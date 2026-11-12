# dnsrank

对多个 DNS 来源的答案做投票，再用分级可达性探测给候选 IP 盖章，**只输出前两名**；
拿不到干净结果就明说拿不到。

这个包是 [`docs/methods/dns.md`](../docs/methods/dns.md) 那份方法的**参考实现**。方法是主产出
（人读、语言无关），代码是用来证明方法不是纸上推演的。两者冲突时以方法卡为准，改代码。

## 它不做什么

- 不是 DNS 服务器，不监听 `:53`，不代理任何请求。
- 不认识任何站点。只认识「一个域名」与「若干份候选 IP」。
- 不保证拿得到答案。**「这里没有干净答案」是合法输出**，不是失败。
- 不做证书校验（见下面 T2 那条）。

## 装在哪里、谁能 import 谁

```
site_bridge/（框架）        dnsrank/（共享库）
        ↑                        ↑
  五个接口项目 ────────────────┘
```

- `dnsrank` 不 import `site_bridge`，不 import 任何站点或扩展。依赖只有标准库 + `httpx`
  （已经在根 `requirements.txt` 里，零新增依赖）。`scripts/check_boundary.py` 强制这条。
- 接口项目**可以** import 它（这条方向被显式放行）。

> **契约：它今天不在任何分享包里。** `site_bridge/deps.py` 的前提是「整个文件夹拷过去
> 就能跑」，而 `dnsrank/` 是可选增强，`make_share_packages.py` 不认识它。**将来哪个站点
> 真的 `import dnsrank`，必须在同一次改动里把它加进那个分享包的 `dirs`**，否则包拷过去
> 直接 `ImportError`。这条没有自动检查，只能靠这次改动自己记得。

## 怎么用

```python
from dnsrank import rank_sync

r = rank_sync("api.iwara.tv", seeds={"api.iwara.tv": ["104.20.28.232", "172.66.170.170"]})
print(r.ips())          # 至多两个，第一个最可信
print(r.confidence)     # 榜首的分数（0-1）
if not r.ok:
    print(r.empty_reason)   # no_answer / all_unreachable / all_unverified
```

异步版本是 `await rank(host, ...)`；一次排多个域名用 `rank_many(hosts)`。

`Ranking` 是冻结的，字段：

| 字段 | 说明 |
|---|---|
| `host` | 被解析的域名 |
| `chosen` | **至多两个** `Candidate`，第 0 位最可信 |
| `rejected` | 没入选的候选，带 `verdict` 原因码。**仅供排障与下次先验，不可连** |
| `sources` | 每个源本次的表现：答没答、答案被不被采信、耗时 |
| `confidence` | 榜首的分数 |
| `checked_at` | 这轮探测的时间（结论有保质期） |
| `empty_reason` | 没有可用候选时的原因 |
| `notes` | 这份答案最远验到哪一档：空 / `http_unverified` / `tls_unverified` |

`chosen` 恒为 **≤2 而不是恰好 2**：只有 1 个通过验证就返回 1 个。硬凑第二个等于塞一个
已知不可用的 IP —— 那正是这个包要避免的事。

## 判定与排序是两件事

不要把它们揉成一个加权和。

**硬闸门（决定能不能用，分数绕不过去）**

1. 三档探测一档都没过 → 出局（`unreachable`）。
2. 只要存在通过 T2 的候选，只通过 T1 的一律不得入选（`no_tls`）。这条专治「TCP 通、
   SNI 一掐就 RST」的假阳性。
3. 答案落在保留网段 → 静态剔除（`private_answer`）；只被已判定污染的源支持 → 出局
   （`polluted_source`）。

**打分（决定谁排前面）**

```
score = 0.4 · vote + 0.6 · tier_factor
vote  = Σ wₛ·hₛ·1(ip ∈ answersₛ) / Σ wₛ·hₛ      # 只算答了且健康的源
```

`w` 是源的先验权重（人工实测种子最高，污染哨兵最低），`h` 是这次请求算出来的源健康因子，
`tier_factor` 是探测档位（三档全过 1.0 / 两档 0.7 / 仅 T1 0.4）。**探测权重高于投票**：
一致不等于正确，同一网络位置的所有源会一起答错。

