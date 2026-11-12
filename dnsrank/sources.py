"""各来源的实现与体检。

每个来源都是 ``async def fetch(ctx) -> SourceReport``，注册在 :data:`SOURCES` 里。
加一条新来源（例如第二批的 DoT）只需往表里加一项，不动 :mod:`dnsrank.rank`。

三条纪律，都在这个文件里落地：

1. **直连客户端必须 ``trust_env=False``** —— 否则环境里的 ``HTTPS_PROXY`` 会把「直连」
   也送进代理，直连与代理两份答案就变成同一个东西，锚当场失效。
2. **代理不可用不降级直连** —— 降级会把「代理坏了」伪装成「代理和直连一样」，
   正好是 R1 要防的那种「看起来有两条独立证据，其实只有一条」。
3. **静态剔除与行为体检分开** —— R2a 不发网络请求就能判死（答出内网段），
   R2b 必须发两次请求（目标域 + 对照域）才能判「这个源这次能不能作数」。
"""

from __future__ import annotations

import asyncio
import ipaddress
import logging
import socket
import time
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

import httpx

from .model import SourceReport
from .policy import Policy

log = logging.getLogger("dnsrank.sources")

#: ``doh:<名字>`` → (JSON 端点, 说明)。都支持 ``GET ?name=&type=A`` +
#: ``accept: application/dns-json`` 这一套，所以一个实现能覆盖全部。
DOH_ENDPOINTS: Mapping[str, tuple[str, str]] = {
    "cloudflare": ("https://cloudflare-dns.com/dns-query", "答案干净，本机常连不上"),
    "google": ("https://dns.google/resolve", "答案干净，本机常连不上"),
    "quad9": ("https://dns.quad9.net/dns-query", "答案干净，本机常连不上"),
    "alidns": ("https://dns.alidns.com/resolve", "对 *.iwara.tv 撒谎，作污染哨兵"),
    "tencent": ("https://doh.pub/dns-query", "对 *.iwara.tv 撒谎，作污染哨兵"),
    "360": ("https://doh.360.cn/resolve", "对 *.iwara.tv 撒谎，作污染哨兵"),
}

#: 默认参与的 DoH 源（直连）。
DEFAULT_DOH_SOURCES = ("cloudflare", "google", "quad9", "alidns", "tencent", "360")

#: 配了代理时额外参与的三个「干净组」的代理变体。哨兵三家不做代理变体：
#: 它们的用途是暴露「被投毒」，走代理之后就不再有那个用途了。
DEFAULT_PROXY_DOH_SOURCES = ("cloudflare", "google", "quad9")

#: 对照域名体检结果在进程内复用多久（秒）。对照域名不随目标域变，
#: 每次排名都重查一遍是浪费，也是白送的额外流量。
CONTROL_CACHE_TTL_S = 600


def is_public_ip(ip, policy):
    """这个答案是不是一个「公网域名不该给出的地址」。

    R2a 静态指纹：对公网域名答出内网 / 保留段，是本地劫持最典型的样子。
    解析不出来的一律当不合法（宁可丢掉，也不拿一个看不懂的东西去连）。
    """
    try:
        address = ipaddress.ip_address(str(ip).strip())
    except ValueError:
        return False
    if address.version != 4:
        # v1 只做 A 记录；AAAA 不参与排名（消费方的 CurlOpt.RESOLVE 也只钉 v4）。
        return False
    for prefix in policy.private_prefixes:
        try:
            if address in ipaddress.ip_network(prefix, strict=False):
                return False
        except ValueError:  # 策略文件里写坏的段：忽略，不让它拖垮整轮
            continue
    return True


def filter_answers(ips, policy):
    """静态剔除，返回 (留下的, 被剔掉的)。保持首次出现顺序去重。"""
    kept: list[str] = []
    dropped: list[str] = []
    seen = set()
    for raw in ips:
        ip = str(raw).strip()
        if not ip or ip in seen:
            continue
        seen.add(ip)
        if is_public_ip(ip, policy):
            kept.append(ip)
        else:
            dropped.append(ip)
    return tuple(kept), tuple(dropped)


