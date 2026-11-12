package com.nightread.pixiv.net

import com.nightread.pixiv.core.Logx

import android.content.Context
import android.os.Build
import java.io.File

data class NativeResponse(val body: ByteArray?, val code: Int, val message: String)

object EchNative {

    private var loaded = false
    private var loadError = ""
    private var caPath: String? = null

    private external fun nativeLoad(dir: String): Int
    private external fun nativeHasEch(): Boolean
    private external fun nativeLastError(): String
    private external fun nativeTakeRetryEch(host: String): ByteArray?
    private external fun nativeInstallCrashLogger(path: String)
    private external fun nativeRequest(
        ip: String,
        port: Int,
        sni: String,
        host: String,
        ech: ByteArray?,
        caFile: String,
        raw: ByteArray,
        timeoutMs: Int,
        errOut: IntArray,
        flags: Int,
    ): ByteArray?

    fun ensureLoaded(context: Context): Boolean {
        if (loaded) return true
        val dir = context.applicationInfo.nativeLibraryDir
        try {
            System.loadLibrary("novelcrypto")
        } catch (t: Throwable) {
            loadError = "libnovelcrypto 加载失败：${t.message ?: t.javaClass.simpleName}"
            Logx.e("EchNative", loadError, t)
            return false
        }
        val ok = try {
            nativeLoad(dir) == 1
        } catch (t: Throwable) {
            loadError = "nativeLoad 异常：${t.message ?: t.javaClass.simpleName}"
            Logx.e("EchNative", loadError, t)
            return false
        }
        if (!ok) {
            loadError = runCatching { nativeLastError() }.getOrDefault("nativeLoad 返回失败")
            Logx.e("EchNative", "OpenSSL 加载失败：$loadError")
            return false
        }
        loaded = true
        runCatching {
            Logx.file()?.let { file ->
                file.appendText("")
                nativeInstallCrashLogger(file.absolutePath)
            }
        }
        caPath = runCatching { copyAsset(context, "cacert.pem") }.getOrElse {
            Logx.e("EchNative", "CA 证书释放失败：${it.message}", it)
            null
        }
        Logx.i("EchNative", "原生层就绪，ECH=${hasEch}，CA=${caPath ?: "缺失"}")
        return true
    }

    private fun copyAsset(context: Context, name: String): String {
        val target = File(context.filesDir, name)
        val stamp = File(context.filesDir, "$name.stamp")
        // 原来只在"文件不存在/为空"时拷贝：APK 升级换了 assets 里的根证书之后，
        // 用户机器上那份旧 cacert.pem 会一直生效（且没有任何自愈机会）。
        // 用 versionCode + 资产长度做标记，任一项变化就重写。
        val assetSize = runCatching { context.assets.openFd(name).use { it.length } }.getOrDefault(-1L)
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        }.getOrDefault(0L)
        val marker = "$version/$assetSize"
        val reusable = target.exists() && target.length() > 0L &&
            runCatching { stamp.readText().trim() }.getOrNull() == marker
        if (!reusable) {
            context.assets.open(name).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            runCatching { stamp.writeText(marker) }
        }
        return target.absolutePath
    }

    val available: Boolean get() = loaded
    val hasEch: Boolean get() = loaded && runCatching { nativeHasEch() }.getOrDefault(false)
    val errorText: String get() = if (loaded) runCatching { nativeLastError() }.getOrDefault("") else loadError
    val caFile: String? get() = caPath

    /**
     * 取回边缘下发的 ECH retry config。必须带上目标 host：native 侧按 SNI 分键存放，
     * 把别的站点的配置喂给当前站点只会握手失败，还会被持久化污染。
     */
    fun takeRetryEch(host: String): ByteArray? {
        if (!loaded) return null
        val config = runCatching { nativeTakeRetryEch(host) }.getOrNull() ?: return null
        if (config.size < 8) return null
        return config
    }

    fun request(
        ip: String,
        port: Int,
        sni: String,
        host: String,
        ech: ByteArray?,
        raw: ByteArray,
        timeoutMs: Int = 20000,
        noSni: Boolean = false,
        insecure: Boolean = false,
    ): NativeResponse {
        if (!loaded) return NativeResponse(null, 1, loadError)
        if (caPath == null) return NativeResponse(null, 6, "CA 证书未就绪，已拒绝不校验证书的连接")
        val err = intArrayOf(0)
        val body = runCatching {
            var flags = 0
            if (noSni) flags = flags or 1
            if (insecure) flags = flags or 2
            nativeRequest(ip, port, sni, host, ech, caPath ?: "", raw, timeoutMs, err, flags)
        }.getOrNull()
        val message = runCatching { nativeLastError() }.getOrDefault("")
        return NativeResponse(body, err[0], message)
    }
}
