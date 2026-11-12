"""编排：采集 → 计票 → 分级探测 → 取前两名。

判定与排序是两件不同的事，这个文件把它们放在两个不同的位置：

- **硬闸门**（:func:`_gate`）决定「能不能用」。它不看分数，只看探测档位与来源健康度。
  分数再高也绕不过去。
- **打分**（:func:`_score`）只决定「谁排前面」。探测权重高于投票（0.6 : 0.4），
  因为投票只说明「有几个人这么说」，探测才说明「它真的通」。

``chosen`` 的长度约束在前两名：**截断只发生在唯一的出口**，没有任何参数能撑大它。
"""

from __future__ import annotations

import asyncio
import logging
from collections.abc import Iterable, Mapping, Sequence

from . import probes as probes_module
from .model import Candidate, EmptyReason, Ranking, SourceReport, Verdict
from .policy import DEFAULT_POLICY, Policy, resolve_proxy
from .sources import ClientPool, FetchContext, build_source_tasks
from .state import State, utc_now_iso

log = logging.getLogger("dnsrank.rank")

#: ``chosen`` 的上限。写成常量而不是参数 —— 「仅前两名」是结构性约束，不是调用方的自律。
MAX_CHOSEN = 2

#: 进程内缓存：``(host, policy_fingerprint) -> Ranking``。不落盘，进程结束即失效。
_CACHE: dict[tuple[str, tuple], tuple[float, Ranking]] = {}


def _now():
    import time

    return time.monotonic()


def clear_cache():
    """清空进程内缓存（测试用，也让长跑进程能主动重来一遍）。"""
    _CACHE.clear()


def _policy_fingerprint(policy):
    """缓存键里带策略指纹：改了参数就不该命中老结论。"""
    return (
        policy.score_vote,
        policy.score_tier,
        tuple(sorted(policy.weights.items())),
        tuple(sorted((int(k), float(v)) for k, v in policy.tier_factor.items())),
        tuple(sorted((k, float(v)) for k, v in policy.timeouts.items())),
        policy.promote,
        policy.finalists,
        _policy_proxy(policy),
    )


def _policy_proxy(policy):
    return policy.proxy or ""


def _control_domain_for(host, policy):
    """按 host 稳定地挑一个对照域名（同样的 host 每次都拿到同一个，便于复现问题）。"""
    domains = tuple(policy.control_domains or ())
    if not domains:
        return ""
    index = sum(ord(char) for char in str(host)) % len(domains)
    return domains[index]


# ---------------------------------------------------------------------------
# 计票与打分
# ---------------------------------------------------------------------------


def _tally(sources):
    """按 IP 汇总票：``{ip: {"weight": 已计权, "votes": [源名], "tiers": {...}}}``。

    只有 ``health > 0`` 且 ``status == "answered"`` 的源参与计票。分母也只用这些源的
    权重之和 —— 连不上的源不该稀释别人（它没提供信息，不是提供了「不支持」）。
    """
    tally: dict[str, dict] = {}
    denominator = 0.0
    for report in sources:
        if report.status != "answered" or report.health <= 0.0:
            continue
        weight = float(report.weight) * float(report.health)
        if weight <= 0.0:
            continue
        denominator += weight
        for ip in report.answers:
            bucket = tally.setdefault(ip, {"weight": 0.0, "votes": [], "sources": []})
            bucket["weight"] += weight
            bucket["votes"].append(report.name)
            bucket["sources"].append(report)
    return tally, denominator


def _vote_value(bucket, denominator):
    """``vote(ip) = Σ 该 IP 的源权重 / Σ 全部有效源权重``。分母为 0 时投票无意义，返回 0。"""
    if denominator <= 0.0:
        return 0.0
    return min(1.0, max(0.0, bucket["weight"] / denominator))


def _score(vote, tier, policy):
    """``score = score_vote * vote + score_tier * tier_factor``。"""
    return float(policy.score_vote) * vote + float(policy.score_tier) * policy.factor_for(tier)


def _sort_key(item, policy, state, host):
    """并列打破顺序**写死**（否则同分随机，同一份输入两次跑出不同答案）。

    档位高 → 种子年龄新 → 握手耗时短 → 源多样性高 → IP 字面排序。
    """
    candidate: Candidate = item
    evidence = candidate.evidence or {}
    handshake = float(evidence.get("tls_ms") or evidence.get("http_ms") or 1e9)
    age = evidence.get("seed_age_days")
    age = float(age) if isinstance(age, (int, float)) else 1e9
    diversity = int(evidence.get("source_count") or 0)
    return (
        -int(candidate.tier),
        age,
        handshake,
        -diversity,
        _ip_sort_key(candidate.ip),
    )


