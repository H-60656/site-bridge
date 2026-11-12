"""dnsrank：多源 DNS 解析结果的置信度排名，只给前两名。

主产出是方法本身 —— ``docs/methods/dns.md``（八条判定规则、落地顺序、能力边界）。
这个包是那份文档的**参考实现**：没有它，方法卡里的「探测档位」「硬闸门」就只是推导，
无法验证；有了它，别的语言（Rust / Kotlin）也有可复算的输出形状。

它不认识任何站点，也不 import ``site_bridge``。依赖只有标准库 + ``httpx``。
"""

from __future__ import annotations

__version__ = "0.1.0"

from .model import Candidate, EmptyReason, Ranking, SourceReport, Verdict  # noqa: E402
from .policy import (  # noqa: E402
    DEFAULT_POLICY,
    Policy,
    load_policy,
    resolve_proxy,
)

__all__ = [
    "Candidate",
    "DEFAULT_POLICY",
    "EmptyReason",
    "Policy",
    "Ranking",
    "SourceReport",
    "Verdict",
    "__version__",
    "load_policy",
    "rank",
    "rank_many",
    "rank_sync",
    "resolve_proxy",
]


def rank(*args, **kwargs):
    """见 :func:`dnsrank.rank.rank`。延迟导入，避免 ``import dnsrank`` 拖起整个编排层。"""
    from .rank import rank as _rank

    return _rank(*args, **kwargs)


def rank_many(*args, **kwargs):
    """见 :func:`dnsrank.rank.rank_many`。"""
    from .rank import rank_many as _rank_many

    return _rank_many(*args, **kwargs)


def rank_sync(*args, **kwargs):
    """见 :func:`dnsrank.rank.rank_sync`。"""
    from .rank import rank_sync as _rank_sync

    return _rank_sync(*args, **kwargs)
