"""``dnsrank`` 的单元测试：策略、探测看门狗、编排、快照、命令行。

分四块，对应四种「真会出错的地方」：

A. **策略与模型** —— 冻结、权重查表、衰减曲线、TOML 覆盖（未知键必须报错）、
   代理四级优先、R2a 静态剔除、``chosen`` 硬截断。
B. **探测看门狗**（``DIRECT.md`` §5 第 6 条「自测代码也会骗人」）—— 在回环上真起
   监听，验证三个探测器**真的能分辨通与不通**。其中两条是反向看门狗：
   - T2 面对**自签/垃圾证书必须返回 True** —— 锁住「不许偷偷启用证书校验」。
     这一条红掉，说明有人把 ``CERT_NONE`` 改掉了，那会误杀自签边缘节点。
   - T3 面对 ``HTTP/1.1 403`` **必须返回 True** —— 锁住「不许把 4xx/5xx 当失败」。
     这一条红掉，说明有人要求每个域名的根路径都得健康，那是另一回事。
C. **编排与快照** —— 用假来源与假探测器离线跑完整 ``rank()``，断言硬闸门、
   ``not_top2``、空结果原因码、盖章时机；DoH 源用 ``httpx.MockTransport`` 顶替网络；
   命令行契约（``--json`` 时 stdout 只有 JSON、退出码）。
D. **真网**（默认跳过）—— 设 ``DNSRANK_LIVE=1`` 才跑。不放进 CI：它会依赖当天网络。

全部不落盘到系统 TEMP：这台机器的沙箱不允许往新建的临时子目录写文件，所以临时文件
一律直接放在工作区 ``_tmp_tests/`` 根下（与 ``tests/test_bridge.py`` 同一约定）。
"""

import asyncio
import contextlib
import io
import itertools
import json
import os
import shutil
import socket
import ssl
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

import httpx

PROJECT_ROOT = Path(__file__).resolve().parent.parent
TEST_TMP_ROOT = PROJECT_ROOT / "_tmp_tests"
_TEMP_COUNTER = itertools.count(1)

#: 真网用例的开关。不进 CI：它依赖当天网络，红了不代表代码坏了。
LIVE = os.environ.get("DNSRANK_LIVE") == "1"

from dnsrank import model, policy as policy_module, probes, snapshot
from dnsrank import cli as cli_module
from dnsrank import sources as sources_module

# ``dnsrank.rank`` 既是子模块名、也是 ``__init__`` 里导出的函数名，``from dnsrank import
# rank`` 拿到的是函数。要拿子模块（为了 patch 它的 ``build_source_tasks``）得走 sys.modules。
import dnsrank.rank  # noqa: F401  仅为确保子模块已加载

rank_module = sys.modules["dnsrank.rank"]
from dnsrank.model import Candidate, EmptyReason, Ranking, SourceReport, Verdict
from dnsrank.policy import DEFAULT_POLICY, Policy, load_policy, policy_from_mapping, resolve_proxy
from dnsrank.state import State, utc_now_iso


def temp_path(name):
    """在 ``_tmp_tests/`` 根下要一个不重名的路径（目录已存在就复用，不新建子目录）。"""
    TEST_TMP_ROOT.mkdir(parents=True, exist_ok=True)
    return TEST_TMP_ROOT / ("%s_%d_%d" % (name, os.getpid(), next(_TEMP_COUNTER)))


def drop_temp(path):
    try:
        Path(path).unlink()
    except OSError:
        pass
    try:
        TEST_TMP_ROOT.rmdir()
    except OSError:
        pass


# ---------------------------------------------------------------------------
# A. 策略与模型
# ---------------------------------------------------------------------------


