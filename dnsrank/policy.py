"""策略：所有权重、阈值、超时的唯一住所。

调参不该改代码 —— 这是「做好更新增强的准备」的落点。所有可调项都在 :class:`Policy`
里，用 `DEFAULT_POLICY` 兜底，用 TOML 覆盖（:func:`load_policy`）。

本模块只 import :mod:`dnsrank.model`，不 import ``rank`` / ``sources`` —— 依赖方向单向，
没有环。
"""

from __future__ import annotations

import math
import os
import tomllib
from collections.abc import Mapping
from dataclasses import dataclass, field, replace
from types import MappingProxyType
from typing import Any

from .model import EmptyReason, Verdict  # noqa: F401  （对外一起导出，方便调用方 from ... import）

#: 每个来源的先验权重。按**境外出口**定一套，不做「境内/境外」双 profile：
#: 本地代理生效时这些源都从境外出去，答案干净程度由健康因子 ``h`` 判定，
#: 不该由权重替它作弊。
DEFAULT_WEIGHTS = MappingProxyType(
    {
        # 人工实测过的种子表：不经过任何解析器，先验最高
        "seed": 1.00,
        # IP 字面量 DoT：绕开明文 DNS，但 v1 还没实现这条来源（第二批）
        "dot:cloudflare": 0.90,
        # 本地出口的 getaddrinfo：代理生效时它就是干净出口
        "system": 0.90,
        # 答案干净的公共 DoH（本机常连不上，连不上按 timeout 处理，不进分母）
        "doh:cloudflare": 0.85,
        "doh:google": 0.85,
        "doh:quad9": 0.85,
        # 对 *.iwara.tv 一致撒谎而对 baidu/example/pypi 正确的三家（见 DIRECT.md:74）：
        # 降级为污染哨兵，权重压到最低
        "doh:alidns": 0.45,
        "doh:tencent": 0.45,
        "doh:360": 0.45,
    }
)

#: 对照域名：R2b 行为体检用，每次轮换取一个。
DEFAULT_CONTROL_DOMAINS = ("www.baidu.com", "example.com", "pypi.org")

#: 公网域名不该答出的地址段（R2a 静态指纹）。抄自 mihomo 的 ``fallback-filter.ipcidr``。
DEFAULT_PRIVATE_PREFIXES = (
    "0.0.0.0/8",
    "10.0.0.0/8",
    "100.64.0.0/10",
    "127.0.0.0/8",
    "169.254.0.0/16",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "224.0.0.0/4",
    "240.0.0.0/4",
    "255.255.255.255/32",
)


