package com.asmr.player.domain

import com.asmr.player.data.remote.MoonVerificationException
import com.asmr.player.data.remote.UpstreamHttpException
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

fun Throwable.friendlyMessage(): String = when (this) {
    is UnknownHostException -> "域名解析失败，检查手机网络"
    is ConnectException -> "连不上上游节点，可换网络或在设置里填备用接口地址"
    is SocketTimeoutException -> "上游响应超时，可能正在换节点，稍后重试"
    // 接口字段变动时不要把 kotlinx.serialization 的原始异常文本直接抛给用户。
    is SerializationException -> "上游返回的数据格式已变化（接口可能更新了），请稍后重试或更换接口地址"
    is HttpException -> when (code()) {
        404 -> "接口不存在，检查服务器地址是否指向 asmr-api"
        502, 503, 504 -> "接口服务到不了 asmr 上游（HTTP ${code()}），稍后重试"
        else -> "服务器返回 HTTP ${code()}"
    }
    is MoonVerificationException -> message?.takeIf { it.isNotBlank() } ?: "ASMR Moon 需要完成站点人机验证"
    is UpstreamHttpException -> when (code) {
        403, 429 -> "上游暂时拒绝了这次请求（HTTP $code），稍后重试"
        404 -> "上游没有这个资源（HTTP 404）"
        502, 503, 504 -> "上游正在换节点（HTTP $code），稍后重试"
        else -> "上游返回 HTTP $code"
    }
    is IOException -> "网络异常：直连与备用接口都没通，可换网络或在设置里填备用接口地址"
    else -> message?.takeIf { it.isNotBlank() } ?: "未知错误"
}