class PolicyTestCase(unittest.TestCase):
    """策略是所有权重与阈值的唯一住所 —— 它自己不能有意外行为。"""

    def test_policy_is_frozen(self):
        with self.assertRaises(Exception):
            DEFAULT_POLICY.promote = 99

    def test_with_overrides_returns_a_new_instance(self):
        changed = DEFAULT_POLICY.with_overrides(promote=2)
        self.assertIsNot(changed, DEFAULT_POLICY)
        self.assertEqual(changed.promote, 2)
        self.assertEqual(DEFAULT_POLICY.promote, 6, "改副本不该动到 DEFAULT_POLICY")

    def test_weight_for_strips_the_proxy_suffix(self):
        # 直连与代理是两条独立源身份，但同权：干净与否由健康因子判，不由权重替它作弊。
        self.assertEqual(
            DEFAULT_POLICY.weight_for("doh:cloudflare@proxy"),
            DEFAULT_POLICY.weight_for("doh:cloudflare"),
        )

    def test_weight_for_falls_back_to_one_for_unknown_sources(self):
        # 未登记的源按满权处理：宁可让它说话，也不偷偷把它压死。
        self.assertEqual(DEFAULT_POLICY.weight_for("doh:nobody"), 1.0)

    def test_sentinel_sources_weigh_less_than_clean_ones(self):
        self.assertLess(
            DEFAULT_POLICY.weight_for("doh:alidns"),
            DEFAULT_POLICY.weight_for("doh:cloudflare"),
        )

    def test_tier_factor_orders_the_three_tiers(self):
        factors = [DEFAULT_POLICY.factor_for(tier) for tier in (3, 2, 1)]
        self.assertEqual(factors, sorted(factors, reverse=True))
        self.assertEqual(DEFAULT_POLICY.factor_for(0), 0.0, "没通 T1 的档位不该有分数")

    def test_decay_curve_hits_the_documented_points(self):
        self.assertAlmostEqual(DEFAULT_POLICY.decay(0), 1.0)
        self.assertAlmostEqual(DEFAULT_POLICY.decay(7), 1.0, places=6)
        self.assertAlmostEqual(DEFAULT_POLICY.decay(30), 0.5, places=6)
        self.assertAlmostEqual(DEFAULT_POLICY.decay(3650), 0.2, places=6)
        self.assertAlmostEqual(DEFAULT_POLICY.decay(None), 0.2, places=6)

    def test_decay_is_monotonic(self):
        samples = [DEFAULT_POLICY.decay(day) for day in (0, 5, 7, 12, 20, 30, 60, 900)]
        self.assertEqual(samples, sorted(samples, reverse=True))

    def test_decay_never_reaches_zero(self):
        # 老种子仍是弱证据，不是噪声 —— 归零等于把人工实测的结论丢掉。
        self.assertGreater(DEFAULT_POLICY.decay(10000), 0.0)

    def test_unknown_policy_key_is_an_error(self):
        # 配置文件拼错却静默生效，是最难查的一类 bug：你以为调了参，实际跑的是默认值。
        with self.assertRaises(ValueError):
            policy_from_mapping({"promte": 3})

    def test_a_scalar_under_the_weights_header_is_rejected(self):
        # TOML 的表头会一直生效到下一个表头，所以 [weights] 下面写 promote = 8
        # 会被解析成 weights["promote"]，真正的 promote 仍是默认值 —— 不报错也不生效。
        # README 里那个「标量写在表头之前」的告示就是防这个，这里把它锁住。
        with self.assertRaises(ValueError):
            policy_from_mapping({"weights": {"promote": 8.0}})
        with self.assertRaises(ValueError):
            policy_from_mapping({"weights": {"finalists": 4.0}})

    def test_weight_names_that_look_like_sources_still_pass(self):
        for name in ("seed", "system", "dot:cloudflare", "doh:cloudflare@proxy", "doh:360"):
            policy_from_mapping({"weights": {name: 0.5}})

    def test_policy_mapping_applies_scalars_and_tables(self):
        overridden = policy_from_mapping(
            {"promote": 2, "score_vote": 0.5, "tier_factor": {"2": 0.9}}
        )
        self.assertEqual(overridden.promote, 2)
        self.assertAlmostEqual(overridden.score_vote, 0.5)
        self.assertAlmostEqual(overridden.factor_for(2), 0.9)
        self.assertAlmostEqual(overridden.factor_for(3), 1.0, msg="没提到的档位应保持原值")

    def test_policy_file_round_trips(self):
        path = temp_path("dnsrank-policy")
        path.write_text('promote = 2\n[weights]\n"seed" = 0.5\n', encoding="utf-8")
        try:
            loaded = load_policy(path)
            self.assertEqual(loaded.promote, 2)
            self.assertAlmostEqual(loaded.weight_for("seed"), 0.5)
        finally:
            drop_temp(path)

    def test_missing_policy_file_returns_the_base(self):
        self.assertIs(load_policy(None), DEFAULT_POLICY)

    def test_proxy_precedence_explicit_beats_everything(self):
        env = {"HTTPS_PROXY": "http://127.0.0.1:7890"}
        self.assertEqual(
            resolve_proxy("http://127.0.0.1:1080", DEFAULT_POLICY, env=env),
            "http://127.0.0.1:1080",
        )

    def test_proxy_explicit_empty_means_force_direct(self):
        # --no-proxy 的语义：显式直连压过一切环境变量。
        env = {"HTTPS_PROXY": "http://127.0.0.1:7890"}
        self.assertEqual(resolve_proxy("", DEFAULT_POLICY, env=env), "")

    def test_proxy_reads_https_then_all(self):
        self.assertEqual(
            resolve_proxy(None, DEFAULT_POLICY, env={"ALL_PROXY": "http://a:1"}), "http://a:1"
        )
        self.assertEqual(
            resolve_proxy(
                None, DEFAULT_POLICY, env={"HTTPS_PROXY": "http://b:2", "ALL_PROXY": "http://a:1"}
            ),
            "http://b:2",
        )

    def test_proxy_ignores_env_when_disabled(self):
        env = {"HTTPS_PROXY": "http://127.0.0.1:7890"}
        self.assertEqual(resolve_proxy(None, DEFAULT_POLICY, env=env, use_env=False), "")
        quiet = DEFAULT_POLICY.with_overrides(use_env_proxy=False)
        self.assertEqual(resolve_proxy(None, quiet, env=env), "")

    def test_proxy_does_not_read_the_plain_http_variable(self):
        # DoH 走 https，HTTP_PROXY 在这里没有语义。读了它反而会让「直连」偷偷变代理。
        self.assertEqual(
            resolve_proxy(None, DEFAULT_POLICY, env={"HTTP_PROXY": "http://127.0.0.1:7890"}), ""
        )


class StaticFilterTestCase(unittest.TestCase):
    """R2a：对公网域名答出内网/保留段 —— 不发任何网络请求就能判死。"""

    def test_private_and_reserved_answers_are_dropped(self):
        for ip in ("127.0.0.1", "10.1.2.3", "192.168.1.1", "172.20.0.1", "0.0.0.0", "240.0.0.1"):
            kept, dropped = sources_module.filter_answers([ip], DEFAULT_POLICY)
            self.assertEqual(kept, (), ip)
            self.assertEqual(dropped, (ip,), ip)

    def test_public_answers_survive(self):
        kept, dropped = sources_module.filter_answers(["1.1.1.1", "104.20.28.232"], DEFAULT_POLICY)
        self.assertEqual(kept, ("1.1.1.1", "104.20.28.232"))
        self.assertEqual(dropped, ())

    def test_answers_are_deduplicated_in_first_seen_order(self):
        kept, _dropped = sources_module.filter_answers(
            ["1.1.1.1", "1.1.1.1", "8.8.8.8"], DEFAULT_POLICY
        )
        self.assertEqual(kept, ("1.1.1.1", "8.8.8.8"))

    def test_non_ipv4_and_garbage_are_not_public(self):
        self.assertFalse(sources_module.is_public_ip("::1", DEFAULT_POLICY))
        self.assertFalse(sources_module.is_public_ip("不是地址", DEFAULT_POLICY))
        self.assertTrue(sources_module.is_public_ip("1.1.1.1", DEFAULT_POLICY))


class ModelTestCase(unittest.TestCase):
    """产物必须不可变、可序列化、且「仅前两名」绕不过去。"""

    def test_ranking_truncates_chosen_even_when_hand_built(self):
        # 「仅前两名」是结构性约束 —— 手工构造也撑不大，免得某个调用方绕过 rank()。
        three = tuple(Candidate(ip=f"1.1.1.{index}", score=1.0) for index in range(1, 4))
        self.assertEqual(len(Ranking(host="a.example", chosen=three).chosen), 2)

    def test_ranking_is_frozen(self):
        ranking = Ranking(host="a.example")
        with self.assertRaises(Exception):
            ranking.host = "b.example"

    def test_ok_and_ips_follow_chosen(self):
        empty = Ranking(host="a.example")
        self.assertFalse(empty.ok)
        self.assertEqual(empty.ips(), ())
        filled = Ranking(host="a.example", chosen=(Candidate(ip="1.1.1.1", score=0.9),))
        self.assertTrue(filled.ok)
        self.assertEqual(filled.ips(), ("1.1.1.1",))

    def test_everything_serializes_to_json(self):
        ranking = Ranking(
            host="a.example",
            chosen=(Candidate(ip="1.1.1.1", score=0.9, tier=3, evidence={"votes": ("seed",)}),),
            rejected=(Candidate(ip="1.1.1.2", score=0.1, verdict=Verdict.NOT_TOP2),),
            sources=(SourceReport(name="seed", weight=1.0, answers=("1.1.1.1",)),),
            confidence=0.9,
            checked_at=utc_now_iso(),
            notes=("http_unverified",),
        )
        payload = json.dumps(ranking.to_dict(), ensure_ascii=False)
        self.assertIn('"1.1.1.1"', payload)
        self.assertEqual(json.loads(payload)["notes"], ["http_unverified"])

    def test_reason_codes_are_plain_strings(self):
        # 它们直接进 JSON（快照、--json、日志），消费方（Rust / Kotlin）读到的就是字符串。
        for value in (Verdict.NO_TLS, EmptyReason.ALL_UNREACHABLE):
            self.assertIsInstance(value, str)


