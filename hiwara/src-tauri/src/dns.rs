//! 用 DoT（DNS over TLS）查出 iwara 主机的**真实**地址。
//!
//! ## 为什么要自己查 DNS
//!
//! 本机（以及大量国内线路）对 `*.iwara.tv` 的 DNS 是被污染的，普通解析给的是别人的地址：
//! `files.iwara.tv` → `157.240.18.18`（Facebook 段）、`i.iwara.tv` → `128.242.240.253`、
//! `hime.iwara.tv` → `45.77.186.255`。连上去必然超时。
//!
//! 视频 CDN 更麻烦：iwara 有一大堆花名主机（`naja` / `bailu` / `yukong` / `welt` /
//! `bronya` / `firefly` / `jade` / `himeko` / `clara` / `lumi` …），**每台的地址都不一样**，
//! 而且这些地址本身会漂移。所以「写死一张种子 IP 表」注定覆盖不全 —— 之前硬编码的
//! 7 个 IP 里就有好几个已经失效（`5.61.209.181` 现在连 443 都不通了）。
//!
//! ## 为什么是 DoT 而不是 DoH
//!
//! 实测（同一台机器、同一时段）：
//!   * DoH `https://cloudflare-dns.com/dns-query` → `Connection was reset`
//!   * DoH `https://dns.google/resolve` → 超时
//!   * DoH `https://1.1.1.1/dns-query`（裸 IP）→ 超时
//!   * 明文 TCP 53 → 被 RST（`WinError 10054`）
//!   * UDP 53 → 被劫持（返回 Facebook / Twitter 段的假地址）
//!   * **DoT `1.1.1.1:853` → 正常，返回真实地址**（本轮实测 20/20 成功）
//!
//! 也就是说这条线路上只有 DoT 没被拦。注意 `223.5.5.5:853` 虽然端口通，但返回的
//! 同样是污染答案，所以服务器列表里只放 Cloudflare 的两台。
//!
//! ## 一个容易踩的点：SNI 必须用 IP 字面量
//!
//! 实测 `sni=one.one.one.one` 或 `sni=cloudflare-dns.com` 都会被 RST / 超时，
//! 只有 `ServerName::IpAddress("1.1.1.1")` 能过，而且**证书校验是通的**（Cloudflare
//! 的证书带 IP SAN，rustls + webpki-roots 直接验得过）。所以这里不做任何
//! 「跳过证书校验」的妥协。
//!
//! ## 失败时的行为
//!
//! `resolve()` 失败**不是致命错误**：调用方（`resolver.rs`）会退回内置种子表。
//! 也就是说 DoT 是「优先走更可信的路径」，而不是「唯一路径」—— 这样在 DoT 也被
//! 临时干扰的时段（实测偶发超时）App 仍然能用。

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// DoT 服务器。只放实测能拿到干净答案的两台（同属 Cloudflare，1.0.0.1 作兜底）。
///
/// 不要加 `223.5.5.5` 之类：那些端口虽然通，但返回的是污染答案，比查不到更糟 ——
/// 查不到还能退回种子表，查错了会把请求钉到 Facebook 的机器上。
const DOT_SERVERS: &[&str] = &["1.1.1.1", "1.0.0.1"];

const DOT_PORT: u16 = 853;

/// 单次查询的整体超时（连 TCP + TLS 握手 + 收发各一步，都受这个总预算约束）。
const QUERY_TIMEOUT: Duration = Duration::from_secs(4);

/// 解析结果缓存时长。iwara 的边缘地址变化不频繁，10 分钟是个稳妥值：
/// 既能避免每条视频请求都查一次 DNS，又不至于地址漂移后长时间用错。
const CACHE_TTL: Duration = Duration::from_secs(600);

/// `(主机名, (地址表, 写入时刻))`
type Cache = HashMap<String, (Vec<IpAddr>, Instant)>;

static CACHE: OnceLock<Mutex<Cache>> = OnceLock::new();

