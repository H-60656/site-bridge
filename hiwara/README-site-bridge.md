# hiwara 直连改版（site-bridge 出品）

把 [hiwara](https://github.com/shanmaomaoymmm/hiwara) v0.3.7 改成**装到手机就能用**的版本：
不翻墙、不改系统 DNS、不装证书、不依赖电脑，APK 里自己解决网络问题。

原版在正常网络下能直连，但在这台机器/这个网络里三件事同时坏掉，改版针对的就是这三件：

| 问题 | 症状 | 改版对策 |
|---|---|---|
| **DNS 污染** | 系统把 `files.iwara.tv` 解析到 `157.240.18.18`（Facebook 网段）、`i.iwara.tv` 解析到 `128.242.240.253`。UDP 53 被劫持、明文 TCP 53 被 RST、DoH（`cloudflare-dns.com` / `dns.google` / 裸 IP `1.1.1.1`）全部不通 | **走 DoT（`1.1.1.1:853`）**——这是唯一能拿到未污染答案的通道（实测 20/20）。查不到才退回内置种子表 |
| **Cloudflare 的 bot 拦截** | 不带 User-Agent 一律 403；即使带 UA，`reqwest`(rustls) / OpenSSL 默认 TLS1.2+1.3 也拿不到 200（回 403 / 挑战页），同一客户端只开 TLS1.3 就 200。它看的是 ClientHello 特征，但表现是 **403，不是断连接** | 把 HTTP 客户端从 `reqwest`(rustls) 换成 `wreq`(BoringSSL)，默认握手稳定 200。这是工程选择，不是原理上非 BoringSSL 不可 |
| **CDN 主机与 IP 一对一** | iwara 有一大堆花名主机（`naja`/`bailu`/`herta`/`hook`/`zani`/`aiko`/`phoebe`/`youhu`…），**每台 IP 都不同**，且会漂移。钉错了上游回 **454**（带 Range 也一样），而 454 是「正常响应」，客户端不会自己重试 | 候选表 = DoT 真实地址 + 同 /24 邻居 + 兜底种子，**并发赛跑**取第一个出字节的（原来串行会卡 105 秒） |

网络层的改动**不改界面**：转发、解析、重试全在底层，原有页面的布局与交互一律照旧。
（后期按需求新增的「离线缓存增强」是**纯增量**：缓存页多了一条工具栏、设置页多了一行存储权限状态，
不删不改原有控件。详见 2.8–2.11。）

---

## 1. 架构

```
┌─ Android WebView ────────────────────────────────┐
│  Vue 前端（原版 UI）                              │
│    ├─ api 请求 ──invoke──┐                       │
│    └─ <video src> ───────┼──┐                    │
└──────────────────────────┼──┼────────────────────┘
                           │  │ http://127.0.0.1:18766/stream?url=&site=
                ┌──────────▼──▼────────────────────┐
                │ Rust (libhiwara_lib.so)          │
                │  snapshot.rs    拉 GitHub 快照    │
                │  dns.rs         DoT 解析 + 缓存   │
                │  resolver.rs    候选表            │
                │  proxy.rs       代理探测          │
                │  network.rs     wreq(BoringSSL)  │
                │  stream_proxy.rs HTTP/1.1 服务    │
                └──────────┬───────────────────────┘
                           │ 地址从哪来（按序尝试）
        ┌──────────────────┼──────────────────┐
        ▼                  ▼                  ▼
  GitHub 快照        DoT 1.1.1.1:853      内置种子表
 （30 台，每小时）    （现查，4s 超时）     （最后兜底）
        │                  │                  │
        └──────────────────┴──────────────────┘
                           │ 并发赛跑取第一个出字节的
                    ┌──────▼───────┐
                    │ api.iwara.tv │  *.iwara.tv（花名 CDN）
                    └──────────────┘
```

两条路各有分工：

- **API 请求**（列表 / 详情 / 登录 / 评论…）走 `invoke('get_https_request')`，即 `network.rs`，它用 `resolver::client_builder()` 建客户端，DoT 解析和 BoringSSL 都在这里生效。**不需要本地转发**，因为 JSON 小、WebView 不参与。
- **视频字节**必须经本地转发。`<video>` 由 WebView 原生播放器取流，它用的是系统 DNS，Rust 的解析对它无效。所以 `stream_proxy.rs` 在 `127.0.0.1:18766` 起一个极简 HTTP/1.1 服务，Rust 去取流再回吐，Range 原样透传。

地址有三条来源，优先级如下：

1. **GitHub 快照**（`snapshot.rs`）— [`H-60656/hiwara-endpoints`](https://github.com/H-60656/hiwara-endpoints) 的 Actions 每小时在境外扫 32 条视频，抽出用到的花名主机、查好 A 记录、逐台验活，发布成 JSON。App 启动时拉下来直接灌进 DNS 缓存。**命中就不再查 DoT**，省掉逐台现查的几秒等待。按 `raw.githubusercontent.com` → `ghproxy.net` → `gh-proxy.com` 顺序试（实测国内只有后两个稳定）。
2. **DoT 现查**（`dns.rs`）— 快照里没有的主机（新上线的花名）走这条。`1.1.1.1:853`，SNI 用 IP 字面量，证书照常校验（Cloudflare 证书带 IP SAN）。
3. **内置种子表**（`resolver.rs` 的 `SEED_CDN_IPS`）— 前两条都失败时的兜底。只有 7 个地址，覆盖不全，是最后的保险。

缓存 10 分钟过期，过期后自动回落到 DoT —— 所以快照滞后或哪天 Actions 挂了都不致命。

---

## 2. 改了什么（43 个文件，+6373 / −280）

完整补丁：`hiwara-upstream.patch`（相对上游 v0.3.7，`git apply` 即用；生成于 2026-11-04，记录当时的 43 个文件 / +6373 / −280，此后的改动见 `doc/TASKS.md`，补丁尚未重生成）。

### 2.1 新增 `src-tauri/src/dns.rs`（DNS over TLS）

自己能用的 DNS 通道只剩 DoT，所以这里手写了一个最小的 DoT 客户端（纯 `tokio` + `rustls`，不引框架）：

```rust
const DOT_SERVERS: &[&str] = &["1.1.1.1", "1.0.0.1"];
const DOT_PORT: u16 = 853;
const QUERY_TIMEOUT: Duration = Duration::from_secs(4);
const CACHE_TTL: Duration = Duration::from_secs(600);
```

三个必须写进注释的实测事实：

- **SNI 必须用 IP 字面量**。`ServerName::IpAddress("1.1.1.1")` 能过；换成 `one.one.one.one` 或 `cloudflare-dns.com` 一律被 RST / 超时。好在 Cloudflare 的证书带 IP SAN，`rustls + webpki-roots` 直接验得过，**不需要跳过证书校验**。
- **不能用国内 DoT**。`223.5.5.5:853` 端口是通的，但返回的仍是污染答案（`jade` → `66.220.149.18`），比查不到更糟。
- **DoT 也会偶发超时**（整轮不可用过一次，几分钟后自己恢复）。所以它是「优先路径」而不是唯一路径：失败时上层退回种子表，App 不会因此挂掉。

对外五个函数：`resolve(host)`（带缓存）、`neighbors(ip, span)`（同 /24 邻段）、`cached(host)`、`seed(host, ips)`（外部快照预填缓存）、`flush()`（「重新加载」时清空）。

### 2.1b 新增 `src-tauri/src/snapshot.rs`（拉 GitHub 快照）

DoT 每次现查要 0.2~1.3 秒，一次播放涉及 filesq + 好几台 CDN，叠加就是「点播放要等几秒」。所以再叠一层：一个 GitHub Actions 每小时把 iwara 的 32 条视频扫一遍，抽出用到的花名主机、查好 A 记录、**逐台验活**，发布成 JSON。

仓库：[`H-60656/hiwara-endpoints`](https://github.com/H-60656/hiwara-endpoints)（公开，`endpoints.json` 是产物）。

```rust
const MIRRORS: &[&str] = &[
    "https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
    "https://ghproxy.net/https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
    "https://gh-proxy.com/https://raw.githubusercontent.com/H-60656/hiwara-endpoints/main/endpoints.json",
];
const FETCH_TIMEOUT: Duration = Duration::from_secs(6);
```

三个设计点：

- **必须多镜像**。实测国内线路：`github.com` 直接超时，`cdn.jsdelivr.net` / `raw.githack.com` 也不通，只有 `raw.githubusercontent.com`（0.46s）、`ghproxy.net`（1.2s）、`gh-proxy.com`（1.2s）能取到。三个都失败不是错误，DoT 主路径还在。
- **只预填缓存，不当作唯一来源**。`dns::seed()` 写进的是同一个 10 分钟缓存，过了 TTL 照样回落 DoT。快照里没有的主机（新上线的花名）也照常走 DoT，不会漏。
- **`seed()` 不覆盖已有条目**。如果这次运行已经通过 DoT 查到了，那是更实时的答案，别用一小时的旧快照盖掉它。

对外只有一个函数：`load() -> Result<Loaded, String>`，返回 `hosts` / `api` 条目数与命中的镜像，供日志用。

### 2.2 `src-tauri/src/resolver.rs` 重写（282 行）

候选表按可信度排序，`candidates_for(host)` 一次给出：

1. **DoT 查到真实地址**（主路径）
2. **它们的同 /24 邻居**（`neighbors`，半径 4）—— DoT 的答案也可能指向刚下线的边缘（实测 `bailu` 的 DoT 给 `62.210.95.208`，活的是 `.211`）
3. **内置种子表兜底**（`SEED_CLOUDFLARE_IPS` / `SEED_CDN_IPS`）—— 早期写死的那 7 个，覆盖不全且已过期（`5.61.209.181` 现在连 443 都不通），只在前两步都空时用

实现 `wreq::dns::Resolve`，对 `*.iwara.tv` / `*.iwara.ai` 走上表，其余主机仍走系统 DNS。

三个对外函数：

| 函数 | 用途 |
|---|---|
| `client_builder()` | 带 DNS 承载的客户端，日常请求用；有代理时只挂代理不覆盖 DNS |
| `client_builder_pinned(host, ip)` | 钉死单个 IP，供逐候选赛跑 |
| `candidates_for(host)` | 异步拿该主机的完整候选表（DoT → 邻居 → 种子） |

> 注意 `ClientBuilder::resolve()` 签名是 `resolve<D: Into<Cow<'static, str>>>`，传 `&str` 会报 `E0521 borrowed data escapes outside of function`，必须 `.resolve(host.to_string(), addr)`。

### 2.3 `src-tauri/src/stream_proxy.rs`（初版 549 行，现 783 行）

手写 HTTP/1.1，绑 `127.0.0.1:18766`（撞了就试 18767…18785）。只接四种请求：

- `GET /health` → `ok`
- `GET /stream?url=<https://…>&site=<www.iwara.tv|www.iwara.ai>` → 远程流（经候选赛跑）
- `GET /local?path=<绝对路径>` → 本地已下载文件（见 2.8）
- 其余 → 404

要点：

- **只放行 iwara 域**（`is_allowed`），防成开放代理。
- **透传 `Range`**。这一行漏了会让拖进度条退化成整段下载——实测会把一个 226 MB 的视频整个拉下来。
- **并发赛跑，不是串行**。候选表里可能有十几个地址，串行 + 每个 15 秒超时意味着最坏要等 105 秒，用户看到的就是「点了播放一直转圈然后失败」。现在是错开 250ms 依次发起、谁先出 `200/206` 谁赢，其余立刻 `abort_all`；单候选超时降到 6 秒，最多同时排 8 个。
- **454 要单独理解**：它是「IP 与这台 CDN 主机不匹配」，**正常响应**，连接没失败，所以客户端不会自己换地址，必须我们这边换。
- 响应头只转发 `content-type / content-length / content-range / accept-ranges / etag / last-modified`，无 `content-length` 时加 `Connection: close`。
- 加 `Access-Control-Allow-Origin: *`（WebView 页面在 `http://tauri.localhost`，与 `127.0.0.1` 不同源）。

### 2.4 `src-tauri/Cargo.toml`

```toml
# 原：reqwest = { version = "0.12", default-features = false, features = ["stream", "rustls-tls"] }
wreq = { version = "0.16", features = ["stream"] }
url = "2"   # wreq 不 re-export Url，转发服务要解析主机名做白名单
# DoT 客户端（这四样本来就是 btls/tauri 的传递依赖，不增加编译负担）
rustls = { version = "0.23", default-features = false, features = ["ring", "std", "tls12", "logging"] }
tokio-rustls = { version = "0.26", default-features = false, features = ["ring", "tls12", "logging"] }
webpki-roots = "1"
rustls-pki-types = "1"
```

> `tokio-rustls` 没有 `std` 特性（可用的是 `aws-lc-rs` / `ring` / `logging` / `tls12` / `zlib`），照抄 `rustls` 的特性列表会报 `failed to select a version for tokio-rustls`。

`tauri-plugin-http` 仍在依赖树里（`lib.rs` 里 `.plugin(tauri_plugin_http::init())` 还在用它），所以 `reqwest` 仍会作为传递依赖被编译，但**我们的代码不再引用它**。

### 2.5 `src-tauri/src/network.rs` +  `lib.rs`

- `use tauri_plugin_http::reqwest` → `use wreq`
- 两处 `reqwest::Client::builder()` + 一处 `lib.rs:219` → `crate::resolver::client_builder()`
- `reqwest::Method::*` → `wreq::Method::*`（两处 match，12 行）
- `reqwest::StatusCode::PARTIAL_CONTENT` → `wreq::StatusCode::PARTIAL_CONTENT`
- `lib.rs` 新增 `mod resolver; mod stream_proxy;`，新增命令 `local_proxy_port`（轮询 150×20ms 等端口就绪），`.setup()` 里 spawn `stream_proxy::start()`，`invoke_handler` 加进去
- 后来陆续加进 `lib.rs` 的还有：`mod dns; mod proxy; mod snapshot; mod storage; mod library;`，命令 `network_status` / `reset_dns_cache` / `storage_status` / `open_storage_settings` / `scan_local_videos` / `check_local_file` / `check_local_files` / `move_local_files` / `local_file_url`（当时共 766 行，现 `lib.rs` 1722 行）
- `.setup()` 的 spawn 顺序有讲究：**先** `stream_proxy::start()`（只是 `TcpListener::bind`，微秒级），**再** 做网络自检（代理探测 + 快照 + DoT 探测）。反过来会让前端等端口等到超时，`proxyPort` 永久为 0，所有播放静默退回直连 CDN。

### 2.6 前端（6 个 api 模块 + 2 处视图）

**新增 `src/core/api/endpoint.ts`（约 140 行）**：

```ts
export const API_ROOT = 'https://api.iwara.tv';
let proxyPort = 0;
export async function ensureProxyPort(): Promise<number>   // invoke('local_proxy_port')，最多重试 30 次 × 800ms
export function currentProxyPort(): number
export function apiBase(): string                          // 返回 API_ROOT
export function streamBase(): string                       // http://127.0.0.1:<port>/stream
export function proxiedStream(protocolRelative, site): string
export async function resetDnsCache(): Promise<void>        // invoke('reset_dns_cache')
```

**端口等待必须能重试**。原来 `ensureProxyPort()` 只调一次、只等 3 秒，超时后 `proxyPort` 永久为 0，`proxiedStream()` 就静默退回直连 CDN —— 画面出不来而且**界面只显示「加载失败」，看不出是转发服务没起来**。现在：最多 30 次 × 800ms（最长 24 秒），并发调用共享同一个 pending Promise，`proxiedStream()` 发现端口还是 0 时会顺手再踢一次自愈。

**`API_URL` → `apiBase()`**：`auth.ts`(2) / `forum.ts`(6) / `image.ts`(13) / `user.ts`(6) / `video.ts`(14) 共 41 处 `` `${API_URL}/…` `` 改成 `` `${apiBase()}/…` ``。因为全部同形，改完不需要动任何「拼什么路径」的逻辑。

**`config.ts` / `index.ts`** 变成兼容层，re-export `endpoint.ts` 的函数，同时保留 `API_URL` / `FILESQ_URL` 常量（标 `@deprecated`）防旧引用炸掉。

**`iwara.ts`**：删掉早期做的 `viaBridge()` 包装（那时是绕外部 bridge，现在不需要），三处 `invoke` 的 url 直接传原值；`getImageIwara` 里 `const target = url;` —— 图片直连，靠 Rust 的 DNS 承载就够了，不必再经本地转发。另外把「非 2xx 直接 throw」改成抛 `HttpStatusError`（带 `status` / `body`），这样登录页原有的 400 / 429 分支才真正生效。

**`main.ts`**：`await initDatabase()` 之后加 `await ensureProxyPort()`，保证任何播放发生前端口已就绪。

**`player.vue`**：`fetchVideoFile()` 的 map 里把 `view` / `download` 包成 `proxiedStream(...)`；`refreshVideoFile()`（换服务器重试）里两处同理；两处都先 `await ensureProxyPort()`。

```ts
// 播放与下载都经本地转发：手机侧解析不到这些 CDN 主机，
// 而且转发服务会带上正确的 Referer / X-Site 并透传 Range。
view: proxiedStream(item.src?.view || '', isAI.value ? 'www.iwara.ai' : 'www.iwara.tv'),
download: proxiedStream(item.src?.download || '', isAI.value ? 'www.iwara.ai' : 'www.iwara.tv')
```

`server` 名的提取正则刻意保持 `item.src.view.match(/\/\/([^.]+)\./)` —— 它必须读**原始**协议相对地址，否则服务器名会变成 `127`。

**「重新加载」为什么要改**（早期版本的通病）：原来播放器组件的 `handleRetry()` 只对**同一个 URL** 调 `videoRef.load()`。但播放失败往往是流地址本身废了（本地转发那一轮候选边缘全失败、或 DNS 缓存里的 IP 正好下线），同一个 URL 再 load 一次还是失败 —— 用户看到的就是「按钮没反应，只能退出去重进」。现在分三层修好：

1. `videoPlayer.vue` 的 `handleRetry()` 改成 `emit('retry')`，并 `defineExpose({ replay, reloadSource })`。
2. `player.vue` 的 `handlePlayerRetry()`：先 `resetDnsCache()`（清掉已下线 IP 的缓存），再 `refreshVideoFile(true)` 真正重新取一遍地址。
3. `refreshVideoFile(force = false)` —— `force` 为真时**即使主机名没变也更新地址**。同一台花名主机换 IP、或本地转发换了另一台活着的边缘时，服务器名不变但底层地址已经不同，早先「主机名相同就放弃」的判断正好漏掉这种情况。

若重取后地址与旧的完全一致（同主机同 fileUrl），props 不变、播放器内部 watcher 不会触发，所以再调一次 `playerRef.value?.reloadSource?.()` 主动重载 —— 否则界面会一直卡在「加载失败」。

> `setup.vue` **没有改动**。早期版本在这里加过「接口服务器」输入框，用户要求界面保持原版后已完全恢复（`git diff` 为空，逐字节与上游一致）。

### 2.7 `src-tauri/gen/android/app/build.gradle.kts`

```kotlin
manifestPlaceholders["usesCleartextTraffic"] = "true"
```

原本只有 debug 构建类型是 `"true"`，release 是 `"false"`。本地转发服务是 `http://127.0.0.1:…`，明文，必须放行。

### 2.8 新增 `/local` 端点 + 播放优先用本地文件

`stream_proxy.rs` 除了 `/stream` 又多了一个端点：

```
GET /local?path=<已下载文件的绝对路径>
```

为什么不直接让 `<video>` 吃 `file://`：Android WebView 对 `file://` 限制多（`allowFileAccess` 默认关、跟页面不同源），而且没法透传 `Range` —— 拖进度条就退化成整段读。走本地转发就只是换个字节来源，Range 逻辑完全复用。

- **只放行视频扩展名**（`storage::is_video`），否则本地端口会变成一个「任意文件读取」接口。
- `parse_range()` 手写解析 `bytes=S-E` / `bytes=S-` / `bytes=-N`；越界或非法一律按整段 200 返回（比 416 宽容，播放器不会因此罢工）。
- 读文件走 `tokio::fs` + 256 KB 缓冲，不一次性读进内存。

前端 `player.vue` 的判定：

```ts
const currentVideoSrc = computed(() => {
  if (localSrc.value) return localSrc.value;                 // 本地有完整文件就用本地
  return videoFile.value[videoSelect.value]?.view || '';
});
```

`resolveLocalSource(videoId)` 在取完在线清单后被调用，判据是**库里有完成记录 且 文件大小对得上**，不是「路径非空」——文件可能被外部删掉或被系统清理，只看记录会拿到一个 404 地址。

三个细节：

- **用户主动换清晰度就清掉 `localSrc`**（`selectDefinition` 里）—— 本地文件只对应它自己那一档。
- **本地文件播放失败时自动退回网络流**（`handlePlayerRetry` 开头）。否则重试永远撞同一个坏文件，看起来又变成「按钮没反应」。
- 日志里打 `[local] 命中本地缓存：<路径>`，真机排查很方便。

### 2.9 新增 `src-tauri/src/library.rs`：完整性检查

**判据刻意只比大小，不哈希**。视频动辄几百 MB，全量 SHA 又慢又费电；而实际会遇到的坏情况是「下到一半断了」「文件被清成 0 字节」，比大小就能查出来。

`check(path, expected)` 给出六种结论：

| verdict | 含义 |
|---|---|
| `ok` | 大小与记录一致（或没有记录可对照） |
| `missing` | 文件不存在（被删了 / 被系统清理了） |
| `empty` | 0 字节 —— 多半是刚开始下就中断 |
| `truncated` | 比记录小 —— 补下这一段就能继续用 |
| `size_mismatch` | 比记录大 —— 续传时重复写入，建议重下 |
| `unreadable` | 路径不是普通文件 / 取不到元数据 |

列表页每加载一屏就顺手量一遍（`void checkIntegrity(...)`，不阻塞渲染），结论以一行小字挂在副标题下面；`ok` 不显示任何东西，免得正常状态也占地方。

点已完成项时若结论不是 `ok`，**不调系统播放器**（那只会弹「无法播放」，用户还得自己回来重试），而是直接 toast 原因 + 重新下载。

### 2.10 批量移动 + 扫描磁盘孤儿文件

两件相关的事，都在缓存页的工具栏里：

**批量移动**（多选 → 移动 N 个）：`move_local_files` 逐个搬，同卷走 `rename`（瞬时）、跨卷走 `copy` + `remove_file`；目标重名时自动加 `_1` / `_2` 后缀，**绝不覆盖**。搬成功的同时更新数据库里的 `file_path`，否则下次完整性检查会去量旧路径。

**扫描磁盘**：把「目录里真实存在的视频文件」与「数据库里记着的 `file_path`」做差集，剩下的就是孤儿 —— 重装 App、手动移动、早期版本丢了 `file_path` 之后留下的好文件。勾选后可以归拢到目标目录（这一步只搬文件，不动数据库，因为库里本来就没它们的记录）。

目录选择在 Android 上走 `plugin:device|pick_folder`（SAF），桌面走 `@tauri-apps/plugin-dialog`。

### 2.11 新增 `src-tauri/src/storage.rs`：存储权限

这是最容易被忽略的一处。默认下载目录是 `/storage/emulated/0/Movies/iwara`，而 targetSdk 33+ 上它是 **scoped storage**：

- `WRITE_EXTERNAL_STORAGE` 无效（manifest 里本来就只声明到 `maxSdkVersion=29`）
- `requestLegacyExternalStorage` 只对 API ≤ 29 生效
- SAF 授权只给你 `DocumentFile` / `ContentResolver`，拿不到能用 `std::fs` 的真路径

所以在 manifest 里直接声明了 `MANAGE_EXTERNAL_STORAGE`，运行时用 `Environment.isExternalStorageManager()` 判断，没授予就跳系统设置页（`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`，失败退回 `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`）。个人使用，这个取舍是划算的。

`storage::writable(path)` 的判据是**真写一个探针文件再删掉**，不是「路径存在」—— 路径存在但被 scoped storage 挡住时，下载会一路跑到写第一个 chunk 才失败，那时进度条已经动过，用户只会看到「下着下着就断了」。

前端因此多了两道闸：

- `ensureStorageReady(dir)` 在所有下载入口前调用（播放页、全屏控件、图片批量、缓存页三处恢复/重试）。不可写就 toast + 跳设置页，**根本不发起下载**。
- 设置页 → 下载设置多了一行「存储权限」，显示当前状态（可写 / 缺权限 / 有权限但路径不存在），点一下跳系统设置页。

### 2.12 下载链路的几处修正

| 问题 | 后果 | 修法 |
|---|---|---|
| 开代理时下载必失败 | `Proxy::all` 默认没有 loopback 直连特判，wreq 的 `Matcher::intercept` 会把 `CONNECT 127.0.0.1:18766` 塞进代理隧道 | `resolver.rs` 加 `LOCAL_NO_PROXY`（`127.0.0.1,localhost,::1`）+ `client_builder_for(url)`，本机地址连代理都不挂 |
| `upsertDownloadCache` 用 `INSERT OR REPLACE` | 每次重试都把 `file_path` / `file_size` 清空，续传能力丢失，旁边还多出 `.1` 副本 | 改成 `ON CONFLICT(id) DO UPDATE`，只更新展示字段，不碰这两个 |
| 非续传分支留下半截文件 | 服务器不支持续传时新建 `.1`，原路径那份残骸永远留在那儿 | 先 `remove_file(原始路径)` 再新建 |
| 无 `flush` / `sync_all` | 拔线/杀进程后最后几 MB 丢失，大小对不上 | 循环内异常也 `flush` + `sync_data`，正常结束 `sync_all` |
| `speed` 是启动以来的平均速度 | 一直是「总量 / 总时长」，看不出当前快慢 | 改成窗口速度（本次与上次 emit 的差 / 窗口秒数） |
| `get_active_downloads` 的 `cancelled` 硬编码 `false` | 前端拿不到真实状态，暂停全靠自己的 Map 猜，重启就丢 | 从队列取真实的 `(paused, cancelled)` |
| 进度写库节流条件 `progress % 2 < 1` 恒真 | 每来一个事件都写一次 SQLite | 改成 `progress % 2 === 0` 才写 |

`download_inner` 现在把「读流出错」和「写盘出错」都收敛成 `final_result`，不再中途 `return` —— 否则文件句柄直接 drop，没有任何 flush 机会。

---

## 3. 打 APK

三个脚本都在这个目录下，**都是 UTF-8 BOM 保存的**（无 BOM 时 Windows PowerShell 5.1 按 GBK 读文件，中文字符串里的引号会被吃掉，报满屏 `Missing closing '}' in statement block`）。

### 3.1 首次：生成签名

```powershell
.\make_keystore.ps1
```

> 这步**不是可选项**。`app/build.gradle.kts:38` 的 `signingConfigs` 块在 gradle **配置阶段**就执行
> `storeFile = rootProject.file(keystoreProperties["key.store"] as String)`。
> `keystore.properties` 不存在时这行抛 `null cannot be cast to non-null type kotlin.String`，
> **debug 包也一样挂**。

脚本用 JDK 自带的 `keytool` 造 PKCS12 密钥库（`android.keystore`），随机 32 位口令，写 `keystore.properties`。

> 备份 `src-tauri/gen/android/android.keystore` 和 `keystore.properties`。换签名就无法覆盖升级，只能卸载重装。

### 3.2 打包

```powershell
.\build_android.ps1
```

默认打 **universal**（`aarch64` + `armv7` 一个包），产物收集到 `release\hiwara_<版本>_android_universal.apk`，当前约 **22.6 MB**（`-Target aarch64` 单架构包；包体优化前的 41.49 MB 基线见 `doc/TASKS.md` B 段，双架构说明见 §4）。

```powershell
.\build_android.ps1 -Target aarch64        # 只要 arm64，包小一半
.\build_android.ps1 -Debug                 # debug 包
.\build_android.ps1 -SkipFrontend          # dist/ 已是最新，省 40 秒
.\build_android.ps1 -SplitPerAbi           # 每个 ABI 独立 apk
```

脚本做的事：

1. 摆环境变量（`CARGO_HOME` / `RUSTUP_HOME` 分别指到 `_scratch\toolchain\cargo` 与 `_scratch\toolchain\rustup`（相对 `hiwara\` 即 `..\_scratch\toolchain\`，可用 `HIWARA_TOOLCHAIN` 覆盖），`TMP`/`TEMP` 指到 `_scratch\tmp\`；`ANDROID_HOME` / `JAVA_HOME` 沿用本机默认位置，未设置时才探测本机安装目录）
2. 检查 `node` / `npm` / `cargo` / `rustc` / NDK
3. **补齐 BoringSSL 的编译工具**（cmake / nasm / ninja / libclang，见下；其中只有 nasm / ninja 缺了会自动下载，其余需手工备好）
4. **把 NDK 挂进 SDK**（见下）
5. **给 NDK sysroot 补 clang 内建头**（见下）
6. 缺 Rust android target 就 `rustup target add`
7. `npx vite build`
8. `npx tauri android build --apk --target ...`
9. 收集 APK 到 `release\`

首次全量约 **25～30 分钟**（BoringSSL 要从 C++ 源码编，两个 ABI 各 10 分钟上下）；改前端后重打约 3 分钟。

### 3.3 四个必踩的坑（脚本已处理，手工构建时要自己注意）

**坑一：tauri CLI 不认 `NDK_HOME`**

`tauri-cli` v2.10.1 的 `ensure_ndk()`（`crates/tauri-cli/src/mobile/android/mod.rs:346-428`）**只扫 `$ANDROID_HOME\ndk\*` 目录取最后一个**，环境变量 `NDK_HOME` 在非交互模式下完全不被采纳。扫不到就报：

```
failed to ensure Android environment: Skipping Android Studio command line tools installation...
```

它想用 `sdkmanager` 装它指定的 `ndk;29.0.13846066`，而交互询问默认答「否」。解法是把已解压的 NDK 链进 SDK：

```powershell
# 需要管理员权限；一次就够
mklink /J "C:\Users\<你>\AppData\Local\Android\Sdk\ndk\27.2.12479018" "E:\github\site-bridge\_scratch\toolchain\android-ndk-r27c"
```

（脚本会自动做，目录名从 NDK 的 `source.properties` 读 `Pkg.Revision` 得到；上面这条只是手工构建示例，目标路径请换成自己机器上 `_scratch\toolchain\android-ndk-r27c` 的实际位置。）

**坑二：btls-sys 自己塞的 cmake 参数会打架**

`btls-sys 0.5.6` 的 `build/main.rs:211` 有个短路：**外部给了 `CMAKE_TOOLCHAIN_FILE` 就完全跳过它自己那套**。不给的话它会塞 `-DCMAKE_C_COMPILER_TARGET=aarch64-linux-android` + `-DCMAKE_SYSTEM_VERSION=21` + `-DCMAKE_ANDROID_STL_TYPE=c++_shared`，与 NDK 自带的 `android.toolchain.cmake` 冲突，CMake 误判成 Windows 目标，报：

```
ld.lld: error: unable to find library -lshell32 / -lole32 / -luuid / -ladvapi32
```

所以必须手工备一份 `_scratch\toolchain\android-toolchain.cmake`，脚本通过 `CMAKE_TOOLCHAIN_FILE` 传进去；缺了脚本会直接 `Fail "找不到 …"`（`build_android.ps1:216-218`），**不会自动生成**。该文件读 cargo 注入的 `$ENV{TARGET}` 自动映射 ABI，因此 universal 双架构能共用一份（一次 `tauri android build --target aarch64 armv7` 会先后对两个 target 调 cargo，环境变量整进程共享，只能有一个 `CMAKE_TOOLCHAIN_FILE`）。

**坑三：bindgen 找不到 `stddef.h`**

```
fatal error: 'stddef.h' file not found
  .../out/boringssl/include/openssl/base.h:23:10
```

`btls-sys` 的 `get_extra_clang_args_for_bindgen()`（`build/main.rs:392`，android 分支在 :775-793）只加 `--sysroot` 和 `-I sysroot/usr/include/<arch>-<os>-<env>`，**从不加 `-isystem <clang resource dir>/include`**；而 pip 装的 `libclang.dll`（`libclang-18.1.1-py2.py3-none-win_amd64.whl`，wheel 里只有 10 个条目）**不含任何 clang 内建头**。

设 `BINDGEN_EXTRA_CLANG_ARGS` 无效（日志里根本没这些参数，它走 bindgen 库调用）。真正有效的办法是把头文件复制进 sysroot：

```powershell
$src = "$ndk\toolchains\llvm\prebuilt\windows-x86_64\lib\clang\18\include"
$dst = "$ndk\toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\include"
Get-ChildItem $src -File | ForEach-Object {
  $t = Join-Path $dst $_.Name
  if (-not (Test-Path $t)) { Copy-Item $_.FullName $t }
}
```

（首次复制约 195 个 clang 内建头文件，脚本自动做、已存在则跳过；当前 clang 18 目录共 199 个，以脚本动态选中的最高版本目录为准。）

**坑四：esbuild 与 `%TEMP%`**

- `npm install` 必须是 `--ignore-scripts`。不加的话 postinstall 要拉子进程走 piped stdio，在受限环境里报 `spawn EPERM`。
- 代价是 esbuild 二进制没被登记，`vite build` 要显式指定：
  ```powershell
  $env:ESBUILD_BINARY_PATH = "$PWD\node_modules\@esbuild\win32-x64\esbuild.exe"
  ```
- 默认 `%TEMP%`（在 `AppData\Local\Temp`）会让 esbuild 报 `remove ...: Access is denied`。把 `TMP`/`TEMP` 指到工作区内即可。

**观察进度**：`npx tauri android build … | Select-Object -Last 50` 会缓冲到进程结束才吐输出，看起来像卡死。要实时看就 `*>&1 | Tee-Object -FilePath build.log`。

### 3.4 BoringSSL 需要的四样工具

| 工具 | 来源 | 说明 |
|---|---|---|
| cmake | **VS 自带** `…\BuildTools\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe`（4.3.1-msvc1） | 系统没有；pip 装会卡住 |
| nasm | `nasm.us/pub/nasm/releasebuilds/2.16.03/win64/` | 系统没有 |
| ninja | `github.com/ninja-build/ninja/releases/v1.12.1/ninja-win.zip` | 用 MSVC 生成器编 BoringSSL 会报 `VCTargetsPath.vcxproj` 的 `BaseOutputPath` 错；换 Ninja 才行 |
| libclang | 从 `libclang-18.1.1-py2.py3-none-win_amd64.whl` 里解 `clang/native/libclang.dll` | 系统、VS、NDK 全都没有 `libclang.dll` |

都在 `_scratch\toolchain\` 下：`nasm` / `ninja` 缺了脚本会自动下载（`build_android.ps1:157-180`）；`cmake` 取 VS BuildTools 自带，`libclang.dll`、`android-ndk-r27c` 与 `android-toolchain.cmake` 都需手工备好，缺了脚本只报错退出（`:154` / `:184-196` / `:216-218` / `:269-271`），不会自动下载或生成。

---

## 4. 装到手机

直接装 APK 即可，**网络部分不需要任何配置**。

- 包名 `com.qisato.hiwara`，versionCode 8 / versionName 0.3.7，minSdk 24，targetSdk 36，application-label `Hiwara`
- 架构：当前 `release\` 里的包只含 `arm64-v8a`（末次用 `-Target aarch64 -SkipFrontend` 重打，文件名仍沿用脚本的 `_universal.apk` 命名）；不带 `-Target` 重打才是 `arm64-v8a` + `armeabi-v7a` 双架构。
- 首次进 App 时 `main.ts` 会调 `local_proxy_port` 拿转发端口，之后 `proxiedStream()` 拼出的播放地址形如 `http://127.0.0.1:18766/stream?url=https%3A%2F%2F…&site=www.iwara.tv`

**唯一需要手动做的一步：给「所有文件访问权限」。** 想缓存视频就要它——默认下载目录 `Movies/iwara` 在 Android 11+ 属于 scoped storage，没有这个权限连一个字节都写不进去。两条路都行：

- 设置页 → 下载设置 → 点「存储权限」那一行（不可写时会标红），跳到系统设置页打开；
- 或者直接在系统「设置 → 应用 → Hiwara → 权限」里找「所有文件访问权限」。

没授权也不会崩：点缓存时会提示「存储目录不可写」并跳过去，不会白下半天再失败。

想自检转发服务是否起来，可以在 App 里播放任意视频；如果画面出不来但列表正常，看是否所有候选边缘都失败了（错误提示会把状态码带出来）。缓存过的视频会优先读本地，日志里能看到 `[local] 命中本地缓存：<路径>`。

---

## 5. 已知限制

- **GitHub 快照会滞后**。Actions 每小时跑一轮，所以最坏情况下一小时前的地址。若期间某台边缘换了 IP，会先命中旧地址、失败、再由 DoT 补上（缓存 10 分钟过期）。不是致命问题，但可能表现为「首次播放慢一拍」。
- **快照依赖 GitHub**。三个镜像全不通时（网络很差或被干扰），快照拉不到，就全部走 DoT —— 功能不丢，只是慢几秒。Actions 那边若上游改了视频清单结构，采集会失败并让 job 变红（宁可失败也不发布空数据）。
- **DoT 本身会偶发抽风**。实测 20 次连查 20 次成功，但也遇到过一次整轮 `1.1.1.1:853` 全部超时、几分钟后自己恢复。此时会退回种子表（能撑住 API 与部分 CDN），不会崩溃，具体表现为日志里出现 `[dns] … 的 DoT 查询失败：…，改用兜底`。
- **种子 IP 只是兜底，而且已经过期**。`SEED_*` 里那 7 个是早期实测值，现在 `5.61.209.181` 连 443 都不通。它们只在前两步（快照 + DoT + 邻居）都空时才用，别再指望它们单独把画面救回来。
- **同 /24 邻居只能补最近下线的边缘**。跨段、跨机房换供应商时救不了——那时就只能靠 DoT。
- **没做 ECH**。site-bridge 的 Python 版（`iwara/client.py`）走 curl_cffi 还有 ECH 相关参数，这里不需要。
- **本地转发服务没有鉴权**。绑的是 `127.0.0.1`，只允许 iwara 域，但同机其它 App 理论上能借它取 iwara 资源。个人使用可以接受。
- **未在真机验证混合内容**。Tauri 2 Android 的 WebView 页面在 `http://tauri.localhost`（`dangerous_use_http_scheme` 默认 false），与 `http://127.0.0.1:18766` 同 scheme，理论上不会被混合内容拦；已确认 `usesCleartextTraffic=true` 在 APK 里生效。
- `src/core/api/base.ts` 的 `getSendRequest` / `postSendRequest` / `deleteRequest` 是上游的死代码（全仓库零调用），没有清理。
- 原项目自带的 `package_app_android.ps1` 用 `--split-per-abi`，与本目录的 `build_android.ps1` 不同（后者默认 universal）。
- **快照仓库只发布 DNS 快照，不代理任何流量**。它不含视频、不含 token、不含任何使用者信息 —— 只是「主机名 → 地址」的公开映射。
- **完整性与批量移动都依赖数据库里的 `file_path` / `file_size`**。早期版本用 `INSERT OR REPLACE` 把这两列清空过，那段时间下载的文件可能缺记录；「扫描磁盘」正是为这种情况准备的（它能找出库里没有的孤儿文件）。扫描只认视频扩展名，别的文件不会被列出来。
- **完整性只比大小，不做哈希**。能查出截断与空文件，查不出「大小相同但内容损坏」—— 后者概率低，代价却是不管多大的文件都要全量读一遍，取舍不划算。
- **`MANAGE_EXTERNAL_STORAGE` 是「所有文件访问权限」**。上架 Google Play 需要说明理由，个人侧载无所谓。Android 11+ 必须用户手动在系统设置页打开，App 只能跳过去，不能代开。
- **本地播放走 `/local` 转发，不是 `file://`**。所以即使文件在本地，拖动进度条也仍然是 HTTP Range —— 好处是逻辑统一，代价是读取速度受这个手写服务限制（256 KB 缓冲，实测够用）。
- **`offlineCache.vue` 的工具栏是新增的**，原版的列表、状态、按钮位置都没动；多选模式下点列表项只勾选，不触发播放/重试。

---

## 6. 上游更新怎么跟

2026-11-04 版的改动记录在 `hiwara-upstream.patch`（相对上游 **v0.3.7**，43 个文件，+6373 / −280）；此后的新增与改动见 `doc/TASKS.md`，补丁尚未回灌重生成。

### 6.1 日常跟版（一条命令）

```powershell
cd ..                   # 回到仓库根
python hiwara\sync_upstream.py              # 只看本地与上游差几版
python hiwara\sync_upstream.py --list       # 列出上游最近的发布
python hiwara\sync_upstream.py --dry-run    # 下载 + 试打补丁，不动 hiwara/
python hiwara\sync_upstream.py --apply      # 补丁干净就真的同步进来
```

`sync_upstream.py` 干的事：问 GitHub 要最新 tag → 下 codeload 源码 zip（缓存在
`_scratch/sync/downloads/`）→ 解到 `_scratch/sync/hiwara-<tag>/` → 在那里 `git init`
并 `git apply --3way` 打我们的补丁 → 干净才覆盖进 `hiwara/`。

覆盖是**加法**：只写「上游 + 补丁」里存在的文件，所以 `node_modules/`、
`src-tauri/target/`、`release/`、签名私钥、`sync_upstream.py` 自己都不会被动。

补丁打不干净时它**什么也不写**，只列出需要人合的文件，并把带冲突标记的树留在
`_scratch/sync/hiwara-<tag>/`。手工合完拷回去，再跑一次 `.\make_patch.ps1` 让补丁重新对齐。

同步完还要做两件事：

```powershell
npm install --ignore-scripts   # 只在依赖有变化时需要
.\make_patch.ps1               # 补丁与工作副本重新对齐（会自动校验）
.\build_android.ps1            # 重打 APK
```

### 6.1.1 手工方案（脚本不适用时）

```powershell
# 1. 新版源码解压到 _scratch\hiwara-pristine（覆盖旧的干净副本）
# 2. 在工作副本上试打旧补丁，冲突就地解决
git init; git config core.autocrlf false; git add -A; git commit -m base
git apply --whitespace=nowarn .\hiwara-upstream.patch   # 冲突手工合并
# 3. 合并完重新生成补丁（脚本会自动校验能否逐字节还原）
.\make_patch.ps1
```

`make_patch.ps1` 干的事：临时 git 仓库里先提交上游基线，再把工作副本覆盖上去，`git diff --cached --binary` 出补丁，最后在另一个干净副本上 `git apply` 并逐文件比 MD5。**它会把文本文件的行尾统一归一到 LF**——这是最容易出岔子的地方，见下。

### 6.2 三处冲突概率最高

| 文件 | 上游为什么可能变 |
|---|---|
| `src/core/api/{auth,forum,image,user,video}.ts` | 加新接口 = 新增 `` `${API_URL}/…` `` 行。冲突时把它改成 `` `${apiBase()}/…` `` 即可 |
| `src-tauri/src/network.rs` | 上游调请求头/解压逻辑 |
| `src-tauri/src/lib.rs` | 上游加下载队列相关命令 |

新增文件（`resolver.rs` / `proxy.rs` / `stream_proxy.rs` / `endpoint.ts` / `sync_upstream.py`）不会冲突，除非上游同名。

### 6.3 行尾是最大的坑

上游仓库是 **LF**。Windows 上编辑过的文件很容易变 CRLF，一旦发生：

- diff 里会混进成百上千行「只有行尾不同」的噪音（早期有过 `lib.rs` 1103 行、`network.rs` 576 行的假 diff）
- 补丁应用端如果没关 autocrlf，校验会对不上

所以两侧都要 `git config core.autocrlf false`，`make_patch.ps1` 与 `sync_upstream.py` 都会主动归一。

> 已实测（2026-11-04）：43 个改动文件在干净上游 v0.3.7 上 `git apply` 后**逐字节等于当时的工作副本**；
> `sync_upstream.py --apply` 重跑一次后工作副本**逐字节不变**（幂等）。
>
> 此后工作副本已继续演进（见 `doc/TASKS.md`），补丁未重生成，上面两条结论仅对 2026-11-04 那一版成立。

---

## 7. 回滚

- **整个目录**：`python hiwara\sync_upstream.py --apply` 会从上游重新铺一遍（补丁干净时最省事）；或者重新解压 `_scratch\hiwara-main.zip`。
- **只想退回某个文件**：`_scratch\hiwara-pristine\` 是上游 v0.3.7 原样副本，直接拷回来。
- **只想关掉本地转发**：删掉 `src-tauri/src/stream_proxy.rs` + `lib.rs` 里三处引用（`mod stream_proxy;`、`local_proxy_port` 命令、`.setup()` 里的 spawn），前端 `proxiedStream()` 就会因端口为 0 退回直连——但那样在污染 DNS 下播不了。
- **想完整恢复原版网络层**：`git apply -R hiwara-upstream.patch`。

---

## 8. 与 site-bridge 的关系

**这一版不再依赖 site-bridge 的 Python 服务。** 早期方案是让 APK 反向代理到电脑上跑的 `iwara/run.py`，用户否掉了（「我要只需要安装该软件，软件内支持直连」）。

site-bridge 侧早期的反向代理路由文件 `iwara/routes/proxy.py` 与本改版无关，是当时那版方案的产物（该文件现已不在仓库中）；视频字节代转现在由 `iwara/routes/videos.py` 的 `/api/iwara/stream` 与 `/api/iwara/image` 提供。
