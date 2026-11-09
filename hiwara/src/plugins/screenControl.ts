import { invoke, isTauri } from '@tauri-apps/api/core';

/**
 * 设置屏幕亮度（仅当前 Activity 有效，离开页面自动恢复）
 * @param brightness 0.0 ~ 1.0；传 -1.0 恢复系统默认
 */
export async function setScreenBrightness(brightness: number): Promise<void> {
  if (!isTauri()) return;
  try {
    await invoke('plugin:device|set_screen_brightness', {
      payload: { brightness }
    });
  } catch (error) {
    console.error('[ScreenControl] 设置亮度失败:', error);
  }
}

/**
 * 获取当前屏幕亮度
 * @returns -1.0 表示系统默认，0.0~1.0 表示具体亮度值
 */
export async function getScreenBrightness(): Promise<number> {
  if (!isTauri()) return -1;
  try {
    const result = await invoke<{ brightness: number }>('plugin:device|get_screen_brightness');
    return result.brightness;
  } catch (error) {
    console.error('[ScreenControl] 获取亮度失败:', error);
    return -1;
  }
}

/**
 * 设置媒体音量
 * @param volume 0.0 ~ 1.0
 */
export async function setVolume(volume: number): Promise<void> {
  if (!isTauri()) return;
  try {
    await invoke('plugin:device|set_volume', {
      payload: { volume }
    });
  } catch (error) {
    console.error('[ScreenControl] 设置音量失败:', error);
  }
}

/**
 * 获取当前媒体音量（归一化到 0.0~1.0）
 */
export async function getVolume(): Promise<number> {
  if (!isTauri()) return 1;
  try {
    const result = await invoke<{ volume: number }>('plugin:device|get_volume');
    return result.volume;
  } catch (error) {
    console.error('[ScreenControl] 获取音量失败:', error);
    return 1;
  }
}

/** 插件是否可用：null = 还没试过，false = 已确认不支持（不再反复尝试） */
let keepScreenOnSupported: boolean | null = null;

/**
 * 设置播放期间屏幕常亮。
 *
 * 走 Android 的 `FLAG_KEEP_SCREEN_ON`（插件侧窗口标志），而不是 WakeLock ——
 * 标志的生命周期跟 window，Activity 不可见时系统自动忽略，既不需要手动配对
 * 释放，也不会因为异常路径漏掉（漏 release 的 WakeLock 会让人「永不锁屏」耗电）。
 *
 * @returns 插件是否真的执行了。桌面端恒为 false，调用方据此走前端兜底
 */
export async function setKeepScreenOn(enabled: boolean): Promise<boolean> {
  if (!isTauri()) return false;
  if (keepScreenOnSupported === false) return false;
  try {
    const result = await invoke<{ success: boolean; enabled: boolean }>(
      'plugin:device|set_keep_screen_on',
      { payload: { enabled } }
    );
    keepScreenOnSupported = result.success === true;
    return keepScreenOnSupported;
  } catch (error) {
    // 只报一次：切集/切清晰度都会调到这里，每次都打会把日志刷满
    if (keepScreenOnSupported !== false) {
      console.warn('[ScreenControl] 屏幕常亮插件不可用，改用前端兜底:', error);
    }
    keepScreenOnSupported = false;
    return false;
  }
}