fn cache() -> &'static Mutex<Cache> {
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

static TLS: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();

fn tls_config() -> Arc<rustls::ClientConfig> {
    TLS.get_or_init(|| {
        let mut roots = rustls::RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        Arc::new(
            rustls::ClientConfig::builder()
                .with_root_certificates(roots)
                .with_no_client_auth(),
        )
    })
    .clone()
}

/// 取缓存的解析结果（过期即视为没有）。
pub fn cached(host: &str) -> Option<Vec<IpAddr>> {
    let key = host.to_ascii_lowercase();
    let guard = cache().lock().ok()?;
    let (ips, at) = guard.get(&key)?;
    if at.elapsed() > CACHE_TTL {
        return None;
    }
    if ips.is_empty() {
        return None;
    }
    Some(ips.clone())
}

fn store(host: &str, ips: &[IpAddr]) {
    if let Ok(mut guard) = cache().lock() {
        guard.insert(host.to_ascii_lowercase(), (ips.to_vec(), Instant::now()));
    }
}

/// 用外部来源（离线快照）预填缓存。
///
/// 给 `snapshot.rs` 用：GitHub Actions 每小时发布一份「花名主机 → 地址」的
/// 快照，灌进缓存后这些主机就不用再各查一次 DoT（一次播放涉及好几台，逐台
/// 现查要等好几秒）。
///
/// **不覆盖已有条目**：如果这次运行已经通过 DoT 查到了，那是更实时的答案。
pub fn seed(host: &str, ips: &[IpAddr]) {
    if ips.is_empty() {
        return;
    }
    let key = host.to_ascii_lowercase();
    if let Ok(mut guard) = cache().lock() {
        let fresh = guard
            .get(&key)
            .map(|(_, at)| at.elapsed() <= CACHE_TTL)
            .unwrap_or(false);
        if !fresh {
            guard.insert(key, (ips.to_vec(), Instant::now()));
        }
    }
}

/// 清空整个缓存。
///
/// 给「重新加载」用 —— 那时我们不知道是清单里的哪台主机废了（一次播放涉及
/// filesq + 好几台 CDN 花名），全清最省事且没有副作用。
pub fn flush() {
    if let Ok(mut guard) = cache().lock() {
        guard.clear();
    }
}

/// 查一个主机名的 A 记录。优先缓存，失败时按顺序换 DoT 服务器。
pub async fn resolve(host: &str) -> Result<Vec<IpAddr>, String> {
    let key = host.to_ascii_lowercase();
    if let Some(ips) = cached(&key) {
        return Ok(ips);
    }

    let mut last = String::from("没有可用的 DoT 服务器");
    for server in DOT_SERVERS {
        match query_server(server, &key).await {
            Ok(ips) if !ips.is_empty() => {
                store(&key, &ips);
                return Ok(ips);
            }
            Ok(_) => last = format!("{server} 返回空结果"),
            Err(e) => last = e,
        }
    }
    Err(last)
}

/// 同 /24 网段里的邻近地址（先自身，再上下交替）。
///
/// 用途：iwara 的边缘会把同一个花名散在相邻地址上，而 DoT 给的地址可能刚好是
/// 那台已经下线/被墙的。实测 `bailu.iwara.tv` 的 DoT 给了 `62.210.95.208`（不通），
/// 而同段的 `.211` 是活的、能出 206。所以「解析结果连不上」时值得顺手试几个邻居。
///
/// `span` 是单侧探测个数，`4` 就是最多试 9 个地址。
pub fn neighbors(ip: IpAddr, span: u8) -> Vec<IpAddr> {
    let IpAddr::V4(v4) = ip else {
        // IPv6 不做邻段猜测：地址空间太大，猜中概率可以忽略。
        return Vec::new();
    };
    let octets = v4.octets();
    let base = Ipv4Addr::new(octets[0], octets[1], octets[2], 0);
    let last = octets[3] as i32;

    let mut out = Vec::new();
    for step in 1..=span as i32 {
        for candidate in [last + step, last - step] {
            if candidate > 0 && candidate < 255 {
                out.push(IpAddr::V4(Ipv4Addr::from(
                    u32::from(base) + candidate as u32,
                )));
            }
        }
    }
    out
}