# ---------------------------------------------------------------------------
# B. 探测看门狗：在回环上真起监听
# ---------------------------------------------------------------------------

#: 自签证书（CN 与 SAN 都是 127.0.0.1，但**不受任何 CA 信任**）。
#: 它就是那条看门狗的诱饵：T2 若开启了证书校验，这份证书会让它返回 False。
#: 有效期到 2126 年，避免哪天突然过期把测试搞红。
TEST_CERT = """-----BEGIN CERTIFICATE-----
MIIDDTCCAfWgAwIBAgIUX6o+9hH3+t6y/ipcNN2s+XHXWmEwDQYJKoZIhvcNAQEL
BQAwHTEbMBkGA1UEAwwSZG5zcmFuay1wcm9iZS10ZXN0MCAXDTI2MTExMDEyMTgz
NFoYDzIxMjYxMDE3MTIxODM0WjAdMRswGQYDVQQDDBJkbnNyYW5rLXByb2JlLXRl
c3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQDF9F9JCzCKoEQd4IJv
Usf2tW8IxQGtWY5DCHwuOyYA2ILzsAK4Y7EdBwGwACLP5D3Fdakz9/jgpxZENs2O
Zlz+CYFfjRHB7paL05SLBqADUOITAm0KcOo+yQedzL97q4tQbhnWbP4QL5OAjy/L
NQ/4g5PWeeBceqSanDrJheVPCfcgfcu4Lx153SOuCaRzbVuhtqgWrd6KWDYW94kI
DllJUrJCQOXeVkAVUOwZbJ4SVLcaQUrkW9CtJrrypLqkcBJkgVZr3nzbCPg6ZLLv
hY3QTqhQ8kIDi3Cj0SuZTDDUFsszyDINAblkuIOBDUZYkUbfhsOXi+kchs+XaHdF
x911AgMBAAGjQzBBMB0GA1UdDgQWBBTZ44GXFq796vqpJY3DqPbp/krPzzAPBgNV
HRMBAf8EBTADAQH/MA8GA1UdEQQIMAaHBH8AAAEwDQYJKoZIhvcNAQELBQADggEB
AJpGoEC+5aZt0jT0UvWN2W26r4fHEvSzanUYOle6wJPB+XvELI9cezCZsDQxLRij
KHdgwHbQ//iv44WIBdQRJJsIangAbEKVO8eRMuX0FPYroAqwKEsg/Y58sjhrUgHs
LEDKUQD0pennkkv4aApY4f2Evod9jGqG7DUITVek6AsQho+gMrJx2oRkBpywy5g2
cNSukUM0ZNBGMpdCSQfks6LxX4tkVm+2kjjTfIM+GYXKaJIzUkrlgVw3Yh1t8IKN
ErerLhY+RINTAyYOIP3kvNGSgkR4XqqmPHRFn2EAEpOeG3fnooOaraqRXvyS8Meq
A6e/+BKCIfNsLa6NK6oYtfs=
-----END CERTIFICATE-----
"""

TEST_KEY = """-----BEGIN PRIVATE KEY-----
MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDF9F9JCzCKoEQd
4IJvUsf2tW8IxQGtWY5DCHwuOyYA2ILzsAK4Y7EdBwGwACLP5D3Fdakz9/jgpxZE
Ns2OZlz+CYFfjRHB7paL05SLBqADUOITAm0KcOo+yQedzL97q4tQbhnWbP4QL5OA
jy/LNQ/4g5PWeeBceqSanDrJheVPCfcgfcu4Lx153SOuCaRzbVuhtqgWrd6KWDYW
94kIDllJUrJCQOXeVkAVUOwZbJ4SVLcaQUrkW9CtJrrypLqkcBJkgVZr3nzbCPg6
ZLLvhY3QTqhQ8kIDi3Cj0SuZTDDUFsszyDINAblkuIOBDUZYkUbfhsOXi+kchs+X
aHdFx911AgMBAAECggEABIISs3KmSdnpgzasMcXUWPl7zFrUNXLvKvakAVeGf4lu
vgb5oOJgU7Vno+703AAqKfeKgWz5xX/4oVgQKViKcJydziPDzkNVOVz5qordlQXA
CEfLXOwCYaipXD4f9DyNYSkIvJnh1VOIC+r23y1XrkSs1rsS0XhXjE/XhORgOwMI
UOt85uKixHWqkl1VjsAKV7TVW5v1ujm1+TfUkn/KGEpMBBcA6Qwty1vcdG/tWafu
Uj2E9iLdEnRX8lqkzmvauRwXl+8/WJlpK934io8M5XCrWAbRHmHe5CYfQkqlESnG
S3RtIvCb8/xvA1xH9xWd4S47OLFtv+CNyVN8d6u04QKBgQDunGxt92OWVIClzubS
qR69jymzZco/Q7WpJndFyiX7dqpSv6rB0340J7oHVr17FaAtGOk6emyc8FimTfsC
vK1TFPR5jQyC85JZ/HF/BODSB7fuE2NBZLl1LpIqNP0KgfjLiWn8tlDBiGLgAZrA
YtCHX1NADbcoplfkigkbRAbj8QKBgQDUYXQb6NboeDgJkqb+B3BOW2sRmkd6MeQf
3Lk+o9Eb265o4KoJnmze+3TKzyPPRN5lGSCgjaQ107fMp6Yss8Lk4XadksbHaqKn
SP0qvCUKmcBb9EpIMpcaPkUyNI5hcZ56RBoDBOr2NwEpwDuqWJ9kirse3doqJ2bO
mYv9ujLFxQKBgCxNTrR8IjlfJyOh7qleTR7U3eE5HPvyDmCBi9OhXLv7pFQI0iN6
qQv19Ew4hqW7timpXmRFJrVcypjWEazIa0Xpthp7Xb9SifG7NTdoKHXWiQfjAaK6
mNRw+SJtBC5XQ2JG+S66ivPj5rfAlILz1dPMlyBla4RYnikIl/hAASeBAoGBANEb
juW38Hl9fLc4NMGjc1lDO31eaQgQPWt9uMrLIqWKPAQ5SFImMU2vSgQxxTFbvpjO
D8jlDQyOg8a2PrB+4eLXdyGYla1c+f85p0M/cj0ouzQOqGDDpvEI5LqU8qdQ5le9
29qjKfD4oWWJR3XmwjGNQsYWa6rblqbOmf5dKYZ9AoGAZ+iXBGXTQxbHTtAgr9jF
WzPI/nGeo+kU8lgSvz3ZwQ1VoivmM0GnK2uf9jmI1tMblZIPeoCX3bWYIjwALjoi
R+PMx0nr6MiBbHhJbefON85zzW290XHcBZY+X/8tepQaRnolTQFgVjn39xdUhDWC
yC5CTZMpcFpo+BNOe+viB1w=
-----END PRIVATE KEY-----
"""


