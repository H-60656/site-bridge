// 配置常量 / 运行时基址
export { API_URL, FILESQ_URL } from './config';
export {
  apiBase,
  streamBase,
  proxiedStream,
  ensureProxyPort,
  currentProxyPort,
  resetDnsCache,
  API_ROOT,
} from './endpoint';

// 基础请求工具
export { getSendRequest, postSendRequest, deleteRequest } from './base';

// Iwara 专用请求函数
// releaseImageCache：内存图片 LRU 缓存（120 条 / 32MB）的显式清理入口。
// **刻意没有调用点**（这是决定，不是遗漏）：
//   1. 内存已有硬上界（120 条 / 32 MB），不清理也不会涨；真正的泄漏源是「创建了没人回收」，
//      而那份缓存自己就是唯一的回收方，淘汰时必定 revoke。
//   2. 唯一像样的接线点是 logout()，但退出登录后 keep-alive 里的页面实例还在
//      （src/App.vue:192 的 <keep-alive :include="cachedPages">），它们仍持有这些 blob URL；
//      在这里 revoke 会让用户重新登录返回时满屏裂图，而且无法自愈（缓存已空、组件不会重新取图）。
// 只有在「确认没有组件实例再引用这些 URL」的场景（如整页 reload 前）才该调它。
export {
  getSendRequestIwara,
  postSendRequestIwara,
  deleteSendRequestIwara,
  getImageIwara,
  releaseImageCache,
} from './iwara';

// 认证 API
export { login, getAccessToken } from './auth';

// 视频 API
export {
  getSubscribeVideoList,
  getFavoritesVideoList,
  getVideoList,
  getVideoInfo,
  getVideoFileSQ,
  likeVideo,
  unlikeVideo,
  getVideoRecommendByUser,
  getVideoRecommendByOther,
  getVideoComments,
  getVideoCommentReplies,
  postVideoComment,
  search,
  searchVideoByTag
} from './video';

// 插画 API
export {
  getSubscribeImageList,
  getFavoritesImageList,
  getImageList,
  getImageInfo,
  likeImage,
  unlikeImage,
  getImageRecommendByUser,
  getImageRecommendByOther,
  getImageComments,
  getImageCommentReplies,
  postImageComment,
  searchImageByTag
} from './image';

// 用户 API
export {
  getMyselfInfo,
  getUserInfo,
  getUserFollowers,
  getUserFans,
  followUser,
  unfollowUser,
  getFriendsList
} from './user';

// 论坛 API
export {
  getForumHome,
  getForumCategoryList,
  getForumPostDetail,
  getForumPostReplies,
  replyForumPost,
  createForumThread
} from './forum';

// Aria2 API
export { addAria2Download, buildAria2Filename, sanitizeFilename } from './aria2';

// 本地缓存文件管理（扫描 / 完整性 / 批量移动 / 本地播放地址）
export {
  storageStatus,
  openStorageSettings,
  ensureStorageReady,
  scanLocalVideos,
  checkLocalFile,
  checkLocalFiles,
  moveLocalFiles,
  localFileUrl,
  isPlayable,
  describeVerdict,
} from './local';
export type {
  LocalFile,
  Integrity,
  MoveOutcome,
  StorageStatus as StorageStatusInfo,
} from './local';