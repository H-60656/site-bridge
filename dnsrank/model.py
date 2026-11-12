"""排名产物：三个不可变结构 + 一组原因码。

这个模块不 import 本包的任何其它模块（``policy`` 依赖它，反向不行），也不 import
``site_bridge`` —— ``dnsrank`` 是共享库，只认域名与候选 IP，不认识任何站点。

为什么全部 ``frozen``：:class:`Ranking` 会被缓存、被并排打印、被别的语言当契约读。
一个能中途改掉的「结论」没法当证据用 —— 出了问题也无从判断是哪一步改的。
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Any


# 出局原因码。用字符串常量而不是 Enum：它们要直接进 JSON（快照、``--json`` 输出、
# 日志），Enum 每次都得额外转换一次，且消费方（Rust / Kotlin）读到的还是字符串。
class Verdict:
    """``Candidate`` 出局的原因码。"""

    #: T1 裸 TCP 就没通（整段不通、IP 级 RST、超时）
    UNREACHABLE = "unreachable"
    #: T1 通了但 T2（带真实 SNI 的 TLS 握手）没过
    NO_TLS = "no_tls"
    #: T2 通了但 T3（极小 HTTP）没过
    NO_HTTP = "no_http"
    #: 通过了验证，但排在第三名及以后 —— 只作下次先验，不可用于连接
    NOT_TOP2 = "not_top2"
    #: 对公网域名答出内网/保留段地址（R2a 静态指纹）
    PRIVATE_ANSWER = "private_answer"
    #: 源本身被判定为污染或不稳定，它给出的答案一并作废（R2b 行为指纹）
    POLLUTED_SOURCE = "polluted_source"


# ``Ranking.empty_reason`` 的取值。空结果必须说明是哪一种空，否则调用方无法区分
# 「这个域名本来就没有 A 记录」和「有记录但一个都连不上」—— 前者是正常，后者要报警。
class EmptyReason:
    """为什么 ``Ranking.chosen`` 是空的。"""

    #: 没有任何源给出答案（或给出的全被静态剔除）
    NO_ANSWER = "no_answer"
    #: 有答案，但全部没通过 T1
    ALL_UNREACHABLE = "all_unreachable"
    #: 有答案且能连，但全部没过该站要求的档位（例如只有 T1 通过者而此处要求 T2）
    ALL_UNVERIFIED = "all_unverified"


def _freeze(mapping):
    """把普通 dict 转成只读视图（浅拷贝，避免调用方事后改到我们存的证据）。"""
    if not mapping:
        return MappingProxyType({})
    if isinstance(mapping, MappingProxyType):
        return mapping
    return MappingProxyType(dict(mapping))


@dataclass(frozen=True)
class Candidate:
    """一个候选 IP 及其得分与证据。

    ``tier`` 是它通过的**最高**探测档位：0 = 没通过 T1，1 = 只过了 T1，2 = 过了 T2，
    3 = 过了 T3。档位是硬信息（能不能用），``score`` 是软信息（谁排前面），两者刻意
    不在一个数里混合。
    """

    #: 点分十进制 IPv4
    ip: str
    #: 综合得分（``score_vote`` 与 ``score_tier`` 加权），只用于排序
    score: float
    #: 通过的探测档位（0–3）
    tier: int = 0
    #: 可复算的支撑证据：票源、握手耗时、种子年龄、对照域名体检结果等
    evidence: Mapping[str, Any] = field(default_factory=dict)
    #: 出局原因码（进 ``Ranking.chosen`` 时为空串）
    verdict: str = ""

    def __post_init__(self):
        object.__setattr__(self, "evidence", _freeze(self.evidence))

    def to_dict(self):
        return {
            "ip": self.ip,
            "score": round(self.score, 4),
            "tier": self.tier,
            "verdict": self.verdict,
            "evidence": {key: _plain(value) for key, value in self.evidence.items()},
        }


@dataclass(frozen=True)
class SourceReport:
    """一个来源在本次排名里的表现。

    来源身份包含路径：``doh:cloudflare``（直连）与 ``doh:cloudflare@proxy``（经本地
    代理）是两个独立条目，各自算权重、各自算健康度。合并成一个再打标记的话，
    「直连被投毒、代理干净」这件事就在输出里看不见了 —— 而那正是锚的价值所在。
    """

    #: ``seed`` / ``doh:<名字>`` / ``doh:<名字>@proxy`` / ``system``
    name: str
    #: 本次实际生效的权重（已含种子衰减与健康度之外的先验）
    weight: float
    #: 健康因子：1.0 = 可信，0.0 = 本轮的票全部作废
    health: float = 1.0
    #: ``answered`` / ``timeout`` / ``error`` / ``polluted`` / ``skipped``
    status: str = "answered"
    #: 该源给出的答案（已做 R2a 静态剔除）
    answers: tuple[str, ...] = ()
    #: 本轮耗时（毫秒），失败时为 0
    elapsed_ms: int = 0
    #: 补充说明：被剔除的地址、对照域名结果、异常类名等
    detail: str = ""

    def to_dict(self):
        return {
            "name": self.name,
            "weight": round(self.weight, 4),
            "health": self.health,
            "status": self.status,
            "answers": list(self.answers),
            "elapsed_ms": self.elapsed_ms,
            "detail": self.detail,
        }


@dataclass(frozen=True)
class Ranking:
    """一次排名的完整结论。

    ``chosen`` 长度恒 ≤2，且没有参数能撑大它 —— 截断发生在唯一出口（``rank`` 返回前）。
    它是「≤2」而不是「恰好 2」：只有 1 个通过验证就返回 1 个，硬凑第二个等于塞一个
    已知不可用的 IP 进去，那正是本项目要防的事。

    没有 ``stale`` 字段：过期且重测失败时返回空（``chosen == ()``），不返回旧结论。
    一个过期的结论比没有结论更危险 —— 调用方会照它去连。
    """

    host: str
    #: 第 0 位最可信；长度 ≤ 2
    chosen: tuple[Candidate, ...] = ()
    #: 出局者（含第三名起的 ``not_top2``），只作排障与下次先验
    rejected: tuple[Candidate, ...] = ()
    #: 每个来源本次的表现
    sources: tuple[SourceReport, ...] = ()
    #: 榜首得分（0–1）；``chosen`` 为空时为 0.0
    confidence: float = 0.0
    #: 本次实际测量的时刻（ISO8601，UTC）
    checked_at: str = ""
    #: 空结果的原因码（``EmptyReason``）；有结果时为空串
    empty_reason: str = ""
    #: 附加说明，例如 ``http_unverified``
    notes: tuple[str, ...] = ()

    def __post_init__(self):
        # 「仅前两名」是结构性约束：即使调用方手工构造也撑不大。
        if len(self.chosen) > 2:
            object.__setattr__(self, "chosen", tuple(self.chosen)[:2])

    @property
    def ok(self):
        """有没有拿到至少一个可用 IP。"""
        return bool(self.chosen)

    def ips(self):
        """``chosen`` 里的 IP 字符串（消费方最常用的形状）。"""
        return tuple(item.ip for item in self.chosen)

    def to_dict(self):
        return {
            "host": self.host,
            "chosen": [item.to_dict() for item in self.chosen],
            "rejected": [item.to_dict() for item in self.rejected],
            "sources": [report.to_dict() for report in self.sources],
            "confidence": round(self.confidence, 4),
            "checked_at": self.checked_at,
            "empty_reason": self.empty_reason,
            "notes": list(self.notes),
        }


def _plain(value):
    """把证据里的 tuple / Mapping 转成可 JSON 序列化的普通结构。"""
    if isinstance(value, tuple):
        return [_plain(item) for item in value]
    if isinstance(value, Mapping):
        return {key: _plain(item) for key, item in value.items()}
    return value