def _cert_paths():
    """把内置的自签证书落到 ``_tmp_tests/`` 根下（``load_cert_chain`` 只吃文件）。"""
    cert = temp_path("dnsrank-probe-cert")
    cert = cert.with_suffix(".pem")
    key = cert.with_name(cert.stem + "-key.pem")
    cert.write_text(TEST_CERT, encoding="utf-8")
    key.write_text(TEST_KEY, encoding="utf-8")
    return cert, key


class _Servers:
    """回环上的三种服务端，供探测看门狗用。

    ``plain``：只监听，不说话（T1 用）。
    ``tls``：自签证书的 TLS + 回一句 ``HTTP/1.1 403``（T2/T3 用）。
    ``garbage``：TLS 建起来但回的不是 HTTP 状态行（T3 的反例）。
    """

    def __init__(self):
        self.plain = None
        self.plain_port = 0
        self.tls = None
        self.tls_port = 0
        self.garbage = None
        self.garbage_port = 0
        self._cert = None
        self._key = None

    async def __aenter__(self):
        self._cert, self._key = _cert_paths()
        self.plain = await asyncio.start_server(self._sink, "127.0.0.1", 0)
        self.plain_port = self.plain.sockets[0].getsockname()[1]

        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(str(self._cert), str(self._key))
        self.tls = await asyncio.start_server(self._answer_403, "127.0.0.1", 0, ssl=context)
        self.tls_port = self.tls.sockets[0].getsockname()[1]

        self.garbage = await asyncio.start_server(self._answer_garbage, "127.0.0.1", 0, ssl=context)
        self.garbage_port = self.garbage.sockets[0].getsockname()[1]
        return self

    async def __aexit__(self, *_exc):
        for server in (self.plain, self.tls, self.garbage):
            if server is None:
                continue
            server.close()
            try:
                await server.wait_closed()
            except Exception:  # noqa: BLE001
                pass
        for path in (self._cert, self._key):
            if path:
                drop_temp(path)
        return False

    @staticmethod
    async def _sink(reader, writer):
        writer.close()

    @staticmethod
    async def _answer_403(reader, writer):
        try:
            await reader.readline()
            writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            await writer.drain()
        except Exception:  # noqa: BLE001
            pass
        finally:
            writer.close()

    @staticmethod
    async def _answer_garbage(reader, writer):
        try:
            await reader.readline()
            writer.write(b"\x00not-an-http-response\r\n")
            await writer.drain()
        except Exception:  # noqa: BLE001
            pass
        finally:
            writer.close()


class ProbeWatchdogTestCase(unittest.IsolatedAsyncioTestCase):
    """探测器自己也要被验证 —— 否则「全部通过」可能只是因为它永远返回 True。"""

    async def test_tcp_probe_separates_open_from_closed(self):
        async with _Servers() as servers:
            ok, _ms = await probes.probe_tcp("127.0.0.1", "example.com", 3.0, servers.plain_port)
            self.assertTrue(ok, "有监听却判不通")
        # 出了 with 之后端口已关，同一个端口必须判不通。
        ok, _ms = await probes.probe_tcp("127.0.0.1", "example.com", 1.0, servers.plain_port)
        self.assertFalse(ok, "没人监听却判通 —— 探测器在撒谎")

    async def test_tcp_probe_gives_up_on_an_unroutable_address(self):
        # 黑洞地址：应当超时并判不通，而不是把异常抛给调用方。
        ok, elapsed = await probes.probe_tcp("192.0.2.1", "example.com", 0.3)
        self.assertFalse(ok)
        self.assertLess(elapsed, 3000)

    async def test_tls_probe_accepts_an_untrusted_certificate(self):
        # 看门狗：这里用的是自签证书，任何 CA 都不认。T2 若偷偷开了证书校验就会
        # 返回 False —— 那会误杀自签/边缘节点，而症状极难归因。
        async with _Servers() as servers:
            ok, _ms = await probes.probe_tls("127.0.0.1", "example.com", 3.0, servers.tls_port)
            self.assertTrue(ok, "T2 启用了证书校验：自签边缘会被误杀")
        self.assertFalse(probes.tls_context().verify_mode == ssl.CERT_REQUIRED)

    async def test_http_probe_treats_403_as_success(self):
        # 看门狗：能回一句状态行就说明对面是真服务。把 4xx 当失败等于要求每个域名的
        # 根路径都健康 —— 那是另一件事，不该混进「这个 IP 能不能用」。
        async with _Servers() as servers:
            ok, _ms = await probes.probe_http("127.0.0.1", "example.com", 3.0, servers.tls_port)
            self.assertTrue(ok, "把 403 当失败了")

    async def test_http_probe_rejects_a_non_http_body(self):
        async with _Servers() as servers:
            ok, _ms = await probes.probe_http(
                "127.0.0.1", "example.com", 3.0, servers.garbage_port
            )
            self.assertFalse(ok, "对面回的不是 HTTP 状态行，不该算通过")

    async def test_status_line_recognizer_only_looks_at_the_shape(self):
        self.assertTrue(probes.looks_like_status_line(b"HTTP/1.1 403 Forbidden\r\n"))
        self.assertTrue(probes.looks_like_status_line(b"HTTP/2 200\r\n"))
        self.assertFalse(probes.looks_like_status_line(b""))
        self.assertFalse(probes.looks_like_status_line(b"<html>"))
        self.assertFalse(probes.looks_like_status_line(b"220 smtp ready\r\n"))


# ---------------------------------------------------------------------------
# C. 编排与快照：离线跑完整 rank()
# ---------------------------------------------------------------------------