class ClientPool:
    """``httpx.AsyncClient`` 的懒创建池，按出口区分：``""`` = 直连，其余 = 代理地址。

    直连客户端显式 ``trust_env=False``：若让它读环境变量，配了 ``HTTPS_PROXY`` 的机器上
    「直连那份」也会走代理，两份答案变成一份，锚失效而没人看得出来。
    """

    def __init__(self, timeout=None):
        self._timeout = timeout
        self._clients: dict[str, httpx.AsyncClient] = {}

    def get(self, proxy=""):
        key = str(proxy or "")
        client = self._clients.get(key)
        if client is None:
            kwargs: dict[str, Any] = {"trust_env": False, "follow_redirects": True}
            if self._timeout is not None:
                kwargs["timeout"] = self._timeout
            if key:
                kwargs["proxy"] = key
            client = httpx.AsyncClient(**kwargs)
            self._clients[key] = client
        return client

    async def aclose(self):
        clients, self._clients = list(self._clients.values()), {}
        for client in clients:
            try:
                await client.aclose()
            except Exception:  # noqa: BLE001  关闭失败不该影响已经算好的结论
                log.debug("关闭 httpx 客户端失败", exc_info=True)


@dataclass
class FetchContext:
    """一次采集所需的全部外部依赖（由 :func:`dnsrank.rank.rank` 组装）。"""

    host: str
    policy: Policy
    clients: ClientPool
    #: 本端状态（种子年龄、源健康基线）。可以是 ``None``，表示没有状态文件。
    state: Any = None
    #: 本轮用哪个对照域名（由调用方按 host 轮换决定，便于复现）
    control_domain: str = ""
    #: 对照域名体检结果的进程内缓存：``(source_name, domain) -> (health, detail, at)``
    control_cache: dict = field(default_factory=dict)


def _now_ms():
    return int(time.monotonic() * 1000)


def _elapsed(start_ms):
    return max(0, _now_ms() - start_ms)


def _doh_name(source_name):
    """``doh:cloudflare@proxy`` → ``cloudflare``；``doh:google`` → ``google``。"""
    base = source_name.split(":", 1)[-1]
    return base.split("@", 1)[0]


async def query_doh(ctx, name, doh_name, proxy="", timeout=None):
    """按名字查一个 DoH 端点，返回 ``(status, raw_answers, detail)``。

    ``status`` 是 ``answered`` / ``timeout`` / ``error``；``raw_answers`` 是**未过滤**的
    原始字符串元组 —— 过滤交给调用方，这样「它答出了内网段」这件事本身还能被看见。
    """
    endpoint = DOH_ENDPOINTS.get(doh_name)
    if endpoint is None:
        return "error", (), f"未登记的 DoH 端点：{doh_name}"
    url, _note = endpoint
    timeout = float(timeout if timeout is not None else ctx.policy.doh_timeout)
    client = ctx.clients.get(proxy)
    try:
        response = await client.get(
            url,
            params={"name": name, "type": "A"},
            headers={"accept": "application/dns-json"},
            timeout=timeout,
        )
    except httpx.TimeoutException:
        return "timeout", (), f"超时 {timeout:g}s"
    except httpx.HTTPError as exc:
        return "error", (), exc.__class__.__name__
    except Exception as exc:  # noqa: BLE001  代理配置写坏时 httpx 会抛别的类型
        return "error", (), f"{exc.__class__.__name__}: {exc}"

    if response.status_code != 200:
        return "error", (), f"HTTP {response.status_code}"
    try:
        payload = response.json()
    except ValueError:
        return "error", (), "响应不是 JSON"

    status = payload.get("Status")
    answers = []
    for record in payload.get("Answer") or ():
        if not isinstance(record, Mapping):
            continue
        if record.get("type") != 1:
            continue
        data = str(record.get("data") or "").strip()
        if data:
            answers.append(data)
    detail = "" if status == 0 else f"rcode={status}"
    return "answered", tuple(answers), detail


