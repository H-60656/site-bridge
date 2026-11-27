package com.asmr.player.ui.screens.settings

import com.asmr.player.data.remote.EchState
import com.asmr.player.data.remote.RouteResult
import com.asmr.player.data.remote.SourceMode
import com.asmr.player.domain.SourceId

enum class ChannelKind { PENDING, BUILTIN, BACKUP, SITE }

internal fun channelKind(sourceId: SourceId, requested: Boolean, mode: SourceMode): ChannelKind = when {
    sourceId != SourceId.ASMR_ONE -> ChannelKind.SITE
    !requested -> ChannelKind.PENDING
    mode == SourceMode.PROXY -> ChannelKind.BACKUP
    else -> ChannelKind.BUILTIN
}

internal fun channelTitle(kind: ChannelKind, sourceId: SourceId = SourceId.ASMR_ONE): String = when (kind) {
    ChannelKind.PENDING -> "等待首次请求"
    ChannelKind.BUILTIN -> "内置 ECH 直连"
    ChannelKind.BACKUP -> "备用接口"
    ChannelKind.SITE -> "${sourceId.label} 站点直连"
}

internal fun requestResultTitle(kind: ChannelKind, result: RouteResult): String = when {
    kind == ChannelKind.SITE -> "站点直连"
    result == RouteResult.IDLE -> "等待首次请求"
    result == RouteResult.BUILTIN_OK -> "内置通道成功"
    result == RouteResult.BACKUP_OK -> "备用接口成功"
    else -> "请求失败"
}

internal fun echTitle(state: EchState, port: Int): String = when (state) {
    EchState.STARTING -> "启动中"
    EchState.READY -> "就绪 · 本地端口 $port"
    EchState.UNAVAILABLE -> "不可用"
}
