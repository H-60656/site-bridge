"""三档探测：决定一个候选 IP **能不能用**。

档位不是按耗时分的，是按「墙在哪里」分的。三档各自能抓住的失败方式不同，
少一档就会漏一类病人：

===========  ====================================  ===============================
档位          做法                                  专门抓住的失败
===========  ====================================  ===============================
T1           裸 TCP 连 443                         整段不通、IP 级 RST、超时
T2           带真实 SNI 的 TLS 握手                 TCP 通、握手被掐（按 SNI 封锁）
T3           极小的 HTTP 请求，只看响应头            网关拦截页、反代静态页
===========  ====================================  ===============================

三个函数签名统一为 ``(ip, host, timeout, port=443) -> (bool, elapsed_ms)``。
``port`` 只是给测试用的 —— 生产路径永远是 443，但要在回环上验「这个探测器真的能
分辨通与不通」，必须能指定端口。
"""

from __future__ import annotations

import asyncio
import ssl
import time

#: 消费方永远连 443（``CurlOpt.RESOLVE`` 钉的就是 ``host:443:ip``）。
DEFAULT_PORT = 443

#: T3 请求的第一行。用 ``HEAD`` 而不是 ``GET``：只关心响应头，不要正文。
HTTP_REQUEST = (
    "HEAD / HTTP/1.1\r\n"
    "Host: {host}\r\n"
    "User-Agent: dnsrank/0.1\r\n"
    "Connection: close\r\n"
    "\r\n"
)


def _now_ms():
    return int(time.monotonic() * 1000)


async def probe_tcp(ip, host, timeout=3.0, port=DEFAULT_PORT):
    """T1：裸 TCP 连 ``ip:443``。

    成功就是「这个地址上有个东西在听 443」。**具体是第几次重试失败不重要，重要的是
    没连上** —— 所以拒绝、超时、网络不可达一律 ``False``，不区分。

    返回 ``(是否连通, 耗时毫秒)``。
    """
    start = _now_ms()
    writer = None
    try:
        _reader, writer = await asyncio.wait_for(
            asyncio.open_connection(host=str(ip), port=int(port)), timeout=float(timeout)
        )
        return True, max(0, _now_ms() - start)
    except (asyncio.TimeoutError, TimeoutError):
        return False, max(0, _now_ms() - start)
    except OSError:
        # ConnectionRefusedError / ConnectionResetError / NetworkUnreachable 都在这里。
        return False, max(0, _now_ms() - start)
    except Exception:  # noqa: BLE001  探测失败不该把整轮排名拖崩
        return False, max(0, _now_ms() - start)
    finally:
        if writer is not None:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:  # noqa: BLE001
                pass


def tls_context():
    """T2/T3 用的 TLS 上下文：**刻意不校验证书**。

    这一档只问一个问题：加密通道能不能建起来。证书链可不可信是**另一件事**，它属于
    消费方的 libcurl（那里有自己的 CA 与主机名校验），不属于「这个 IP 通不通」。
    把证书校验塞进探测会误杀自签的边缘节点，而症状（某些本可用的 IP 莫名不可用）极难
    归因 —— ``hiwara/src-tauri/src/dns.rs`` 已经踩过一次：那里连 SNI 都得用 IP 字面量，
    Cloudflare 的证书恰好带 IP SAN 才对得上。判据必须为场景设计，不能默认从严。
    """
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    return context


async def _open_tls(ip, host, timeout, port):
    return await asyncio.wait_for(
        asyncio.open_connection(
            host=str(ip),
            port=int(port),
            ssl=tls_context(),
            server_hostname=str(host),
        ),
        timeout=float(timeout),
    )


async def probe_tls(ip, host, timeout=5.0, port=DEFAULT_PORT):
    """T2：带真实 SNI 的 TLS 握手（``server_hostname=host``），不校验证书。

    这一档抓的是「TCP 通、握手被掐」：连接能建起来，但客户端一报出目标域名，
    中间设备就发 RST。``e-hentai.org`` 那几个自解析出来的 Cloudflare IP 就是这个病 ——
    T1 全绿，实际一个都用不了。所以「有 T2 通过者时，只过 T1 的一律不得入选」是硬闸门。

    返回 ``(握手是否完成, 耗时毫秒)``。
    """
    start = _now_ms()
    writer = None
    try:
        _reader, writer = await _open_tls(ip, host, timeout, port)
        return True, max(0, _now_ms() - start)
    except (asyncio.TimeoutError, TimeoutError, ssl.SSLError, OSError):
        return False, max(0, _now_ms() - start)
    except Exception:  # noqa: BLE001
        return False, max(0, _now_ms() - start)
    finally:
        if writer is not None:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:  # noqa: BLE001
                pass


async def probe_http(ip, host, timeout=5.0, port=DEFAULT_PORT):
    """T3：在 T2 的通道上发一个极小的请求，**只看响应头**。

    任何状态码都算通过 —— 包括 ``403`` / ``404`` / ``503``。能回一句 HTTP 状态行，
    就说明对面是个真服务，而不是一层只会返回拦截页的网关。把 4xx/5xx 当失败，
    等于要求每个域名的根路径都必须健康，那跟「这个 IP 能不能用」是两回事。

    返回 ``(是否拿到状态行, 耗时毫秒)``。
    """
    start = _now_ms()
    writer = None
    try:
        reader, writer = await _open_tls(ip, host, timeout, port)
        writer.write(HTTP_REQUEST.format(host=host).encode("ascii", "idna"))
        await writer.drain()
        line = await asyncio.wait_for(reader.readline(), timeout=float(timeout))
        return looks_like_status_line(line), max(0, _now_ms() - start)
    except (asyncio.TimeoutError, TimeoutError, ssl.SSLError, OSError):
        return False, max(0, _now_ms() - start)
    except Exception:  # noqa: BLE001
        return False, max(0, _now_ms() - start)
    finally:
        if writer is not None:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:  # noqa: BLE001
                pass


def looks_like_status_line(line):
    """``b"HTTP/1.1 403 Forbidden\\r\\n"`` → True。只看形状，不看状态码数值。"""
    if not line:
        return False
    text = line.decode("latin-1", "replace").strip()
    return text.upper().startswith("HTTP/")


class Prober:
    """三条探测的可替换集合。

    存在的理由是可测性：要验证「有 T2 通过者时 T1-only 不得入选」这条硬闸门，必须能在
    不碰真实网络的前提下决定每个 IP 各档过不过。生产路径用它自己，测试传别的进来。
    """

    async def tcp(self, ip, host, timeout, port=DEFAULT_PORT):
        return await probe_tcp(ip, host, timeout, port=port)

    async def tls(self, ip, host, timeout, port=DEFAULT_PORT):
        return await probe_tls(ip, host, timeout, port=port)

    async def http(self, ip, host, timeout, port=DEFAULT_PORT):
        return await probe_http(ip, host, timeout, port=port)


__all__ = [
    "DEFAULT_PORT",
    "HTTP_REQUEST",
    "Prober",
    "looks_like_status_line",
    "probe_http",
    "probe_tcp",
    "probe_tls",
    "tls_context",
]