@dataclass(frozen=True)
class Policy:
    """一次排名用到的全部参数。冻结，改一个值就换一个实例（:func:`with_overrides`）。"""

    #: 来源名 → 先验权重（``doh:cloudflare@proxy`` 这类带路径的名字按去后缀查表）
    weights: Mapping[str, float] = field(default_factory=lambda: DEFAULT_WEIGHTS)
    #: T2 最多升多少名（票数 ≥2 的不受此限）
    promote: int = 6
    #: T3 最多升多少名
    finalists: int = 3
    #: T1 并发上限
    tcp_concurrency: int = 16
    #: 各档超时（秒）：``tcp`` / ``tls`` / ``http`` / ``doh``
    timeouts: Mapping[str, float] = field(
        default_factory=lambda: MappingProxyType(
            {"tcp": 3.0, "tls": 5.0, "http": 5.0, "doh": 4.0}
        )
    )
    #: 打分的两个系数（相加为 1）
    score_vote: float = 0.4
    score_tier: float = 0.6
    #: 探测档位 → 得分系数
    tier_factor: Mapping[int, float] = field(
        default_factory=lambda: MappingProxyType({3: 1.0, 2: 0.7, 1: 0.4})
    )
    #: 种子衰减曲线：(天数上限, 系数)，按顺序匹配，最后一段是地板
    seed_decay: tuple[tuple[float, float], ...] = ((7.0, 1.0), (30.0, 0.5), (math.inf, 0.2))
    #: 对照域名池（轮换）
    control_domains: tuple[str, ...] = DEFAULT_CONTROL_DOMAINS
    #: R2a 静态剔除的地址段
    private_prefixes: tuple[str, ...] = DEFAULT_PRIVATE_PREFIXES
    #: 进程内缓存时长（秒）
    cache_ttl_s: int = 600
    #: 本地代理地址（空 = 直连）。只用于查 DNS，探测永远直连。
    proxy: str = ""
    #: 是否允许从环境变量（``HTTPS_PROXY`` / ``ALL_PROXY``）取代理。
    #: ``--no-proxy`` 会把它置 False —— 否则「强制直连」在 rank 内部又被环境变量推翻。
    use_env_proxy: bool = True
    #: 本端状态文件路径（相对 CWD；状态文件丢了只影响种子衰减，不影响正确性）
    state_path: str = "data/dnsrank-state.json"
    #: early stop 的榜首分差门槛
    early_stop_margin: float = 0.15

    @property
    def tcp_timeout(self):
        return float(self.timeouts.get("tcp", 3.0))

    @property
    def tls_timeout(self):
        return float(self.timeouts.get("tls", 5.0))

    @property
    def http_timeout(self):
        return float(self.timeouts.get("http", 5.0))

    @property
    def doh_timeout(self):
        return float(self.timeouts.get("doh", 4.0))

    def weight_for(self, source_name):
        """查一个来源的先验权重；``xxx@proxy`` 与 ``xxx`` 同权（干净与否由 ``h`` 判）。"""
        weight = self.weights.get(source_name)
        if weight is None and "@" in source_name:
            weight = self.weights.get(source_name.split("@", 1)[0])
        return 1.0 if weight is None else float(weight)

    def factor_for(self, tier):
        """档位 → 得分系数。低于 1 的档位没配就按 0 处理（没用）。"""
        return float(self.tier_factor.get(int(tier), 0.0))

    def decay(self, age_days):
        """种子衰减：越久越弱，但**不归零** —— 老种子仍是弱证据，不是噪声。

        ≤7 天满值；≤30 天线性降到一半；更久落地板 0.2。
        """
        if age_days is None or age_days != age_days:  # None / NaN 都当「很老」
            return float(self.seed_decay[-1][1])
        age_days = max(0.0, float(age_days))
        points = list(self.seed_decay)
        floor = float(points[-1][1])
        previous_limit, previous_factor = 0.0, float(points[0][1])
        for limit, factor in points:
            limit, factor = float(limit), float(factor)
            if age_days <= limit:
                if math.isinf(limit):
                    return factor
                span = limit - previous_limit
                if span <= 0:
                    return factor
                ratio = (age_days - previous_limit) / span
                return previous_factor + (factor - previous_factor) * ratio
            previous_limit, previous_factor = limit, factor
        return floor

    def with_overrides(self, **kwargs):
        """返回改了几个字段的新策略（不改原实例）。"""
        return replace(self, **kwargs)


DEFAULT_POLICY = Policy()

#: TOML 允许出现的顶层标量键。
_SCALAR_KEYS = {
    "promote": int,
    "finalists": int,
    "tcp_concurrency": int,
    "score_vote": float,
    "score_tier": float,
    "cache_ttl_s": int,
    "proxy": str,
    "state_path": str,
    "early_stop_margin": float,
}

#: TOML 允许出现的表键 → 值类型。
_TABLE_KEYS = {
    "weights": float,
    "timeouts": float,
    "tier_factor": float,
}


def load_policy(path=None, base=None):
    """读一份 TOML 覆盖到 ``base`` 上；``path`` 为 None 或空文件就返回 ``base``。

    **未知键一律报错，不忽略**：配置文件拼错却静默生效，是最难查的一类 bug ——
    你会以为调了参，实际跑的还是默认值。
    """
    base = base or DEFAULT_POLICY
    if not path:
        return base
    with open(path, "rb") as handle:
        data = tomllib.load(handle)
    if not isinstance(data, dict):
        raise ValueError(f"{path} 不是一个 TOML 表")
    return policy_from_mapping(data, base=base)


