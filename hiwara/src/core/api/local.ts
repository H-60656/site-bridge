/**
 * 本地缓存文件的管理接口。
 *
 * 与 `endpoint.ts` 的分工：那边管「怎么把网上的视频流下来」，这边管
 * 「已经流下来的文件在磁盘上到底怎么样」—— 扫描、完整性检查、批量移动、
 * 以及给本地文件生成可播放地址。
 *
 * 所有重量级动作都在 Rust 侧（`storage.rs` / `library.rs`），这里只做薄封装：
 * 前端不该为了一次「检查缓存完整性」把整页文件列表连同大小一起读进内存。
 */

/** 扫描到的一个视频文件。 */
export interface LocalFile {
  path: string;
  name: string;
  size: number;
  modified: number;
}

/** 完整性检查结论。 */
export interface Integrity {
  path: string;
  /**
   * ok / missing / empty / truncated / size_mismatch / unreadable / not_video
   *
   * `not_video` 是「文件在那儿、大小也够，但压根不是视频」—— 服务器/代理返回的
   * 错误页（HTML、JSON、HLS m3u8）就是这种。它跟 `truncated` 要分开，因为处理
   * 方式不同：前者必须重下，后者补下剩余区间就行。
   */
  verdict: string;
  actual: number;
  expected: number;
  detail: string;
}

/** 单个文件的移动结果。 */
export interface MoveOutcome {
  from: string;
  to: string;
  ok: boolean;
  detail: string;
}

/** 存储状态。 */
export interface StorageStatus {
  path: string;
  writable: boolean;
  android: boolean;
  all_files_access: boolean;
  detail: string;
}

async function invokeCommand<T>(command: string, args?: Record<string, unknown>): Promise<T> {
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<T>(command, args);
}

/**
 * 查目录能不能写，并在 Android 上报告「所有文件访问权限」是否已授予。
 *
 * 必须在真正开始下载之前查一次：默认目录在 `/storage/emulated/0/Movies/iwara`，
 * 没有该权限时 `std::fs` 直接 EACCES，下载会在写第一个 chunk 时才失败 ——
 * 那时候进度条已经动过，用户只会觉得「下着下着就断了」。
 */
export async function storageStatus(path: string): Promise<StorageStatus> {
  return invokeCommand<StorageStatus>('storage_status', { path });
}

/** 跳到系统的「所有文件访问权限」设置页（仅 Android）。 */
export async function openStorageSettings(): Promise<void> {
  await invokeCommand<void>('open_storage_settings');
}

/**
 * 扫出目录里实际存在的视频文件。
 *
 * 返回的不只是数据库里记录过的 —— 重装 App、换过下载目录之后留下的孤儿文件
 * 也会被扫出来。它们本身是好的，不该被当成不存在。
 */
export async function scanLocalVideos(dir: string, maxDepth = 2): Promise<LocalFile[]> {
  return invokeCommand<LocalFile[]>('scan_local_videos', { dir, maxDepth });
}

/** 检查单个文件。`expectedSize` 未知就传 0（只确认存在且非空）。 */
export async function checkLocalFile(path: string, expectedSize = 0): Promise<Integrity> {
  return invokeCommand<Integrity>('check_local_file', { path, expectedSize });
}

/** 批量检查 —— 整页丢进去，省掉几百次 invoke 往返。 */
export async function checkLocalFiles(
  items: Array<{ path: string; expectedSize?: number }>,
): Promise<Integrity[]> {
  const payload = items.map((item) => ({
    path: item.path,
    expected_size: item.expectedSize ?? 0,
  }));
  return invokeCommand<Integrity[]>('check_local_files', { items: payload });
}

/** 批量移动。中途失败不影响后面的，逐项返回结果。 */
export async function moveLocalFiles(paths: string[], destDir: string): Promise<MoveOutcome[]> {
  return invokeCommand<MoveOutcome[]>('move_local_files', { paths, destDir });
}

/**
 * 本地文件的播放地址。
 *
 * 走的是本地转发服务的 `/local` 端点，而不是 `file://` —— Android 的 WebView
 * 对 `file://` 限制很多（跨源、`allowFileAccess`、`asset://localhost` 不认外部
 * 路径），而且没法透传 Range，拖动进度条会失效。
 */
export async function localFileUrl(path: string): Promise<string> {
  return invokeCommand<string>('local_file_url', { path });
}

/** 完整性结论是否算「能正常播」。 */
export function isPlayable(integrity: Integrity): boolean {
  return integrity.verdict === 'ok';
}

/** 把结论翻译成一句人话（用于列表角标 / toast）。 */
export function describeVerdict(integrity: Integrity): string {
  return integrity.detail;
}

/**
 * 下载前的存储闸门。
 *
 * 所有发起下载的地方都该先过这一关：目录不可写时 Rust 会一直下到写第一个
 * chunk 才失败，那时进度条已经动过，用户只会看到「下着下着就断了」，而真正
 * 的原因（缺「所有文件访问权限」）一句提示都没有。
 *
 * 返回 `true` 表示可以开始下载；`false` 表示已经弹过提示（必要时还跳了设置页）。
 */
export async function ensureStorageReady(dir: string): Promise<boolean> {
  try {
    const status = await storageStatus(dir);
    if (status.writable) return true;
    // Android 上直接把用户送到系统设置页；桌面端没有这个页面，只提示。
    if (status.android && !status.all_files_access) {
      await openStorageSettings().catch(() => {});
    }
    return false;
  } catch (error) {
    // 查不出来就不要拦着下载（比如桌面端路径是相对路径的情形）
    console.warn('[storage] 检查存储状态失败', error);
    return true;
  }
}
