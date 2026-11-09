<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch, provide } from 'vue';
import { useRouter, useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import videoPlayer from '../component/player/videoPlayer.vue';
import infoView from '../component/player/info.vue';
import commentView from '../component/player/comment.vue';
import recommend from '../component/player/recommend.vue';
import { useAutoStatusBar } from '../composables/useAutoStatusBar';
import { Swiper, SwiperSlide } from 'swiper/vue';
import type { Swiper as SwiperType } from 'swiper';
import 'swiper/swiper-bundle.css';
import {
  getVideoInfo as api_getVideoInfo,
  getVideoFileSQ as api_getVideoFileSQ,
  addAria2Download,
  buildAria2Filename,
  ensureProxyPort,
  proxiedStream,
  resetDnsCache,
  checkLocalFile,
  localFileUrl,
  isPlayable
} from '../core/api';
import type { IwaraResponse } from '../core/api/iwara';
import { showShortToast } from '../core/toast';
import { setupStore } from '../core/store';
import { insertVideoHistory, getVideoHistoryProgress, updateVideoHistoryProgress, getDownloadCacheById } from '../core/database';
import type { DownloadCacheRecord } from '../core/database';
import loadingHuawu from '../component/loadingHuawu.vue';
import errorHuawu from '../component/errorHuawu.vue';

const { t } = useI18n();

// 设置组件名称，确保与路由name一致
defineOptions({
  name: 'Player'
})

const router = useRouter();
const route = useRoute();

// 从路由查询参数获取 isAI（由前一个页面传入），不存在时默认为 false
const isAI = ref(route.query.isAI === 'true');

const tab = ref('info');  // 当前选中的tab
const tab2 = ref('recommend');  // 当前选中的tab
const id = ref(route.params.id);  // 视频id
// view-side 侧边栏是否已获取到推荐数据（独立于 main 的 videoInfoState）
const sideDataLoaded = ref(false);
const onSideDataLoaded = () => {
  sideDataLoaded.value = true;
};
const title = ref<string>('');   // 视频标题
const synopsis = ref<string>('');  // 视频简介
const poster = ref<string>(''); //视频封面
const playNum = ref<number>(0);  // 播放次数
const likeNum = ref<number>(0);  // 点赞数
const createdAt = ref<string>('');  // 创建时间
const isLike = ref(false);  // 是否已点赞
const tags = ref<string[]>([]);  // 标签
const authorname = ref<string>('');  // 作者名称
const username = ref<string>(''); // 用户名
const avatar = ref<string>('');   // 作者头像
const uid = ref<string>('');  // 作者ID
const fansNum = ref<number>(0);   // 作者粉丝数（无API）
const videoNum = ref<number>(0);  // 作者视频数（无API）
const isFollow = ref(false);  // 是否已关注
const slug = ref<string>('');
const fileExtension = ref('.mp4'); // 视频文件扩展名，用于 aria2 下载

interface VideoFileItem {
  id: string;
  name: string;
  server: string;
  type: string;
  view: string;
  download: string;
}
/**
 * `api_getVideoFileSQ` 返回数组里元素的真实形状。
 * Iwara 没有公开 schema（见 core/api/iwara.ts 的 IwaraPayload 注释），
 * 这里只声明本文件真正读的字段，多出来的字段忽略。
 */
interface VideoFileRaw {
  id: string;
  name: string;
  type: string;
  src?: { view?: string; download?: string };
}

const videoFile = ref<VideoFileItem[]>([]);
const videoSelect = ref<number>(0);
const showDefinitionDialog = ref(false); // 控制清晰度选择对话框显示

// 聚合状态：'failed' | 'loading' | 'success'
type VideoInfoState = 'failed' | 'loading' | 'success';
const videoInfoState = ref<VideoInfoState>('loading');
// 是否正在切换服务器
const isRefreshingServer = ref(false)
// 播放器组件的引用（「重新加载」时可能需要直接驱动它）
/** videoPlayer 暴露出来的方法里，本文件只用到 reloadSource（见 `:624`）。 */
interface VideoPlayerExposed {
  reloadSource?: () => void;
}
const playerRef = ref<VideoPlayerExposed | null>(null)
// 本地缓存文件的播放地址：非空时优先于网络流
const localSrc = ref<string>('')
// 降级标记：这次播放完全靠本地缓存文件起来的（没拿到网络的视频信息）
// 用来关掉一切需要联网的区块（推荐、评论、服务器/清晰度切换、点赞关注下载）
const localOnly = ref(false)
// 命中的缓存记录：降级时拿它的 title / author / cover_url 当兜底文案
const localCache = ref<DownloadCacheRecord | null>(null)
// 断点续播：起播位置（秒）。0 表示从头播
const resumePosition = ref(0)

// 读这个作品上次看到哪儿。失败/无记录一律回到 0（从头播），绝不让它阻断播放
async function loadResumePosition(videoId: string | string[]): Promise<void> {
  const key = Array.isArray(videoId) ? String(videoId[0] || '') : String(videoId || '')
  if (!key) {
    resumePosition.value = 0
    return
  }
  try {
    const progress = await getVideoHistoryProgress(key)
    // 剩下的判断（是否落在片尾 3 秒内）交给播放器，这里只负责取数
    resumePosition.value = progress.position > 0 ? progress.position : 0
  } catch (error) {
    console.warn('[player] 读取播放进度失败', error)
    resumePosition.value = 0
  }
}

// 播放器节流上报进度 → 写库。写失败只告警：进度是附加能力，不能打断播放
async function handleProgress(payload: { currentTime: number; duration: number }): Promise<void> {
  const key = Array.isArray(id.value) ? String(id.value[0] || '') : String(id.value || '')
  if (!key) return
  try {
    await updateVideoHistoryProgress(key, payload.currentTime, payload.duration)
  } catch (error) {
    console.warn('[player] 写入播放进度失败', error)
  }
}

// 查一遍这个视频本地有没有完整文件，有就把播放地址换成 /local
//
// 判据是「库里有完成记录 + 文件大小对得上」，而不是「路径非空」——
// 文件可能被外部删掉或被系统清理，仅凭记录会拿到一个 404 的地址。
// 返回是否命中，调用方（尤其断网降级那条路）要据此决定下一步。
async function resolveLocalSource(videoId: string): Promise<boolean> {
  localSrc.value = ''
  localCache.value = null
  try {
    const cached = await getDownloadCacheById(videoId)
    if (!cached || !cached.filePath) return false
    // 还在下的文件不能当缓存用。边看边下的时候，磁盘上那份是**正在变长**的半成品：
    // /local 只会按当前长度给 Range，而 mp4 的 moov（索引）通常压在文件尾部，
    // 放出来的结果就是「画面卡在第一帧」或者直接报解码错误 —— 用户会以为下载坏了。
    // 库里 status 是 completed 才说明这份文件已经收尾、长度不会再变。
    if (cached.status !== 'completed') {
      return false
    }
    const integrity = await checkLocalFile(cached.filePath, cached.fileSize || 0)
    if (!isPlayable(integrity)) {
      console.warn('[local] 缓存文件不可用：', integrity.verdict, integrity.detail)
      return false
    }
    const url = await localFileUrl(cached.filePath)
    if (!url) return false
    localSrc.value = url
    localCache.value = cached
    return true
  } catch (error) {
    console.warn('[local] 检查本地缓存失败', error)
    return false
  }
}

// 拿缓存记录里的字段凑一个能渲染的页面（断网/接口挂掉时的降级路径）。
// 缺什么就留空，绝不编内容 —— info.vue 对空串是安全的（avatar 空串会走默认头像）。
function applyLocalFallback(cached: DownloadCacheRecord | null) {
  localOnly.value = true
  title.value = cached?.title || ''
  authorname.value = cached?.author || ''
  poster.value = cached?.img || ''
  // 播放数/点赞数库里存的是字符串，转成数字；转不出来就当 0
  const views = Number(cached?.viewNum || 0)
  playNum.value = Number.isFinite(views) ? views : 0
  const likes = Number(cached?.likeNum || 0)
  likeNum.value = Number.isFinite(likes) ? likes : 0
  isAI.value = !!cached?.ai
  // 这些只有接口才给，降级时保持空/默认
  synopsis.value = ''
  tags.value = []
  createdAt.value = ''
  uid.value = ''
  username.value = ''
  avatar.value = ''
  fansNum.value = 0
  videoNum.value = 0
  isFollow.value = false
  isLike.value = false
  // 没有服务器列表，播放器那边的服务器/清晰度入口要能容忍空数组
  videoFile.value = []
  videoSelect.value = 0
}

// 网络这条线断了之后的兜底：只要本地有能播的缓存文件，就降级成「纯本地播放」。
// 返回 true 表示已经成功进入降级播放状态（调用方不要再报错）。
async function tryLocalOnlyFallback(): Promise<boolean> {
  if (localOnly.value) return true
  const hit = await resolveLocalSource(id.value as string)
  if (!hit || !localSrc.value) return false
  applyLocalFallback(localCache.value)
  videoInfoState.value = 'success'
  // 侧边栏依赖网络，降级时直接认为「已加载完」，别再挂着转圈
  sideDataLoaded.value = true
  // 降级态同样要能续播：进度跟网络无关，库里有什么就用什么
  await loadResumePosition(id.value)
  showShortToast(t('player.offlinePlayback'))
  return true
}


// 当前选中的视频文件信息
const currentServer = computed(() => {
  return videoFile.value[videoSelect.value]?.server || '';
});
const currentDefinition = computed(() => {
  return videoFile.value[videoSelect.value]?.name || '';
});
const currentVideoSrc = computed(() => {
  // 本地缓存优先：磁盘上有完整文件时直接读本地（走 /local 转发，支持 Range），
  // 省掉一次跨网取流，也避开 CDN 边缘 IP 下线导致的播放失败。
  if (localSrc.value) return localSrc.value;
  return videoFile.value[videoSelect.value]?.view || '';
});
const currentDownloadUrl = computed(() => {
  return videoFile.value[videoSelect.value]?.download || '';
});

// --- Swiper 联动逻辑 ---
// 左侧主内容区 Swiper（info / comment）
const swiperInstance = ref<SwiperType | null>(null);

const onSwiper = (swiper: SwiperType) => {
  swiperInstance.value = swiper;
};

watch(tab, (newVal) => {
  if (swiperInstance.value) {
    const targetIndex = newVal === 'info' ? 0 : 1;
    if (swiperInstance.value.activeIndex !== targetIndex) {
      swiperInstance.value.slideTo(targetIndex);
    }
  }
});

const onSlideChange = (swiper: SwiperType) => {
  tab.value = swiper.activeIndex === 0 ? 'info' : 'comment';
};

// 右侧侧边栏 Swiper（recommend / comment）
const swiperInstance2 = ref<SwiperType | null>(null);

const onSwiper2 = (swiper: SwiperType) => {
  swiperInstance2.value = swiper;
};

watch(tab2, (newVal) => {
  if (swiperInstance2.value) {
    const targetIndex = newVal === 'recommend' ? 0 : 1;
    if (swiperInstance2.value.activeIndex !== targetIndex) {
      swiperInstance2.value.slideTo(targetIndex);
    }
  }
});

const onSlideChange2 = (swiper: SwiperType) => {
  tab2.value = swiper.activeIndex === 0 ? 'recommend' : 'comment';
};
// --- End Swiper 联动逻辑 ---

const goBack = () => {
  router.back();
};
provide('goBack', goBack);
const goHome = () => {
  router.replace('/');
};
provide('goHome', goHome);

// 自动状态栏文字颜色自适应（根据 --color-primary-90 亮度判断）
const { forceUpdate: forceStatusBarStyle } = useAutoStatusBar({ cssVar: '--color-primary-90' })

// 全屏进入/退出后：重新应用状态栏样式 + 同步桌面/移动端布局状态
// 1) 避免退出沉浸模式时系统把状态栏图标颜色重置回默认（浅色模式下为黑色）；
// 2) 避免退出全屏后 isDesktop 残留 true，界面停留在平板/PC 布局。
const onFullscreenChange = () => {
  forceStatusBarStyle();
  updateDesktopState();
};

// 获取视频信息
const fetchVideoInfo = async () => {
  videoInfoState.value = 'loading'; // 开始加载
  // 断点续播：必须在设置播放地址（fetchVideoFile 里填 videoFile）之前把断点查出来，
  // 否则播放器先以 initialTime=0 完成一次「起播定位」，等断点晚到就已经错过了，
  // 表现为「有时能续播、有时从头播」。本地库查询很快，放在网络请求之前不拖慢首屏。
  await loadResumePosition(id.value)
  try {
    // 若站点归属判定错误（API 返回 301 重定向）则自动切换站点重试一次
    let res: IwaraResponse;
    try {
      res = await api_getVideoInfo(id.value as string, isAI.value);
    } catch (error) {
      // 以错误站点（Referer/X-Site）请求时，api.iwara.tv 会对归属他站的作品返回 301，
      // 切换站点（isAI）后重试即可正常获取
      const retryMessage = error instanceof Error ? error.message : String(error);
      if (retryMessage.includes('301')) {
        isAI.value = !isAI.value;
        router.replace({ query: { ...route.query, isAI: isAI.value ? 'true' : 'false' } });
        res = await api_getVideoInfo(id.value as string, isAI.value);
      } else {
        throw error;
      }
    }
    // console.log(res);
    if (res.ok) {
      const data = res.data;
      title.value = data.title || '';
      synopsis.value = data.body || '';
      playNum.value = data.numViews || 0;
      likeNum.value = data.numLikes || 0;
      isLike.value = data.liked || false;
      slug.value = data.slug || '';
      // 修改: 直接传递原始时间字符串，由 info 组件格式化
      createdAt.value = data.createdAt || '';
      // 处理标签
      if (data.tags && Array.isArray(data.tags)) {
        tags.value = data.tags.map((tag: { id: string }) => tag.id);
      } else {
        tags.value = [];
      }
      // 处理作者信息
      if (data.user) {
        authorname.value = data.user.name || '';
        username.value = data.user.username || '';
        uid.value = data.user.id || '';
        avatar.value = data.user.avatar ? `https://i.iwara.tv/image/avatar/${data.user.avatar.id}/${data.user.avatar.name}` : '';
        isFollow.value = data.user.following || false;
      }
      // 获取视频封面
      if (data.file && data.file.id) {
        // 使用 API 返回的 thumbnail 索引，如果不存在则默认为 0
        const thumbnailIndex = data.thumbnail ?? 0;
        poster.value = `https://i.iwara.tv/image/thumbnail/${data.file.id}/thumbnail-${String(thumbnailIndex).padStart(2, '0')}.jpg`;
      }
      // 获取视频文件
      let extension = '.mp4'; // 默认扩展名
      if (data.file?.name) {
        const lastDotIndex = data.file.name.lastIndexOf('.');
        if (lastDotIndex !== -1) {
          extension = data.file.name.substring(lastDotIndex);
        }
      }
      fileExtension.value = extension;
      const filename = `Iwara - ${data.title} [${data.id}]${extension}`;
      await fetchVideoFile(data.fileUrl, filename);
      // 本地有完整缓存就优先放本地（解析失败不影响在线播放）
      await resolveLocalSource(data.id);

      // 数据获取成功
      videoInfoState.value = 'success';

      // 添加视频历史记录
      try {
        // 解析 createdAt 为时间戳
        const createTimeTimestamp = data.createdAt ? new Date(data.createdAt).getTime() : 0;

        await insertVideoHistory(
          data.id,
          data.title || '',
          data.user?.name || '',
          poster.value,
          data.file?.duration || 0, // 视频时长（秒）
          createTimeTimestamp, // 作品发布时间
          data.siteId === 'iwara_ai' // 是否为AI站（依据 API 返回的 siteId 判定）
        );
      } catch (error) {
        console.error('添加视频历史记录失败:', error);
      }
    } else {
      console.error(`状态码：${res.status}`, `错误信息：${res.data?.message ?? 'unknown'}`);
      // 接口挂了不代表看不了：本地有完整缓存就直接离线起播
      if (!(await tryLocalOnlyFallback())) {
        showShortToast(t('player.fetchInfoFailed'));
        videoInfoState.value = 'failed';
      }
    }
  } catch (error) {
    console.error(error);
    // 断网/超时同样先试本地缓存，别让用户对着「加载失败」干瞪眼
    if (!(await tryLocalOnlyFallback())) {
      showShortToast(t('player.fetchInfoFailed'));
      videoInfoState.value = 'failed';
    }
  }
};
fetchVideoInfo();
// 获取视频文件
async function fetchVideoFile(url: string, filename: string) {
  try {
    // 必须先等到本地转发端口，否则下面 proxiedStream() 会静默退回直连 CDN ——
    // 那条路在 DNS 被污染的网络里必然失败，而且看起来只像「加载失败」，没有线索。
    await ensureProxyPort();
    const res = await api_getVideoFileSQ(url, filename, isAI.value)
    // console.log(res);
    // 补全逻辑：解析并存储视频文件信息
    if (res.ok && res.data && Array.isArray(res.data)) {
      videoFile.value = res.data.map((item: VideoFileRaw) => {
        // 从 view URL 中提取 server 名称 (例如: //hime.iwara.tv/... -> hime)
        let server = 'unknown';
        if (item.src && item.src.view) {
          const match = item.src.view.match(/\/\/([^.]+)\./);
          if (match && match[1]) {
            server = match[1];
          }
        }
        return {
          id: item.id,
          name: item.name,
          server: server,
          type: item.type,
          // 播放与下载都经本机 bridge 转发：手机侧解析不到这些 CDN 主机，
          // 而且 bridge 会带上正确的 Referer / X-Site 并透传 Range。
          view: proxiedStream(item.src?.view || '', isAI.value ? 'www.iwara.ai' : 'www.iwara.tv'),
          download: proxiedStream(item.src?.download || '', isAI.value ? 'www.iwara.ai' : 'www.iwara.tv')
        };
      });
      // console.log('Processed video files:', videoFile.value);

      // 根据 store 中的 definition 值设置 videoSelect
      const setup = setupStore();
      const targetDefinition = setup.definition;
      // console.log('Target definition:', targetDefinition);
      const selectedIndex = videoFile.value.findIndex(file => file.name === targetDefinition);
      if (selectedIndex !== -1) {
        videoSelect.value = selectedIndex;
      } else {
        // 如果找不到匹配的，默认选择第一个
        videoSelect.value = 0;
      }
      // console.log(videoFile.value[videoSelect.value])
    }
  } catch (error) {
    showShortToast(t('player.fetchFileFailed'));
    console.error('获取视频文件失败：', error);
  }
}
// 重试加载视频信息
const retryFetchVideoInfo = () => {
  fetchVideoInfo();
};

function definitionTextFormat(text: string): string {
  // 如果输入是数字，返回值后面加个P
  if (!isNaN(Number(text))) {
    return `${text}P`;
  }
  // 如果输入是Source，返回原画
  if (text === 'Source') {
    return t('player.original');
  }
  // 其他情况返回原文本
  return text;
}

// 选择清晰度
const selectDefinition = async (index: number) => {
  // 降级播放时没有服务器列表，任何档位都不存在，直接忽略
  if (!videoFile.value[index]) {
    showDefinitionDialog.value = false;
    return;
  }
  // 如果选择的清晰度与当前相同,则不执行切换
  if (index === videoSelect.value) {
    showDefinitionDialog.value = false;
    return;
  }

  videoSelect.value = index;
  showDefinitionDialog.value = false;
  // 用户明确换了清晰度，就按他选的走网络流；本地文件只对应它自己那一档
  localSrc.value = '';

  // 同步到 store 和数据库
  const setup = setupStore();
  await setup.updateSetting('definition', videoFile.value[index].name);

  showShortToast(t('player.switchedTo', { definition: definitionTextFormat(videoFile.value[index].name) }));
};

// 过滤并排序视频文件列表
const sortedVideoFiles = computed(() => {
  // 先过滤掉 preview
  const filtered = videoFile.value.filter(file => file.name.toLowerCase() !== 'preview');

  // 排序函数
  return filtered.sort((a, b) => {
    // Source(原画)排最后
    if (a.name === 'Source' && b.name !== 'Source') return 1;
    if (a.name !== 'Source' && b.name === 'Source') return -1;

    // 都是数字类型,按数值大小排序
    const aNum = Number(a.name);
    const bNum = Number(b.name);
    if (!isNaN(aNum) && !isNaN(bNum)) {
      return aNum - bNum;
    }

    // 其他情况保持原顺序
    return 0;
  });
});

// 获取排序后文件在原数组中的索引
const getOriginalIndex = (file: VideoFileItem) => {
  return videoFile.value.findIndex(f => f.id === file.id);
};

// 刷新视频文件列表（切换服务器 / 重新加载，最多重试 10 次）
//
// `force` 为真时即使主机名没变也把地址换掉：同一台花名主机换 IP、或本地转发
// 换了一台活着的边缘时，服务器名不变但底层地址已经不同 —— 早先「主机名相同
// 就放弃」的写法会把这种情况漏掉，表现就是「点了重新加载没反应」。
const refreshVideoFile = async (force = false) => {
  // 切换中防止重复点击
  if (isRefreshingServer.value) return
  const maxRetries = 10
  const originalServer = currentServer.value
  const currentDefName = videoFile.value[videoSelect.value]?.name

  isRefreshingServer.value = true

  for (let attempt = 0; attempt < maxRetries; attempt++) {
    try {
      const res = await api_getVideoInfo(id.value as string, isAI.value)
      if (!res.ok || !res.data?.fileUrl) continue

      let extension = '.mp4'
      if (res.data.file?.name) {
        const lastDotIndex = res.data.file.name.lastIndexOf('.')
        if (lastDotIndex !== -1) {
          extension = res.data.file.name.substring(lastDotIndex)
        }
      }
      const filename = `Iwara - ${res.data.title} [${res.data.id}]${extension}`

      const fileRes = await api_getVideoFileSQ(res.data.fileUrl, filename, isAI.value)
      if (!fileRes.ok || !fileRes.data || !Array.isArray(fileRes.data)) continue

      // 在返回数据中找当前清晰度对应的文件
      const matchedItem = fileRes.data.find(
        (item: VideoFileRaw) => item.name === currentDefName
      )

      if (matchedItem) {
        // 提取新服务器名
        let newServer = 'unknown'
        if (matchedItem.src && matchedItem.src.view) {
          const match = matchedItem.src.view.match(/\/\/([^.]+)\./)
          if (match && match[1]) newServer = match[1]
        }

        if (newServer !== originalServer || force) {
          // 找到不同服务器（或强制刷新）→ 更新当前清晰度的 view/download URL 和 server 名
          // 与首次拉取一样，先确认转发端口在，否则拼出来的是直连 CDN 的地址。
          await ensureProxyPort()
          const newViewUrl = proxiedStream(matchedItem.src.view, isAI.value ? 'www.iwara.ai' : 'www.iwara.tv')
          const newDownloadUrl = proxiedStream(matchedItem.src.download, isAI.value ? 'www.iwara.ai' : 'www.iwara.tv')
          videoFile.value = videoFile.value.map((file, index) => {
            if (index === videoSelect.value) {
              return { ...file, view: newViewUrl, download: newDownloadUrl, server: newServer }
            }
            return file
          })
          isRefreshingServer.value = false
          if (newServer !== originalServer) {
            showShortToast(t('player.switchComplete'))
          }
          return
        }

      }
    } catch (error) {
      console.error('刷新服务器列表失败:', error)
    }
  }

  // 10 次重试后服务器仍相同，不更新 URL（无提示）
  isRefreshingServer.value = false
}

// 播放器点了「重新加载」
//
// 失败通常是流地址本身废了（本地转发那一轮候选边缘全失败、或 DNS 缓存里的
// IP 正好下线），所以不能只让 <video> 再 load 一次同一个 URL。这里重新走
// 一遍「详情 → 清晰度清单 → 重新解析 IP」拿新地址。
//
// 若拿到的地址和旧的完全一样（同一主机、同一 fileUrl），props 不变、
// player 内部的 watcher 不会触发，需要主动让它 reloadSource() 一次，
// 否则界面会一直卡在「加载失败」—— 这正是之前「只能退出去重进」的原因。
const handlePlayerRetry = async () => {
  if (isRefreshingServer.value) return

  // 降级播放中点了重试：说明用户想回网络流，整页按正常流程重新拉一次详情
  if (localOnly.value) {
    localOnly.value = false
    localSrc.value = ''
    await fetchVideoInfo()
    return
  }

  const beforeSrc = videoFile.value[videoSelect.value]?.view || ''

  // 正在放本地文件却失败了：文件本身可能被删/被截断，先把本地方案撤掉，
  // 退回网络流，这样至少还能看（否则重试永远撞同一个坏文件）。
  if (localSrc.value) {
    console.warn('[local] 本地文件播放失败，改走网络流')
    localSrc.value = ''
  }

  // 先清 DNS 缓存：不清的话重试还是用那个已下线的 IP
  await resetDnsCache()
  await ensureProxyPort()

  await refreshVideoFile(true)

  const afterSrc = videoFile.value[videoSelect.value]?.view || ''
  if (afterSrc && afterSrc === beforeSrc) {
    playerRef.value?.reloadSource?.()
  }
}

const likeTrigger = (val: boolean) => {
  isLike.value = val;
  // 降级播放时没有登录态，也没有下载地址：点赞只改本地样式，别去发请求
  if (localOnly.value) return;
  if (val) {
    // 点赞时触发 aria2 下载
    addAria2DownloadTask();
  }
}

/**
 * 向 aria2 发送添加下载任务的请求
 * 从 store 读取 aria2 配置，按 标题[id]username.扩展名 格式命名文件
 * 仅在 aria2 启用且推送失败时提示用户
 */
async function addAria2DownloadTask() {
  const setup = setupStore();
  // 检查 aria2 开关是否开启
  if (!setup.aria2Switch) {
    return;
  }
  // 检查是否有下载链接
  const downloadUrl = currentDownloadUrl.value;
  if (!downloadUrl) {
    console.warn('aria2 下载失败: 未获取到下载链接');
    return;
  }
  // 检查 RPC 地址是否已配置
  if (!setup.aria2Rpc || setup.aria2Rpc.trim() === '') {
    console.warn('aria2 下载失败: 未配置 RPC 地址');
    return;
  }

  // 构建文件名: 标题[id]username.扩展名
  const filename = buildAria2Filename(
    title.value,
    id.value as string,
    username.value,
    fileExtension.value
  );


  const result = await addAria2Download(
    setup.aria2Rpc,
    setup.aria2Token || null,
    downloadUrl,
    setup.aria2Download,
    filename
  );

  if (!result.ok) {
    console.error('aria2 下载任务添加失败:', result.error);
    showShortToast(t('player.aria2Failed'));
  }
}
const followTrigger = (val: boolean) => {
  isFollow.value = val;
}

// 桌面端检测（>=720px），用于条件渲染
const isDesktop = ref(window.innerWidth >= 720);

// 统一同步桌面/移动端布局状态。
// 同时依赖 mql change、resize、orientationchange、fullscreenchange 多个信号，
// 避免 Android WebView 在全屏/横竖屏切换时 matchMedia change 事件漏发，
// 导致退出全屏后 isDesktop 残留 true，界面停留在平板/PC 布局。
const updateDesktopState = () => {
  const desktop = window.innerWidth >= 720;
  // 仅在从桌面布局切换回移动端布局时，重置 tab 防止评论 slide 仍处于选中状态；
  // 通过旧值 isDesktop 判断“真切换”，避免移动端软键盘弹出触发 resize 时误把评论页重置回简介页
  if (!desktop && isDesktop.value && tab.value === 'comment') {
    tab.value = 'info';
  }
  isDesktop.value = desktop;
};

const mql = window.matchMedia('(min-width: 720px)');
const onMqlChange = () => {
  updateDesktopState();
};

onMounted(() => {
  mql.addEventListener('change', onMqlChange);
  document.addEventListener('fullscreenchange', onFullscreenChange);
  window.addEventListener('resize', updateDesktopState);
  window.addEventListener('orientationchange', updateDesktopState);
});
onUnmounted(() => {
  mql.removeEventListener('change', onMqlChange);
  document.removeEventListener('fullscreenchange', onFullscreenChange);
  window.removeEventListener('resize', updateDesktopState);
  window.removeEventListener('orientationchange', updateDesktopState);
});
</script>
<template>
  <div id="playerView">
    <div class="view-main">
      <div class="topBar"></div>
      <div class="video-player-wrapper">
        <videoPlayer ref="playerRef" class="video-player" :poster="poster" :src="currentVideoSrc" :title="title" :server="currentServer"
          :video-files="videoFile" :current-definition-index="videoSelect" :is-refreshing-server="isRefreshingServer"
          :is-like="isLike" :vid="id as string" :like-num="likeNum"
          :username="username" :author-name="authorname" :play-num="playNum"
          :initial-time="resumePosition"
          @refresh-server="refreshVideoFile()" @definition-change="selectDefinition" @like="likeTrigger"
          @retry="handlePlayerRetry" @progress="handleProgress" />
      </div>

      <!-- 加载中 -->
      <div class="status-view" v-if="videoInfoState === 'loading'">
        <loadingHuawu>{{ t('player.loading') }}</loadingHuawu>
      </div>
      <!-- 加载失败 -->
      <div class="status-view" v-else-if="videoInfoState === 'failed'">
        <errorHuawu>{{ t('player.failed') }}</errorHuawu>
        <!-- 重试入口：原来这里只有一个 huawu 图，用户除了退出重进没有别的办法 -->
        <button class="retry-btn" type="button" @click="retryFetchVideoInfo">
          {{ t('common.retry') }}
        </button>
      </div>
      <!-- 加载成功：视频信息 + Swiper 内容 -->
      <div class="video-info" v-else>
        <!-- 纯本地播放：没有网络的视频信息，给个轻提示解释为什么下面都是空的 -->
        <div v-if="localOnly" class="local-only-badge">
          <font-awesome-icon icon="fa-solid fa-download" />
          <span>{{ t('player.offlinePlayback') }}</span>
        </div>
        <div class="tabs">
          <div class="tabs-bar">
            <v-tabs class="left" v-model="tab" color="#00796B" density="comfortable">
              <v-tab value="info">{{ t('player.infoTab') }}</v-tab>
              <v-tab v-if="!isDesktop && !localOnly" value="comment">{{ t('player.commentTab') }}</v-tab>
            </v-tabs>
            <div class="right" v-if="videoFile.length > 0">
              <span v-ripple @click="refreshVideoFile()" :class="{ 'right-btn-disabled': isRefreshingServer }">
                <template v-if="isRefreshingServer">
                  <v-progress-circular :size="16" :width="2" color="inherit" indeterminate />
                </template>
                <template v-else>
                  <font-awesome-icon icon="fa-solid fa-server" />{{ currentServer }}
                </template>
              </span>
              <span v-ripple @click="showDefinitionDialog = true">
                <font-awesome-icon icon="fa-solid fa-film" />{{ definitionTextFormat(currentDefinition) }}
              </span>
            </div>
          </div>
          <v-divider></v-divider>
        </div>
        <div class="tabs-content">
          <swiper class="tabs-window" :slides-per-view="1" :space-between="0" @swiper="onSwiper"
            @slide-change="onSlideChange">
            <swiper-slide>
              <!-- 纯本地播放：infoView 内部无条件挂载了 recommend（会联网），
                   这里不能复用它，改成一个只读的本地信息块。 -->
              <div v-if="localOnly" class="local-info">
                <div class="local-info-title">{{ title || t('player.unknownTitle') }}</div>
                <div v-if="authorname" class="local-info-author">{{ authorname }}</div>
                <div class="local-info-meta">
                  <span v-if="playNum > 0">{{ playNum }}{{ t('offlineCache.views') }}</span>
                  <span v-if="likeNum > 0">{{ likeNum }}{{ t('offlineCache.likes') }}</span>
                </div>
                <div class="local-info-tip">{{ t('player.offlinePlayback') }}</div>
              </div>
              <infoView v-else :title="title" :synopsis="synopsis" :playNum="playNum" :likeNum="likeNum" :createdAt="createdAt"
                :isLike="isLike" :tags="tags" :authorname="authorname" :username="username" :avatar="avatar"
                :fansNum="fansNum" :videoNum="videoNum" :isFollow="isFollow" :vid="id as string" :uid="uid"
                :download="currentDownloadUrl" :slug="slug" :poster="poster" @like="likeTrigger" @follow="followTrigger" />
            </swiper-slide>
            <swiper-slide v-if="!isDesktop && !localOnly">
              <commentView :vid="id as string" :isAI="isAI" />
            </swiper-slide>
          </swiper>
        </div>
        <!-- 清晰度选择对话框 -->
        <v-dialog v-model="showDefinitionDialog" max-width="400">
          <v-card>
            <v-card-title class="text-center">
              {{ t('player.selectDefinition') }}
            </v-card-title>
            <v-divider></v-divider>
            <v-list>
              <v-list-item v-for="file in sortedVideoFiles" :key="file.id"
                @click="selectDefinition(getOriginalIndex(file))" :active="getOriginalIndex(file) === videoSelect">
                <template v-slot:prepend>
                  <v-icon icon="fa-solid fa-film"></v-icon>
                </template>
                <v-list-item-title>{{ definitionTextFormat(file.name) }}</v-list-item-title>
                <template v-slot:append v-if="getOriginalIndex(file) === videoSelect">
                  <v-icon color="primary" icon="fa-solid fa-check"></v-icon>
                </template>
              </v-list-item>
            </v-list>
          </v-card>
        </v-dialog>
      </div>
    </div>
    <div class="view-side">
      <!-- 纯本地播放：推荐/评论都要联网，整块不挂载，省得对着转圈 -->
      <div v-if="localOnly" class="status-view local-only-side">
        <span>{{ t('player.offlinePlayback') }}</span>
      </div>
      <template v-else>
        <!-- 加载中 -->
        <div class="status-view" v-show="videoInfoState === 'loading' || (videoInfoState === 'success' && !sideDataLoaded)">
          <loadingHuawu>{{ t('player.loading') }}</loadingHuawu>
        </div>
        <!-- 加载失败 -->
        <div class="status-view" v-show="videoInfoState === 'failed'">
          <errorHuawu>{{ t('player.failed') }}</errorHuawu>
        </div>
        <!-- 加载成功 / side 已有数据 -->
        <div class="view-side-content" v-show="sideDataLoaded && videoInfoState === 'success'">
          <div class="tabs">
            <div class="tabs-bar">
              <v-tabs class="left" v-model="tab2" color="#00796B" density="comfortable">
                <v-tab value="recommend">{{ t('player.recommendTab') }}</v-tab>
                <v-tab value="comment">{{ t('player.commentTab') }}</v-tab>
              </v-tabs>
            </div>
            <v-divider></v-divider>
          </div>
          <div class="tabs-content">
            <swiper class="tabs-window" :slides-per-view="1" :space-between="0" @swiper="onSwiper2"
              @slide-change="onSlideChange2">
              <swiper-slide>
                <recommend :vid="id as string" :uid="uid" :isAI="isAI" @data-loaded="onSideDataLoaded" />
              </swiper-slide>
              <swiper-slide>
                <commentView :vid="id as string" :isAI="isAI" />
              </swiper-slide>
            </swiper>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>
<style lang="scss" scoped>
@use '../assets/mixins' as *;

#playerView {
  background-color: var(--color-bg-page);
  display: flex;
}

