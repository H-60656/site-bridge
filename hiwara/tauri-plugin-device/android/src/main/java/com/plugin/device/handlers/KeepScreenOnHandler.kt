package com.plugin.device.handlers

import android.app.Activity
import android.view.WindowManager
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject

/**
 * 屏幕常亮开关。
 *
 * 用 window flag 而不是 PowerManager.WakeLock：
 *   · wake lock 要 WAKE_LOCK 权限（已声明，那是给下载前台服务的），而且是全局的，
 *     忘了 release 就是「永不锁屏 + 耗电」，进程被杀才回收；
 *   · `FLAG_KEEP_SCREEN_ON` 的生命周期跟着 window，Activity 不可见时系统自动忽略，
 *     不需要手动配对释放，也不会因为异常路径漏掉。
 *
 * 只影响「本应用在前台时不要锁屏」，用户按电源键照样熄灭 —— 这正是播放器要的语义。
 */
class KeepScreenOnHandler(private val activity: Activity) {

    private var enabled = false

    fun setKeepScreenOn(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                val args = invoke.parseArgs(SetKeepScreenOnArgs::class.java)
                enabled = args.enabled

                if (enabled) {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }

                val ret = JSObject()
                ret.put("success", true)
                ret.put("enabled", enabled)
                invoke.resolve(ret)
            } catch (e: Exception) {
                invoke.reject(e.message ?: "设置屏幕常亮失败")
            }
        }
    }
}

class SetKeepScreenOnArgs {
    var enabled: Boolean = false
}
