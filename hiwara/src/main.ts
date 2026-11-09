import { createApp } from "vue";
import { createPinia } from 'pinia';
import App from "./App.vue";
import router from "./router";
import "./assets/style.scss";

// 在 Vue 挂载前立即设置背景色，防止闪烁
// document.documentElement.style.backgroundColor = '#4DB6AC';
// document.body.style.backgroundColor = '#4DB6AC';

import 'vuetify/styles'
import { createVuetify } from 'vuetify'

// ---------------------------------------------------------------------------
// Vuetify 按需注册（体积优化）
//
// 原来这里是 `import * as components from 'vuetify/components'`，把 Vuetify 全部
// 100+ 组件和 directive 都打进包里，但模板里实际只用到下面这 28 个。
// 显式列举后，rollup 能 tree-shake 掉没引用的组件。
//
// 新增 <v-xxx> 用法时**必须**回到这里补一行，否则运行时控制台会报
// "Failed to resolve component: v-xxx"，界面直接缺块。
// ---------------------------------------------------------------------------
// 注意：这里**不**从 'vuetify/directives' 引入 Ripple。项目用
// src/directives/ripple.ts 里的自定义实现覆盖了 Vuetify 3.12.5 的 touchend
// ripple bug（详见该文件头部注释），并通过 app.directive('ripple', Ripple)
// 全局注册。两个同名符号只能留一个，留自定义的那个。
import {
  VBottomSheet,
  VBtn,
  VCard,
  VCardActions,
  VCardText,
  VCardTitle,
  VChip,
  VDialog,
  VDivider,
  VIcon,
  VImg,
  VInfiniteScroll,
  VList,
  VListItem,
  VListItemTitle,
  VProgressCircular,
  VProgressLinear,
  VSelect,
  VSheet,
  VSlider,
  VSnackbar,
  VSwitch,
  VTab,
  VTabs,
  VTabsWindow,
  VTabsWindowItem,
  VTextField,
  VTextarea,
} from 'vuetify/components'

const vuetify = createVuetify({
  components: {
    VBottomSheet,
    VBtn,
    VCard,
    VCardActions,
    VCardText,
    VCardTitle,
    VChip,
    VDialog,
    VDivider,
    VIcon,
    VImg,
    VInfiniteScroll,
    VList,
    VListItem,
    VListItemTitle,
    VProgressCircular,
    VProgressLinear,
    VSelect,
    VSheet,
    VSlider,
    VSnackbar,
    VSwitch,
    VTab,
    VTabs,
    VTabsWindow,
    VTabsWindowItem,
    VTextField,
    VTextarea,
  },
  directives: { Ripple },
})

// 只保留 icon-park 的样式表。全局 install(app) / install(app, 'i') 已移除 ——
// 全仓没有任何 <i-xxx> 或 <icon-xxx> 形式的标签，所有 icon-park 组件都是各组件自己
// 具名 import 后局部注册的，不依赖全局注册（全量 install 会打进上千个图标组件）。
import '@icon-park/vue-next/styles/index.css';

// FontAwesome：只注册实际用到的 71 个图标（明细见 src/core/icons.ts）。
// 注意模板里是字符串形式 icon="fa-solid fa-xxx"，所以仍必须走 library 注册。
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import { registerFontAwesomeIcons } from './core/icons'

import Hammer from 'hammerjs';

// 初始化数据库
import { initDatabase } from "./core/database";
await initDatabase();

// 拿本地视频转发服务的端口。必须在任何播放发生之前完成 —— `proxiedStream()`
// 要靠它拼出 `http://127.0.0.1:<port>/stream?...`。失败也不阻塞启动：
// endpoint.ts 会退回直连（虽然多半播不了，但不至于打不开 App）。
import { ensureProxyPort } from "./core/api/endpoint";
await ensureProxyPort();

// 引入store和统一初始化函数
import { initializeAllStores, setupStore } from "./core/store";
// 把「允许本地转发服务读取的根目录」下发给 Rust（见 core/localRoots.ts）
import { installLocalRootsSync } from "./core/localRoots";
import { invoke } from "@tauri-apps/api/core";
// 引入 i18n
import { createI18nInstance, initI18nLanguage } from "./core/i18n";

