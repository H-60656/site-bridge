package com.nightread.pixiv.net

import com.nightread.pixiv.core.AppSettings
import com.nightread.pixiv.core.Logx
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class EndpointHealth(private val settings: AppSettings) {

    data class Endpoint(val ip: String, val ech: Boolean)

    private data class Failure(val until: Long, val hard: Boolean)

    private val failures = ConcurrentHashMap<String, Failure>()

    private val preferred = ConcurrentHashMap<String, Endpoint>()

    init {
        runCatching {
            val json = JSONObject(settings.preferredHosts)
            json.keys().forEach { host ->
                val value = json.optString(host)
                val parts = value.split("|")
                if (parts.size == 2 && parts[0].isNotBlank()) {
                    preferred[host] = Endpoint(parts[0], parts[1] == "1")
                }
            }
        }
    }

    fun preferredFor(host: String): Endpoint? = preferred[host]

    fun rank(host: String, candidates: List<Endpoint>): List<Endpoint> {
        val now = System.currentTimeMillis()
        val best = preferred[host]
        val first = candidates.filter { best != null && it.ip == best.ip && it.ech == best.ech }
        val healthy = candidates.filter { candidate ->
            failures[key(host, candidate)]?.let { it.until <= now } != false &&
                first.none { it.ip == candidate.ip && it.ech == candidate.ech }
        }
        val cooling = candidates.filter { candidate ->
            failures[key(host, candidate)]?.let { it.until > now } == true
        }.sortedBy { failures[key(host, it)]?.until ?: 0L }
        return first + healthy + cooling
    }

    fun markOk(host: String, endpoint: Endpoint) {
        failures.remove(key(host, endpoint))
        if (preferred[host] == endpoint) return
        preferred[host] = endpoint
        persist()
        Logx.i("Ech", "$host 优选节点更新为 ${endpoint.ip}${if (endpoint.ech) "(ECH)" else ""}")
    }

    fun markFail(host: String, endpoint: Endpoint, hard: Boolean) {
        failures[key(host, endpoint)] = Failure(
            System.currentTimeMillis() + if (hard) HARD_COOLDOWN else SOFT_COOLDOWN,
            hard,
        )
        if (preferred[host] == endpoint) {
            preferred.remove(host)
            persist()
        }
    }

    fun clear(host: String) {
        failures.keys.removeIf { it.startsWith("$host|") }
        preferred.remove(host)
        persist()
    }

    private fun key(host: String, endpoint: Endpoint): String =
        "$host|${endpoint.ip}|${if (endpoint.ech) 1 else 0}"

    private fun persist() {
        val json = JSONObject()
        preferred.forEach { (host, endpoint) ->
            json.put(host, "${endpoint.ip}|${if (endpoint.ech) 1 else 0}")
        }
        settings.preferredHosts = json.toString()
    }

    companion object {
        private const val HARD_COOLDOWN = 10 * 60 * 1000L
        private const val SOFT_COOLDOWN = 60 * 1000L
    }
}