def _ip_sort_key(ip):
    """IP 字面排序：按数值而不是字符串（``10.0.0.2`` 不该排在 ``10.0.0.10`` 后面）。"""
    parts = str(ip).split(".")
    try:
        return tuple(int(part) for part in parts)
    except ValueError:
        return (999, 999, 999, 999, str(ip))


# ---------------------------------------------------------------------------
# 分级探测
# ---------------------------------------------------------------------------


async def _probe_all(ips, host, policy, prober, semaphore, stage):
    """对一个 IP 集合并发跑某一档，返回 ``{ip: (ok, ms)}``。"""

    async def one(ip):
        async with semaphore:
            if stage == "tcp":
                return ip, await prober.tcp(ip, host, policy.tcp_timeout)
            if stage == "tls":
                return ip, await prober.tls(ip, host, policy.tls_timeout)
            return ip, await prober.http(ip, host, policy.http_timeout)

    results = await asyncio.gather(*(one(ip) for ip in ips), return_exceptions=True)
    out: dict[str, tuple[bool, int]] = {}
    for item in results:
        if isinstance(item, BaseException):
            # 单条探测炸了只意味着这条不可用，不该让整轮排名失败。
            log.debug("探测异常", exc_info=item)
            continue
        ip, value = item
        out[ip] = value
    return out


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------


async def rank(
    host,
    *,
    seeds=(),
    sources=None,
    policy=None,
    state=None,
    prober=None,
    refresh=False,
    max_age=None,
    clients=None,
):
    """对一个域名做置信度排名，返回 :class:`Ranking`（``chosen`` 恒 ≤2）。

    参数：

    - ``seeds``：人工实测种子表。三种写法见 :func:`dnsrank.sources._normalize_seeds`。
    - ``sources``：显式指定来源名（``("seed", "system")`` 之类）；``None`` 用默认组合。
    - ``prober``：可替换的探测实现（测试用），默认 :class:`dnsrank.probes.Prober`。
    - ``refresh=True`` 或 ``max_age=0``：跳过进程内缓存。
    - ``max_age``：缓存有效期（秒），默认取 ``policy.cache_ttl_s``。

    **过期且重测失败时返回空结论，不返回旧结果**。一个过期的结论比没有结论更危险：
    调用方会照着它去连。所以 :class:`Ranking` 里没有 ``stale`` 字段，只有 ``checked_at``。
    """
    policy = policy or DEFAULT_POLICY
    host = str(host or "").strip()
    if not host:
        raise ValueError("host 不能为空")
    if any(ch in host for ch in " \t\r\n/"):
        raise ValueError(f"host 不合法：{host!r}")

    ttl = policy.cache_ttl_s if max_age is None else float(max_age)
    key = (host, _policy_fingerprint(policy))
    if refresh:
        ttl = 0.0
    if ttl > 0:
        cached = _CACHE.get(key)
        if cached and (_now() - cached[0]) < ttl:
            return cached[1]

    owned_clients = clients is None
    clients = clients or ClientPool()
    state = state if state is not None else State()
    prober = prober or probes_module.Prober()

    ctx = FetchContext(
        host=host,
        policy=policy,
        clients=clients,
        state=state,
        control_domain=_control_domain_for(host, policy),
    )
    try:
        reports = await _collect(ctx, seeds=seeds, sources=sources)
        ranking = await _rank_reports(host, reports, policy, state, prober)
    finally:
        if owned_clients:
            await clients.aclose()

    if ttl > 0:
        _CACHE[key] = (_now(), ranking)
        # 只保留最近的若干条，避免长跑服务把内存越吃越多。
        if len(_CACHE) > 256:
            oldest = sorted(_CACHE.items(), key=lambda item: item[1][0])[:64]
            for old_key, _value in oldest:
                _CACHE.pop(old_key, None)
    return ranking


async def _collect(ctx, *, seeds, sources):
    """S0：并发跑全部来源。任一源失败不影响其它（每个源自己吞异常并回报状态）。"""
    tasks = build_source_tasks(
        ctx,
        seeds=seeds,
        sources=sources,
        proxy=resolve_proxy(None, ctx.policy),
    )
    results = await asyncio.gather(*tasks, return_exceptions=True)
    reports = []
    for item in results:
        if isinstance(item, BaseException):
            log.warning("来源异常：%s", item, exc_info=item)
            continue
        reports.append(item)
    return tuple(reports)