// 检测是否为桌面端（非触摸设备）
const isDesktop = !window.matchMedia('(pointer: coarse)').matches;
if (isDesktop) {
  document.documentElement.classList.add('desktop-only');
}

const app = createApp(App);
const pinia = createPinia();

app.use(pinia);
app.use(router);
app.use(vuetify);

// 在 Pinia 安装后创建 i18n 实例
const i18n = createI18nInstance();
app.use(i18n);

registerFontAwesomeIcons();
// 注册名用 PascalCase，模板里现有的 <font-awesome-icon icon="fa-solid fa-xxx" />
// 仍然能解析到 —— Vue 的 resolveAsset 会按「原名 → camelize → capitalize(camelize)」
// 依次查找，所以 kebab 标签会自动匹配到 'FontAwesomeIcon'。
// 这样既满足 vue/component-definition-name-casing，又不用改 70+ 处模板标签。
app.component('FontAwesomeIcon', FontAwesomeIcon);
app.config.globalProperties.$hammer = Hammer;

// 注册自定义 v-ripple 指令覆盖 Vuetify 的 buggy 实现
// 修复：touchend 在 80ms 前触发时，setTimeout 中 e.currentTarget 为 null 导致涟漪不消失
import Ripple from './directives/ripple';
app.directive('ripple', Ripple);

// 在挂载应用之前，统一初始化所有 Store
await initializeAllStores();

// 把 video/image 存储目录下发给 Rust 的本地转发服务当路径白名单。
// 必须放在 initializeAllStores() 之后 —— 早于它 store 里还是默认空串，下发的
// 就是「没有根目录」，Rust 侧会一直停在只校验扩展名的降级态。
// 函数本身不 await IPC 结果（启动不被拖慢），失败只打一行 warn。
installLocalRootsSync();

// 初始化 i18n 语言（根据 store 中的设置）
// 必须 await：非主力语言（ja/ko/... 共 21 种）现在是懒加载的，等语言包落地
// 再挂载，否则用户会先看到一帧英文界面。
await initI18nLanguage();

// 把用户设的并发上限告诉 Rust。
// 启动时的队列恢复只能用内置默认值（那时还没有人设过任何东西），所以前端一
// 就绪就得纠正一次，否则「设置里写 5、实际只跑 2」会一直持续到用户手动去动
// 那个滑块为止。
try {
  await invoke('set_download_concurrency', {
    maxConcurrent: setupStore().maxConcurrentDownloads || 2,
  });
} catch (error) {
  console.warn('[download] 同步并发上限失败', error);
}

// 全局下载事件监听：必须在这里装，不能留在离线缓存页里。
// 下载真正跑在后台的时候，用户根本不在那个页面上，而页面级监听的装/卸
// 时机正好与「切后台」重合 —— 那段时间的完成/失败事件会全部丢失。
import { startDownloadTracking } from "./core/downloads";
await startDownloadTracking();

// 全局错误处理（Vue errorHandler + unhandledrejection + window error）。
// 必须早于 app.mount()，否则挂载阶段炸掉的组件一个都抓不到。
import { installGlobalErrorHandlers } from "./core/errors";
installGlobalErrorHandlers(app);

app.mount("#app");

router.isReady().then(() => {
  // 等待页面渲染和过渡动画完成后，再隐藏加载遮罩
  // 使用 requestAnimationFrame 确保 Vue 已完成首帧渲染，
  // 再等待 300ms（CSS 过渡动画时长 250ms + 缓冲）让入场动画完整播放
  requestAnimationFrame(() => {
    setTimeout(() => {
      hideLoading();
    }, 300);
  });
});

// 隐藏加载遮罩
function hideLoading() {
  const loadingElement = document.getElementById('loading');
  if (loadingElement) {
    loadingElement.classList.add('fade');
    setTimeout(() => {
      loadingElement.classList.add('hidden');
    }, 200);
  }
}

/** 测试代码 */
// import { getDeviceInfo } from "./plugins/deviceInfo";
// const deviceInfo = await getDeviceInfo();
// console.log(deviceInfo);
// import { invoke } from '@tauri-apps/api/core'
// console.log(await invoke('test'))