class FakeProber:
    """按 IP 决定各档过不过。真网络的结论不该进单测。"""

    def __init__(self, tiers, handshakes=None):
        self.tiers = dict(tiers)
        self.handshakes = dict(handshakes or {})
        self.calls = []

    def _probe(self, stage, ip):
        self.calls.append((stage, ip))
        need = {"tcp": 1, "tls": 2, "http": 3}[stage]
        return self.tiers.get(ip, 0) >= need

    async def tcp(self, ip, host, timeout, port=probes.DEFAULT_PORT):
        return self._probe("tcp", ip), self.handshakes.get(ip, 10)

    async def tls(self, ip, host, timeout, port=probes.DEFAULT_PORT):
        return self._probe("tls", ip), self.handshakes.get(ip, 20)

    async def http(self, ip, host, timeout, port=probes.DEFAULT_PORT):
        return self._probe("http", ip), self.handshakes.get(ip, 30)


def reports_from(answers):
    """``{"seed": ["1.1.1.1"]}`` → 一组 SourceReport。"""
    out = []
    for name, ips in answers.items():
        out.append(
            SourceReport(
                name=name,
                weight=DEFAULT_POLICY.weight_for(name),
                health=1.0,
                status="answered",
                answers=tuple(ips),
            )
        )
    return tuple(out)


@contextlib.contextmanager
def fake_sources(answers):
    """把 ``_collect`` 的来源任务换成静态答案 —— 完全不碰网络。"""
    reports = reports_from(answers)

    def fake_build(ctx, *, seeds=None, sources=None, doh_sources=None, proxy=""):
        return [_done(report) for report in reports]

    with patch.object(rank_module, "build_source_tasks", fake_build):
        yield reports


async def _done(value):
    return value


async def _rank(host, answers, tiers, state=None, handshakes=None):
    with fake_sources(answers):
        return await rank_module.rank(
            host,
            policy=DEFAULT_POLICY.with_overrides(cache_ttl_s=0),
            state=state if state is not None else State(),
            prober=FakeProber(tiers, handshakes),
            refresh=True,
        )


class RankingOrchestrationTestCase(unittest.IsolatedAsyncioTestCase):
    """S0–S5 的骨架与三条硬闸门。"""

    async def asyncSetUp(self):
        rank_module.clear_cache()

    async def test_consensus_beats_a_lone_source(self):
        answers = {
            "doh:cloudflare": ["1.1.1.1"],
            "doh:google": ["1.1.1.1"],
            "doh:alidns": ["9.9.9.9"],
        }
        ranking = await _rank("a.example", answers, {"1.1.1.1": 3, "9.9.9.9": 3})
        self.assertEqual(ranking.ips()[0], "1.1.1.1", "三家说同一个地址，它该排第一")

    async def test_chosen_never_exceeds_two(self):
        answers = {"seed": ["1.1.1.1", "1.1.1.2", "1.1.1.3", "1.1.1.4"]}
        tiers = {ip: 3 for ip in answers["seed"]}
        ranking = await _rank("a.example", answers, tiers)
        self.assertEqual(len(ranking.chosen), 2)
        self.assertEqual(len(ranking.ips()), 2)

    async def test_third_place_lands_in_rejected_with_not_top2(self):
        # 第三名起仍要留痕：它是「下次先验」与排障的证据，只是不可用于连接。
        answers = {"seed": ["1.1.1.1", "1.1.1.2", "1.1.1.3"]}
        tiers = {ip: 3 for ip in answers["seed"]}
        ranking = await _rank("a.example", answers, tiers)
        not_top2 = [item for item in ranking.rejected if item.verdict == Verdict.NOT_TOP2]
        self.assertEqual(len(not_top2), 1)
        self.assertNotIn(not_top2[0].ip, ranking.ips())

    async def test_tcp_only_candidates_are_excluded_when_a_tls_one_exists(self):
        # ehviewer 那个病：TCP 通、SNI 一报就被 RST。有更好的就必须用更好的。
        answers = {"doh:cloudflare": ["1.1.1.1"], "seed": ["2.2.2.2"]}
        ranking = await _rank("a.example", answers, {"1.1.1.1": 1, "2.2.2.2": 3})
        self.assertEqual(ranking.ips(), ("2.2.2.2",))
        verdicts = {item.ip: item.verdict for item in ranking.rejected}
        self.assertEqual(verdicts.get("1.1.1.1"), Verdict.NO_TLS)

    async def test_tcp_only_candidates_are_kept_when_nothing_better_exists(self):
        # 没有更好的就只能退回 T1 档 —— 硬闸门是「有更好的才排他」，不是「T1 一律死」。
        ranking = await _rank("a.example", {"seed": ["2.2.2.2"]}, {"2.2.2.2": 1})
        self.assertEqual(ranking.ips(), ("2.2.2.2",))
        # 只过了 T1 时不能只说「HTTP 没验」——连 TLS 都没验，得说清最远验到哪一档。
        self.assertIn("tls_unverified", ranking.notes)
        self.assertNotIn("http_unverified", ranking.notes)

    async def test_notes_name_the_highest_tier_actually_verified(self):
        # T2 通过但 T3 没通过：这份答案停在「加密通道建得起来」，消费方要能看出来。
        ranking = await _rank("a.example", {"seed": ["2.2.2.2"]}, {"2.2.2.2": 2})
        self.assertEqual(ranking.ips(), ("2.2.2.2",))
        self.assertIn("http_unverified", ranking.notes)
        self.assertNotIn("tls_unverified", ranking.notes)

    async def test_no_note_when_the_top_pick_passed_every_tier(self):
        ranking = await _rank("a.example", {"seed": ["2.2.2.2"]}, {"2.2.2.2": 3})
        self.assertEqual(ranking.ips(), ("2.2.2.2",))
        self.assertEqual(ranking.notes, ())

    async def test_failed_stage_timing_is_not_recorded_as_evidence(self):
        # 失败的探测耗时是「卡了多久才失败」，不是握手快慢。把它写进 evidence 会和
        # 「握手很快」混为一谈，而 evidence 里的时间还要参与并列打破。
        ranking = await _rank(
            "a.example",
            {"seed": ["2.2.2.2"]},
            {"2.2.2.2": 2},
            handshakes={"2.2.2.2": 40},
        )
        evidence = ranking.chosen[0].evidence
        self.assertIn("tls_ms", evidence)  # 这一档过了，耗时有意义
        self.assertNotIn("http_ms", evidence)  # 这一档没过，耗时没有意义

    async def test_tcp_only_pick_has_no_handshake_timing(self):
        ranking = await _rank(
            "a.example",
            {"seed": ["2.2.2.2"]},
            {"2.2.2.2": 1},
            handshakes={"2.2.2.2": 40},
        )
        evidence = ranking.chosen[0].evidence
        self.assertIn("tcp_ms", evidence)
        self.assertNotIn("tls_ms", evidence)
        self.assertNotIn("http_ms", evidence)

    async def test_unreachable_candidates_never_enter_chosen(self):
        ranking = await _rank("a.example", {"seed": ["3.3.3.3"]}, {"3.3.3.3": 0})
        self.assertEqual(ranking.chosen, ())
        self.assertEqual(ranking.empty_reason, EmptyReason.ALL_UNREACHABLE)
        self.assertEqual(ranking.rejected[0].verdict, Verdict.UNREACHABLE)

    async def test_no_answers_at_all_yields_no_answer(self):
        ranking = await _rank("a.example", {}, {})
        self.assertEqual(ranking.chosen, ())
        self.assertEqual(ranking.empty_reason, EmptyReason.NO_ANSWER)

    async def test_polluted_sources_do_not_vote(self):
        # 健康度 0 的源连答案带票一起作废，但答案仍留在报告里供排障。
        def fake_build(ctx, *, seeds=None, sources=None, doh_sources=None, proxy=""):
            return [
                _done(
                    SourceReport(
                        name="doh:alidns",
                        weight=0.45,
                        health=0.0,
                        status="polluted",
                        answers=("4.4.4.4",),
                        detail="对照域名正常、目标异常",
                    )
                )
            ]

        with patch.object(rank_module, "build_source_tasks", fake_build):
            ranking = await rank_module.rank(
                "a.example",
                policy=DEFAULT_POLICY.with_overrides(cache_ttl_s=0),
                state=State(),
                prober=FakeProber({"4.4.4.4": 3}),
                refresh=True,
            )
        self.assertEqual(ranking.chosen, ())
        self.assertEqual(ranking.sources[0].answers, ("4.4.4.4",), "排障信息不该被抹掉")

    async def test_only_tier_two_and_above_stamp_the_state(self):
        # T1 通过不算「我最近真的连通过它」—— 那只能证明有个端口开着。
        state = State()
        await _rank("a.example", {"seed": ["5.5.5.5"]}, {"5.5.5.5": 1}, state=state)
        self.assertIsNone(state.age_days("a.example", "5.5.5.5"))

        await _rank("b.example", {"seed": ["6.6.6.6"]}, {"6.6.6.6": 2}, state=state)
        self.assertIsNotNone(state.age_days("b.example", "6.6.6.6"))

    async def test_chosen_is_ordered_by_tier_first(self):
        # 并列打破顺序写死：档位高 → …… 否则同一份输入两次跑出不同答案。
        answers = {"doh:cloudflare": ["1.1.1.1"], "doh:google": ["1.1.1.1"], "seed": ["2.2.2.2"]}
        ranking = await _rank("a.example", answers, {"1.1.1.1": 2, "2.2.2.2": 3})
        self.assertEqual(ranking.ips()[0], "2.2.2.2", "T3 通过者应排在 T2 通过者前面")

    async def test_rank_rejects_an_empty_host(self):
        with self.assertRaises(ValueError):
            await rank_module.rank("")
        with self.assertRaises(ValueError):
            await rank_module.rank("a.example/../b")