async def _control_health(ctx, source_name, doh_name, proxy):
    """R2b 行为体检：这个源**这一轮**能不能作数。

    同一次排名里另查一个对照域名，按四象限判：

    - 目标有干净答案 + 对照有干净答案 → 这个源可信（``health=1``）；
    - 目标异常 + 对照正常 → 目标域被**定点**投毒（``health=0``）；
    - 两个都异常 → 源本身坏了（``health=0``）；
    - 目标正常 + 对照异常 → 源不稳定（``health=0``）。

    体检结果按 ``(源, 对照域名)`` 缓存 10 分钟 —— 对照域名不随目标域变。
    """
    domain = ctx.control_domain
    if not domain:
        return 1.0, ""
    key = (source_name, domain)
    cached = ctx.control_cache.get(key)
    now = time.monotonic()
    if cached and now - cached[2] < CONTROL_CACHE_TTL_S:
        return cached[0], cached[1]

    status, raw, detail = await query_doh(ctx, domain, doh_name, proxy=proxy)
    healthy = tuple(ip for ip in raw if is_public_ip(ip, ctx.policy))
    if status != "answered":
        health, note = 0.0, f"对照域名 {domain} {status}（{detail}）"
    elif not healthy:
        health, note = 0.0, f"对照域名 {domain} 给出本地/保留地址：{', '.join(raw) or '无答案'}"
    else:
        health, note = 1.0, ""
    ctx.control_cache[key] = (health, note, now)
    return health, note


def _seed_age_days(ctx, host, ip, human_date=None):
    """种子的年龄（天）：本端验证记录优先，其次人工实测日期。

    人工日期只是**初始值** —— 它靠人记得更新，而人总会忘（``SEED_HOSTS`` 的注释已经
    很久没动了）。真正可信的时效信号是「我最近真的连通过它」，那由状态文件记。

    ``ctx.state`` 可以是 ``None``（没有状态文件），也可以是一个没有 ``age_days`` 的
    替身（测试里常见）—— 两种情况都退回人工日期，不把它当错误。
    """
    state = ctx.state
    age_days = getattr(state, "age_days", None)
    if callable(age_days):
        age = age_days(host, ip)
        if age is not None:
            return max(0.0, float(age))
    if human_date is not None:
        return max(0.0, float(human_date))
    # 既没有验证记录也没有人工日期：当作很老，衰减到地板。不假装它是新的。
    return 365.0


def _normalize_seeds(seeds, host):
    """把调用方给的种子表归一成 ``[(ip, 人工实测天数 或 None)]``。

    接受三种写法（都只看当前 host 的那一份）：

    - ``{"host": ["1.2.3.4", ...]}``
    - ``{"host": [("1.2.3.4", 3), ...]}``（第二个元素是「几天前实测」）
    - ``{"1.2.3.4": 3}`` 或 ``{"1.2.3.4": None}``（不分 host，对该 host 全部适用）
    """
    if not seeds:
        return []
    if isinstance(seeds, Mapping):
        if host in seeds:
            return _entries(seeds[host])
        # 不是按 host 分组的写法：整个映射当 ip → 年龄
        return _entries(seeds)
    return _entries(seeds)


def _entries(value):
    out = []
    for item in value or ():
        if isinstance(item, str):
            out.append((item.strip(), None))
        elif isinstance(item, (tuple, list)) and item:
            ip = str(item[0]).strip()
            age = None
            if len(item) > 1 and item[1] is not None:
                try:
                    age = float(item[1])
                except (TypeError, ValueError):
                    age = None
            out.append((ip, age))
    return [(ip, age) for ip, age in out if ip]


