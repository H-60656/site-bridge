<script setup lang="ts">
import { computed, onActivated, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { setupStore } from '../../core/store'
import { storeToRefs } from 'pinia'
import { isTauri, invoke } from '@tauri-apps/api/core'
// 导入Tauri的dialog插件（仅桌面端使用）
import { open } from '@tauri-apps/plugin-dialog'
import { storageStatus, openStorageSettings } from '../../core/api'
import type { StorageStatusInfo } from '../../core/api'
import { showShortToast } from '../../core/toast'
import { isRustError, RustErrorCode } from '../../core/rustError'

defineOptions({
  name: 'SetupDownload'
})

const { t } = useI18n()
const router = useRouter()
const setup = setupStore()
const { videoSavePath, imageSavePath, maxConcurrentDownloads } = storeToRefs(setup)

// 是否为 Android 平台
const isAndroid = computed(() => {
  if (!isTauri()) return false
  return /android/i.test(navigator.userAgent)
})

// 存储权限状态。
// Android 11 起 `/storage/emulated/0/Movies` 属 scoped storage，写文件必须拿到
// 「所有文件访问权限」（且只能去系统设置页手动开），所以这里把状态显示出来，
// 点一下直接跳过去 —— 否则用户只会看到「缓存失败」，完全不知道要去授权。
const storageInfo = ref<StorageStatusInfo | null>(null)
const storageBusy = ref(false)

// 并发上限改动：除了写进设置，还得通知 Rust 侧重新调度。
// 光改设置没用 —— 队列那边是按自己的上限算空位的，没人告诉它，用户把 2 调到 5
// 之后排队的任务照样一个都不会被拉起来，看起来就像「设置没生效」。
async function onConcurrencyChange(value: number | string) {
  const count = Number(value) || 2
  await setup.updateSetting('maxConcurrentDownloads', count)
  if (!isTauri()) return
  try {
    await invoke<number>('set_download_concurrency', { maxConcurrent: count })
  } catch (error) {
    console.warn('同步下载并发上限失败', error)
  }
}

async function refreshStorage() {
  if (!isAndroid.value) return
  try {
    storageInfo.value = await storageStatus(videoSavePath.value || '')
  } catch (error) {
    console.warn('读取存储状态失败', error)
  }
}

async function fixStoragePermission() {
  if (storageBusy.value) return
  storageBusy.value = true
  try {
    await openStorageSettings()
    showShortToast(t('setup.downloadPage.storageGrantHint'))
  } catch (error) {
    console.error('打开存储权限设置失败', error)
    // 三种情况要给三种说法，不能一律「这台设备没有设置页」：
    //   1) E_STORAGE_NO_SETTINGS_PAGE —— ROM 真的把两个 action 都删了
    //   2) E_STORAGE_NOT_NEEDED —— 桌面端（这条分支其实到不了，防御性留着）
    //   3) 其它（比如 E_ANDROID_CONTEXT：拿不到上下文）—— 说明是环境问题，
    //      而不是「你的手机不支持」，让用户重试比让他去设置里找更合理
    if (isRustError(error, RustErrorCode.STORAGE_NO_SETTINGS_PAGE)) {
      showShortToast(t('setup.downloadPage.storageNoSettings'))
    } else if (isRustError(error, RustErrorCode.STORAGE_NOT_NEEDED)) {
      // 桌面端本来就不需要授权，提示「已就绪」比报错更准确
      showShortToast(t('setup.downloadPage.storageGranted'))
    } else {
      showShortToast(t('common.error'))
    }
  } finally {
    storageBusy.value = false
  }
}

onMounted(() => {
  void refreshStorage()
})

// 从系统设置页回来时页面不会重建（keep-alive 或路由返回），再量一次
onActivated(() => {
  void refreshStorage()
})

// 返回上一页
const goBack = () => {
  router.back();
}

// 选择视频保存路径
const selectVideoSavePath = async () => {
  let selectedPath: string | null = null

  if (isAndroid.value) {
    // Android 使用原生 SAF 目录选择器（通过 tauri-plugin-device）
    try {
      const result = await invoke<{ path?: string }>('plugin:device|pick_folder', {
        payload: { initialPath: videoSavePath.value || undefined }
      })
      selectedPath = result?.path ?? null
    } catch (error) {
      console.error('选择目录失败:', error)
      return
    }
  } else {
    // 桌面端使用系统对话框
    selectedPath = await open({
      directory: true,
      multiple: false,
      title: t('setup.downloadPage.selectVideoPath')
    }) as string | null
  }

  if (selectedPath) {
    await setup.updateSetting('videoSavePath', selectedPath)
    // 换了目录后权限状态可能变（例如换到不需要授权的目录）
    void refreshStorage()
  }
}

// 选择图片保存路径
const selectImageSavePath = async () => {
  let selectedPath: string | null = null

  if (isAndroid.value) {
    try {
      const result = await invoke<{ path?: string }>('plugin:device|pick_folder', {
        payload: { initialPath: imageSavePath.value || undefined }
      })
      selectedPath = result?.path ?? null
    } catch (error) {
      console.error('选择目录失败:', error)
      return
    }
  } else {
    selectedPath = await open({
      directory: true,
      multiple: false,
      title: t('setup.downloadPage.selectImagePath')
    }) as string | null
  }

  if (selectedPath) {
    await setup.updateSetting('imageSavePath', selectedPath)
  }
}
</script>

<template>
  <div id="setupDownloadView">
    <div class="topBar">
      <div class="goback" @click="goBack">
        <font-awesome-icon icon="fa-solid fa-angle-left" />
      </div>
      <div class="label">
        {{ t('setup.downloadPage.title') }}
      </div>
    </div>
    <!-- 内容区域 -->
    <!-- Android 上写外置存储需要「所有文件访问权限」，这里直接暴露状态并提供入口 -->
    <div v-if="isAndroid" class="item storage-item" @click="fixStoragePermission">
      <div class="label">{{ t('setup.downloadPage.storagePermission') }}</div>
      <div class="path-display" :class="{ warn: storageInfo ? !storageInfo.writable : false }">
        {{ storageInfo ? storageInfo.detail : t('setup.downloadPage.storageChecking') }}
      </div>
      <div v-if="storageInfo && !storageInfo.writable" class="storage-action">
        {{ t('setup.downloadPage.storageGrant') }}
      </div>
    </div>
    <div class="item" @click="selectVideoSavePath">
      <div class="label">{{ t('setup.downloadPage.videoSavePath') }}</div>
      <div class="path-display">{{ videoSavePath || t('setup.downloadPage.notSet') }}</div>
    </div>
    <div class="item" @click="selectImageSavePath">
      <div class="label">{{ t('setup.downloadPage.imageSavePath') }}</div>
      <div class="path-display">{{ imageSavePath || t('setup.downloadPage.notSet') }}</div>
    </div>
    <div class="item">
      <div class="label">{{ t('setup.downloadPage.maxConcurrent') }}</div>
      <div class="slider-row">
        <v-slider v-model="maxConcurrentDownloads" min="1" max="8" step="1" thumb-label color="#00796B" hide-details
          @update:model-value="onConcurrencyChange" class="slider"></v-slider>
        <span class="slider-value">{{ maxConcurrentDownloads }}</span>
      </div>
    </div>
  </div>
</template>

<style lang="scss" scoped>
#setupDownloadView {
  overflow-y: auto;
  padding: calc(60px + env(safe-area-inset-top, 0)) 0 env(safe-area-inset-bottom, 0) 0;
  background-color: var(--color-bg-page);

  &::-webkit-scrollbar-track {
    margin: calc(60px + env(safe-area-inset-top, 0)) 0 env(safe-area-inset-bottom, 0) 0;
  }

  .container {
    padding-top: 20px;
  }
}