class SnapshotTestCase(unittest.TestCase):
    """快照是跨语言契约：形状只有一个出处，且 ``chosen`` 最多两项。"""

    def _ranking(self, host, ips):
        return Ranking(
            host=host,
            chosen=tuple(Candidate(ip=ip, score=0.9) for ip in ips),
            confidence=0.9,
            checked_at="2026-11-10T00:00:00Z",
        )

    def test_snapshot_carries_only_what_consumers_need(self):
        data = snapshot.build_snapshot(
            {"a.example": self._ranking("a.example", ["1.1.1.1"])},
            generated_at="2026-11-10T00:00:00Z",
            generator="dnsrank",
            version="0.1.0",
        )
        self.assertEqual(data["schema"], snapshot.SNAPSHOT_SCHEMA)
        self.assertEqual(data["generator"], "dnsrank 0.1.0")
        entry = data["hosts"]["a.example"]
        self.assertEqual(entry["chosen"], ["1.1.1.1"])
        self.assertEqual(
            sorted(entry), ["checked_at", "chosen", "confidence", "empty_reason"]
        )

    def test_snapshot_keeps_hosts_sorted_and_accepts_a_list(self):
        data = snapshot.build_snapshot(
            [self._ranking("b.example", []), self._ranking("a.example", [])]
        )
        self.assertEqual(list(data["hosts"]), ["a.example", "b.example"])

    def test_empty_result_is_still_written(self):
        # 消费方需要知道「这个词今天没结果」，而不是「这个词从来没被问过」。
        data = snapshot.build_snapshot({"a.example": Ranking(host="a.example")})
        self.assertEqual(data["hosts"]["a.example"]["chosen"], [])

    def test_check_snapshot_rejects_more_than_two(self):
        problems = snapshot.check_snapshot(
            {"hosts": {"a.example": {"chosen": ["1.1.1.1", "1.1.1.2", "1.1.1.3"]}}}
        )
        self.assertTrue(problems)

    def test_check_snapshot_accepts_a_good_one(self):
        data = snapshot.build_snapshot(
            {"a.example": self._ranking("a.example", ["1.1.1.1", "1.1.1.2"])}
        )
        self.assertEqual(snapshot.check_snapshot(data), [])

    def test_write_then_read_round_trips(self):
        path = temp_path("dnsrank-snapshot")
        path = path.with_suffix(".json")
        try:
            data = snapshot.build_snapshot({"a.example": self._ranking("a.example", ["1.1.1.1"])})
            snapshot.write_snapshot(path, data)
            self.assertEqual(snapshot.read_snapshot(path)["hosts"]["a.example"]["chosen"], ["1.1.1.1"])
        finally:
            drop_temp(path)

    def test_read_rejects_an_unknown_schema(self):
        path = temp_path("dnsrank-snapshot-bad")
        path = path.with_suffix(".json")
        path.write_text('{"schema": 99, "hosts": {}}', encoding="utf-8")
        try:
            with self.assertRaises(ValueError):
                snapshot.read_snapshot(path)
        finally:
            drop_temp(path)


