#!/usr/bin/env python3
"""生成**软件子项目包**：把 ``SOFTWARE_PROJECTS`` 里的每个软件打成一份源码 zip。

和 ``make_share_packages.py`` 的分工：那个管接口包（解压就能跑接口服务），
这个管软件包（解压之后要自己编译出 APK）。两者互不重叠，产物都落 ``dist/``。

四条验收标准（用户定的，也是本脚本全部断言来源）：

1. **能复现构建** —— 包里有构建入口、有版本锁文件（npm / cargo / gradle wrapper）、
   工具链版本写进 ``PACKAGE.json``、``BUILD.md`` 说清怎么装工具链。
2. **版本可追溯** —— 版本号从**权威文件**现场解析（不写死），多来源不一致直接报错；
   同时记下打包时的 git commit、分支、以及哪些文件是未提交改动。
3. **内容最小** —— 只收 ``git ls-files`` 认识的入库集，再按排除表剔掉重物与生成物；
   单文件与整包都有体积上限，超了要显式登记理由。
4. **无敏感信息** —— 签名密钥、``keystore.properties``、``local.properties``、日志
   一律不进包；打包后回读 zip 再断言一遍（不信任自己的拷贝逻辑）。

用法::

    python scripts/make_project_packages.py            # 打全部软件包到 dist/
    python scripts/make_project_packages.py --check     # 只验收四标准，不写 zip
    python scripts/make_project_packages.py --list      # 列出会打哪些包
    python scripts/make_project_packages.py hiwara      # 只打一个

包内结构（解压后是一个同名文件夹）::

    hiwara/
    ├── PACKAGE.json     # 清单：版本、commit、锁文件 hash、工具链、排除项
    ├── BUILD.md         # 怎么构建、怎么补回没带的重物
    └── <源码>

为什么清单要放包里而不是只在 dist/：包会被单独拷走（U 盘、网盘、另一台机器），
脱离了本仓库还能自证「这是哪个 commit、用什么工具链打的」，才算版本可追溯。

项目清单来自 ``scripts/sites.py`` 的 ``SOFTWARE_PROJECTS``（唯一事实来源）；
本脚本只负责「打成什么内容、按什么规则验收」，与 ``make_share_packages.py``
的分工一致。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
import zipfile
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(PROJECT_ROOT / "scripts"))

from sites import SOFTWARE_PROJECTS, SOFTWARE_PROJECTS_BY_NAME  # noqa: E402

DIST_DIR = PROJECT_ROOT / "dist"
MANIFEST_NAME = "PACKAGE.json"
BUILD_DOC_NAME = "BUILD.md"

# --------------------------------------------------------------------------- #
# 标准 3「内容最小」：排除表
# --------------------------------------------------------------------------- #
# 只排除**构建产物 / 依赖缓存 / 工具中间件**这类「能重新生成」的目录。有一条例外
# 必须记住：``hiwara/src-tauri/gen/android/`` 名字里带 ``gen``，但它是**入库的
# Android 工程本体**（gradlew、manifest、图标资源都在里面），把它排掉就等于交一个
# 编译不出来的包。所以这里按目录名精确匹配，不用 ``*gen*`` 这种通配。
# 排除目录分两组，按「这个名字会不会撞上 Java/Kotlin 包名」来分。
#
# 第一组：名字本身不可能是包名（带点、带下划线、全是工具约定），任何深度都排。
EXCLUDED_DIR_NAMES_ANY_DEPTH = frozenset(
    {
        "__pycache__",
        ".pytest_cache",
        ".mypy_cache",
        ".ruff_cache",
        "node_modules",
        ".venv",
        "venv",
        ".gradle",
        ".kotlin",
        ".cxx",
        ".idea",
        ".vscode",
        "_scratch",
        "_tmp_tests",
    }
)

# 第二组：``target`` / ``build`` / ``data`` 都是普通英文单词，Java 包名里到处都是。
# 只在**项目根往下两三层内**才算排除。
#
# 为什么必须有深度限制 —— 这是踩过的坑：``data`` 原先全层级匹配，把
# ``com/asmr/player/data/**`` 的 55 个真实源文件（Room 实体、Repository、翻译引擎）
# 和 ``com/nightread/pixiv/data/**`` 的 14 个一起排掉了，整个 data 层从包里消失，
# 而四标准断言照样「通过」（断言只查构建入口与锁文件在不在，查不出少了一个包目录）。
# 构建产物永远贴着构建文件放（``app/build``、``src-tauri/target``），不会深埋在
# 源码树里，所以限定深度是安全的。
EXCLUDED_DIR_NAMES_SHALLOW = frozenset({"target", "build", "data"})
MAX_EXCLUDED_DIR_DEPTH = 2

EXCLUDED_SUFFIXES = (
    ".pyc",
    ".pyo",
    ".log",
    ".keystore",   # 签名密钥本体
    ".jks",        # 同上
    ".p12",
    ".pfx",
)

# 标准 4「无敏感信息」的路径黑名单。``keystore.properties.example`` 不在此列 ——
# 它是模板（值全是 ``your_xxx``），而且正应该随包走：收包的人要照着它填。
EXCLUDED_FILENAMES = frozenset(
    {
        "keystore.properties",
        "local.properties",      # 里面是 sdk.dir，逐机不同
        "tauri.properties",
        ".env",
        "tokens.json",
        "history.jsonl",
        ".env.local",
    }
)

# 标准 3 的体积上限。超了不是「不能打」，而是要在 NOTES 里登记理由。
MAX_FILE_BYTES = 8 * 1024 * 1024        # 单文件 8 MB
MAX_TOTAL_BYTES = 32 * 1024 * 1024      # 整包解压后 32 MB

# 单文件超限但**确实必须随包走**的内容（照抄 make_share_packages 的思路：例外要
# 写明为什么，而不是把上限调大到失去意义）。
LARGE_FILE_ALLOWANCES = {
    # 5.00 MB 的翻译引擎 wasm：asmr_player 的翻译功能要在离线时能用，
    # README 里也没给重编步骤（上游只发布这个产物），重下不现实。
    "asmr_player/app/src/main/assets/bergamot/worker/bergamot-translator-worker.wasm",
}

# 标准 4 的内容扫描：只认**凭据形态**，不扫 ``SECRET = "..."`` 这类常量。
# 依据：实测扫到 ``nightread/app/src/main/java/com/nightread/pixiv/net/PixivCrypto.kt``
# 里的 ``SECRET = "lsACyCD94..."`` —— 那是 Pixiv 网页端的公开常量，任何第三方客户端
# 都得用它，属于误报。凭据形态（私钥块 / 云厂商 key）才是真信号。
SECRET_PATTERNS = (
    (re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"), "私钥块"),
    (re.compile(r"AKIA[0-9A-Z]{16}"), "AWS Access Key"),
    (re.compile(r"gh[pousr]_[0-9A-Za-z]{36}"), "GitHub token"),
    # 只认**字面量**：`storePassword = "hunter2"`。
    # 不能放宽成「等号后面跟点东西」—— `storeFile = rootProject.file(
    # keystoreProps.getProperty("storeFile"))` 这种「运行时从 properties 读」的写法
    # 是正确姿势，放宽就会把它当成泄露（实测在 5 个文件上误报）。
    (
        re.compile(
            r"""(?:storePassword|keyPassword|storeFile)\s*=\s*["'][^"']{6,}["']"""
        ),
        "签名口令字面量",
    ),
)


# --------------------------------------------------------------------------- #
# 每个软件包的构建说明（内容与文案放这里，项目清单留在 sites.py）
# --------------------------------------------------------------------------- #
@dataclass(frozen=True)
class ProjectNotes:
    """一个软件包的构建/补回说明，以及该项目的验收清单。"""

    build_command: str                  # 在包根目录执行的构建命令
    toolchain: tuple                    # 构建需要的工具链（写进清单）
    lock_files: tuple                   # 版本锁文件（必须真的在包里）
    version_sources: tuple              # 版本号权威来源（必须真的在包里）
    required_files: tuple               # 少一个就构不出来的文件
    restore_steps: tuple                # 没随包走的重物怎么补回来
    absent: tuple                       # 明确不带、且原因要说清的东西


NOTES = {
    "hiwara": ProjectNotes(
        build_command="powershell -ExecutionPolicy Bypass -File hiwara/build_android.ps1",
        toolchain=(
            "JDK 17+（build_android.ps1 会探测 jdk-21.0.12 / jdk-17.0.11，找不到就报错）",
            "Node.js + npm（先 npm ci 装前端依赖）",
            "Rust 稳定版 + 四个 android target（aarch64 / armv7 / x86_64 / i686-linux-android）",
            "Android NDK r27c（tauri CLI 只认 $ANDROID_HOME/ndk/<version>）",
            "libclang（btls-sys 的 bindgen 编译期需要）",
        ),
        lock_files=(
            "package-lock.json",
            "src-tauri/Cargo.lock",
            "src-tauri/gen/android/gradle/wrapper/gradle-wrapper.properties",
        ),
        version_sources=(
            "package.json",
            "src-tauri/tauri.conf.json",
            "src-tauri/Cargo.toml",
        ),
        required_files=(
            "package.json",
            "package-lock.json",
            "vite.config.ts",
            "tsconfig.json",
            "index.html",
            "build_android.ps1",
            "make_keystore.ps1",
            "make_patch.ps1",
            "sync_upstream.py",
            "README-site-bridge.md",
            "hiwara-upstream.patch",
            "src-tauri/Cargo.toml",
            "src-tauri/Cargo.lock",
            "src-tauri/tauri.conf.json",
            "src-tauri/build.rs",
            "src-tauri/src/main.rs",
            "src-tauri/gen/android/gradlew",
            "src-tauri/gen/android/settings.gradle",
            "src-tauri/gen/android/keystore.properties.example",
            "src/core/api/endpoint.ts",
            "src/core/api/local.ts",
        ),
        restore_steps=(
            "前端依赖：npm ci（package-lock.json 已随包走，装出来与打包时一致）",
            "Rust 依赖：首次构建自动按 Cargo.lock 拉取；国内网络可用 rsproxy.cn 镜像",
            "签名：cp src-tauri/gen/android/keystore.properties.example "
            "src-tauri/gen/android/keystore.properties 后填自己的口令，"
            "或跑 make_keystore.ps1 现生成一个（不上架的调试签名足够）",
            "工具链目录默认落在 _scratch/toolchain/，可用 HIWARA_TOOLCHAIN 指到别处",
        ),
        absent=(
            "node_modules/（201 MB，npm ci 重新装）",
            "src-tauri/target/（6.9 GB，编译产物）",
            "release/（107 MB，已打好的安装包）",
            "edit/（56.7 MB 设计稿，上游 shanmaomaoymmm/hiwara 里逐字节相同，要用自己 clone）",
            "android.keystore / keystore.properties（签名密钥，绝不随包）",
        ),
    ),
    "asmr_player": ProjectNotes(
        build_command="./gradlew assembleDebug",
        toolchain=(
            "JDK 17",
            "Android SDK Platform 35 + Build-Tools 35.0.0",
            "Android NDK 27.0.12077973（app/build.gradle.kts 里钉的版本）",
            "CMake 3.22.1",
            "Gradle 8.11.1（gradle wrapper 已钉，首次构建自动下载）",
        ),
        lock_files=(
            "gradle/wrapper/gradle-wrapper.properties",
            "gradle/wrapper/gradle-wrapper.jar",
        ),
        version_sources=("app/build.gradle.kts",),
        required_files=(
            "gradlew",
            "gradlew.bat",
            "settings.gradle.kts",
            "build.gradle.kts",
            "gradle.properties",
            "app/build.gradle.kts",
            "gradle/wrapper/gradle-wrapper.jar",
            "gradle/wrapper/gradle-wrapper.properties",
            "README.md",
        ),
        restore_steps=(
            "local.properties：echo \"sdk.dir=$ANDROID_HOME\" > local.properties（逐机不同，未随包）",
            "BoringSSL 静态库：app/src/main/cpp/libs/ 里的 libcrypto.a + libssl.a 要自己编，"
            "步骤见 README.md「构建」一节（clone boringssl → cmake 用 NDK 工具链 → ninja ssl crypto）",
            "Gradle 依赖：首次 assembleDebug 自动按 settings.gradle.kts 的 google()/mavenCentral() 拉取",
        ),
        absent=(
            "app/src/main/cpp/libs/（41 MB 静态库，需按 README 重编 BoringSSL）",
            "app/build/（186 MB Gradle 产物）",
            ".gradle/（Gradle 缓存）",
            "local.properties（sdk.dir 逐机不同）",
        ),
    ),
    "nightread": ProjectNotes(
        build_command="./gradlew assembleRelease",
        toolchain=(
            "JDK 21",
            "Android SDK platform-36 + build-tools 35.0.0",
            "Gradle 8.14.3（gradle wrapper 已钉）",
            "Android NDK r27c（只有重编原生层时才需要）",
        ),
        lock_files=(
            "gradle/wrapper/gradle-wrapper.properties",
            "gradle/wrapper/gradle-wrapper.jar",
        ),
        version_sources=("app/build.gradle.kts",),
        required_files=(
            "gradlew",
            "gradlew.bat",
            "settings.gradle.kts",
            "build.gradle.kts",
            "gradle.properties",
            "app/build.gradle.kts",
            "gradle/wrapper/gradle-wrapper.jar",
            "gradle/wrapper/gradle-wrapper.properties",
            "native/novelcrypto.c",
            "native/CMakeLists.txt",
            "README.md",
        ),
        restore_steps=(
            "三个 .so：app/src/main/jniLibs/arm64-v8a/ 里的 libssl.so + libcrypto.so 从仓库根 "
            "openssl-libs/android-arm64/ 拷（同名文件逐字节相同），"
            "libnovelcrypto.so 用 clang 重编 native/novelcrypto.c（命令见 README.md）",
            "签名：keystore.properties 写 storeFile/storePassword/keyAlias/keyPassword 四项，"
            "配套的 .jks 自己生成。注意 README 的提醒：早期源码包里的签名口令外泄过，"
            "不要拿它当可信更新签名",
            "local.properties：echo \"sdk.dir=$ANDROID_HOME\" > local.properties",
        ),
        absent=(
            "app/src/main/jniLibs/（7.5 MB 预编译 .so，需从 openssl-libs/ 拷 + 重编）",
            "app/build/（176 MB Gradle 产物）",
            ".gradle/",
            "keystore.properties / nightread-release.jks（签名，绝不随包）",
            "夜读Pixiv_*_src.zip（旧源码包，内容是这些的子集）",
        ),
    ),
}


# --------------------------------------------------------------------------- #
# git 与文件系统
# --------------------------------------------------------------------------- #
def _git(*args: str) -> str:
    """在项目根跑一条 git 命令，返回 stdout（失败就抛，不静默降级）。"""
    result = subprocess.run(
        ["git", *args],
        cwd=str(PROJECT_ROOT),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if result.returncode != 0:
        raise SystemExit(
            f"git {' '.join(args)} 失败（退出码 {result.returncode}）：{result.stderr.strip()}"
        )
    return result.stdout


def project_tracked_files(name: str) -> list:
    """该项目的**入库集**（相对项目目录的 posix 路径）。

    只认 ``git ls-files``：工作区里没入库的东西（编译产物、下载的依赖、自己塞的
    笔记）本来就不该进包，用入库集当起点比维护一份排除表更可靠 —— 排除表只负责
    「入库了但不该随包走」的那一类（比如上游把某个大文件也提交了）。
    """
    out = _git("-c", "core.quotepath=false", "ls-files", "-z", "--", name)
    paths = [item for item in out.split("\0") if item]
    prefix = name + "/"
    return sorted(p[len(prefix):] for p in paths if p.startswith(prefix))


def exclude_reason(relative: str) -> str:
    """这个路径要不要排除；返回原因（空串表示保留）。

    目录名分两组判（见 ``EXCLUDED_DIR_NAMES_ANY_DEPTH`` / ``..._SHALLOW``）：
    工具目录名任何深度都排，``target``/``build``/``data`` 这类普通单词只在
    项目根附近两三层的构建产物位置才排 —— 否则会连 Java 包名一起排掉。
    """
    parts = relative.split("/")
    for index, part in enumerate(parts[:-1]):
        if part in EXCLUDED_DIR_NAMES_ANY_DEPTH:
            return f"目录 {part}/ 是工具产物或依赖缓存"
        if part in EXCLUDED_DIR_NAMES_SHALLOW and index < MAX_EXCLUDED_DIR_DEPTH:
            return f"目录 {part}/ 是构建产物或依赖缓存"
    filename = parts[-1]
    if filename in EXCLUDED_FILENAMES:
        return f"{filename} 逐机不同或含凭据"
    if filename.endswith(EXCLUDED_SUFFIXES):
        return f"{filename} 是生成物或凭据类文件"
    return ""


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


# --------------------------------------------------------------------------- #
# 标准 2「版本可追溯」：版本号现场解析（不写死）
# --------------------------------------------------------------------------- #
def _json_version(path: Path) -> str:
    try:
        return str(json.loads(read_text(path)).get("version", "")).strip()
    except json.JSONDecodeError as error:
        raise SystemExit(f"{path} 不是合法 JSON：{error}") from error


def _cargo_package_version(path: Path) -> str:
    """只取 ``[package]`` 段里的 version，别把依赖的 version 认成自己的。"""
    section = ""
    for line in read_text(path).splitlines():
        stripped = line.strip()
        if stripped.startswith("["):
            section = stripped
            continue
        if section == "[package]":
            match = re.match(r'version\s*=\s*"([^"]+)"', stripped)
            if match:
                return match.group(1)
    return ""


def _gradle_field(path: Path, field: str) -> str:
    match = re.search(rf"^\s*{field}\s*=\s*\"?([\w.\-]+)\"?", read_text(path), re.MULTILINE)
    return match.group(1) if match else ""


def collect_versions(project, notes: ProjectNotes) -> dict:
    """返回 ``{来源文件: 版本号}``，键就是版本权威文件。"""
    found = {}
    for relative in notes.version_sources:
        path = project.path / relative
        if relative.endswith("package.json") or relative.endswith("tauri.conf.json"):
            found[relative] = _json_version(path)
        elif relative.endswith("Cargo.toml"):
            found[relative] = _cargo_package_version(path)
        elif relative.endswith("build.gradle.kts"):
            found[relative] = _gradle_field(path, "versionName")
        else:  # pragma: no cover - 新增项目时会撞到这里，提醒补解析方式
            raise SystemExit(f"{project.name}: 不知道怎么从 {relative} 读版本号")
    return found


def collect_toolchain(project, notes: ProjectNotes) -> dict:
    """抓**包里能自证**的工具链版本，编造不出来的留空并注明看哪份文档。"""
    toolchain: dict = {}

    wrapper = project.path / "gradle/wrapper/gradle-wrapper.properties"
    if wrapper.is_file():
        match = re.search(r"gradle-([\w.\-]+)-bin\.zip", read_text(wrapper))
        if match:
            toolchain["gradle"] = match.group(1)

    android_wrapper = (
        project.path / "src-tauri/gen/android/gradle/wrapper/gradle-wrapper.properties"
    )
    if android_wrapper.is_file():
        match = re.search(r"gradle-([\w.\-]+)-bin\.zip", read_text(android_wrapper))
        if match:
            toolchain["gradle"] = match.group(1)

    app_gradle = project.path / "app/build.gradle.kts"
    if app_gradle.is_file():
        text = read_text(app_gradle)
        ndk = re.search(r'ndkVersion\s*=\s*"([^"]+)"', text)
        if ndk:
            toolchain["ndk"] = ndk.group(1)
        compile_sdk = re.search(r"^compileSdk\s*=\s*(\d+)", text, re.MULTILINE)
        if compile_sdk:
            toolchain["compileSdk"] = compile_sdk.group(1)

    root_gradle = project.path / "build.gradle.kts"
    if root_gradle.is_file():
        plugins = re.findall(
            r'id\("([^"]+)"\)\s*version\s+"([^"]+)"', read_text(root_gradle)
        )
        for plugin_id, version in plugins:
            key = {
                "com.android.application": "androidGradlePlugin",
                "org.jetbrains.kotlin.android": "kotlin",
                "com.google.devtools.ksp": "ksp",
            }.get(plugin_id)
            if key:
                toolchain[key] = version

    package_json = project.path / "package.json"
    if package_json.is_file():
        try:
            manifest = json.loads(read_text(package_json))
        except json.JSONDecodeError:
            manifest = {}
        dev = manifest.get("devDependencies") or {}
        deps = manifest.get("dependencies") or {}
        for key in ("@tauri-apps/cli", "vite", "vue"):
            version = dev.get(key) or deps.get(key)
            if version:
                toolchain[key] = version

    lock = project.path / "package-lock.json"
    if lock.is_file():
        try:
            toolchain["npmLockfileVersion"] = str(
                json.loads(read_text(lock)).get("lockfileVersion", "")
            )
        except json.JSONDecodeError:
            pass

    cargo = project.path / "src-tauri/Cargo.toml"
    if cargo.is_file():
        edition = re.search(r'^edition\s*=\s*"([^"]+)"', read_text(cargo), re.MULTILINE)
        if edition:
            toolchain["rustEdition"] = edition.group(1)
        # Rust 工具链本身**没有钉版**（仓库里没有 rust-toolchain.toml）。这不是遗漏，
        # 是现状：如实写进清单，别让收包的人以为版本已经被锁住了。
        toolchain["rustToolchainFile"] = "缺席（仓库未提供 rust-toolchain.toml）"

    return {key: value for key, value in toolchain.items() if value}


def collect_source_state(project) -> dict:
    """打包时的源码状态：commit、分支、以及**未提交改动**。"""
    commit = _git("rev-parse", "HEAD").strip()
    branch = _git("rev-parse", "--abbrev-ref", "HEAD").strip()
    status = _git("-c", "core.quotepath=false", "status", "--porcelain", "--", project.name)
    dirty = sorted(
        line[3:] for line in status.splitlines() if len(line) > 3
    )
    return {
        "commit": commit,
        "commitShort": commit[:7],
        "branch": branch,
        "dirty": dirty,
    }


# --------------------------------------------------------------------------- #
# 打包内容
# --------------------------------------------------------------------------- #
@dataclass
class StagedProject:
    """算好内容但还没写 zip 的中间态。"""

    project: object
    notes: ProjectNotes
    root_name: str
    files: list            # 相对项目目录的 posix 路径（已过排除表）
    excluded: list         # (路径, 原因)
    manifest: dict


def collect_exclusions(project, tracked: list) -> tuple:
    kept, excluded = [], []
    for relative in tracked:
        reason = exclude_reason(relative)
        if reason:
            excluded.append((relative, reason))
        else:
            kept.append(relative)
    return kept, excluded


def build_manifest(project, notes: ProjectNotes, files: list, excluded: list) -> dict:
    versions = collect_versions(project, notes)
    version = next(iter(versions.values()), "")
    version_code = ""
    app_gradle = project.path / "app/build.gradle.kts"
    if app_gradle.is_file():
        version_code = _gradle_field(app_gradle, "versionCode")
    tauri_conf = project.path / "src-tauri/tauri.conf.json"
    if tauri_conf.is_file():
        try:
            android = json.loads(read_text(tauri_conf)).get("bundle", {}).get("android", {})
        except json.JSONDecodeError:
            android = {}
        if android.get("versionCode"):
            version_code = str(android["versionCode"])

    lock_files = []
    for relative in notes.lock_files:
        path = project.path / relative
        if path.is_file():
            lock_files.append({"path": relative, "sha256": sha256_of(path)})

    return {
        "schema": 1,
        "name": project.name,
        "title": project.title,
        "summary": project.summary,
        "version": version,
        "versionCode": version_code,
        "versionSources": versions,
        "upstream": project.upstream,
        "upstreamSyncScript": project.sync_script,
        "methods": list(project.uses_methods),
        "buildCommand": notes.build_command,
        "buildDoc": project.doc,
        "source": collect_source_state(project),
        "toolchain": collect_toolchain(project, notes),
        "toolchainNotes": list(notes.toolchain),
        "lockFiles": lock_files,
        "fileCount": len(files),
        "restore": list(notes.restore_steps),
        "absent": list(notes.absent),
        "excluded": [{"path": path, "reason": reason} for path, reason in excluded],
        "packedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
    }


def stage(project) -> StagedProject:
    notes = NOTES.get(project.name)
    if notes is None:
        raise SystemExit(
            f"{project.name} 在 SOFTWARE_PROJECTS 里登记了，但本脚本没有它的构建清单"
            "（NOTES 里补一条）"
        )
    tracked = project_tracked_files(project.name)
    if not tracked:
        raise SystemExit(f"{project.name} 没有任何入库文件，先 git add")
    files, excluded = collect_exclusions(project, tracked)
    manifest = build_manifest(project, notes, files, excluded)
    return StagedProject(
        project=project,
        notes=notes,
        root_name=project.name,
        files=files,
        excluded=excluded,
        manifest=manifest,
    )


def render_build_doc(staged: StagedProject) -> str:
    manifest = staged.manifest
    toolchain = manifest["toolchain"]
    lines = [
        f"# {manifest['title']} —— 源码包",
        "",
        f"版本 **{manifest['version']}**"
        + (f"（versionCode {manifest['versionCode']}）" if manifest["versionCode"] else ""),
        "",
        manifest["summary"],
        "",
        "这份包由 `scripts/make_project_packages.py` 生成，只带**能重新编译出这个版本**"
        "所需要的源码；重物（依赖、编译产物、静态库）按下面的步骤补回来。",
        "",
        "---",
        "",
        "## 一、先看身份",
        "",
        "| 项 | 值 |",
        "| --- | --- |",
        f"| 项目 | `{manifest['name']}` |",
        f"| 版本 | `{manifest['version']}` |",
    ]
    if manifest["versionCode"]:
        lines.append(f"| versionCode | `{manifest['versionCode']}` |")
    if manifest["upstream"]:
        lines.append(f"| 上游 | {manifest['upstream']} |")
    if manifest["upstreamSyncScript"]:
        lines.append(f"| 同步上游的脚本 | `{manifest['upstreamSyncScript']}` |")
    source = manifest["source"]
    lines.append(f"| 打包自 | `{source['commitShort']}`（{source['branch']}） |")
    if source["dirty"]:
        lines.append(
            f"| 未提交改动 | {len(source['dirty'])} 个文件（清单见 `{MANIFEST_NAME}`） |"
        )
    else:
        lines.append("| 未提交改动 | 无 |")
    lines.append(f"| 打包时间 | {manifest['packedAt']} |")
    lines.append(f"| 文件数 | {manifest['fileCount']} |")
    lines += ["", "## 二、构建", "", "```", manifest["buildCommand"], "```", ""]

    lines += ["### 工具链", ""]
    lines += [f"- {item}" for item in manifest["toolchainNotes"]]
    lines += [""]
    if toolchain:
        lines += ["包里能自证的版本：", "", "| 项 | 版本 |", "| --- | --- |"]
        for key, value in sorted(toolchain.items()):
            lines.append(f"| {key} | `{value}` |")
        lines += [""]

    lines += ["### 版本锁文件（保证依赖可复现）", ""]
    if manifest["lockFiles"]:
        lines += ["| 文件 | sha256 |", "| --- | --- |"]
        for item in manifest["lockFiles"]:
            lines.append(f"| `{item['path']}` | `{item['sha256'][:16]}…` |")
        lines += [""]
    else:
        lines += ["（无）", ""]

    lines += ["## 三、补回没随包走的东西", ""]
    lines += [f"{index}. {text}" for index, text in enumerate(manifest["restore"], 1)]
    lines += ["", "### 明确不带的东西", ""]
    lines += [f"- {text}" for text in manifest["absent"]]
    lines += [
        "",
        "## 四、包里没有敏感信息",
        "",
        "签名密钥（`*.keystore` / `*.jks`）、`keystore.properties`、`local.properties`、"
        "日志都不在包里，打包时逐个路径与内容都校验过。"
        "需要签名的照着模板自己填，不要用别人给的签名文件。",
        "",
        "## 五、完整文档",
        "",
        f"`{manifest['buildDoc']}`（包里同一路径）写了这个项目的全貌：架构、"
        "网络链路、打包细节、已知限制。**从这一份看起。**",
        "",
    ]
    return "\n".join(lines)


def zip_name_for(staged: StagedProject) -> str:
    return f"{staged.project.name}-{staged.manifest['version']}-src"


def write_zip(staged: StagedProject) -> Path:
    DIST_DIR.mkdir(parents=True, exist_ok=True)
    target = DIST_DIR / f"{zip_name_for(staged)}.zip"
    if target.exists():
        target.unlink()
    root = staged.root_name
    manifest_json = json.dumps(staged.manifest, ensure_ascii=False, indent=2) + "\n"
    build_doc = render_build_doc(staged)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as archive:
        for relative in sorted(staged.files):
            path = staged.project.path / relative
            archive.write(path, f"{root}/{relative}")
        archive.writestr(f"{root}/{MANIFEST_NAME}", manifest_json)
        archive.writestr(f"{root}/{BUILD_DOC_NAME}", build_doc)
    return target


# --------------------------------------------------------------------------- #
# 四标准的验收断言
# --------------------------------------------------------------------------- #
def check_reproducible(staged: StagedProject) -> list:
    """标准 1：构建入口、锁文件、工具链说明都得在包里。"""
    problems = []
    project = staged.project
    notes = staged.notes
    available = set(staged.files)

    if not project.build_script:
        problems.append("没有登记构建入口（sites.py 的 build_script 为空）")
    else:
        entry = project.build_script[len(project.name) + 1:] if project.build_script.startswith(
            project.name + "/"
        ) else project.build_script
        if entry not in available:
            problems.append(f"构建入口 {entry} 不在包里（是不是被排除表误伤，或没入库）")

    for relative in notes.lock_files:
        if relative not in available:
            problems.append(f"版本锁文件 {relative} 不在包里，依赖版本无法复现")

    if not notes.toolchain:
        problems.append("没有写工具链要求，收包的人不知道要装什么")

    for relative in notes.version_sources:
        if relative not in available:
            problems.append(f"版本权威文件 {relative} 不在包里")
    return problems


def check_traceable(staged: StagedProject) -> list:
    """标准 2：版本号必须能从权威文件解析出来，且多来源一致。"""
    problems = []
    manifest = staged.manifest
    versions = manifest["versionSources"]
    if not manifest["version"]:
        problems.append("解析不出版本号")
    distinct = {value for value in versions.values() if value}
    if len(distinct) > 1:
        detail = "、".join(f"{path}={value}" for path, value in sorted(versions.items()))
        problems.append(f"版本号在多个权威文件里不一致：{detail}")
    if not manifest["source"]["commit"]:
        problems.append("拿不到打包时的 commit，版本不可追溯")
    return problems


def warnings_for(staged: StagedProject) -> list:
    """不算失败、但必须让人看到的提醒。

    目前只有一条：从**脏树**打出来的包。它仍然可追溯（清单里记了 commit 和改动
    清单），只是不能与某个 commit 一一对应。把它升级成失败会逼人先 stash 再打包，
    而实际工作里打包时手上有点没提交的改动是常态 —— 记清楚比拦下来有用。
    """
    manifest = staged.manifest
    dirty = manifest["source"]["dirty"]
    if not dirty:
        return []
    preview = "、".join(dirty[:3]) + ("等" if len(dirty) > 3 else "")
    return [
        f"源码树有 {len(dirty)} 个未提交改动（{preview}），"
        f"包内容与 commit {manifest['source']['commitShort']} 不完全一致"
        f"（逐个列在 {MANIFEST_NAME} 的 source.dirty 里）"
    ]


def check_minimal(staged: StagedProject) -> list:
    """标准 3：排除表生效 + 体积上限（超限要有明确理由）。

    除了「该排的排掉了」，还要反过来查「不该排的没被排掉」：排除表用的都是
    ``build``/``data``/``target`` 这类普通英文单词，一旦按全层级匹配，就会把
    ``com/xxx/data/**`` 这样的真实源码层整层吞掉，而包看起来仍然「结构完整」。
    这是实际踩过的坑，所以这里对「源码目录里被排掉的文件」单独报警。
    """
    problems = []
    project = staged.project
    total = 0
    for relative in staged.files:
        reason = exclude_reason(relative)
        if reason:
            problems.append(f"该排除却进了包：{relative}（{reason}）")
            continue
        path = project.path / relative
        size = path.stat().st_size
        total += size
        if size > MAX_FILE_BYTES:
            key = f"{project.name}/{relative}"
            if key not in LARGE_FILE_ALLOWANCES:
                problems.append(
                    f"单文件 {relative} 有 {size / 1024 / 1024:.2f} MB，超过 "
                    f"{MAX_FILE_BYTES // 1024 // 1024} MB 上限且没登记理由"
                )
    if total > MAX_TOTAL_BYTES:
        problems.append(
            f"整包 {total / 1024 / 1024:.2f} MB，超过 {MAX_TOTAL_BYTES // 1024 // 1024} MB 上限"
        )
    staged.manifest["totalBytes"] = total

    dropped_source = [
        entry["path"]
        for entry in staged.manifest["excluded"]
        if "/src/" in f"/{entry['path']}" or entry["path"].startswith("src/")
    ]
    if dropped_source:
        preview = "、".join(dropped_source[:3]) + ("等" if len(dropped_source) > 3 else "")
        problems.append(
            f"排除表误伤了 {len(dropped_source)} 个源码文件（{preview}），"
            f"包会缺源码、编译不过 —— 检查 EXCLUDED_DIR_NAMES_SHALLOW 的深度限制"
        )
    return problems


def check_no_secrets(staged: StagedProject) -> list:
    """标准 4：路径黑名单 + 内容特征扫描。"""
    problems = []
    project = staged.project
    for relative in staged.files:
        filename = relative.rsplit("/", 1)[-1]
        if filename in EXCLUDED_FILENAMES or filename.endswith(EXCLUDED_SUFFIXES):
            problems.append(f"疑似凭据文件进了包：{relative}")
            continue
        path = project.path / relative
        if path.stat().st_size > 1024 * 1024:
            continue  # 二进制与超大文件不扫内容（体积与误报都不值得）
        try:
            text = read_text(path)
        except OSError:
            continue
        for pattern, label in SECRET_PATTERNS:
            match = pattern.search(text)
            if match:
                excerpt = match.group(0)[:48].replace("\n", " ")
                problems.append(f"{relative} 命中{label}：{excerpt}")
                break
    return problems


CHECKS = (
    ("能复现构建", check_reproducible),
    ("版本可追溯", check_traceable),
    ("内容最小", check_minimal),
    ("无敏感信息", check_no_secrets),
)


def inspect_zip(target: Path, root_name: str) -> tuple:
    """回读 zip 再验一遍，不信任自己的拷贝逻辑。返回 ``(文件数, 字节数, 问题)``。

    根文件夹名必须由调用方传入（就是 ``staged.root_name``，即项目名），
    不能从 zip 文件名反推：产物叫 ``hiwara-0.3.7-src.zip``，但包内顶层是
    ``hiwara/`` —— 拿 stem 去比，每一个条目都会被判成「不在同名根文件夹里」。
    """
    problems = []
    total = 0
    root = root_name
    with zipfile.ZipFile(target) as archive:
        names = archive.namelist()
        for info in archive.infolist():
            total += info.file_size
        for name in names:
            parts = Path(name).parts
            if not parts or parts[0] != root:
                problems.append(f"不在同名根文件夹里：{name}")
                continue
            reason = exclude_reason("/".join(parts[1:]))
            if reason:
                problems.append(f"带了不该带的内容：{name}（{reason}）")
            filename = parts[-1]
            if filename in EXCLUDED_FILENAMES:
                problems.append(f"带了凭据文件：{name}")
            if filename.endswith(EXCLUDED_SUFFIXES):
                problems.append(f"带了生成物或凭据：{name}")
        if f"{root}/{MANIFEST_NAME}" not in names:
            problems.append(f"根目录没有 {MANIFEST_NAME}")
        if f"{root}/{BUILD_DOC_NAME}" not in names:
            problems.append(f"根目录没有 {BUILD_DOC_NAME}")
        if not any(name.endswith("README.md") for name in names):
            problems.append("没有 README.md，收包的人不知道该从哪看起")
    return len(names), total, problems


def validate_all() -> list:
    """结构自检：注册表与 NOTES 必须一一对应（新增项目时最常忘的一步）。"""
    problems = []
    registered = {project.name for project in SOFTWARE_PROJECTS}
    missing = registered - set(NOTES)
    if missing:
        problems.append(f"这些软件子项目没有构建清单（NOTES 缺条目）：{sorted(missing)}")
    stale = set(NOTES) - registered
    if stale:
        problems.append(f"NOTES 里有已经不存在的项目：{sorted(stale)}")
    return problems


# --------------------------------------------------------------------------- #
# 命令行
# --------------------------------------------------------------------------- #
def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        prog="make_project_packages",
        description=f"把 {len(SOFTWARE_PROJECTS)} 个软件子项目打成源码包（按四标准验收）。",
    )
    parser.add_argument(
        "names",
        nargs="*",
        help=f"只打指定的包（默认全部）。可选：{', '.join(p.name for p in SOFTWARE_PROJECTS)}",
    )
    parser.add_argument("--check", action="store_true", help="只验收四标准，不写 zip")
    parser.add_argument("--list", action="store_true", help="列出所有软件包就退出")
    args = parser.parse_args(argv)

    if args.list:
        for project in SOFTWARE_PROJECTS:
            notes = NOTES.get(project.name)
            command = notes.build_command if notes else "（缺构建清单）"
            print(f"{project.name:<16} {project.title:<28} {command}")
        return 0

    problems = validate_all()
    if problems:
        for problem in problems:
            print(f"[FAIL] {problem}", file=sys.stderr)
        return 1

    unknown = [name for name in args.names if name not in SOFTWARE_PROJECTS_BY_NAME]
    if unknown:
        print(f"没有这些软件子项目：{', '.join(unknown)}", file=sys.stderr)
        print(f"可选：{', '.join(SOFTWARE_PROJECTS_BY_NAME)}", file=sys.stderr)
        return 2
    selected = (
        [SOFTWARE_PROJECTS_BY_NAME[name] for name in args.names]
        if args.names
        else list(SOFTWARE_PROJECTS)
    )

    failures = 0
    for project in selected:
        staged = stage(project)
        problems = []
        for label, check in CHECKS:
            for problem in check(staged):
                problems.append(f"{label}：{problem}")
        warnings = warnings_for(staged)

        if args.check:
            for problem in problems:
                print(f"[FAIL] {project.name} {problem}", file=sys.stderr)
            for warning in warnings:
                print(f"[注意] {project.name} {warning}", file=sys.stderr)
            failures += len(problems)
            if not problems:
                print(
                    f"[检查] {project.name:<16} 版本 {staged.manifest['version']:<10} "
                    f"{len(staged.files):>4} 个文件 四标准通过"
                )
            continue

        target = write_zip(staged)
        count, size, zip_problems = inspect_zip(target, staged.root_name)
        problems.extend(f"回读：{item}" for item in zip_problems)
        for problem in problems:
            print(f"[FAIL] {project.name} {problem}", file=sys.stderr)
        for warning in warnings:
            print(f"[注意] {project.name} {warning}", file=sys.stderr)
        failures += len(problems)
        mark = "OK" if not problems else f"{len(problems)} 项问题"
        print(
            f"[打包] {target.name:<32} {count:>5} 个文件 "
            f"{size / 1024 / 1024:>6.2f} MB 压缩后 "
            f"{target.stat().st_size / 1024 / 1024:>6.2f} MB  {mark}"
        )

    if failures:
        print(f"软件包有 {failures} 项不符合标准", file=sys.stderr)
        return 1
    print("软件包处理完成（四标准全部通过）" if not args.check else "软件包验收通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