def policy_from_mapping(data, base=None):
    """把已解析的映射覆盖到 ``base`` 上（供 TOML 与测试共用）。"""
    base = base or DEFAULT_POLICY
    unknown = set(data) - set(_SCALAR_KEYS) - set(_TABLE_KEYS)
    if unknown:
        raise ValueError(
            "策略文件里有不认识的键：%s（可用：%s）"
            % (
                ", ".join(sorted(unknown)),
                ", ".join(sorted(list(_SCALAR_KEYS) + list(_TABLE_KEYS))),
            )
        )

    changes: dict[str, Any] = {}
    for key, caster in _SCALAR_KEYS.items():
        if key not in data:
            continue
        value = data[key]
        if caster is str:
            changes[key] = str(value).strip()
        elif caster is int:
            changes[key] = int(value)
        else:
            changes[key] = float(value)

    for key, caster in _TABLE_KEYS.items():
        if key not in data:
            continue
        table = data[key]
        if not isinstance(table, dict):
            raise ValueError(f"策略文件的 {key} 应该是一个表，实际是 {type(table).__name__}")
        current = dict(getattr(base, key) or {})
        for name, value in table.items():
            if caster is float and key == "tier_factor":
                try:
                    name = int(name)
                except (TypeError, ValueError):
                    raise ValueError(f"tier_factor 的键应该是整数档位，实际是 {name!r}")
            if key == "weights":
                _check_weight_name(name)
            current[name] = caster(value)
        changes[key] = MappingProxyType(current)

    if "control_domains" in data:
        changes["control_domains"] = _as_str_tuple(data["control_domains"], "control_domains")
    if "private_prefixes" in data:
        changes["private_prefixes"] = _as_str_tuple(data["private_prefixes"], "private_prefixes")

    return base.with_overrides(**changes)


def _as_str_tuple(value, key):
    if isinstance(value, str) or not isinstance(value, (list, tuple)):
        raise ValueError(f"策略文件的 {key} 应该是字符串数组")
    return tuple(str(item).strip() for item in value if str(item).strip())


#: 权重表里允许出现的源名：两个固定源，加上 ``dot:`` / ``doh:`` 两个族。
_WEIGHT_FAMILIES = ("dot:", "doh:")
_WEIGHT_PLAIN_NAMES = frozenset({"seed", "system"})


def _check_weight_name(name):
    """挡住「把标量写在 ``[weights]`` 表头下面」这类静默错位。

    TOML 的表头会一直生效到下一个表头，所以

    .. code-block:: toml

        [weights]
        "doh:alidns" = 0.30

        promote = 8

    里的 ``promote`` 会被解析成 *权重项* ``weights["promote"] = 8``，真正的
    ``promote`` 仍是默认值 —— 不报错、不生效，正是 ``load_policy`` 的 docstring
    里说的「最难查的一类 bug」。这里用「源名必须长得像源名」把它变成显式错误。
    """
    text = str(name).strip()
    if text in _WEIGHT_PLAIN_NAMES:
        return
    for family in _WEIGHT_FAMILIES:
        if text.startswith(family) and len(text) > len(family):
            return
    raise ValueError(
        "策略文件的 [weights] 里有个不像源名的键：%r"
        "（权重只接受 seed / system / dot:* / doh:*，含 doh:*@proxy）。"
        "如果那是想改的标量（如 promote / finalists），把它写在所有表头之前 —— "
        "TOML 的表头会一直生效到下一个表头，写在下面会被当成表里的一项。" % (text,)
    )


def resolve_proxy(explicit=None, policy=None, env=None, use_env=True):
    """按四级优先决定代理地址。

    1. 显式参数（``""`` 表示**显式直连**，压过一切环境变量）；
    2. 策略里的 ``proxy``；
    3. 环境变量 ``HTTPS_PROXY``（大小写两种写法都认）；
    4. 环境变量 ``ALL_PROXY``（同上）。

    ``use_env=False`` 时跳过 3、4（``--no-proxy`` 用它）。策略上的
    ``Policy.use_env_proxy`` 也会参与：两者任一为假就不读环境变量。

    返回空串表示直连。刻意**不**读 ``HTTP_PROXY``：DoH 走的是 https，
    http 那个代理变量在这里没有语义。
    """
    if explicit is not None:
        return str(explicit).strip()
    policy = policy or DEFAULT_POLICY
    if policy.proxy:
        return str(policy.proxy).strip()
    if not use_env or not getattr(policy, "use_env_proxy", True):
        return ""
    env = os.environ if env is None else env
    for name in ("HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"):
        value = env.get(name)
        if value and str(value).strip():
            return str(value).strip()
    return ""


#: 让调用方 ``from dnsrank.policy import EmptyReason, Verdict`` 也能拿到。
__all__ = [
    "DEFAULT_CONTROL_DOMAINS",
    "DEFAULT_POLICY",
    "DEFAULT_PRIVATE_PREFIXES",
    "DEFAULT_WEIGHTS",
    "EmptyReason",
    "Policy",
    "Verdict",
    "load_policy",
    "policy_from_mapping",
    "resolve_proxy",
]
