"""本端状态：种子年龄与源健康基线的跨运行记忆。

职责单一 —— 只读写「我最近真的连通过什么」。**不决定任何策略**：
衰减怎么算在 :mod:`dnsrank.policy`，状态只回答「上次成功是哪天」。

这是一个加速用的文件，不是事实来源。丢了只影响种子衰减（老种子会被当成老的），
不影响正确性 —— 排名照样能跑，探测照样能判定。所以这里所有失败路径都是 warning，
不抛异常：为了写一个缓存文件而让整轮排名失败，是拿次要目标毁主要目标。
"""

from __future__ import annotations

import json
import logging
import os
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

log = logging.getLogger("dnsrank.state")

#: 状态文件的 schema 版本。形状不兼容时升这个数，读到别的值就整份丢弃。
SCHEMA = 1

#: Windows 上 ``os.replace`` 撞到只读目标会抛这些。清掉只读属性再试一次，仍失败就放弃。
_READONLY_ERRNOS = (13, 1)  # EACCES / EPERM


def utc_now_iso():
    """当前时刻的 ISO8601（UTC，秒级）。全项目只在这里取时间戳，便于测试打桩。"""
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def parse_iso(text):
    """ISO8601 → aware datetime。解析不了返回 ``None``（不抛）。"""
    if not text:
        return None
    try:
        raw = str(text).strip()
        if raw.endswith("Z"):
            raw = raw[:-1] + "+00:00"
        moment = datetime.fromisoformat(raw)
    except (TypeError, ValueError):
        return None
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=timezone.utc)
    return moment


def days_since(text):
    """``text`` 距今多少天（负数当 0）。解析不了返回 ``None``。"""
    moment = parse_iso(text)
    if moment is None:
        return None
    delta = datetime.now(timezone.utc) - moment
    return max(0.0, delta.total_seconds() / 86400.0)


class State:
    """一台机器上的解析历史。"""

    def __init__(self, hosts=None, sources=None, path=None):
        #: ``{host: {ip: {"last_ok": "ISO8601"}}}``
        self.hosts = dict(hosts or {})
        #: ``{source_name: {"last_ok": "ISO8601"}}``
        self.sources = dict(sources or {})
        #: 落盘路径；``None`` 表示不落盘（纯内存）
        self.path = path
        self._dirty = False

    # ---- 读 ---------------------------------------------------------------

    @classmethod
    def load(cls, path):
        """读状态文件。缺失 / 损坏 / 版本不符 → 空状态（损坏时把原文件改名 ``.bak``）。"""
        if not path:
            return cls()
        target = Path(path)
        if not target.is_file():
            return cls(path=str(target))
        try:
            with target.open("r", encoding="utf-8") as handle:
                data = json.load(handle)
        except (OSError, ValueError) as exc:
            log.warning("状态文件 %s 读不出来（%s），当作空状态", target, exc)
            _quarantine(target)
            return cls(path=str(target))

        if not isinstance(data, dict) or data.get("schema") != SCHEMA:
            log.warning(
                "状态文件 %s 的 schema 是 %r，不是 %d，当作空状态并改名",
                target,
                (data or {}).get("schema") if isinstance(data, dict) else None,
                SCHEMA,
            )
            _quarantine(target)
            return cls(path=str(target))

        hosts = data.get("hosts")
        sources = data.get("sources")
        return cls(
            hosts=hosts if isinstance(hosts, dict) else {},
            sources=sources if isinstance(sources, dict) else {},
            path=str(target),
        )

    def age_days(self, host, ip):
        """``(host, ip)`` 距上次验证成功多少天；没有记录返回 ``None``。"""
        entry = self.hosts.get(host)
        if not isinstance(entry, dict):
            return None
        record = entry.get(ip)
        if not isinstance(record, dict):
            return None
        return days_since(record.get("last_ok"))

    def source_age_days(self, source_name):
        """某个来源距上次成功多少天；没有记录返回 ``None``。"""
        record = self.sources.get(source_name)
        if not isinstance(record, dict):
            return None
        return days_since(record.get("last_ok"))

    # ---- 写 ---------------------------------------------------------------

    def record_ok(self, host, ip, when=None):
        """记一条「此刻这个 IP 是通的」。只在 T2/T3 通过时调用 —— T1 通过不算盖章。"""
        stamp = when or utc_now_iso()
        entry = self.hosts.setdefault(host, {})
        if not isinstance(entry, dict):
            entry = self.hosts[host] = {}
        entry[str(ip)] = {"last_ok": stamp}
        self._dirty = True

    def record_source_ok(self, source_name, when=None):
        stamp = when or utc_now_iso()
        self.sources[str(source_name)] = {"last_ok": stamp}
        self._dirty = True

    def to_dict(self):
        return {"schema": SCHEMA, "hosts": self.hosts, "sources": self.sources}

    def save(self, path=None):
        """落盘。成功返回 ``True``；任何失败只 warning 并返回 ``False``（**不抛**）。"""
        target = Path(path or self.path or "")
        if not str(target):
            return False
        try:
            target.parent.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            log.warning("状态目录 %s 建不出来（%s），跳过落盘", target.parent, exc)
            return False

        payload = json.dumps(self.to_dict(), ensure_ascii=False, indent=2, sort_keys=True)
        handle = None
        tmp_name = ""
        try:
            handle = tempfile.NamedTemporaryFile(
                mode="w",
                encoding="utf-8",
                dir=str(target.parent),
                prefix=".dnsrank-state-",
                suffix=".tmp",
                delete=False,
            )
            tmp_name = handle.name
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
            handle.close()
            handle = None
            _replace(tmp_name, target)
            self._dirty = False
            return True
        except OSError as exc:
            log.warning("状态文件写不进去（%s），本轮结论不受影响", exc)
            return False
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

    @property
    def dirty(self):
        return self._dirty


def _replace(source, target):
    """``os.replace``，撞到只读目标时清属性重试一次。不无限重试。"""
    try:
        os.replace(source, target)
        return
    except OSError as exc:
        if getattr(exc, "errno", None) not in _READONLY_ERRNOS:
            raise
    try:
        os.chmod(target, 0o666)
    except OSError:
        pass
    os.replace(source, target)


def _quarantine(target):
    """把读不懂的状态文件改名成 ``.bak``，让下次写入从干净状态开始。

    只保留一份 ``.bak``：反复损坏时不想堆出一串文件，最近那份才有诊断价值。
    """
    backup = target.with_suffix(target.suffix + ".bak")
    try:
        if backup.exists():
            backup.unlink()
        os.replace(target, backup)
        log.warning("原状态文件已改名为 %s", backup)
    except OSError as exc:
        log.warning("原状态文件改名失败（%s），下次写入会覆盖它", exc)


__all__ = ["SCHEMA", "State", "days_since", "parse_iso", "utc_now_iso"]