async def seed_source(ctx, seeds=None):
    """人工实测种子表：不经过任何解析器，先验最高，但**照旧要过探测**。"""
    start = _now_ms()
    entries = _normalize_seeds(seeds, ctx.host)
    if not entries:
        return SourceReport(
            name="seed", weight=0.0, health=1.0, status="skipped", answers=(), elapsed_ms=0,
            detail="没有种子",
        )
    kept, dropped = filter_answers([ip for ip, _age in entries], ctx.policy)
    ages = {}
    for ip, age in entries:
        if ip in kept:
            ages[ip] = _seed_age_days(ctx, ctx.host, ip, age)
    # 权重取「最新那颗种子」的衰减值：整张表按最可信的一条计，避免老条目把新条目拖下去。
    best_age = min(ages.values()) if ages else 365.0
    weight = ctx.policy.weight_for("seed") * ctx.policy.decay(best_age)
    return SourceReport(
        name="seed",
        weight=weight,
        health=1.0,  # 种子不经解析器，不需要 R2b 体检
        status="answered" if kept else "polluted",
        answers=kept,
        elapsed_ms=_elapsed(start),
        detail=(
            ("剔除：%s；" % ", ".join(dropped) if dropped else "")
            + ("种子年龄 %g 天" % best_age if ages else "")
        ).strip("；"),
    )


async def doh_source(ctx, doh_name, proxy=""):
    """一个公共 DoH 端点。``proxy`` 非空时它是**另一条独立源身份**。"""
    start = _now_ms()
    suffix = "@proxy" if proxy else ""
    name = f"doh:{doh_name}{suffix}"
    status, raw, detail = await query_doh(ctx, ctx.host, doh_name, proxy=proxy)
    kept, dropped = filter_answers(raw, ctx.policy)
    weight = ctx.policy.weight_for(name)

    if status != "answered":
        return SourceReport(
            name=name, weight=weight, health=0.0, status=status, answers=(),
            elapsed_ms=_elapsed(start), detail=detail,
        )

    health, note = await _control_health(ctx, name, doh_name, proxy)
    notes = [part for part in (detail, note) if part]
    if dropped:
        notes.append("剔除本地/保留地址：" + ", ".join(dropped))

    if health <= 0.0:
        # 体检没过：这个源本轮给出的票全部作废，但答案原样留在报告里供排障 ——
        # 否则「明明它答了，为什么没算」就无从解释。
        return SourceReport(
            name=name, weight=weight, health=0.0, status="polluted", answers=kept,
            elapsed_ms=_elapsed(start), detail="；".join(notes),
        )

    if not kept:
        return SourceReport(
            name=name, weight=weight, health=1.0, status="answered", answers=(),
            elapsed_ms=_elapsed(start), detail="；".join(notes) or "无 A 记录",
        )

    return SourceReport(
        name=name, weight=weight, health=1.0, status="answered", answers=kept,
        elapsed_ms=_elapsed(start), detail="；".join(notes),
    )