.topBar {
  backdrop-filter: blur(10px);
  position: fixed;
  top: 0;
  width: 100%;
  z-index: 400;
  padding-top: env(safe-area-inset-top, 0);
  height: calc(env(safe-area-inset-top, 0) + 60px);
  background-color: var(--color-primary-90);
  color: var(--color-text-on-primary);
  display: flex;
  align-items: center;
  user-select: none;

  .goback {
    padding: 0 16px;
    height: 100%;
    display: flex;
    align-items: center;
    cursor: pointer;

    svg {
      font-size: 1.5rem;
      color: white;
    }

    &:active {
      opacity: 0.7;
    }
  }

  .label {
    font-size: 1.2rem;
    font-weight: 500;
  }
}

.item {
  border-bottom: solid 1px var(--color-border-setting);
  color: var(--color-text-primary);
  font-size: 1rem;
  user-select: none;
  display: flex;
  flex-direction: column;
  width: 100%;
  overflow: hidden;
  padding: 14px;
  cursor: pointer;

  .label {
    margin-bottom: 8px;
  }

  .path-display {
    font-size: 0.8rem;
    color: var(--color-text-muted-light);
    word-break: break-all;

    &.warn {
      color: var(--color-like-active);
    }
  }

  .storage-action {
    margin-top: 8px;
    align-self: flex-start;
    font-size: 0.78rem;
    color: var(--color-primary);
    border: 1px solid var(--color-primary);
    border-radius: 4px;
    padding: 4px 10px;
  }

  .slider-row {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;

    .slider-value {
      font-size: 1.1rem;
      font-weight: 500;
      color: var(--color-primary);
      min-width: 24px;
      text-align: center;
    }

    .slider {
      flex: 1;
    }
  }
}
</style>
