"""快照 JSON：给别的语言（Rust / Kotlin）吃的那一份。

**只有一个地方构造快照**（:func:`build_snapshot`）。改形状只改这里，然后升
:data:`SNAPSHOT_SCHEMA` —— 别在别处拼 dict，否则形状会分叉。

形状照抄 ``hiwara-endpoints/endpoints.json`` 那套「扫 → 验活 → 发布快照」的既有先例：
顶层 ``schema`` / ``generated_at`` / ``generator`` / ``hosts``，每个 host 只有消费方真正
需要的东西。``chosen`` 是字符串数组，**最多两项** —— 这是「仅前两名」在跨语言边界上的
落地形式，消费方拿到就能直接钉 ``CurlOpt.RESOLVE`` / 走 DoT 兜底。
"""

from __future__ import annotations

import json
import os
import tempfile
from collections.abc import Mapping
from pathlib import Path

#: 快照格式版本。形状不兼容时升这个数。
SNAPSHOT_SCHEMA = 1

#: 每个 host 的 ``chosen`` 最多几项。消费方可以拿它做自检。
MAX_CHOSEN = 2


def build_snapshot(rankings, *, generated_at="", generator="", version=""):
    """把一批 :class:`dnsrank.Ranking` 变成快照 dict。

    ``rankings`` 接受 ``{host: Ranking}`` 或 ``[Ranking, ...]``。空结论也照写
    （``chosen`` 为 ``[]``）—— 消费方需要知道「这个词今天没结果」，而不是「这个词
    从来没被问过」；两者的差别在于前者要触发兜底，后者只是没配置。
    """
    if isinstance(rankings, Mapping):
        items = list(rankings.values())
    else:
        items = list(rankings or ())

    hosts: dict[str, dict] = {}
    for ranking in items:
        if ranking is None:
            continue
        hosts[ranking.host] = {
            "chosen": [item.ip for item in ranking.chosen][:MAX_CHOSEN],
            "confidence": round(float(ranking.confidence or 0.0), 4),
            "checked_at": ranking.checked_at or "",
            "empty_reason": ranking.empty_reason or "",
        }

    name = generator or "dnsrank"
    if version:
        name = f"{name} {version}"
    return {
        "schema": SNAPSHOT_SCHEMA,
        "generated_at": generated_at or "",
        "generator": name,
        "hosts": dict(sorted(hosts.items())),
    }


def write_snapshot(path, data):
    """原子写快照文件。失败抛 ``OSError``（这是产物，不是缓存 —— 写不出来必须让调用方知道）。"""
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    handle = None
    tmp_name = ""
    try:
        handle = tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            dir=str(target.parent),
            prefix=".dnsrank-snapshot-",
            suffix=".tmp",
            delete=False,
        )
        tmp_name = handle.name
        handle.write(payload)
        handle.flush()
        os.fsync(handle.fileno())
        handle.close()
        handle = None
        os.replace(tmp_name, target)
        return target
    finally:
        if handle is not None:
            try:
                handle.close()
            except OSError:
                pass
        if tmp_name and Path(tmp_name).exists():
            try:
                os.unlink(tmp_name)
            except OSError:
                pass


def read_snapshot(path):
    """读快照；schema 不认识时抛 ``ValueError``（消费方不该拿一份看不懂的表去用）。"""
    with open(path, "r", encoding="utf-8") as handle:
        data = json.load(handle)
    if not isinstance(data, Mapping):
        raise ValueError(f"{path} 不是一个 JSON 对象")
    schema = data.get("schema")
    if schema != SNAPSHOT_SCHEMA:
        raise ValueError(f"{path} 的 schema 是 {schema!r}，本版本只认 {SNAPSHOT_SCHEMA}")
    return data


def check_snapshot(data):
    """自检：每个 host 的 ``chosen`` 不超过两项。返回问题列表（空 = 通过）。"""
    problems = []
    hosts = data.get("hosts") if isinstance(data, Mapping) else None
    if not isinstance(hosts, Mapping):
        return ["hosts 不是一个对象"]
    for host, entry in hosts.items():
        if not isinstance(entry, Mapping):
            problems.append(f"{host}: 条目不是对象")
            continue
        chosen = entry.get("chosen")
        if not isinstance(chosen, list) or not all(isinstance(ip, str) for ip in chosen):
            problems.append(f"{host}: chosen 应该是字符串数组")
        elif len(chosen) > MAX_CHOSEN:
            problems.append(f"{host}: chosen 有 {len(chosen)} 项，超过 {MAX_CHOSEN}")
    return problems


__all__ = [
    "MAX_CHOSEN",
    "SNAPSHOT_SCHEMA",
    "build_snapshot",
    "check_snapshot",
    "read_snapshot",
    "write_snapshot",
]
