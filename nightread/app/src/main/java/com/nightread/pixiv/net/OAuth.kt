package com.nightread.pixiv.net

import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class LoginSession(val url: String, val verifier: String)

data class LoginResult(val success: Boolean, val message: String)

class OAuth(
    private val settings: AppSettings,
    private val transport: Transport,
) {

    private val refreshLock = Mutex()
    @Volatile private var lastNetworkFailureAt = 0L

    suspend fun accessToken(forceRefresh: Boolean = false): String? {
        if (!settings.loggedIn) return null
        val expired = settings.tokenExpiresAt - 60_000L < System.currentTimeMillis()
        if (!forceRefresh && settings.accessToken.isNotEmpty() && !expired) return settings.accessToken
        return refresh()
    }

    suspend fun refresh(): String? = refreshLock.withLock {
        if (!settings.loggedIn) return null
        val refreshToken = settings.refreshToken
        if (refreshToken.isEmpty()) return settings.accessToken.ifEmpty { null }
        if (System.currentTimeMillis() - lastNetworkFailureAt < NETWORK_COOLDOWN_MS) return null
        val form = mutableMapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "include_policy" to "true",
            "get_secure_url" to "true",
            "client_id" to PixivCrypto.CLIENT_ID,
            "client_secret" to PixivCrypto.CLIENT_SECRET,
        )
        val response = runCatching {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = "${PixivCrypto.OAUTH_BASE}/auth/token",
                    headers = PixivCrypto.baseHeaders(),
                    form = form,
                ),
            )
        }.getOrElse {
            // 网络异常时不能把手里这枚已经过期的 accessToken 返回给调用方：
            // 调用方正是在 401 之后才来刷新的，拿回同一枚必然再 401，等于白跑一轮。
            lastNetworkFailureAt = System.currentTimeMillis()
            Logx.w("OAuth", "刷新令牌时网络异常：${it.message}")
            return null
        }
        if (response.code != 200) {
            Logx.w("OAuth", "刷新令牌被拒绝：HTTP ${response.code} ${response.text.take(200)}")
            if (settings.accessToken.isNotEmpty() && response.code >= 500) return settings.accessToken
            throw HttpException("刷新令牌被拒绝（HTTP ${response.code}）：${serverMessage(response.text)}", response.code, response.text.take(300))
        }
        lastNetworkFailureAt = 0L
        storeTokens(JSONObject(response.text))
        settings.accessToken.ifEmpty { null }
    }

    private companion object {
        const val NETWORK_COOLDOWN_MS = 30_000L
    }

    suspend fun exchangeCode(code: String, verifier: String): LoginResult = withContext(Dispatchers.IO) {
        val form = mapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to PixivCrypto.REDIRECT_URI,
            "include_policy" to "true",
            "client_id" to PixivCrypto.CLIENT_ID,
            "client_secret" to PixivCrypto.CLIENT_SECRET,
        )
        val response = runCatching {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = "${PixivCrypto.OAUTH_BASE}/auth/token",
                    headers = PixivCrypto.baseHeaders(),
                    form = form,
                ),
            )
        }.getOrElse {
            return@withContext LoginResult(false, "网络错误：${it.message}")
        }
        if (response.code != 200) {
            val message = runCatching {
                JSONObject(response.text).optJSONObject("error")?.optString("message")
            }.getOrNull().orEmpty()
            return@withContext LoginResult(false, message.ifEmpty { "登录失败（HTTP ${response.code}）" })
        }
        val ok = runCatching { storeTokens(JSONObject(response.text)) }.getOrElse {
            return@withContext LoginResult(false, "响应解析失败：${it.message}")
        }
        if (ok) LoginResult(true, "登录成功") else LoginResult(false, "响应中缺少 access_token")
    }

    /** 清掉 access_token 与过期时间（保留 refresh_token / 用户信息）。 */
    private fun clearTokens() {
        settings.accessToken = ""
        settings.tokenExpiresAt = 0L
    }

    suspend fun storeManualToken(token: String): LoginResult {
        val value = token.trim()
        if (value.length < 10) return LoginResult(false, "令牌太短或为空")
        settings.refreshToken = value
        settings.accessToken = ""
        settings.tokenExpiresAt = 0L
        val refreshed = runCatching { refresh() }
        refreshed.getOrNull()?.let { return LoginResult(true, "登录成功") }
        val failure = refreshed.exceptionOrNull()
        val status = (failure as? HttpException)?.status ?: 0
        if (status == 400 || status == 401) {
            // 粘进来的这枚 refresh_token 被服务端明确拒绝，不能留在 prefs 里 ——
            // 否则 loggedIn 恒为 true，之后每次请求都是 401→刷新失败→报错。
            settings.refreshToken = ""
            return verifyAsAccessToken(value)
        }
        return LoginResult(false, failure?.message ?: "令牌不可用")
    }

    private suspend fun verifyAsAccessToken(value: String): LoginResult {
        settings.accessToken = value
        settings.tokenExpiresAt = System.currentTimeMillis() + 3600_000L
        val knownId = settings.userId
        val path = if (knownId > 0L) {
            "/v1/user/detail?user_id=$knownId&filter=for_android"
        } else {
            "/v1/novel/follow?restrict=public"
        }
        val response = runCatching {
            transport.execute(
                HttpRequest(
                    method = "GET",
                    url = PixivCrypto.API_BASE + path,
                    headers = PixivCrypto.baseHeaders(value),
                ),
            )
        }.getOrElse {
            clearTokens()
            return LoginResult(false, "网络错误：${it.message}")
        }
        if (response.code == 401 || response.code == 403) {
            clearTokens()
            return LoginResult(false, "令牌无效（HTTP ${response.code}），refresh_token 与 access_token 都不被接受")
        }
        if (response.code !in 200..299) {
            clearTokens()
            return LoginResult(false, "令牌校验失败（HTTP ${response.code}）")
        }
        val name = runCatching {
            JSONObject(response.text).optJSONObject("user")?.optString("name").orEmpty()
        }.getOrDefault("")
        if (name.isNotEmpty()) settings.userName = name
        val detail = if (knownId > 0L) {
            "已作为 access_token 使用（约 1 小时有效）"
        } else {
            "已保存 access_token（约 1 小时有效），但拿不到用户 ID，收藏同步请改用 refresh_token"
        }
        return LoginResult(true, detail)
    }

    fun storeRefreshToken(token: String): Boolean {
        val value = token.trim()
        if (value.length < 10) return false
        settings.refreshToken = value
        settings.accessToken = ""
        settings.tokenExpiresAt = 0L
        return true
    }

    fun logout() {
        settings.accessToken = ""
        settings.refreshToken = ""
        settings.tokenExpiresAt = 0L
        settings.userName = ""
        settings.userId = 0L
    }

    fun newLoginSession(): LoginSession {
        val verifier = PixivCrypto.randomString(64)
        val challenge = PixivCrypto.s256Challenge(verifier)
        val url = "${PixivCrypto.API_BASE}/web/v1/login?code_challenge=$challenge&code_challenge_method=S256&client=pixiv-android"
        return LoginSession(url, verifier)
    }

    private fun serverMessage(body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return body.take(120)
        root.optJSONObject("errors")?.optJSONObject("system")?.optString("message")
            ?.takeIf { it.isNotBlank() }?.let { return it }
        root.optString("error_description").takeIf { it.isNotBlank() }?.let { return it }
        return root.optString("error").ifBlank { body.take(120) }
    }

    private fun storeTokens(json: JSONObject): Boolean {
        val root = json.optJSONObject("response") ?: json
        val access = root.optString("access_token")
        if (access.isEmpty()) return false
        val refresh = root.optString("refresh_token")
        val expiresIn = root.optLong("expires_in", 3600L)
        settings.accessToken = access
        if (refresh.isNotEmpty()) settings.refreshToken = refresh
        settings.tokenExpiresAt = System.currentTimeMillis() + expiresIn * 1000L
        val user = root.optJSONObject("user")
        if (user != null) {
            settings.userName = user.optString("name")
            settings.userId = user.optString("id").toLongOrNull() ?: 0L
        }
        return true
    }
}
