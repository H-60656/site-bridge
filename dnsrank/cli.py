"""命令行：给非 Python 的消费方（内嵌脚本、任务计划、别的语言）一个稳定入口。

契约（改动会破坏调用方，升主版本再说）：

- ``--json`` 时 **stdout 只有 JSON**，一行日志都不许混进去；所有日志走 stderr。
- 退出码：``0`` = 每个被问到的 host 都至少拿到 1 个 IP；``3`` = 有 host 一个都没拿到；
  ``2`` = 参数错误（``argparse`` 默认）。
- ``--quiet`` 把日志级别提到 ``ERROR``，但 JSON 照常输出。
"""

from __future__ import annotations

import argparse
import json
import logging
import sys
from pathlib import Path

from . import __version__
from .policy import DEFAULT_POLICY, load_policy, resolve_proxy
from .rank import rank_many_sync
from .snapshot import build_snapshot, check_snapshot, write_snapshot
from .state import State, utc_now_iso

#: 退出码。数字本身是契约的一部分 —— 脚本会用它们做分支。
EXIT_OK = 0
EXIT_USAGE = 2
EXIT_NO_RESULT = 3

log = logging.getLogger("dnsrank")


def build_parser():
    parser = argparse.ArgumentParser(
        prog="python -m dnsrank",
        description="多源 DNS 解析结果的置信度排名，只给前两名。",
    )
    parser.add_argument("--version", action="version", version=f"dnsrank {__version__}")
    subparsers = parser.add_subparsers(dest="command", required=True)

    def add_common(sub):
        sub.add_argument("--policy", metavar="PATH", help="策略 TOML（覆盖默认权重与阈值）")
        sub.add_argument("--state", metavar="PATH", help="状态文件路径（默认取策略里的值）")
        sub.add_argument(
            "--proxy",
            metavar="URL",
            help="本地代理地址，例如 http://127.0.0.1:7890；只用于查 DNS，探测永远直连",
        )
        sub.add_argument(
            "--no-proxy",
            action="store_true",
            help="强制直连，忽略策略与 HTTPS_PROXY / ALL_PROXY（用来验证代理是否真在起作用）",
        )
        sub.add_argument("--refresh", action="store_true", help="跳过进程内缓存，重新测")
        sub.add_argument("--max-age", type=float, metavar="SECONDS", help="缓存有效期（秒）")
        sub.add_argument("--quiet", action="store_true", help="只输出结果，不打印过程")
        return sub

    rank_parser = add_common(
        subparsers.add_parser("rank", help="对给定域名排名并打印结果")
    )
    rank_parser.add_argument("hosts", nargs="+", metavar="HOST", help="要排名的域名")
    rank_parser.add_argument("--json", action="store_true", help="以 JSON 输出完整 Ranking")
    rank_parser.add_argument(
        "--seed",
        action="append",
        default=[],
        metavar="HOST=IP[,IP]",
        help="人工实测种子（可重复），例如 --seed api.iwara.tv=104.20.28.232,172.66.170.170",
    )
    rank_parser.add_argument(
        "--sources",
        metavar="NAMES",
        help="逗号分隔的来源名，例如 seed,system,doh:cloudflare@proxy；不给则用默认组合",
    )

    snapshot_parser = add_common(
        subparsers.add_parser("snapshot", help="对一批域名排名并写快照 JSON")
    )
    source = snapshot_parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--hosts-file", metavar="PATH", help="每行一个域名（# 开头为注释）")
    source.add_argument("--hosts", metavar="HOST[,HOST]", help="直接列出域名")
    snapshot_parser.add_argument("--out", metavar="PATH", required=True, help="快照输出路径")
    snapshot_parser.add_argument(
        "--seed", action="append", default=[], metavar="HOST=IP[,IP]", help="人工实测种子（可重复）"
    )
    snapshot_parser.add_argument("--sources", metavar="NAMES", help="逗号分隔的来源名")

    subparsers.add_parser("endpoints", help="列出内置的 DoH 端点与它们的用途")
    return parser


def parse_seeds(entries):
    """``["api.iwara.tv=1.2.3.4,5.6.7.8"]`` → ``{"api.iwara.tv": ["1.2.3.4", "5.6.7.8"]}``。"""
    seeds: dict[str, list[str]] = {}
    for entry in entries or ():
        if "=" not in entry:
            raise SystemExit(f"--seed 需要 HOST=IP 形式，收到：{entry!r}")
        host, _, ips = entry.partition("=")
        host = host.strip()
        values = [ip.strip() for ip in ips.split(",") if ip.strip()]
        if not host or not values:
            raise SystemExit(f"--seed 需要 HOST=IP 形式，收到：{entry!r}")
        seeds.setdefault(host, []).extend(values)
    return seeds


