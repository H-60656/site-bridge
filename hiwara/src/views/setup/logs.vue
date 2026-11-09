<script setup lang="ts">
import { ref, onMounted, onActivated } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { showShortToast } from '../../core/toast'
import { clearRecentErrors } from '../../core/errors'
import { getErrorLogs, clearErrorLogs, type ErrorLogRow } from '../../core/database'
import { formatForExport } from '../../core/errorLog'

defineOptions({
  name: 'SetupLogs'
})

const { t } = useI18n()
const router = useRouter()

const logs = ref<ErrorLogRow[]>([])
const expandedId = ref<number | null>(null)
const isSaving = ref(false)
const isSharing = ref(false)
const showClearDialog = ref(false)

const goBack = () => {
  router.back();
}

async function loadLogs() {
  try {
    logs.value = await getErrorLogs()
  } catch (error) {
    console.error('读取错误日志失败:', error)
    logs.value = []
  }
}

onMounted(() => {
  void loadLogs()
})

// 设置子页默认进 keep-alive，停用后再回来 onMounted 不会重跑。
// 与 download.vue / offlineCache.vue 一致，onActivated 也刷一次，
// 否则这期间新落库的错误在列表里看不到。首次进入两个钩子都会触发，
// 多一次 SELECT 无所谓（低频设置页）。
onActivated(() => {
  void loadLogs()
})

/** 另存 .log / 分享共用同一份已脱敏文本。 */
function buildText(): string {
  return formatForExport(logs.value, {
    version: typeof __APP_VERSION__ === 'string' ? __APP_VERSION__ : 'unknown',
  })
}

/** 复用离线缓存页的选目录逻辑：Android 走 SAF，桌面走系统对话框。 */
async function pickDestDir(): Promise<string | null> {
  try {
    if (/android/i.test(navigator.userAgent)) {
      const result = await invoke<{ path?: string }>('plugin:device|pick_folder', {
        payload: { initialPath: undefined },
      })
      return result?.path ?? null
    }
    const { open } = await import('@tauri-apps/plugin-dialog')
    return (await open({ directory: true, multiple: false })) as string | null
  } catch (error) {
    console.error('选择目录失败:', error)
    return null
  }
}

async function saveToFile() {
  if (isSaving.value) return
  isSaving.value = true
  try {
    const dir = await pickDestDir()
    if (!dir) return
    const path = await invoke<string>('save_error_log', {
      directory: dir,
      content: buildText(),
    })
    void showShortToast(t('errorLogs.savedTo', { path }))
  } catch (error) {
    console.error('保存错误日志失败:', error)
    void showShortToast(t('errorLogs.saveFailed'))
  } finally {
    isSaving.value = false
  }
}

/** 文本分享：原生插件 → 浏览器分享 → 桌面剪贴板，最后才提示不支持。 */
async function shareLogs() {
  if (isSharing.value) return
  isSharing.value = true
  // 外层 finally 兜住「原生分享成功就 return」这条早退路径：
  // 若只在内层 try 上挂 finally，Android 分享成功一次后 isSharing 永远为 true，
  // 「分享」按钮就再点不动了。
  try {
    const text = buildText()
    const title = t('errorLogs.title')
    try {
      const result = await invoke<{ success: boolean }>('plugin:device|share', {
        payload: { title, text, url: '' },
      })
      if (result?.success) return
    } catch {
      // 桌面上没有这个命令时静默回退到下面的浏览器/剪贴板路径
    }
    try {
      if (navigator.share) {
        await navigator.share({ title, text })
      } else if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text)
        void showShortToast(t('common.shareSuccess'))
      } else {
        void showShortToast(t('common.shareNotSupported'))
      }
    } catch (error) {
      if ((error as Error)?.name !== 'AbortError') {
        void showShortToast(t('common.shareFailed'))
      }
    }
  } finally {
    isSharing.value = false
  }
}

async function confirmClear() {
  showClearDialog.value = false
  try {
    await clearErrorLogs()
    clearRecentErrors()
    expandedId.value = null
    await loadLogs()
  } catch (error) {
    console.error('清空错误日志失败:', error)
  }
}