/// 真正发一次 DoT 查询。
async fn query_server(server: &str, host: &str) -> Result<Vec<IpAddr>, String> {
    let ip: IpAddr = server
        .parse()
        .map_err(|_| format!("DoT 服务器地址无效：{server}"))?;

    let tcp = tokio::time::timeout(
        QUERY_TIMEOUT,
        tokio::net::TcpStream::connect(SocketAddr::new(ip, DOT_PORT)),
    )
    .await
    .map_err(|_| format!("连 {server}:{DOT_PORT} 超时"))?
    .map_err(|e| format!("连 {server}:{DOT_PORT} 失败：{e}"))?;
    let _ = tcp.set_nodelay(true);

    let connector = tokio_rustls::TlsConnector::from(tls_config());
    // SNI 用 IP 字面量 —— 换成域名会被拦（见模块文档）。
    let name = rustls_pki_types::ServerName::IpAddress(ip.into());
    let mut tls = tokio::time::timeout(QUERY_TIMEOUT, connector.connect(name, tcp))
        .await
        .map_err(|_| format!("{server} TLS 握手超时"))?
        .map_err(|e| format!("{server} TLS 握手失败：{e}"))?;

    let query = build_query(host, next_id());
    let mut framed = Vec::with_capacity(query.len() + 2);
    framed.extend_from_slice(&(query.len() as u16).to_be_bytes());
    framed.extend_from_slice(&query);

    tokio::time::timeout(QUERY_TIMEOUT, async {
        tls.write_all(&framed).await?;
        tls.flush().await?;

        let mut length = [0u8; 2];
        tls.read_exact(&mut length).await?;
        let size = u16::from_be_bytes(length) as usize;
        // 一个 A 查询的响应不该这么大，防一下异常对端。
        if size == 0 || size > 4096 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "响应长度异常",
            ));
        }
        let mut body = vec![0u8; size];
        tls.read_exact(&mut body).await?;
        Ok::<Vec<u8>, std::io::Error>(body)
    })
    .await
    .map_err(|_| format!("{server} 读写超时"))?
    .map_err(|e| format!("{server} 读写失败：{e}"))
    .and_then(|body| {
        let (rcode, ips) = parse_response(&body);
        if rcode != 0 {
            return Err(format!("{server} 返回 rcode={rcode}"));
        }
        if ips.is_empty() {
            return Err(format!("{server} 没有 A 记录"));
        }
        Ok(ips)
    })
}

/// 事务 ID：不引额外随机数依赖，用时间戳低位 + 一个原子计数。
fn next_id() -> u16 {
    use std::sync::atomic::{AtomicU16, Ordering};
    static COUNTER: AtomicU16 = AtomicU16::new(0x3c00);

    let tick = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.subsec_nanos() as u16)
        .unwrap_or(0);
    COUNTER.fetch_add(1, Ordering::Relaxed) ^ tick
}

fn build_query(host: &str, id: u16) -> Vec<u8> {
    let mut q = Vec::with_capacity(32 + host.len());
    q.extend_from_slice(&id.to_be_bytes());
    q.extend_from_slice(&0x0100u16.to_be_bytes()); // 标准查询，期望递归
    q.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    q.extend_from_slice(&0u16.to_be_bytes()); // ANCOUNT
    q.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT
    q.extend_from_slice(&0u16.to_be_bytes()); // ARCOUNT

    for part in host.split('.') {
        q.push(part.len() as u8);
        q.extend_from_slice(part.as_bytes());
    }
    q.push(0);

    q.extend_from_slice(&1u16.to_be_bytes()); // QTYPE = A
    q.extend_from_slice(&1u16.to_be_bytes()); // QCLASS = IN
    q
}