def _split_sources(text):
    if not text:
        return None
    return tuple(part.strip() for part in text.split(",") if part.strip())


def _read_hosts(path):
    hosts = []
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            hosts.append(line)
    return hosts


def main(argv=None):
    args = build_parser().parse_args(argv)
    # ``endpoints`` 子命令不接公共参数，用 getattr 兜住，避免它独享一套分支逻辑。
    quiet = getattr(args, "quiet", False)
    logging.basicConfig(
        stream=sys.stderr,
        level=logging.ERROR if quiet else logging.INFO,
        format="dnsrank: %(message)s",
    )

    if args.command == "endpoints":
        from .sources import describe_endpoints

        for row in describe_endpoints():
            print(f"{row['source']:<20} {row['endpoint']:<40} {row['note']}")
        return EXIT_OK

    policy = load_policy(args.policy) if args.policy else DEFAULT_POLICY

    # 代理四级优先：显式 --proxy > --no-proxy（显式直连）> 策略 > 环境变量。
    explicit = "" if args.no_proxy else (args.proxy if args.proxy else None)
    proxy = resolve_proxy(explicit, policy, use_env=not args.no_proxy)
    if proxy:
        log.info("DoH 走代理 %s（探测仍直连）", proxy)
    # use_env_proxy 必须一起关掉：否则 rank() 内部再解析一次时，--no-proxy 会被环境变量推翻。
    policy = policy.with_overrides(proxy=proxy, use_env_proxy=not args.no_proxy)

    state_path = args.state or policy.state_path
    state = State.load(state_path)

    seeds = parse_seeds(getattr(args, "seed", []))
    sources = _split_sources(getattr(args, "sources", None))

    if args.command == "rank":
        rankings = rank_many_sync(
            args.hosts,
            policy=policy,
            state=state,
            refresh=args.refresh,
            max_age=args.max_age,
            seeds=seeds or None,
            sources=sources,
        )
        if args.json:
            payload = {
                "schema": 1,
                "generated_at": utc_now_iso(),
                "generator": f"dnsrank {__version__}",
                "results": {host: item.to_dict() for host, item in rankings.items()},
            }
            json.dump(payload, sys.stdout, ensure_ascii=False, indent=2)
            sys.stdout.write("\n")
        else:
            _print_table(rankings)
        return EXIT_OK if all(item.ok for item in rankings.values()) else EXIT_NO_RESULT

    if args.command == "snapshot":
        if args.hosts_file:
            hosts = _read_hosts(args.hosts_file)
        else:
            hosts = [part.strip() for part in args.hosts.split(",") if part.strip()]
        if not hosts:
            raise SystemExit("没有要处理的域名")
        rankings = rank_many_sync(
            hosts,
            policy=policy,
            state=state,
            refresh=args.refresh,
            max_age=args.max_age,
            seeds=seeds or None,
            sources=sources,
        )
        data = build_snapshot(
            rankings,
            generated_at=utc_now_iso(),
            generator="dnsrank",
            version=__version__,
        )
        problems = check_snapshot(data)
        if problems:
            raise SystemExit("快照自检失败：" + "；".join(problems))
        written = write_snapshot(args.out, data)
        log.info("写入 %s（%d 个 host）", written, len(data["hosts"]))
        return EXIT_OK if any(item.ok for item in rankings.values()) else EXIT_NO_RESULT

    return EXIT_USAGE


def _print_table(rankings):
    """人读表格：每个 host 一节，第一行是排名，下面跟来源明细。"""
    for host, ranking in rankings.items():
        header = f"{host}"
        if ranking.ok:
            print(f"{header}  →  {' , '.join(ranking.ips())}   (置信度 {ranking.confidence:.3f})")
        else:
            print(f"{header}  →  （无可用候选：{ranking.empty_reason}）")
        for item in ranking.chosen:
            print(f"    1. {item.ip:<16} tier={item.tier} score={item.score:.3f}")
        for report in ranking.sources:
            mark = "+" if report.health > 0 and report.answers else "-"
            answers = ", ".join(report.answers) or "-"
            print(
                f"    {mark} {report.name:<22} w={report.weight:.2f} h={report.health:.0f} "
                f"{report.status:<9} {answers}"
            )
        for note in ranking.notes:
            print(f"    ! {note}")
        print()


if __name__ == "__main__":  # pragma: no cover
    raise SystemExit(main())
