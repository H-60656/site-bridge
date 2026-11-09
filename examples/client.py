"""Site Bridge 的 Python 调用示例（同步 httpx 客户端 + 一个命令行 demo）。

分两层，边界跟代码里那条边界是**同一条**：

* ``SiteBridge`` —— 只用**框架自带**的东西：``GET /api/health``、``GET /openapi.json``
  （路由清单）、以及一个裸的 ``get`` / ``post``。这四样任何一站都有，所以拿它
  打哪个接口项目都成立。
* ``PixivBridge`` —— pixiv 站专有的部分：``/api/auth/status``、``/api/illust/...``、
  ``/api/ranking``、``/api/search/illust``、``/api/user/...``、``/api/next``、``/img``。

其余四站（iwara / asmr_one / ehviewer / github）的路由都是 ``/api/<前缀>/...``，
没有专属客户端方法，直接 ``SiteBridge().get("/api/iwara/videos")`` 这样打即可；
完整清单见根目录 README 的「接口清单」，或者让程序自己列：``--list-routes``。

用法::

    python examples/client.py                  # 默认 http://127.0.0.1:8765，跑 pixiv demo
    python examples/client.py --base http://127.0.0.1:8766
    python examples/client.py --list-routes    # 只打 /openapi.json，看这一站有哪些接口
"""

import argparse
from urllib.parse import quote

import httpx

DEFAULT_BASE = "http://127.0.0.1:8765"


class SiteBridge:
    """任意一个接口项目的客户端：只覆盖框架自带的路由。"""

    def __init__(self, base=DEFAULT_BASE, timeout=30.0):
        self._client = httpx.Client(base_url=base, timeout=timeout)

    # -- 通用 ---------------------------------------------------------------
    def get(self, path, **params):
        """GET 一个接口，返回解析后的 JSON（``None`` 值的参数会被丢掉）。"""
        query = {k: v for k, v in params.items() if v is not None}
        resp = self._client.get(path, params=query)
        resp.raise_for_status()
        return resp.json()

    def post(self, path, json=None):
        resp = self._client.post(path, json=json or {})
        resp.raise_for_status()
        return resp.json()

    def health(self):
        """框架自带的健康检查：``{"ok": true}``（任何一站都一样）。"""
        return self.get("/api/health")

    def routes(self):
        """这一站暴露了哪些路由（读 ``/openapi.json``，不需要凭据、不碰上游）。"""
        return sorted(self.get("/openapi.json").get("paths", {}))


class PixivBridge(SiteBridge):
    """pixiv 站专有的那几个接口（含图片代理与 URL 游标翻页）。"""

    def auth_status(self):
        return self.get("/api/auth/status")

    def illust(self, illust_id):
        return self.get(f"/api/illust/{illust_id}")

    def ranking(self, mode="day", date=None, next_url=None):
        return self.get("/api/ranking", mode=mode, date=date, next_url=next_url)

    def search_illust(self, word, **kwargs):
        return self.get("/api/search/illust", word=word, **kwargs)

    def user(self, user_id):
        return self.get(f"/api/user/{user_id}")

    def user_illusts(self, user_id, type="illust", next_url=None):
        return self.get(
            f"/api/user/{user_id}/illusts", type=type, next_url=next_url
        )

    def next(self, next_url):
        """翻页：把上一页返回的 ``next_url`` 原样交回去。"""
        return self.get("/api/next", url=next_url)

    def image_url(self, path_or_url):
        """图片代理地址：传上游绝对 URL 或上游的相对路径都行。"""
        base = str(self._client.base_url).rstrip("/")
        if path_or_url.startswith("http"):
            return f"{base}/img?url={quote(path_or_url, safe='')}"
        return f"{base}/img/{path_or_url.lstrip('/')}"


def demo(base):
    """pixiv 站的完整 demo：认证状态 → 日榜前三 → 翻一页。"""
    client = PixivBridge(base)
    print(f"认证状态: {client.auth_status()}")
    ranking = client.ranking("day")
    for item in ranking.get("illusts", [])[:3]:
        print(f"- {item['title']} by {item['user']['name']} (id={item['id']})")
    if ranking.get("next_url"):
        page2 = client.next(ranking["next_url"])
        print(f"下一页: {len(page2.get('illusts', []))} 条")


def main():
    parser = argparse.ArgumentParser(
        description="Site Bridge Python 客户端示例（默认演示 pixiv 站）"
    )
    parser.add_argument("--base", default=DEFAULT_BASE, help="接口地址")
    parser.add_argument(
        "--list-routes",
        action="store_true",
        help="只列出这一站的路由（哪站都能用，不碰任何内容接口）",
    )
    args = parser.parse_args()

    if args.list_routes:
        for path in SiteBridge(args.base).routes():
            print(path)
        return

    demo(args.base)


if __name__ == "__main__":
    main()