class DoHSourceTestCase(unittest.TestCase):
    """DoH 源与 R2b 体检。网络层用 ``httpx.MockTransport`` 顶替。"""

    def _ctx(self, handler, control_domain="example.com", state=None):
        transport = httpx.MockTransport(handler)
        client = httpx.AsyncClient(transport=transport)

        class _Pool:
            # 注意：``query_doh`` 是同步取客户端（``ctx.clients.get(proxy)``），
            # 所以这里的 ``get`` 不能写成 ``async def`` —— 写成协程会让 httpx 调用报
            # "'coroutine' object has no attribute 'get'"。
            def get(self, proxy=""):
                return client

            async def aclose(self):
                pass

        return (
            sources_module.FetchContext(
                host="a.example",
                policy=DEFAULT_POLICY,
                clients=_Pool(),
                state=state,
                control_domain=control_domain,
            ),
            client,
        )

    def test_answers_are_read_from_an_a_record(self):
        def handler(request):
            return httpx.Response(
                200,
                json={
                    "Status": 0,
                    "Answer": [
                        {"type": 5, "data": "cname.example."},
                        {"type": 1, "data": "104.20.28.232"},
                    ],
                },
            )

        ctx, client = self._ctx(handler)
        status, raw, _detail = asyncio.run(sources_module.query_doh(ctx, "a.example", "cloudflare"))
        asyncio.run(client.aclose())
        self.assertEqual(status, "answered")
        self.assertEqual(raw, ("104.20.28.232",), "只认 A 记录，CNAME 不该混进候选")

    def test_http_error_is_reported_not_raised(self):
        ctx, client = self._ctx(lambda request: httpx.Response(500))
        status, raw, detail = asyncio.run(sources_module.query_doh(ctx, "a.example", "cloudflare"))
        asyncio.run(client.aclose())
        self.assertEqual(status, "error")
        self.assertEqual(raw, ())
        self.assertIn("500", detail)

    def test_a_polluted_control_domain_kills_the_vote(self):
        # R2b 四象限之一：对照域名答出内网段 → 这个源这一轮整个不可信。
        def handler(request):
            name = request.url.params.get("name")
            if name == "example.com":
                return httpx.Response(200, json={"Status": 0, "Answer": [{"type": 1, "data": "127.0.0.1"}]})
            return httpx.Response(200, json={"Status": 0, "Answer": [{"type": 1, "data": "1.1.1.1"}]})

        ctx, client = self._ctx(handler)
        report = asyncio.run(sources_module.doh_source(ctx, "cloudflare"))
        asyncio.run(client.aclose())
        self.assertEqual(report.status, "polluted")
        self.assertEqual(report.health, 0.0)
        self.assertEqual(report.answers, ("1.1.1.1",), "答案要留着，否则没法解释它为什么没算")

    def test_a_healthy_source_keeps_its_weight(self):
        def handler(request):
            return httpx.Response(200, json={"Status": 0, "Answer": [{"type": 1, "data": "1.1.1.1"}]})

        ctx, client = self._ctx(handler)
        report = asyncio.run(sources_module.doh_source(ctx, "cloudflare"))
        asyncio.run(client.aclose())
        self.assertEqual(report.status, "answered")
        self.assertEqual(report.health, 1.0)
        self.assertAlmostEqual(report.weight, DEFAULT_POLICY.weight_for("doh:cloudflare"))

    def test_private_answers_are_dropped_before_voting(self):
        def handler(request):
            return httpx.Response(
                200,
                json={
                    "Status": 0,
                    "Answer": [
                        {"type": 1, "data": "10.0.0.1"},
                        {"type": 1, "data": "1.1.1.1"},
                    ],
                },
            )

        ctx, client = self._ctx(handler)
        report = asyncio.run(sources_module.doh_source(ctx, "cloudflare"))
        asyncio.run(client.aclose())
        self.assertEqual(report.answers, ("1.1.1.1",))
        self.assertIn("10.0.0.1", report.detail)

    def test_the_proxy_variant_is_its_own_source_identity(self):
        # 合并成一个再打标记的话，「直连被投毒、代理干净」这件事在输出里就看不见了 ——
        # 而那正是锚的价值所在。
        def handler(request):
            return httpx.Response(200, json={"Status": 0, "Answer": [{"type": 1, "data": "1.1.1.1"}]})

        ctx, client = self._ctx(handler)
        report = asyncio.run(sources_module.doh_source(ctx, "cloudflare", proxy="http://127.0.0.1:7890"))
        asyncio.run(client.aclose())
        self.assertEqual(report.name, "doh:cloudflare@proxy")

    def test_seed_source_skips_cleanly_when_there_are_no_seeds(self):
        ctx = sources_module.FetchContext(host="a.example", policy=DEFAULT_POLICY, clients=None)
        report = asyncio.run(sources_module.seed_source(ctx, seeds=None))
        self.assertEqual(report.status, "skipped")
        self.assertEqual(report.weight, 0.0)

    def test_a_fresh_seed_keeps_full_weight(self):
        ctx = sources_module.FetchContext(host="a.example", policy=DEFAULT_POLICY, clients=None)
        report = asyncio.run(sources_module.seed_source(ctx, seeds={"a.example": [("1.1.1.1", 2)]}))
        self.assertEqual(report.answers, ("1.1.1.1",))
        self.assertAlmostEqual(report.weight, 1.0)

    def test_a_stale_seed_decays_to_the_floor(self):
        ctx = sources_module.FetchContext(host="a.example", policy=DEFAULT_POLICY, clients=None)
        report = asyncio.run(
            sources_module.seed_source(ctx, seeds={"a.example": [("1.1.1.1", 900)]})
        )
        self.assertAlmostEqual(report.weight, 0.2, places=6)

    def test_a_local_verification_record_beats_the_human_date(self):
        # 人工日期只是初始值 —— 它靠人记得更新，而人总会忘。真正可信的是「我最近连通过」。
        state = State()
        state.record_ok("a.example", "1.1.1.1")
        ctx = sources_module.FetchContext(
            host="a.example", policy=DEFAULT_POLICY, clients=None, state=state
        )
        report = asyncio.run(
            sources_module.seed_source(ctx, seeds={"a.example": [("1.1.1.1", 900)]})
        )
        self.assertGreater(report.weight, 0.9, "本端刚验证过，不该按 900 天前的旧账衰减")