.view-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.view-side {
  flex: 0 0 auto;
  width: clamp(380px, 25vw, 580px);
  display: flex;
  flex-direction: column;
  overflow: hidden;

  @include down(md) {
    display: none;
  }

  @media (orientation: portrait) {
    display: none;
  }
}

.view-side-content {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.topBar {
  height: env(safe-area-inset-top, 0);
  width: 100%;
  background-color: #000;
}

.video-player-wrapper {
  position: relative;
  width: 100%;

  @include up(md) {
    @media (orientation: landscape) {
      max-height: 66.67vh;
    }
  }
}

.video-player {
  width: 100%;
  aspect-ratio: 16 / 9;
  display: block;

  @include up(md) {
    @media (orientation: landscape) {
      max-height: 66.67vh;
    }
  }
}

/* 加载/失败 状态容器 */
.status-view {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
}

/* 加载失败页的重试按钮：跟着 huawu 图下面走，别抢主色 */
.retry-btn {
  margin-top: 16px;
  padding: 8px 24px;
  font-size: 0.85rem;
  color: var(--color-primary);
  background: transparent;
  border: 1px solid var(--color-primary);
  border-radius: 20px;
  cursor: pointer;
}

.retry-btn:active {
  opacity: 0.6;
}

/* 纯本地播放提示：不吵，但要能解释「为什么下面空空的」 */
.local-only-badge {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 16px;
  font-size: 0.78rem;
  color: var(--color-text-muted);
  background-color: var(--color-bg-section-alt);
}

.local-only-side {
  font-size: 0.8rem;
  color: var(--color-text-muted);
  padding: 24px 16px;
}

/* 纯本地播放时的只读信息块（替代 infoView，避开它内部联网的推荐列表） */
.local-info {
  padding: 16px;
  background-color: var(--color-bg-card);
  height: 100%;
  overflow: auto;

  .local-info-title {
    font-size: 1rem;
    font-weight: 500;
    color: var(--color-text-primary);
    line-height: 1.4;
    word-break: break-word;
  }

  .local-info-author {
    margin-top: 8px;
    font-size: 0.85rem;
    color: var(--color-text-muted);
  }

  .local-info-meta {
    margin-top: 8px;
    display: flex;
    gap: 12px;
    font-size: 0.78rem;
    color: var(--color-text-muted);
  }

  .local-info-tip {
    margin-top: 16px;
    font-size: 0.75rem;
    color: var(--color-text-muted-light);
  }
}

.video-info {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.tabs {
  background-color: var(--color-bg-card);
  box-shadow: var(--shadow-tab-bar);

  :deep(.v-tab) {
    min-width: 0 !important;
    color: var(--color-text-muted);

    &.v-tab--selected {
      color: var(--color-primary);
    }
  }

  :deep(.v-divider) {
    border-color: var(--color-border-divider) !important;
  }

  .tabs-bar {
    display: flex;

    .left {
      flex: 1;
      padding: 0 16px;
    }

    .right {
      display: flex;
      padding: 0 14px;
      color: var(--color-text-muted);
      font-size: 0.9rem;

      span {
        display: inline-flex;
        align-items: center;
        user-select: none;
        justify-content: center;
        cursor: pointer;
      }

      .right-btn-disabled {
        pointer-events: none;
        min-width: 60px;
        justify-content: center;
      }

      span:nth-child(1) {
        padding: 0 6px;
      }

      span:nth-child(2) {
        padding: 0 6px;
      }
    }
  }
}

.tabs-content {
  flex: 1;
  overflow: hidden;

  .tabs-window {
    height: 100%;

    :deep(.swiper-wrapper) {
      height: 100%;
    }

    :deep(.swiper-slide) {
      height: 100%;
    }
  }
}
</style>