async def _rank_reports(host, reports, policy, state, prober):
    """S1–S5：剔除已在来源层做完，这里做计票、探测、闸门、取前两名。"""
    tally, denominator = _tally(reports)

    if not tally:
        reason = EmptyReason.NO_ANSWER
        if any(report.status in ("timeout", "error") for report in reports):
            reason = EmptyReason.NO_ANSWER
        return Ranking(
            host=host,
            chosen=(),
            rejected=(),
            sources=reports,
            confidence=0.0,
            checked_at=utc_now_iso(),
            empty_reason=reason,
        )

    # S3：先算票与预排，探测预算按这个顺序花。
    prelim = []
    for ip, bucket in tally.items():
        vote = _vote_value(bucket, denominator)
        prelim.append(
            {
                "ip": ip,
                "vote": vote,
                "weight": bucket["weight"],
                "votes": tuple(bucket["votes"]),
                "source_count": len(bucket["votes"]),
                "pre": _score(vote, 0, policy),  # 只用来排序，不含档位
            }
        )
    prelim.sort(key=lambda item: (-item["pre"], -item["source_count"], _ip_sort_key(item["ip"])))

    # S4：T1 全量并发。
    semaphore = asyncio.Semaphore(max(1, int(policy.tcp_concurrency)))
    tcp_results = await _probe_all(
        [item["ip"] for item in prelim], host, policy, prober, semaphore, "tcp"
    )

    tiers: dict[str, int] = {}
    timing: dict[str, dict] = {}
    for item in prelim:
        ok, ms = tcp_results.get(item["ip"], (False, 0))
        tiers[item["ip"]] = 1 if ok else 0
        timing.setdefault(item["ip"], {})["tcp_ms"] = ms

    # T2 的升档名单：预排前 promote 名，加上**票数 ≥2 的一律升**
    # （共识票稀缺，不该被预算裁掉）。
    alive = [item for item in prelim if tiers.get(item["ip"])]
    promote_names = {item["ip"] for item in alive[: max(0, int(policy.promote))]}
    promote_names |= {item["ip"] for item in alive if item["source_count"] >= 2}
    if promote_names:
        tls_results = await _probe_all(
            sorted(promote_names, key=_ip_sort_key), host, policy, prober, semaphore, "tls"
        )
        for ip, (ok, ms) in tls_results.items():
            # 只记**成功**那一档的耗时：失败时这个数字是「卡了多久才失败」，放进 evidence
            # 会和「握手很快」混为一谈，而它还要参与并列打破。档位本身已经说明没通过。
            if ok:
                tiers[ip] = 2
                timing.setdefault(ip, {})["tls_ms"] = ms

    # T3 的升档名单：过了 T2 的按预排顺序取前 finalists 名。
    order = {item["ip"]: index for index, item in enumerate(prelim)}
    tls_ok = sorted(
        (ip for ip, tier in tiers.items() if tier >= 2), key=lambda ip: order.get(ip, 10**6)
    )
    http_targets = tls_ok[: max(0, int(policy.finalists))]
    if http_targets:
        http_results = await _probe_all(http_targets, host, policy, prober, semaphore, "http")
        for ip, (ok, ms) in http_results.items():
            if ok:
                tiers[ip] = 3
                timing.setdefault(ip, {})["http_ms"] = ms

    # early stop 只影响「还要不要继续升档」，不影响结论正确性 —— 上面已经跑完了。
    notes: list[str] = []

    # S5：算最终分，过硬闸门，排序，截前两名。
    best_available_tier = max(tiers.values()) if tiers else 0
    candidates: list[Candidate] = []
    for item in prelim:
        ip = item["ip"]
        tier = tiers.get(ip, 0)
        score = _score(item["vote"], tier, policy)
        evidence = {
            "vote": round(item["vote"], 4),
            "votes": item["votes"],
            "source_count": item["source_count"],
            "tier": tier,
        }
        evidence.update({key: value for key, value in timing.get(ip, {}).items() if value})
        seed_age = getattr(state, "age_days", lambda *_a: None)(host, ip)
        if seed_age is not None:
            evidence["seed_age_days"] = round(float(seed_age), 2)
        candidates.append(Candidate(ip=ip, score=score, tier=tier, evidence=evidence))

    candidates = _apply_gates(candidates, best_available_tier, reports)
    candidates.sort(key=lambda item: _sort_key(item, policy, state, host))

    usable = [item for item in candidates if not item.verdict]
    chosen = tuple(usable[:MAX_CHOSEN])
    rest = [item for item in usable[MAX_CHOSEN:]]
    rejected = [
        Candidate(
            ip=item.ip,
            score=item.score,
            tier=item.tier,
            evidence=item.evidence,
            verdict=Verdict.NOT_TOP2,
        )
        for item in rest
    ]
    rejected.extend(item for item in candidates if item.verdict)
    rejected.sort(key=lambda item: (-item.score, _ip_sort_key(item.ip)))

    # 盖章：只有过了 T2 或 T3 才算「我最近真的连通过它」。
    # T1 通过不算 —— 那只能证明有个端口开着，不能证明它对这个域名有用。
    stamped = False
    for item in chosen:
        if item.tier >= 2:
            state.record_ok(host, item.ip)
            stamped = True
    for report in reports:
        if report.status == "answered" and report.health > 0.0:
            state.record_source_ok(report.name)
    if stamped and getattr(state, "path", None):
        state.save()

    if chosen:
        best_chosen_tier = max(item.tier for item in chosen)
        # 结论里必须能看出「这份答案最远只验到哪一档」——否则消费方会以为 HTTP 也试过了。
        if best_chosen_tier < 2:
            notes.append("tls_unverified")
        elif best_chosen_tier < 3:
            notes.append("http_unverified")

    if chosen:
        empty_reason = ""
    elif best_available_tier == 0:
        empty_reason = EmptyReason.ALL_UNREACHABLE
    else:
        empty_reason = EmptyReason.ALL_UNVERIFIED

    return Ranking(
        host=host,
        chosen=chosen,
        rejected=tuple(rejected),
        sources=reports,
        confidence=chosen[0].score if chosen else 0.0,
        checked_at=utc_now_iso(),
        empty_reason=empty_reason,
        notes=tuple(notes),
    )