## 三档探测

| 档 | 做什么 | 抓到什么 |
|---|---|---|
| T1 | 裸 TCP 连 `:443` | 整段不通、IP 级 RST |
| T2 | 带**真实 SNI** 的 TLS 握手，**刻意不校验证书** | TCP 通但握手被掐（按域名封锁的指纹） |
| T3 | 极小 HTTP，只看响应头 | 网关拦截页、反代静态页 |

T2 不校验证书是刻意的：这一档只问「加密通道能不能建起来」，PKI 交给消费方自己的 HTTP
客户端。把证书校验塞进来会误杀自签边缘主机。`tests/test_dnsrank.py` 里有一条看门狗
——**自签证书必须返回 True**——专门锁住这一点，别为了「更严格」把它改坏。

只过了 T2 也能入选（`tier_factor=0.7`），此时 `notes` 会写 `http_unverified`：有些主机
本来就不响应 `HEAD /`，把 T3 当硬死会误杀。同理只过了 T1 会写 `tls_unverified` ——
`notes` 记的是**这份答案最远验到哪一档**，不是「有没有问题」。全部通过时 `notes` 为空。

## 源

| 源 | 先验权重 | v1 是否接上 | 备注 |
|---|---|---|---|
| `seed` | 1.00（乘时效衰减） | ✅ | 调用方传进来的手工实测 IP 表 |
| `dot:cloudflare` | 0.90 | ❌ 第二批 | IP 字面量 DoT `1.1.1.1:853`：**另一种失败方式**，最像锚的一档 |
| `system` | 0.90 | ✅ | 系统 `getaddrinfo`（本机出口） |
| `doh:cloudflare` / `doh:google` / `doh:quad9` | 0.85 | ✅ | 答案干净，本机常连不上 |
| `doh:alidns` / `doh:tencent` / `doh:360` | 0.45 | ✅ | 对部分域名一致撒谎，主要当污染哨兵 |
| `doh:*@proxy` | 同上 | ✅ | 经本地代理的同名源，**独立身份**，各自算 `h` |

`dot:cloudflare` 的权重先留在表里但**没有实现**：加一条源只动 `sources.py`（约 80–100 行手写
DNS 报文，标准库 `ssl` + `struct` 就够），`SOURCES` 是可插拔表，其它地方不用改。这一条是
`hiwara/src-tauri/src/dns.rs` 实测 20/20 通的那条路，也是唯一「不看明文 HTTP、也不看明文
DNS」的源。

每个 DoH/DoT 源在查目标域名时**同时**查一个对照域名（`www.baidu.com` / `example.com` /
`pypi.org` 轮换），按四象限给 `h` 打分：目标异常+对照正常 = 这个域名被定点投毒；双异常 =
源坏了；双正常 = 可计票；目标正常+对照异常 = 源不稳定，不计票。这一条是
[`DIRECT.md`](../DIRECT.md) 里手工验真的代码化。

种子带**年龄**：`age` 取本端最近一次验证成功的时间（状态文件里记着），状态缺失才退回
注释里的人工日期。衰减 ≤7 天满值、≤30 天线性降到一半、更久落地板 0.2 ——不归零，老种子
仍是弱证据。

## 本地代理

代理**只用于查 DNS**，三档探测永远直连。原因很实在：消费方（`iwara/client.py` 的
`CurlOpt.RESOLVE`、`asmr_player` 的 `SeedProvider`）是直连的，探测走代理就变成在测
「代理到目标通不通」，还会把「代理能连」误判成「本机能连」。

地址按四级优先：显式参数 > 策略里的 `proxy` > `HTTPS_PROXY` > `ALL_PROXY`。`--no-proxy`
强制直连。注意 `http://` 的代理变量不读：DoH 走的是 https。

`doh:cloudflare@proxy` 与 `doh:cloudflare` 是**两个源**，各自算权重与健康度。这样才看得见
「直连那份和本机被投毒的源一样、经代理那份不一样」——差异本身就是锚的价值。

## 命令行

