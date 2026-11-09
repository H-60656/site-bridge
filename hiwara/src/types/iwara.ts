/**
 * Iwara 列表接口返回的元素形状（前端只声明真正读的字段）。
 *
 * 为什么不复用 `core/api/iwara.ts` 的 `IwaraPayload`：那是「整个响应体」的
 * 兜底类型（`any`，见那边的注释）。而列表项是**逐个字段取值**的地方，
 * 收窄成具体形状能挡住拼错字段名、也能让 `map()` 的回调参数自带类型，
 * 不用每处都写 `(item: any)`。
 *
 * 所有字段都可选：Iwara 没有公开 schema，缺字段是常态（例如视频项没有
 * `numImages`，插画项没有 `file.duration`），用法上本来就都带 `||` /
 * `?.` 兜底。
 */

/** 头像 / 封面 / 视频文件这类「带 id + name」的资源引用 */
export interface IwaraResourceRef {
  id?: string;
  name?: string;
  /** 头像接口会额外带 path（多数资源引用没有） */
  path?: string;
}

/** 视频文件（同一个作品的不同清晰度/服务器） */
export interface IwaraFileRef extends IwaraResourceRef {
  /** 时长（秒） */
  duration?: number;
  /** 文件大小（字节） */
  size?: number;
  /** 插画：像素宽 */
  width?: number;
  /** 插画：像素高 */
  height?: number;
  /** 插画：MIME 类型 */
  mime?: string;
  /** 分辨率标签，如 'Source' / '720' */
  name?: string;
}

/** 作者信息 */
export interface IwaraUserRef {
  id?: string;
  name?: string;
  username?: string;
  avatar?: IwaraResourceRef | null;
  /** 我是否关注了 TA */
  following?: boolean;
  /** TA 是否关注了我（互相关注时与 following 同时为 true） */
  followedBy?: boolean;
  /** 是否好友 */
  friend?: boolean;
}

/** 视频 / 插画列表项共有的字段 */
export interface IwaraMediaItem {
  id?: string;
  title?: string;
  slug?: string;
  body?: string;
  createdAt?: string;
  numViews?: number;
  numLikes?: number;
  numImages?: number;
  /** 'ecchi' / 'r18' / 其它（普通） */
  rating?: string;
  liked?: boolean;
  /** 站点标识：'iwara_ai' 表示 AI 站（列表接口会带，用于区分 AI/普通站） */
  siteId?: string;
  /** 封面资源 */
  file?: IwaraFileRef | null;
  user?: IwaraUserRef | null;
  tags?: IwaraTagRef[];
  files?: IwaraFileRef[];
}

/** 标签 */
export interface IwaraTagRef {
  id?: string;
  name?: string;
}

/** 评论 / 回复 */
export interface IwaraCommentItem {
  id?: string;
  body?: string;
  approved?: boolean;
  numReplies?: number;
  /** 父评论：后端有时给 id 字符串，有时给带 id 的对象，两种都要认 */
  parent?: string | { id?: string } | null;
  createdAt?: string;
  updatedAt?: string;
  user?: IwaraUserRef | null;
  imageId?: string;
  videoId?: string;
  /** 评论者头像（部分接口直接内联） */
  avatar?: IwaraResourceRef | null;
}

/** 用户卡片（关注/粉丝/好友列表项） */
export interface IwaraUserListItem {
  id?: string;
  name?: string;
  username?: string;
  avatar?: IwaraResourceRef | null;
  following?: boolean;
  videoCount?: number;
  imageCount?: number;
  followerCount?: number;
  followingCount?: number;
}

/** 视频列表项：`thumbnail` 是**索引数字**（拼 cover 图时用） */
export interface IwaraVideoItem extends IwaraMediaItem {
  thumbnail?: number;
}

/** 插画列表项：`thumbnail` 是**资源引用**（id + name） */
export interface IwaraImageItem extends IwaraMediaItem {
  thumbnail?: IwaraResourceRef | null;
}

/** 收藏列表项：外面包一层，作品本体在 `image` / `video` 里 */
export interface IwaraFavoriteItem<T> {
  id?: string;
  /** 收藏时间（不是作品发布时间） */
  createdAt?: string;
  image?: T;
  video?: T;
}

/** 粉丝 / 关注列表项：外面包一层，用户本体在 `follower` / `user` 里 */
export interface IwaraRelationItem<T> {
  id?: string;
  follower?: T;
  user?: T;
}

/** 搜索用户结果：avatar 既可能是资源引用对象，也可能直接是 id 字符串 */
export interface IwaraSearchUser {
  id?: string;
  name?: string;
  username?: string;
  avatar?: IwaraResourceRef | string | null;
}