def _apply_gates(candidates, best_tier, reports):
    """硬闸门。**在任何排序之前**执行 —— 分数不能绕过去。

    三条：

    1. ``tier == 0`` → ``unreachable``；
    2. 存在 ``tier >= 2`` 的候选时，``tier == 1`` 一律 ``no_tls``。
       这是 ``ehviewer`` 那个病的解药：TCP 通、SNI 一报就被 RST，只过 T1 的 IP
       看着健康，实际一个都用不了。有更好的就该用它，没有才退回 T1 档（此时
       ``best_tier`` 就是 1，不会触发本闸门）。
    3. 来源全被体检判死（``health == 0``）且没有任何其他源支持这个 IP → ``polluted_source``。
       这条其实是兜底：:func:`_tally` 已经把死源的票排除在计票之外，所以这里的候选
       都至少有一个活源背书。留这条是为了让「万一将来有人改了计票逻辑」时仍能挡住。
    """
    healthy_sources = [report for report in reports if report.health > 0.0]
    healthy_names = {report.name for report in healthy_sources}
    out = []
    for item in candidates:
        verdict = ""
        if item.tier <= 0:
            verdict = Verdict.UNREACHABLE
        elif best_tier >= 2 and item.tier < 2:
            verdict = Verdict.NO_TLS
        else:
            votes = set(item.evidence.get("votes") or ())
            if votes and healthy_names and not (votes & healthy_names):
                verdict = Verdict.POLLUTED_SOURCE
        out.append(
            Candidate(
                ip=item.ip,
                score=item.score,
                tier=item.tier,
                evidence=item.evidence,
                verdict=verdict,
            )
        )
    return out


async def rank_many(hosts, *, policy=None, state=None, prober=None, refresh=False, max_age=None,
                   seeds=None, sources=None, clients=None):
    """对一批域名排名。共享一个 ``httpx.AsyncClient`` 池与一份状态文件。

    ``seeds`` 可以是 ``{"host": [...]}``（按 host 分组）也可以是单个种子表
    （对所有 host 适用）。
    """
    hosts = [str(item).strip() for item in (hosts or ()) if str(item).strip()]
    owned_clients = clients is None
    clients = clients or ClientPool()
    state = state if state is not None else State()
    try:
        results = {}
        for host in hosts:
            host_seeds = seeds
            if isinstance(seeds, Mapping) and seeds and host not in seeds:
                # 传进来的映射不是按 host 分组的（键看起来像 IP），整份适用于每个 host。
                host_seeds = seeds
            results[host] = await rank(
                host,
                seeds=host_seeds,
                sources=sources,
                policy=policy,
                state=state,
                prober=prober,
                refresh=refresh,
                max_age=max_age,
                clients=clients,
            )
        return results
    finally:
        if owned_clients:
            await clients.aclose()
        if getattr(state, "path", None) and getattr(state, "dirty", False):
            state.save()


def rank_sync(host, **kwargs):
    """同步包装：给 CLI 与非 async 调用方用。

    **不能在已有事件循环里调用**（``asyncio.run`` 会直接抛 ``RuntimeError``）。
    已经在一个循环里时请 ``await dnsrank.rank(...)``。
    """
    return asyncio.run(rank(host, **kwargs))


def rank_many_sync(hosts, **kwargs):
    """同步包装，见 :func:`rank_sync`。"""
    return asyncio.run(rank_many(hosts, **kwargs))


__all__ = [
    "MAX_CHOSEN",
    "clear_cache",
    "rank",
    "rank_many",
    "rank_many_sync",
    "rank_sync",
]
