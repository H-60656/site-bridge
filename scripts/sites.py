#!/usr/bin/env python3
"""构建侧的站点注册表：三处工具共用同一份「有哪些项目」的事实。

**这个仓库的三层，这份文件是它的骨架**：

    方法层        ``DIRECT.md`` + ``docs/methods/*.md``     怎么判断、用什么手段
    验证载体      ``SITES`` 里的五个接口项目                  把方法写成能跑的代码 + 能回归的测试
    软件子项目    ``SOFTWARE_PROJECTS`` 里的条目              把验证过的方法落成给人用的软件

接口项目**不是**这个项目的最终形态，它只是方法的验证载体：每一层手段（DNS / IP /
TLS / 应用）都得先在一个能跑的站点里证明「这条路真能出数据」，否则下次链路一变，
分不清是方法失效还是自己记错。软件子项目才是方法的落点 —— 它们不 import 框架、
不挂路由、不进分享包，只消费方法。每一条 ``SiteInfo`` 都用 ``method_doc`` 指向自己
的方法卡，``check_boundary.py`` 会核对那张卡真的存在。

运行时的站点元数据在各自的 ``<site>/app.py`` 里（那里的 ``SITE`` 是框架认的契约），
但构建侧工具不该 import 站点模块 —— 那会连带拖上 ``curl_cffi`` 这类运行时依赖，
打包测试与边界检查就都得先装好整个运行环境才能跑。所以「有哪些接口项目、在哪个
目录、用哪个入口、比框架外壳多出哪些路由、哪个扩展挂在谁身上」这份清单放在这里：

    scripts/check_boundary.py       边界、布局与路由隔离检查
    scripts/make_share_packages.py  分享包内容
    tests/test_packaging.py         打包清单

新增一个接口项目 = 写 ``<site>/app.py`` + ``<site>/run.py`` + 一张方法卡，再在这里
补一条 ``SiteInfo``（新增扩展同理补 ``ExtensionInfo``）—— 上面三处工具就都跟上了。

另有 ``SOFTWARE_PROJECTS``：登记「软件子项目」（消费方法、自带上游与构建脚本、
不参与框架运行时的项目，例如 ``hiwara/``）。它与 ``SITES`` 刻意分开，见该段注释。
``SHARED_LIBRARIES`` 登记「共享库」（被多个项目复用、不属于框架的通用库，例如
``dnsrank/``；它不许 import 框架与站点，站点可以 import 它）。
``EXTERNAL_PROJECTS`` 登记「自己的 git 与远端的独立仓库」（本仓库不跟踪它），
``INFRA_DIRS`` + ``dir_owners()`` 兜住剩下的基础设施目录 —— 合起来让
``check_boundary.py`` 能断言「根目录里每个目录都有归属」，不会再有来路不明的目录。
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent

#: 框架包名（所有接口项目都依赖它，它不认识任何接口项目）。
FRAMEWORK_PACKAGE = "site_bridge"

#: 扩展机制约定的固定入口文件名（与 ``site_bridge/extensions.py`` 一致）。
EXTENSION_FILENAME = "extension.py"


@dataclass(frozen=True)
class SiteInfo:
    """一个接口项目（验证载体）。"""

    name: str                      # 站点名，与 ``<site>/app.py`` 里的 ``SITE.name`` 一致
    directory: str                 # 项目根下的目录名
    title: str                     # 人类可读的名字（与 ``SITE.title`` 一致）
    version: str = "1.0.0"
    extra_modules: tuple = ()      # 入口自举时要补装的顶层模块（编译包）
    requirements: str = ""         # 站点自己的依赖清单（相对项目根，空表示没有）
    files: tuple = ("run.py",)     # 站点目录下必须随包拷齐的文件
    token_script: str = ""         # 可选登录脚本（相对项目根，用于分享包说明）
    method_doc: str = ""           # 该方法卡（相对项目根；check_boundary 核对存在）

    @property
    def path(self) -> Path:
        return PROJECT_ROOT / self.directory

    @property
    def entry(self) -> str:
        """入口脚本相对项目根的路径（命令行与分享包说明都用它）。"""
        return f"{self.directory}/run.py"

    def command(self, windows: bool = False) -> str:
        """启动命令（分享包 README 里照抄这行）。"""
        separator = "\\" if windows else "/"
        return f"python {self.directory}{separator}run.py"


#: 接口项目 = 方法的**验证载体**：同级、互不挂载，各自只依赖框架包。
#:
#: 它们不是这个项目的最终形态。留在这里的意义是「方法有可运行的证据」：
#: 每条 ``method_doc`` 指向的卡片写清这一站的阻塞形态与四层手段，代码与单测
#: 保证那些结论今天仍然成立。真正要交付的是 ``SOFTWARE_PROJECTS`` 里的软件。
SITES = (
    SiteInfo(
        name="pixiv",
        directory="pixiv",
        title="Pixiv Bridge",
        token_script="pixiv/get_token.py",
        method_doc="docs/methods/pixiv.md",
    ),
    SiteInfo(
        name="iwara",
        directory="iwara",
        title="Iwara Bridge",
        # iwara 的传输层要 curl_cffi（Cloudflare 只认浏览器 TLS 指纹），
        # 它是编译包，不放进框架 REQUIRED，免得只跑 pixiv 的人也被要求装。
        extra_modules=("curl_cffi",),
        requirements="iwara/requirements.txt",
        files=("run.py", "requirements.txt"),
        token_script="iwara/get_token.py",
        method_doc="docs/methods/iwara.md",
    ),
    SiteInfo(
        name="asmr_one",
        directory="asmr_one",
        title="ASMR Bridge",
        # 与 iwara 同因：换边缘 IP（CURLOPT_RESOLVE）与叠 ECH 都要 libcurl，
        # 纯 httpx 做不到。asmr 没有自己的登录脚本（匿名就能浏览与播放）。
        extra_modules=("curl_cffi",),
        requirements="asmr_one/requirements.txt",
        files=("run.py", "requirements.txt"),
        method_doc="docs/methods/asmr_one.md",
    ),
    SiteInfo(
        name="ehviewer",
        directory="ehviewer",
        title="EHViewer Bridge",
        # 同样要 libcurl，而且**必须带 HTTP/3**：e-hentai.org 在本机是按 SNI
        # 字符串封锁的（本地 DNS 答案也被投毒），TCP+TLS 钉哪个 IP 都是 RST，
        # 只有 QUIC 能过。匿名可用，所以没有登录脚本。
        extra_modules=("curl_cffi",),
        requirements="ehviewer/requirements.txt",
        files=("run.py", "requirements.txt"),
        method_doc="docs/methods/ehviewer.md",
    ),
    SiteInfo(
        name="github",
        directory="github",
        title="GitHub Bridge",
        # 唯一一个**不需要**额外依赖的站点：api.github.com 在本机直连就通，
        # 既不要 curl_cffi（没有 Cloudflare 要骗），也不要 ECH / 借道 / HTTP/3。
        # httpx 已在根 requirements.txt 里，所以没有站点自己的清单，也没有
        # 登录脚本（token 是可选的，配了只是为了把 60 次/小时提到 5000）。
        method_doc="docs/methods/github.md",
    ),
)

SITES_BY_NAME = {site.name: site for site in SITES}

#: 分享包里「站点 → 额外要带的目录」：站点的专有资产（Pixiv 的 ECH 动态库等）。
SITE_ASSETS = {
    "pixiv": ("openssl-libs",),
    "iwara": (),
    "asmr_one": (),
    "ehviewer": (),
    "github": (),
}


@dataclass(frozen=True)
class ExtensionInfo:
    """一个扩展包（挂在某个接口项目上的附属目录）。"""

    name: str                          # 目录名，也是配置里 ``SITE_BRIDGE_EXTENSIONS`` 写的值
    host: str                          # 宿主站点名（``SITES_BY_NAME`` 的键）
    title: str = ""
    extra_paths: frozenset = frozenset()  # 挂上后比宿主多出来的路由路径

    @property
    def path(self) -> Path:
        return PROJECT_ROOT / self.name

    @property
    def entry(self) -> str:
        return f"{self.name}/{EXTENSION_FILENAME}"

    @property
    def host_site(self) -> SiteInfo:
        return SITES_BY_NAME[self.host]


#: 两个扩展包：只有路由，由宿主站点按配置挂载。
EXTENSIONS = (
    ExtensionInfo(
        name="novel",
        host="pixiv",
        title="小说阅读器",
        extra_paths=frozenset(
            {
                "/api/bookmarks",
                "/api/bookmarks/delete",
                "/api/config",
                "/api/downloads",
                "/api/downloads/clear",
                "/api/history",
                "/api/library",
                "/api/library/file",
                "/api/library/preview",
                # 阅读器页面：以前在 `/`，有了导航页之后让位到 `/novel`。
                "/novel",
            }
        ),
    ),
    ExtensionInfo(
        name="iwara_web",
        host="iwara",
        title="iwara 视频页面",
        extra_paths=frozenset(
            {
                # 视频页面。根地址 `/` 留给框架的导航页。
                "/iwara",
            }
        ),
    ),
)

EXTENSIONS_BY_NAME = {ext.name: ext for ext in EXTENSIONS}

#: 站点自己的接口（相对框架外壳多出来的部分），用于路由隔离检查。
IWARA_ROUTE_PATHS = frozenset(
    {
        "/api/iwara/auth",
        "/api/iwara/image",
        "/api/iwara/me",
        "/api/iwara/related/{video_id}",
        "/api/iwara/resolve/{video_id}",
        "/api/iwara/search",
        "/api/iwara/stream",
        "/api/iwara/thumbnail/{video_id}",
        "/api/iwara/video/{video_id}",
        "/api/iwara/videos",
    }
)

ASM_ROUTE_PATHS = frozenset(
    {
        "/api/asmr/auth",
        "/api/asmr/cover/{work_id}",
        "/api/asmr/search",
        "/api/asmr/stream",
        "/api/asmr/tracks/{work_id}",
        "/api/asmr/work/{work_id}",
        "/api/asmr/works",
    }
)

EH_ROUTE_PATHS = frozenset(
    {
        "/api/eh/auth",
        "/api/eh/gallery/{gid}/{token}",
        "/api/eh/images/{gid}/{token}",
        "/api/eh/list",
        "/api/eh/metadata",
        "/api/eh/page",
        "/api/eh/popular",
        "/api/eh/proxy",
        "/api/eh/search",
    }
)

GITHUB_ROUTE_PATHS = frozenset(
    {
        "/api/github/auth",
        "/api/github/commits/{owner}/{repo}",
        "/api/github/contents/{owner}/{repo}",
        "/api/github/contents/{owner}/{repo}/{path:path}",
        "/api/github/issues/{owner}/{repo}",
        "/api/github/rate_limit",
        "/api/github/readme/{owner}/{repo}",
        "/api/github/releases/{owner}/{repo}",
        "/api/github/repo/{owner}/{repo}",
        "/api/github/search/repositories",
        "/api/github/user/{login}",
    }
)

#: 「站点名 → 该站点自己的路由」：路由隔离检查按这张表逐个站点比对，
#: 加站点时只要在这里补一条（不写死某个站点名）。
#:
#: 为什么**没有 pixiv**：这里是「站点自有路由**全集**」，用来抓「多挂了一条 /
#: 少挂了一条」的漏挂与串台。pixiv 有 54 条自有路由（含 ``/img`` 与
#: ``/img/{path:path}`` 这种带路径参数的通配路由），逐条抄一遍的维护成本高、
#: 手抄出错反而会制造假警报，所以 pixiv 只受「站点之间的路由不许相交」这条
#: 间接约束（见 ``check_boundary.check_apps`` 的 ``shared`` 判定）。
#: 四个前缀式站点（iwara / asmr_one / ehviewer / github）路由少、都挂在
#: ``/api/<前缀>/`` 之下，抄全集的性价比高，因此都登记了。
SITE_ROUTE_PATHS = {
    "iwara": IWARA_ROUTE_PATHS,
    "asmr_one": ASM_ROUTE_PATHS,
    "ehviewer": EH_ROUTE_PATHS,
    "github": GITHUB_ROUTE_PATHS,
}

#: 顶层包名：项目根下所有「有 __init__.py 的目录」+ 各站点目录。
SUB_PACKAGES = tuple(site.directory for site in SITES) + tuple(
    ext.name for ext in EXTENSIONS
)

#: 出入口：每个接口项目一个 ``run.py``，扩展包只有 ``extension.py``。
ENTRY_POINTS = tuple(site.entry for site in SITES)
FORBIDDEN_ENTRIES = tuple(
    f"{ext.name}/run.py" for ext in EXTENSIONS
) + ("run.py",)  # 根目录不再有入口


# --------------------------------------------------------------------------- #
# 软件子项目
# --------------------------------------------------------------------------- #
# 这才是这个项目的**落点**：把验证过的方法做成真正给人用的软件。
# 它们**不是**接口项目：没有 ``run.py``、不 import 框架、不挂任何路由，也不进
# 分享包。登记在这里做三件事：项目根下有哪些软件子项目有唯一一份清单；每个
# 条目用 ``uses_methods`` 说清它消费哪几站的方法（``check_projects`` 会核对那些
# 站点真的登记在 ``SITES`` 里）；根目录看见 ``hiwara/`` 时能直接查到它从哪来、
# 怎么更新、依赖哪些方法卡。
#
# 刻意用独立的数据结构而不是往 ``SITES`` 里塞：``make_share_packages.py``
# 与 ``tests/test_packaging.py`` 都断言「分享包数 == len(SITES) + 4」，
# 把一个软件子项目混进 SITES 会直接炸掉那条断言。
#
# 一个目录的走向通常是：先是「独立仓库」或「还没定型的新目录」→ 定下来做成
# 软件就登记成软件子项目 → 如果它需要亲自验证链路，才另外在 ``SITES`` 里补一个
# 验证载体。软件子项目**不需要**为了被登记而变成接口项目。


@dataclass(frozen=True)
class SoftwareProjectInfo:
    """一个软件子项目（消费方法、自带构建脚本，不参与框架运行时）。"""

    name: str                      # 项目根下的目录名
    title: str                     # 人类可读的名字
    summary: str                   # 一句话说明它是什么
    upstream: str = ""             # 上游仓库（空表示本项目自己维护）
    sync_script: str = ""          # 同步脚本（相对项目根，空表示没有）
    build_script: str = ""         # 构建脚本（相对项目根，空表示没有）
    doc: str = ""                  # 补充说明（相对项目根）
    uses_methods: tuple = ()       # 它消费哪几站的方法（填 SITES 里的 name）

    @property
    def path(self) -> Path:
        return PROJECT_ROOT / self.name


#: 软件子项目：同级、互不挂载、不被框架认识。
SOFTWARE_PROJECTS = (
    SoftwareProjectInfo(
        name="hiwara",
        title="Hiwara（Android 客户端）",
        summary=(
            "上游 shanmaomaoymmm/hiwara 的 Tauri 客户端，改造成在本机网络环境下"
            "能直连 iwara.tv 的完全自治 APK（DoT 解析 + GitHub 边缘主机快照 + 代理探测"
            " + 本地视频转发）。"
        ),
        upstream="https://github.com/shanmaomaoymmm/hiwara",
        sync_script="hiwara/sync_upstream.py",
        build_script="hiwara/build_android.ps1",
        doc="hiwara/README-site-bridge.md",
        # 它把 iwara 那一站验证过的三件事搬进了 App：种子池 + 可达性探测换 IP、
        # 浏览器 TLS 指纹、edge 主机快照（由 hiwara-endpoints 定时生成）。
        uses_methods=("iwara",),
    ),
    SoftwareProjectInfo(
        name="asmr_player",
        title="ASMR 播放器（Android 客户端）",
        summary=(
            "asmr.one 的原生安卓客户端（Kotlin + Compose + Media3 + Room）。接口层内置："
            "BoringSSL 静态链进 asmr_ech.c 做 TLS 1.3 + ECH，钉 Cloudflare anycast IP，"
            "DoH 动态种子（6 小时缓存），失败换节点；接口 JSON、封面、音频、离线下载"
            "共用 127.0.0.1 上的一条本地回环隧道。"
        ),
        build_script="asmr_player/gradlew",
        doc="asmr_player/README.md",
        # 它把 asmr_one 那一站验证过的四件事搬进了 App：ECH 是必需项（不带 ECH
        # 一律握手失败）、借道别的 Cloudflare anycast 种子、裸 TCP 探可达再换 IP、
        # 媒体字节在另一台主机（raw.kiko-play-niptan.one）所以要单独钉。
        uses_methods=("asmr_one",),
    ),
    SoftwareProjectInfo(
        name="nightread",
        title="夜读 Pixiv（Android 客户端）",
        summary=(
            "Pixiv 小说的原生安卓客户端（Kotlin + Compose + NanoHTTPD）。连接层内置三条"
            "通道并让它们赛跑：OkHttp 直连、原生 libnovelcrypto.so 经 JNI 驱动 OpenSSL 4.0"
            "（DoH 查 A 记录与 type=65 的 ECH 配置、只协商 TLS 1.3、SSL_set1_ech_config_list"
            "下发 ECH、候选地址按「CF 边缘 → 内置 IP 池 → DoH 结果」排序逐个试）、以及"
            "应用自己拉起的本地 8765 内置接口；图片统一走 127.0.0.1 代理并只放行 pximg.net。"
        ),
        # 源码包里没有 gradle wrapper，这里补了一份（gradle 8.14.3，与 README 要求的
        # 版本一致），所以构建入口就是标准的 ./gradlew。原生层的重编命令写在
        # nightread/README.md 的「构建」一节（native/CMakeLists.txt 默认不接入构建，
        # 因为仓库同时带着预编译的 libnovelcrypto.so）。
        build_script="nightread/gradlew",
        doc="nightread/README.md",
        # 它把 pixiv 那一站验证过的方法搬进了 App：DoH 拿 ECH 配置 + 固定 IP 池、
        # 只协商 TLS 1.3、ECH 下发失败（错误码 3）就作废配置重取、直连与「内置
        # 接口」并发赛跑取先成功者。
        uses_methods=("pixiv",),
    ),
)

SOFTWARE_PROJECTS_BY_NAME = {item.name: item for item in SOFTWARE_PROJECTS}


# --------------------------------------------------------------------------- #
# 外部仓库
# --------------------------------------------------------------------------- #
# 有自己的 ``.git`` 与远端、被本仓库 ``.gitignore`` 排除的**独立仓库**。
# 它们不能被当成普通子目录跟踪（没有 ``.gitmodules`` 的话就是一个半吊子
# submodule：既不会跟着 clone，也不会跟着更新）。登记在这里只为两件事：
# 「根目录每个目录都有归属」有唯一一份清单，以及文档里能指向它的远端。


@dataclass(frozen=True)
class ExternalProjectInfo:
    """一个独立仓库（同级目录，自己的 git 与远端，本仓库不跟踪它）。"""

    name: str                      # 项目根下的目录名
    title: str                     # 人类可读的名字
    summary: str                   # 一句话说明它是什么
    upstream: str = ""             # 它的远端仓库
    consumed_by: str = ""          # 谁在用它的产物（本仓库内的目录名）


#: 独立仓库：同级、不被本仓库跟踪、由它自己的仓库单独发布。
EXTERNAL_PROJECTS = (
    ExternalProjectInfo(
        name="hiwara-endpoints",
        title="hiwara-endpoints（边缘主机快照）",
        summary=(
            "GitHub Actions 定时扫 iwara 视频、抽出边缘主机（花名 CDN）、解析并逐台验活，"
            "发布成 endpoints.json；另有一个 Cloudflare Worker 定时触发 workflow_dispatch "
            "兜底 GitHub 自带的 cron。"
        ),
        upstream="https://github.com/H-60656/hiwara-endpoints",
        consumed_by="hiwara",
    ),
)

EXTERNAL_PROJECTS_BY_NAME = {item.name: item for item in EXTERNAL_PROJECTS}


# --------------------------------------------------------------------------- #
# 共享库
# --------------------------------------------------------------------------- #
# 供多个项目复用、但**不属于框架**的库（现在的条目是 ``dnsrank/``）。
#
# 为什么要单列一类而不是塞进 ``INFRA_DIRS``：塞进去就只剩一句中文说明，谁都能
# import 它、它也能 import 任何东西，没有任何机器强制的边界。单列之后
# ``check_boundary.py`` 能断言两件事：
#
#   * 共享库**不许** import 框架（``site_bridge``）、不许 import 任何站点或扩展 ——
#     它是通用的，一旦依赖框架就再也拆不出去；
#   * 接口项目与扩展**可以** import 共享库 —— 这条方向是合法的新增，今天还没人走，
#     但不先放行的话，将来正常用法会被判成越界。
#
# 它也不进分享包（``make_share_packages.py`` 不认识它）：分享包的前提是「整个文件夹
# 拷过去就能跑」，而共享库是可选增强。**将来哪个站点真的 import 它，必须在同一次
# 改动里把它加进那个包的 dirs**，否则包拷过去直接 ImportError。


@dataclass(frozen=True)
class SharedLibraryInfo:
    """一个共享库（被多个项目复用的通用库，不属于框架，不进分享包）。"""

    name: str                      # 项目根下的目录名，也是 import 时的包名
    title: str                     # 人类可读的名字
    summary: str                   # 一句话说明它是什么
    doc: str = ""                  # 它的 README（相对项目根，空表示没有）

    @property
    def path(self) -> Path:
        return PROJECT_ROOT / self.name


#: 共享库：顶层平级，单向依赖（它依赖第三方，站点依赖它，它不依赖框架与站点）。
SHARED_LIBRARIES = (
    SharedLibraryInfo(
        name="dnsrank",
        title="dnsrank（解析结果置信度排名）",
        summary=(
            "对多个 DNS 来源的答案做投票与分级可达性探测，只输出前两名 IP，"
            "拿不到就明说拿不到。方法写在 docs/methods/dns.md，这个包是它的参考实现，"
            "另带 CLI 出快照 JSON 供 Rust / Kotlin 消费。"
        ),
        doc="dnsrank/README.md",
    ),
)

SHARED_LIBRARIES_BY_NAME = {item.name: item for item in SHARED_LIBRARIES}

#: 共享库的包名（`check_boundary.py` 用它放行「站点 import 共享库」这条方向）。
SHARED_PACKAGES = tuple(lib.name for lib in SHARED_LIBRARIES)


# --------------------------------------------------------------------------- #
# 项目根的目录归属
# --------------------------------------------------------------------------- #
# `check_boundary.py` 的 `check_projects` 用这张表判定「根目录下一个目录该归谁」。
# 只做一件事：**根目录里出现一个没登记过的目录就报错**。这是为了防止再出现
# 「某天根目录多了个 hiwara/ ，谁都不知道它是接口项目还是软件子项目，能不能删」。
#
# 新增一个目录时，先想清楚它属于哪一类：
#   1. 接口项目（验证载体）→ 往 SITES 补一条 SiteInfo（自动进三类工具）
#   2. 扩展                → 往 EXTENSIONS 补一条 ExtensionInfo
#   3. 软件子项目          → 往 SOFTWARE_PROJECTS 补一条 SoftwareProjectInfo
#   4. 共享库              → 往 SHARED_LIBRARIES 补一条 SharedLibraryInfo
#                            （被多个项目复用的通用库；边界是它不许 import 框架与站点）
#   5. 独立仓库            → 往 EXTERNAL_PROJECTS 补一条 ExternalProjectInfo
#   6. 基础设施（下面）    → 确实既不是项目也不是上面五类的，才加进 INFRA_DIRS，
#                           并在注释里写清它是什么、谁在用
#
# 校验方向要分清：
#   * 根下**存在的目录必须有归属** —— 这条对所有类别都成立；
#   * 反过来「登记的目录必须存在」只对 SITES / EXTENSIONS 成立（分享包里
#     只会有 site_bridge/ + 一个站点目录，但站点目录本身一定得在）。软件子
#     项目、共享库与独立仓库是「可能不在」的：分享包里没有，只想跑接口服务的人
#     也可能不拉，所以它们缺席不算错。

#: 根目录下的基础设施目录：「不是项目，但根下得有」。
INFRA_DIRS = {
    "site_bridge": "框架包本身（不是站点，也不是扩展）",
    "tests": "单元测试（不属于任何单个项目，跨项目断言边界与打包）",
    "scripts": "构建侧工具（check_boundary / make_share_packages / sites），不是包",
    "docs": "文档与实施计划记录，不影响运行",
    "examples": "调用示例（被拷进每个接口分享包，所以不归任何单个站点）",
    "data": "个人数据目录（运行时生成，.gitignore 排除）",
    "openssl-libs": "OpenSSL 4.x 动态库，按平台-架构分目录；经 SITE_ASSETS 归属 pixiv",
    "_scratch": "本机临时目录：hiwara 工具链与探针缓存（.gitignore 排除，见其中说明）",
    "_tmp_tests": "测试专用临时根（系统 TEMP 不可写的环境用，.gitignore 排除）",
}

#: 以 ``.`` 开头或在这里列出的目录不算「根目录项目」，一律跳过。
#:
#: ``dist/`` 是 ``make_share_packages.py`` 的产物（.gitignore 里也排除），
#: 它随生成而有无，不该被当成需要登记的目录。
SKIP_DIRS = frozenset({"__pycache__", "node_modules", "venv", "dist"})


def dir_owners() -> dict:
    """根目录目录名 → 它属于哪一类（供 ``check_projects`` 使用）。"""
    owners = {}
    for site in SITES:
        owners[site.directory] = f"接口项目（SITES 里的 {site.name}）"
    for ext in EXTENSIONS:
        owners[ext.name] = f"扩展（EXTENSIONS 里的 {ext.name}，宿于 {ext.host}）"
    for software in SOFTWARE_PROJECTS:
        owners[software.name] = f"软件子项目（SOFTWARE_PROJECTS 里的 {software.name}）"
    for library in SHARED_LIBRARIES:
        owners[library.name] = f"共享库（SHARED_LIBRARIES 里的 {library.name}）"
    for external in EXTERNAL_PROJECTS:
        owners[external.name] = f"独立仓库（EXTERNAL_PROJECTS 里的 {external.name}）"
    for name, reason in INFRA_DIRS.items():
        owners.setdefault(name, f"基础设施（INFRA_DIRS：{reason}）")
    return owners