class StateTestCase(unittest.TestCase):
    """状态文件是缓存性质的：坏了就重建，但**绝不能**把排名拖崩。"""

    def test_missing_file_is_an_empty_state(self):
        path = temp_path("dnsrank-state-missing").with_suffix(".json")
        state = State.load(path)
        self.assertEqual(state.hosts, {})

    def test_a_corrupt_file_is_quarantined_and_treated_as_empty(self):
        path = temp_path("dnsrank-state-corrupt").with_suffix(".json")
        path.write_text("{ 这不是 JSON", encoding="utf-8")
        backup = path.with_suffix(path.suffix + ".bak")
        try:
            state = State.load(path)
            self.assertEqual(state.hosts, {})
            self.assertTrue(backup.is_file(), "坏文件应改名 .bak 留证，而不是直接删掉")
        finally:
            drop_temp(backup)
            drop_temp(path)

    def test_an_unknown_schema_is_treated_as_empty(self):
        path = temp_path("dnsrank-state-schema").with_suffix(".json")
        path.write_text('{"schema": 99, "hosts": {}}', encoding="utf-8")
        backup = path.with_suffix(path.suffix + ".bak")
        try:
            self.assertEqual(State.load(path).hosts, {})
        finally:
            drop_temp(backup)
            drop_temp(path)

    def test_record_then_reload_keeps_the_stamp(self):
        path = temp_path("dnsrank-state-save").with_suffix(".json")
        try:
            state = State(path=str(path))
            state.record_ok("a.example", "1.1.1.1")
            self.assertTrue(state.save())
            reloaded = State.load(path)
            self.assertIsNotNone(reloaded.age_days("a.example", "1.1.1.1"))
            self.assertAlmostEqual(reloaded.age_days("a.example", "1.1.1.1"), 0.0, places=2)
        finally:
            drop_temp(path)

    def test_an_unwritable_path_only_warns(self):
        # 落盘失败不该影响已经算好的结论 —— 状态只是缓存性质的加速器。
        # 把「父目录」指到一个**文件**上：mkdir 必失败，且不会在磁盘上留下任何东西。
        blocker = temp_path("dnsrank-state-blocker").with_suffix(".json")
        blocker.write_text("{}", encoding="utf-8")
        try:
            state = State(path=str(blocker / "state.json"))
            state.record_ok("a.example", "1.1.1.1")
            with self.assertLogs("dnsrank.state", level="WARNING"):
                self.assertFalse(state.save())
        finally:
            drop_temp(blocker)


class CliTestCase(unittest.TestCase):
    """命令行契约：脚本会用退出码与 stdout 做分支，改不得。"""

    def _run(self, argv, rankings):
        out, err = io.StringIO(), io.StringIO()
        with patch.object(cli_module, "rank_many_sync", lambda *a, **k: rankings):
            with patch.object(cli_module, "State") as state_cls:
                state_cls.load.return_value = State()
                with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                    code = cli_module.main(argv)
        return code, out.getvalue(), err.getvalue()

    def _good(self):
        return {
            "a.example": Ranking(
                host="a.example",
                chosen=(Candidate(ip="1.1.1.1", score=0.9, tier=3),),
                confidence=0.9,
                checked_at=utc_now_iso(),
            )
        }

    def _bad(self):
        return {"a.example": Ranking(host="a.example", empty_reason=EmptyReason.NO_ANSWER)}

    def test_json_output_is_the_only_thing_on_stdout(self):
        code, out, _err = self._run(["rank", "a.example", "--json"], self._good())
        self.assertEqual(code, cli_module.EXIT_OK)
        payload = json.loads(out)
        self.assertEqual(payload["results"]["a.example"]["chosen"][0]["ip"], "1.1.1.1")

    def test_no_result_exits_three(self):
        code, _out, _err = self._run(["rank", "a.example"], self._bad())
        self.assertEqual(code, cli_module.EXIT_NO_RESULT)

    def test_ok_exits_zero(self):
        code, _out, _err = self._run(["rank", "a.example"], self._good())
        self.assertEqual(code, cli_module.EXIT_OK)

    def test_no_proxy_wins_over_the_environment(self):
        seen = {}

        def capture(hosts, **kwargs):
            seen["policy"] = kwargs.get("policy")
            return self._good()

        out = io.StringIO()
        with patch.object(cli_module, "rank_many_sync", capture):
            with patch.object(cli_module, "State") as state_cls:
                state_cls.load.return_value = State()
                with patch.dict(os.environ, {"HTTPS_PROXY": "http://127.0.0.1:7890"}):
                    with contextlib.redirect_stdout(out):
                        cli_module.main(["rank", "a.example", "--no-proxy"])
        self.assertEqual(seen["policy"].proxy, "")
        self.assertFalse(seen["policy"].use_env_proxy)

    def test_seeds_are_parsed_from_the_command_line(self):
        seen = {}

        def capture(hosts, **kwargs):
            seen["seeds"] = kwargs.get("seeds")
            return self._good()

        with patch.object(cli_module, "rank_many_sync", capture):
            with patch.object(cli_module, "State") as state_cls:
                state_cls.load.return_value = State()
                with contextlib.redirect_stdout(io.StringIO()):
                    cli_module.main(
                        ["rank", "a.example", "--seed", "a.example=1.1.1.1,1.1.1.2"]
                    )
        self.assertEqual(seen["seeds"], {"a.example": ["1.1.1.1", "1.1.1.2"]})

    def test_malformed_seed_is_a_usage_error(self):
        with self.assertRaises(SystemExit):
            cli_module.parse_seeds(["没有等号"])

    def test_a_bad_argument_uses_argparse_exit_code_two(self):
        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as caught:
                cli_module.main(["rank"])
        self.assertEqual(caught.exception.code, cli_module.EXIT_USAGE)


# ---------------------------------------------------------------------------
# D. 真网（默认跳过）
# ---------------------------------------------------------------------------


@unittest.skipUnless(LIVE, "真网用例：设 DNSRANK_LIVE=1 才跑（不进 CI）")
class LiveTestCase(unittest.TestCase):
    """跑真实域名，验证整条链在今天的网络上确实能出结论。

    刻意只断言「结构」不断言具体 IP：真实 IP 会变，写死就等于给自己埋一颗定时炸弹。
    """

    def test_a_real_domain_yields_at_most_two_reachable_ips(self):
        ranking = rank_module.rank_sync(
            "example.com",
            policy=DEFAULT_POLICY.with_overrides(cache_ttl_s=0),
            state=State(),
        )
        self.assertLessEqual(len(ranking.chosen), 2)
        for item in ranking.chosen:
            self.assertGreaterEqual(item.tier, 1)
            self.assertEqual(item.verdict, "")
        self.assertTrue(ranking.checked_at)
        if ranking.ok:
            self.assertGreater(ranking.confidence, 0.0)

    def test_a_domain_that_cannot_exist_reports_no_answer(self):
        ranking = rank_module.rank_sync(
            "no-such-host.invalid",
            policy=DEFAULT_POLICY.with_overrides(cache_ttl_s=0),
            state=State(),
        )
        self.assertEqual(ranking.chosen, ())
        self.assertTrue(ranking.empty_reason)


def tearDownModule():
    try:
        TEST_TMP_ROOT.rmdir()
    except OSError:
        pass


if __name__ == "__main__":  # pragma: no cover
    unittest.main()