/// 解析响应，只取 A 记录（CNAME 会自然被跳过，因为只看 TYPE=1 的那几条）。
fn parse_response(data: &[u8]) -> (u8, Vec<IpAddr>) {
    if data.len() < 12 {
        return (255, Vec::new());
    }
    let flags = u16::from_be_bytes([data[2], data[3]]);
    let rcode = (flags & 0x000f) as u8;
    let qdcount = u16::from_be_bytes([data[4], data[5]]) as usize;
    let ancount = u16::from_be_bytes([data[6], data[7]]) as usize;

    let mut offset = 12usize;
    for _ in 0..qdcount {
        let (_, next) = read_name(data, offset);
        offset = next + 4; // QTYPE + QCLASS
        if offset > data.len() {
            return (rcode, Vec::new());
        }
    }

    let mut ips = Vec::new();
    for _ in 0..ancount {
        let (_, next) = read_name(data, offset);
        offset = next;
        if offset + 10 > data.len() {
            break;
        }
        let rtype = u16::from_be_bytes([data[offset], data[offset + 1]]);
        let rdlength = u16::from_be_bytes([data[offset + 8], data[offset + 9]]) as usize;
        offset += 10;
        if offset + rdlength > data.len() {
            break;
        }
        if rtype == 1 && rdlength == 4 {
            ips.push(IpAddr::V4(Ipv4Addr::new(
                data[offset],
                data[offset + 1],
                data[offset + 2],
                data[offset + 3],
            )));
        }
        offset += rdlength;
    }
    (rcode, ips)
}

/// 读域名。处理 DNS 的压缩指针（0xC0），返回 `(名字, 下一个字段的偏移)`。
fn read_name(data: &[u8], mut offset: usize) -> (String, usize) {
    let mut parts: Vec<String> = Vec::new();
    let mut jumped = false;
    let mut resume = offset;

    // 压缩指针理论上可以连环指向，加个上限防止畸形报文造成死循环。
    for _ in 0..64 {
        let Some(&len) = data.get(offset) else {
            return (parts.join("."), offset);
        };
        if len == 0 {
            offset += 1;
            break;
        }
        if len & 0xc0 == 0xc0 {
            let Some(&low) = data.get(offset + 1) else {
                return (parts.join("."), offset);
            };
            if !jumped {
                resume = offset + 2;
            }
            jumped = true;
            offset = (((len & 0x3f) as usize) << 8) | low as usize;
            continue;
        }
        offset += 1;
        let end = offset + len as usize;
        let Some(chunk) = data.get(offset..end) else {
            return (parts.join("."), offset);
        };
        parts.push(String::from_utf8_lossy(chunk).to_string());
        offset = end;
    }

    (parts.join("."), if jumped { resume } else { offset })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn query_roundtrip_shape() {
        let q = build_query("jade.iwara.tv", 0x1234);
        assert_eq!(&q[0..2], &0x1234u16.to_be_bytes());
        assert_eq!(&q[4..6], &1u16.to_be_bytes()); // QDCOUNT
        // 末尾是 QTYPE=1, QCLASS=1
        assert_eq!(&q[q.len() - 4..], &[0, 1, 0, 1]);
    }

    #[test]
    fn neighbors_stay_in_subnet() {
        let ip: IpAddr = "62.210.95.208".parse().unwrap();
        let found = neighbors(ip, 2);
        assert_eq!(found.len(), 4);
        assert!(found
            .iter()
            .all(|c| c.to_string().starts_with("62.210.95.")));
        assert!(!found.contains(&ip)); // 自身不在里面
    }

    #[test]
    fn neighbors_skip_ipv6() {
        let ip: IpAddr = "2606:4700::1".parse().unwrap();
        assert!(neighbors(ip, 4).is_empty());
    }
}
