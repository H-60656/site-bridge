package com.asmr.player.data.remote

import com.asmr.player.data.prefs.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

enum class SourceMode { DIRECT, PROXY }

enum class RouteResult { IDLE, BUILTIN_OK, BACKUP_OK, FAILED }

class SourceRouter(private val settings: SettingsStore) {

    private val bridge = AsmrBridge()

    private val _mode = MutableStateFlow(SourceMode.DIRECT)
    val mode: StateFlow<SourceMode> = _mode.asStateFlow()
    private val _requested = MutableStateFlow(false)
    val requested: StateFlow<Boolean> = _requested.asStateFlow()
    private val _lastResult = MutableStateFlow(RouteResult.IDLE)
    val lastResult: StateFlow<RouteResult> = _lastResult.asStateFlow()

    private val _proxyBase = MutableStateFlow("")
    val proxyBase: StateFlow<String> = _proxyBase.asStateFlow()

    suspend fun <T> call(
        direct: suspend AsmrBridge.() -> T,
        proxy: suspend AsmrApi.() -> T,
    ): T {
        _requested.value = true
        val base = BaseUrl.normalize(settings.baseUrl.first())
        _proxyBase.value = base
        if (!BaseUrl.isUsable(base)) {
            _mode.value = SourceMode.DIRECT
            return try {
                bridge.direct().also { _lastResult.value = RouteResult.BUILTIN_OK }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _lastResult.value = RouteResult.FAILED
                throw error
            }
        }
        val api = NetworkFactory.api(base)
        return coroutineScope {
            val directJob = async { settleOutcome { bridge.direct() } }
            val proxyJob = async { settleOutcome { api.proxy() } }
            val early = withTimeoutOrNull(DIRECT_GRACE_MS) { directJob.await() }
            if (early != null && early.isSuccess) {
                proxyJob.cancel()
                _mode.value = SourceMode.DIRECT
                _lastResult.value = RouteResult.BUILTIN_OK
                return@coroutineScope early.getOrThrow()
            }
            // 同样不能用 runCatching：外层被取消时这里会把取消当成"代理失败"，转而抛 direct 的错误。
            val proxyResult = try {
                proxyJob.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (proxyResult != null && proxyResult.isSuccess) {
                // 代理已胜出：取消仍在跑的直连分支，否则 coroutineScope 要等全部子协程结束，
                // 会被最慢约 22s 的 DIRECT 拖住，1.5s 抢跑就失去意义。
                directJob.cancel()
                _mode.value = SourceMode.PROXY
                _lastResult.value = RouteResult.BACKUP_OK
                return@coroutineScope proxyResult.getOrThrow()
            }
            val finalDirect = early ?: directJob.await()
            _mode.value = SourceMode.DIRECT
            return@coroutineScope try {
                finalDirect.getOrThrow().also { _lastResult.value = RouteResult.BUILTIN_OK }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _lastResult.value = RouteResult.FAILED
                throw error
            }
        }
    }

    /** 结构上等同 runCatching，但取消信号继续向上抛，避免被取消的分支被当作"请求失败"处理。 */
    private inline fun <T> settleOutcome(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private companion object {
        const val DIRECT_GRACE_MS = 1500L
    }
}