function toggleRow(id: number) {
  expandedId.value = expandedId.value === id ? null : id
}

function formatTime(ts: number): string {
  const date = new Date(ts)
  return Number.isNaN(date.getTime()) ? String(ts) : date.toLocaleString()
}
</script>

<template>
  <div id="setupLogsView">
    <div class="topBar">
      <div class="goback" @click="goBack">
        <font-awesome-icon icon="fa-solid fa-angle-left" />
      </div>
      <div class="label">
        {{ t('errorLogs.title') }}
      </div>
    </div>

    <div class="toolbar">
      <span class="count">{{ t('errorLogs.count', { n: logs.length }) }}</span>
      <div class="actions">
        <v-btn variant="text" size="small" :disabled="isSaving || logs.length === 0" @click="saveToFile">
          {{ t('errorLogs.saveToFile') }}
        </v-btn>
        <v-btn variant="text" size="small" :disabled="isSharing || logs.length === 0" @click="shareLogs">
          {{ t('errorLogs.share') }}
        </v-btn>
        <v-btn variant="text" size="small" :disabled="logs.length === 0" @click="showClearDialog = true">
          {{ t('errorLogs.clear') }}
        </v-btn>
      </div>
    </div>

    <div v-if="logs.length === 0" class="empty">
      {{ t('errorLogs.empty') }}
    </div>

    <div v-for="row in logs" :key="row.id" class="logItem" @click="toggleRow(row.id)">
      <div class="meta">
        <span class="time">{{ formatTime(row.timestamp) }}</span>
        <span class="source">[{{ row.source }}]</span>
        <span v-if="row.component" class="component">{{ row.component }}</span>
      </div>
      <div class="message">{{ row.message }}</div>
      <div v-if="expandedId === row.id" class="detail">
        <div v-if="row.info" class="detailLine">info: {{ row.info }}</div>
        <div v-if="row.stack" class="detailLine stack">stack: {{ row.stack }}</div>
      </div>
    </div>

    <v-dialog v-model="showClearDialog" max-width="320" scrim="transparent">
      <v-card>
        <v-card-title>
          {{ t('errorLogs.clearTitle') }}
        </v-card-title>
        <v-card-text>
          {{ t('errorLogs.clearMessage') }}
        </v-card-text>
        <v-divider></v-divider>
        <v-card-actions class="justify-end">
          <v-btn variant="text" @click="showClearDialog = false">
            {{ t('setup.logoutDialog.cancel') }}
          </v-btn>
          <v-btn variant="text" color="#00796B" @click="confirmClear">
            {{ t('setup.logoutDialog.confirm') }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </div>
</template>

<style lang="scss" scoped>
#setupLogsView {
  overflow-y: auto;
  padding: calc(60px + env(safe-area-inset-top, 0)) 0 env(safe-area-inset-bottom, 0) 0;
  background-color: var(--color-bg-page);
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

.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  padding: 8px 14px;
  border-bottom: solid 1px var(--color-border-setting);

  .count {
    font-size: 0.85rem;
    color: var(--color-text-hint);
  }

  .actions {
    display: flex;
    gap: 4px;
  }
}

.empty {
  padding: 48px 14px;
  text-align: center;
  color: var(--color-text-hint);
}

.logItem {
  padding: 10px 14px;
  border-bottom: solid 1px var(--color-border-setting);
  cursor: pointer;
  user-select: none;
  color: var(--color-text-primary);

  .meta {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    font-size: 0.75rem;
    color: var(--color-text-hint);
    margin-bottom: 4px;
  }

  .source {
    color: var(--color-primary, #00796b);
  }

  .message {
    font-size: 0.9rem;
    word-break: break-word;
  }

  .detail {
    margin-top: 8px;
    padding: 8px;
    background-color: var(--color-bg-page);
    border-radius: 4px;
  }

  .detailLine {
    font-size: 0.78rem;
    color: var(--color-text-hint);
    word-break: break-word;
    white-space: pre-wrap;

    &.stack {
      margin-top: 6px;
      font-family: monospace;
    }
  }
}
</style>
