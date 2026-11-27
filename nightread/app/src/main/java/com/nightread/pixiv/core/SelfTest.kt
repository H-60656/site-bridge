package com.nightread.pixiv.core

import com.nightread.pixiv.net.EchNative
import com.nightread.pixiv.net.HttpRequest
import com.nightread.pixiv.net.PixivCrypto
import com.nightread.pixiv.net.Pools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class CheckItem(val name: String, val ok: Boolean, val detail: String)

object SelfTest {

    private const val PROBE = "/v1/novel/ranking?mode=day&filter=for_android"

    suspend fun run(): List<CheckItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<CheckItem>()
        items.add(
            CheckItem(
                "原生加密层",
                EchNative.available && EchNative.hasEch,
                if (EchNative.available) {
                    if (EchNative.hasEch) "已加载，OpenSSL 支持 ECH" else "已加载，但缺少 ECH 符号"
                } else {
                    "未加载：${EchNative.errorText.ifEmpty { "库文件缺失" }}"
                },
            ),
        )
        val ips = Pools.known(Pools.API_HOST)
        items.add(
            CheckItem(
                "IP 池",
                ips.isNotEmpty(),
                if (ips.isEmpty()) "没有可用的固定地址" else "使用固定 IP 池 ${ips.size} 个：${ips.take(2).joinToString()}（DoH 的 A 记录不可信，已不采用）",
            ),
        )
        val ech = runCatching { Container.doh.echConfig() }.getOrNull()
        val echName = ech?.let { Container.doh.echName(it) }
        items.add(
            CheckItem(
                "ECH 配置",
                ech != null && echName == "cloudflare-ech.com",
                when {
                    ech == null -> "拿不到配置"
                    echName != "cloudflare-ech.com" -> "配置不可用：公钥名=$echName（可能被篡改）"
                    else -> "${ech.size} 字节，公钥名 $echName"
                },
            ),
        )
        val probe = coroutineScope {
            val directJob = async { probe(Container.directTransport) }
            val interfaceJob = async { probe(Container.interfaceTransport) }
            val directCode = directJob.await()
            val interfaceCode = interfaceJob.await()
            CheckItem(
                "直连通道",
                directCode != null,
                if (directCode != null) "已收到响应 HTTP $directCode" else "连接失败（被墙或需代理）",
            ) to CheckItem(
                "内置通道",
                interfaceCode != null,
                if (interfaceCode != null) "已收到响应 HTTP $interfaceCode" else "连接失败（ECH/证书/网络问题）",
            )
        }
        items.add(probe.first)
        items.add(probe.second)
        items.add(cacheCheck())
        items.add(statusCheck())
        items.add(downloadCheck())
        items.add(archiveCheck())
        items.add(parserCheck())
        items.add(logCheck())
        items.add(
            CheckItem(
                "登录状态",
                Container.settings.loggedIn,
                if (Container.settings.loggedIn) {
                    "已登录：${Container.settings.userName.ifEmpty { "用户" }}，令牌${if (Container.settings.tokenExpiresAt - 60_000L > System.currentTimeMillis()) "有效" else "已过期"}"
                } else {
                    "未登录，正文阅读与关注需要登录"
                },
            ),
        )
        items
    }

    private fun cacheCheck(): CheckItem {
        val ids = Container.cache.ids()
        if (ids.isEmpty()) return CheckItem("本地正文缓存", true, "暂无缓存（首次阅读后会写入）")
        val repaired = mutableListOf<Long>()
        val broken = mutableListOf<Long>()
        ids.forEach { id ->
            val loaded = Container.cache.load(id)
            if (loaded == null) broken.add(id) else if (loaded.repaired) repaired.add(id)
        }
        val ok = broken.isEmpty()
        val detail = buildString {
            append("共 ${ids.size} 章，可读 ${ids.size - broken.size} 章")
            if (repaired.isNotEmpty()) append("，修复 ${repaired.size} 章（${repaired.take(3).joinToString()}）")
            if (broken.isNotEmpty()) append("，失败 ${broken.size} 章（${broken.take(3).joinToString()}）")
            append("，占用 ${Container.cache.sizeBytes() / 1024} KB")
        }
        return CheckItem("本地正文缓存", ok, detail)
    }

    private fun statusCheck(): CheckItem {
        val cached = Container.cacheStatus.allCached()
        val readable = Container.readableIds()
        val cachedIds = cached.map { it.novelId }.toSet()
        val ghost = cached.filter { it.novelId !in readable }
        val untracked = readable.size - readable.count { it in cachedIds }
        return CheckItem(
            "缓存状态表",
            ghost.isEmpty(),
            buildString {
                append("状态为已缓存 ${cached.size} 章，实际可读 ${cached.count { it.novelId in readable }} 章")
                if (ghost.isNotEmpty()) {
                    append("；有 ${ghost.size} 章状态可读但正文不可读（${ghost.take(3).joinToString { it.novelId.toString() }}），阅读时会自动标记为缺失")
                }
                if (untracked > 0) append("；另有 $untracked 章本地可读但状态表未记录，阅读时会自动补记")
            },
        )
    }

    private fun downloadCheck(): CheckItem {
        val all = Container.downloads.all()
        if (all.isEmpty()) return CheckItem("下载队列", true, "暂无下载任务")
        val done = all.filter { it.state == "done" }
        val ghost = done.filter { !Container.readable(it.novelId) }
        val failed = all.count { it.state == "failed" }
        val pending = all.count { it.state == "pending" || it.state == "running" }
        val ok = ghost.isEmpty()
        val detail = buildString {
            append("完成 ${done.size}、排队 $pending、失败 $failed")
            if (ghost.isNotEmpty()) append("；有 ${ghost.size} 条标为完成但正文不可读（${ghost.take(3).joinToString { it.novelId.toString() }}），重新下载即可修复")
        }
        return CheckItem("下载队列", ok, detail)
    }

    private fun archiveCheck(): CheckItem {
        val uri = Container.settings.downloadDirUri
        if (uri.isBlank()) return CheckItem("自定义下载目录", true, "未设置，使用应用私有目录")
        val result = runCatching { com.nightread.pixiv.data.SafFiles.probe(Container.appContext, uri) }.getOrNull()
            ?: return CheckItem("自定义下载目录", false, "检测失败，无法访问目录")
        return CheckItem("自定义下载目录", result.ok, result.detail)
    }

    private fun parserCheck(): CheckItem {
        val sample = Container.cache.ids().asSequence()
            .mapNotNull { Container.cache.read(it) }
            .firstOrNull { it.text.length > 20 }
            ?: return CheckItem("正文解析", true, "暂无缓存样本，联网阅读后再自检")
        val blocks = com.nightread.pixiv.novel.NovelTextParser.parse(sample)
        val chars = blocks.filterIsInstance<com.nightread.pixiv.novel.ContentBlock.Text>()
            .sumOf { block -> block.runs.sumOf { run -> if (run is com.nightread.pixiv.novel.TextRun.Plain) run.text.length else 0 } }
        val ok = blocks.isNotEmpty()
        return CheckItem("正文解析", ok, "样本 ${sample.novelId} 解析出 ${blocks.size} 块 / $chars 字")
    }

    private fun logCheck(): CheckItem {
        val file = Logx.file()
        if (file == null || !file.exists()) return CheckItem("运行日志", false, "日志文件未创建")
        val last = runCatching { file.readLines().lastOrNull() }.getOrNull().orEmpty()
        return CheckItem("运行日志", last.isNotEmpty(), "${file.length() / 1024} KB，末行 ${last.take(60)}")
    }

    private suspend fun probe(transport: com.nightread.pixiv.net.Transport): Int? = withTimeoutOrNull(25_000) {
        runCatching {
            val token = Container.oauth.accessToken()
            val response = transport.execute(
                HttpRequest(
                    method = "GET",
                    url = PixivCrypto.API_BASE + PROBE,
                    headers = PixivCrypto.baseHeaders(token),
                    timeoutMs = 20_000,
                ),
            )
            response.code
        }.getOrNull()
    }
}
