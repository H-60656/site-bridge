#!/usr/bin/env bash
# Site Bridge 的 curl 示例。
#
#   前两段与站点无关（健康检查、路由清单），哪一站都能跑：
#     BASE=http://127.0.0.1:8766 ./examples/curl.sh
#
#   后面按站点分段，靠 SITE 环境变量挑一段（默认 pixiv）：
#     SITE=iwara ./examples/curl.sh
#     SITE=github ./examples/curl.sh
#
# 为什么要分段：五个接口项目共用 8765、同一时刻只起一个，而且每站自己的认证
# 路由和参数都不一样（pixiv 是 /api/auth/status，其余四站是 /api/<前缀>/auth）。
set -euo pipefail

BASE="${BASE:-${SITE_BRIDGE_URL:-http://127.0.0.1:8765}}"
SITE="${SITE:-pixiv}"

echo "== 健康检查（框架自带，任何一站都一样） =="
curl -s "$BASE/api/health"
echo

echo "== 这一站有哪些路由（读 /openapi.json，不需要凭据、不碰上游） =="
curl -s "$BASE/openapi.json" \
  | python -c 'import json,sys; print("\n".join(sorted(json.load(sys.stdin)["paths"])))'
echo

case "$SITE" in
  pixiv)
    echo "== [pixiv] 认证状态 =="
    curl -s "$BASE/api/auth/status"
    echo

    echo "== [pixiv] 插画详情（替换 ILLUST_ID） =="
    curl -s "$BASE/api/illust/${ILLUST_ID:-12345678}"
    echo

    echo "== [pixiv] 日榜排行 =="
    curl -s "$BASE/api/ranking?mode=day"
    echo

    echo "== [pixiv] 搜索插画（中文词自动 URL 编码） =="
    curl -s -G "$BASE/api/search/illust" \
      --data-urlencode "word=初音ミク" \
      --data-urlencode "sort=popular_desc"
    echo

    echo "== [pixiv] 用户作品 =="
    curl -s "$BASE/api/user/${USER_ID:-11}/illusts?type=illust"
    echo

    echo "== [pixiv] 翻页：把上一响应里的 next_url 传给 /api/next（只有 pixiv 有它） =="
    curl -s -G "$BASE/api/next" \
      --data-urlencode "url=https://app-api.pixiv.net/v1/illust/ranking?mode=day&offset=30&filter=for_android"
    echo

    echo "== [pixiv] 图片代理（绕过 i.pximg.net 防盗链） =="
    curl -s -o sample.jpg -w "http_code=%{http_code} size=%{size_download}\n" \
      "$BASE/img?url=https://i.pximg.net/c/250x250_80_a2/img-master/img/2023/01/01/00/00/00/11122333_p0_master1200.jpg"
    ;;
  iwara)
    echo "== [iwara] 认证状态 / 视频列表 / 搜索 / 视频详情 =="
    curl -s "$BASE/api/iwara/auth";                       echo
    curl -s "$BASE/api/iwara/videos?page=0&limit=5";      echo
    curl -s -G "$BASE/api/iwara/search" \
      --data-urlencode "query=初音ミク" --data-urlencode "page=0"; echo
    curl -s "$BASE/api/iwara/video/${VIDEO_ID:-abc123}";  echo
    ;;
  asmr_one)
    echo "== [asmr_one] 认证状态 / 作品列表 / 搜索 / 音轨树 =="
    curl -s "$BASE/api/asmr/auth";                              echo
    curl -s "$BASE/api/asmr/works?page=1";                      echo
    curl -s -G "$BASE/api/asmr/search" \
      --data-urlencode "query=睡眠" --data-urlencode "page=1";  echo
    curl -s "$BASE/api/asmr/tracks/${WORK_ID:-RJ000000}";       echo
    ;;
  ehviewer)
    echo "== [ehviewer] 登录状态 / 画廊列表（光标翻页）/ 搜索 =="
    curl -s "$BASE/api/eh/auth";                            echo
    curl -s "$BASE/api/eh/list?cursor=";                    echo
    curl -s -G "$BASE/api/eh/search" \
      --data-urlencode "query=touhou" --data-urlencode "cursor="; echo
    ;;
  github)
    echo "== [github] 认证状态 / 仓库 / README / 配额 =="
    curl -s "$BASE/api/github/auth";                          echo
    curl -s "$BASE/api/github/repo/encode/httpx";             echo
    curl -s "$BASE/api/github/readme/${OWNER:-encode}/${REPO:-httpx}"; echo
    curl -s "$BASE/api/github/rate_limit";                    echo
    ;;
  *)
    echo "未知 SITE=$SITE（可选：pixiv / iwara / asmr_one / ehviewer / github）" >&2
    exit 1
    ;;
esac