```bash
python -m dnsrank rank api.iwara.tv                         # 打一张表
python -m dnsrank rank api.iwara.tv --json --quiet          # stdout 只有 JSON
python -m dnsrank rank api.iwara.tv --proxy http://127.0.0.1:7890
python -m dnsrank snapshot --hosts-file hosts.txt --out dnsrank.json
python -m dnsrank endpoints                                 # 列全部 DoH 端点
```

退出码：`0` 有结果、`3` 没有可用候选、`2` 参数错。`--json` 时 stdout 只有 JSON，日志走
stderr。

快照形状：

```json
{
  "generated_at": "2026-11-10T13:49:09Z",
  "generator": "dnsrank 0.1.0",
  "hosts": {
    "api.iwara.tv": {
      "checked_at": "2026-11-10T13:48:58Z",
      "chosen": ["104.20.28.232", "172.66.170.170"],
      "confidence": 0.3733,
      "empty_reason": ""
    }
  },
  "schema": 1
}
```

（上面这段是 `python -m dnsrank snapshot` 在本机的真实输出，未删改。版本号拼在 `generator`
里而不是单独的 `version` 字段 —— 消费方只需要知道「谁生成的」，多一个字段就多一个要校验的
东西。）

`chosen` 恒 ≤2（`maxItems: 2`）。Rust / Kotlin 侧优先读快照，读不到再用 CLI 兜底 ——
快照是一次性的事实，CLI 才需要在这台机器上真的能连出去。

## 策略与状态

所有阈值、权重、超时集中在 `dnsrank/policy.py` 的 `DEFAULT_POLICY`，可以用 TOML 覆盖：

```bash
python -m dnsrank rank api.iwara.tv --policy my-policy.toml
```

```toml
# 标量必须写在所有表头之前 —— TOML 的表头会一直生效到下一个表头，
# 写在 [weights] 下面会被解析成「一个叫 promote 的权重」。
promote = 8
finalists = 4

[weights]
"doh:alidns" = 0.30

[timeouts]
tcp = 2.5
tls = 4.0
```

未知键直接报错 —— 打错的配置静默失效比报错更难查。`[weights]` 里的键还必须长得像源名
（`seed` / `system` / `dot:*` / `doh:*`），所以上面那个「把 `promote` 写错位置」的坑会当场
变成一条报错，而不是悄悄不生效。

状态文件默认 `data/dnsrank-state.json`（`--state` 可改），只记「哪个 `(host, ip)` 最近一次
验证成功」与各源健康基线。写不进去只 warning，不影响结果：状态是锦上添花，不是前提。
文件坏了或 schema 不认识就当空状态，并把原文件改名 `.bak` 留证。

## 测试

```bash
python -m unittest tests.test_dnsrank -v                       # 离线，全绿
DNSRANK_LIVE=1 python -m unittest tests.test_dnsrank -v        # 加跑真网用例
```

真网用例默认跳过：它们依赖这台机器当前的网络状态，进了 CI 就会变成随机失败的噪音。

## 已知边界

1. **代理和直连指向同一批上游时，仍然没有锚。** 换路径不等于换答案来源。
2. **所有源在同一个网络位置会一起答错。** 一致性不等于正确性，这是方法的根本局限，
   也是为什么必须保留人工种子这类「错误方式不同」的证据。
3. **按域名封锁的站点换 IP 是徒劳的。** 那是手段问题（例如必须强制 HTTP/3），不是解析
   问题 —— 这时候 `rank()` 会返回空，那是正确答案。
4. **只做 A 记录。** AAAA / CNAME 链 / DNSSEC 都不看。
5. **探测走本机直连，所以本机被掐时结论会退到 T1。** 这不是缺陷而是设计：消费方
   （`CurlOpt.RESOLVE`、客户端种子表）也是直连的，把「代理能连」当成「本机能连」才是
   真正的错误。实测在本机（未配代理）上 `api.iwara.tv`、`pypi.org` 的 T2 一律被 RST，
   于是一份答案会写成 `notes=("tls_unverified",)` 且只剩只过 T1 的候选 —— 这正是方法卡
   R4 第 3 条要保护的那条边界。想借代理拿干净**答案**时配 `--proxy`，但**探测不会被
   代理接管**，这一点不会因为配了代理而改变。