async def system_source(ctx):
    """本机出口的 ``getaddrinfo``。

    用 ``loop.getaddrinfo`` 而不是 ``socket.getaddrinfo``：后者是同步阻塞调用，
    在事件循环里跑会把并发探测全部串行化。

    必须套 ``wait_for``：``getaddrinfo`` 没有超时参数，系统解析器在域名被投毒/被丢包时
    会一路重试到它自己放弃（实测 Windows 上 ``example.com`` 卡了 11 秒）。不设上限的话，
    一个卡死的源会把整次排名拖成串行 —— 排名是给别人用的，不能因为最慢的源而不可用。
    超时口径与 DoH 一致，都是「解析」这件事。
    """
    start = _now_ms()
    loop = asyncio.get_running_loop()
    timeout = ctx.policy.doh_timeout
    try:
        infos = await asyncio.wait_for(
            loop.getaddrinfo(
                ctx.host, None, type=socket.SOCK_STREAM, family=socket.AF_INET
            ),
            timeout,
        )
    except (asyncio.TimeoutError, TimeoutError):
        return SourceReport(
            name="system", weight=ctx.policy.weight_for("system"), health=1.0,
            status="timeout", answers=(), elapsed_ms=_elapsed(start),
            detail="超时 %gs" % timeout,
        )
    except socket.gaierror as exc:
        status = "timeout" if getattr(exc, "errno", None) in (110, None) else "error"
        return SourceReport(
            name="system", weight=ctx.policy.weight_for("system"), health=1.0,
            status=status, answers=(), elapsed_ms=_elapsed(start), detail=f"gaierror: {exc}",
        )
    except Exception as exc:  # noqa: BLE001  解析器抛什么都只意味着「这次没答案」
        return SourceReport(
            name="system", weight=ctx.policy.weight_for("system"), health=1.0,
            status="error", answers=(), elapsed_ms=_elapsed(start),
            detail=f"{exc.__class__.__name__}: {exc}",
        )

    raw = tuple(info[4][0] for info in infos if info and info[4])
    kept, dropped = filter_answers(raw, ctx.policy)
    # 本机出口就是消费方将来要走的出口，它不需要 R2b 体检：没有「另一条路径」可以对照。
    return SourceReport(
        name="system", weight=ctx.policy.weight_for("system"), health=1.0,
        status="answered" if kept else ("polluted" if dropped else "answered"),
        answers=kept, elapsed_ms=_elapsed(start),
        detail=("剔除本地/保留地址：" + ", ".join(dropped)) if dropped else "",
    )


#: 来源注册表：``名字 → 工厂``。工厂接收 ``FetchContext``，返回 :class:`SourceReport`。
#: 加 DoT 时往这里加两项即可，:mod:`dnsrank.rank` 不需要改。
SOURCES: dict[str, Any] = {
    "seed": seed_source,
    "system": system_source,
}


def build_source_tasks(ctx, *, seeds=None, sources=None, doh_sources=None, proxy=""):
    """按策略组装本轮要跑的全部来源任务。

    ``sources`` 显式给出时按它来（可传 ``("seed", "system")`` 只跑两条）；
    否则用默认组合：种子 + 直连 DoH 六家 + 本机出口，配了代理再加三个代理变体。
    """
    doh_sources = doh_sources if doh_sources is not None else DEFAULT_DOH_SOURCES

    if sources is not None:
        wanted = tuple(str(name) for name in sources)
        tasks = []
        for name in wanted:
            if name.startswith("doh:"):
                base = _doh_name(name)
                tasks.append(doh_source(ctx, base, proxy=proxy if "@proxy" in name else ""))
            elif name == "seed":
                tasks.append(seed_source(ctx, seeds))
            elif name == "system":
                tasks.append(system_source(ctx))
            else:
                log.warning("忽略未登记的来源：%s", name)
        return tasks

    tasks = [seed_source(ctx, seeds)]
    for name in doh_sources:
        tasks.append(doh_source(ctx, name, proxy=""))
    if proxy:
        for name in DEFAULT_PROXY_DOH_SOURCES:
            tasks.append(doh_source(ctx, name, proxy=proxy))
    tasks.append(system_source(ctx))
    return tasks


def describe_endpoints():
    """给 ``dnsrank endpoints`` 子命令与 README 用的人类可读表。"""
    rows = []
    for name, (url, note) in DOH_ENDPOINTS.items():
        rows.append({"source": f"doh:{name}", "endpoint": url, "note": note})
    return rows


__all__ = [
    "CONTROL_CACHE_TTL_S",
    "ClientPool",
    "DEFAULT_DOH_SOURCES",
    "DEFAULT_PROXY_DOH_SOURCES",
    "DOH_ENDPOINTS",
    "FetchContext",
    "SOURCES",
    "build_source_tasks",
    "describe_endpoints",
    "doh_source",
    "filter_answers",
    "is_public_ip",
    "query_doh",
    "seed_source",
    "system_source",
]
