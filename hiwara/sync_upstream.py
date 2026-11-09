#!/usr/bin/env python3
"""把上游 hiwara 拉到本机，套上我们的改动，再同步进 ``hiwara/``。

为什么需要这个脚本
==================
``hiwara/`` 不是上游的直接克隆：它是在上游 **v0.3.7** 上改过的树（DNS 覆盖、
Cloudflare 指纹、本地视频转发、代理探测、登录提示……）。这些改动都记在
``hiwara/hiwara-upstream.patch`` 里，由 ``make_patch.ps1`` 生成并校验。

上游一发包，光靠 ``git pull`` 是合不动的 —— 那两棵树根本没有关系。这里的
做法是「**上游 zip + 补丁 = 我们要的树**」：

    1. 问 GitHub 上游最新 tag（也可以 --ref 自己指定）
    2. 下 codeload 的源码 zip（缓存到 _scratch/sync/downloads/）
    3. 解到 _scratch/sync/hiwara-<tag>/（干净的、未改的上游）
    4. 在那个目录里 git init + commit，再 git apply --3way 打我们的补丁
    5. 没冲突（且有 --apply）就把结果覆盖进 hiwara/

覆盖是**加法**：只写「上游 + 补丁」里存在的文件，所以本机独有的东西
（``node_modules/``、``src-tauri/target/``、``release/``、签名私钥、
``sync_upstream.py`` 自己）都不会被动。

用法
====
    python hiwara/sync_upstream.py                  # 只检查：本地 vs 上游差几版
    python hiwara/sync_upstream.py --check          # 同上
    python hiwara/sync_upstream.py --dry-run        # 下载 + 试打补丁，不动 hiwara/
    python hiwara/sync_upstream.py --apply          # 真的同步（必须先无冲突）
    python hiwara/sync_upstream.py --ref v0.3.8 --apply
    python hiwara/sync_upstream.py --list           # 列出上游最近的几个 tag

冲突时脚本**不会**动 ``hiwara/``，而是把带冲突标记的树留在
``_scratch/sync/hiwara-<tag>/`` 供手工合并，并列出「哪几个文件需要人看」。

同步完成后还要做两件事（脚本会把它们打出来）：
    .\\make_patch.ps1        # 让补丁与新的工作副本重新对齐
    .\\build_android.ps1     # 重打 APK
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROJECT_ROOT = HERE.parent
SCRATCH = PROJECT_ROOT / "_scratch"

UPSTREAM_REPO = "shanmaomaoymmm/hiwara"
API_LATEST = f"https://api.github.com/repos/{UPSTREAM_REPO}/releases/latest"
API_LIST = f"https://api.github.com/repos/{UPSTREAM_REPO}/releases?per_page=10"
CODELOAD = "https://codeload.github.com/" + UPSTREAM_REPO + "/zip/refs/tags/{ref}"

PATCH_NAME = "hiwara-upstream.patch"

#: GitHub 对没有 User-Agent 的请求一律 403；codeload 也吃这一套。
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

#: 同步时**永远不要**被上游内容覆盖的本机路径（相对 hiwara/）。
#: 补丁本身不会带这些文件，写在这里是为了将来有人手滑把补丁范围放大时兜底。
PROTECTED = (
    "node_modules",
    "dist",
    "release",
    "src-tauri/target",
    "src-tauri/gen/android/android.keystore",
    "src-tauri/gen/android/keystore.properties",
    "sync_upstream.py",
    ".env",
)


# --------------------------------------------------------------------------- #
# 小工具
# --------------------------------------------------------------------------- #
def info(message: str) -> None:
    print(f"  {message}")


def step(title: str) -> None:
    print(f"\n=== {title} ===")


def fail(message: str) -> "NoReturn":  # type: ignore[name-defined]
    print(f"\n[FAIL] {message}", file=sys.stderr)
    raise SystemExit(1)


def read_local_version() -> str:
    """本地 hiwara 的版本号（取 package.json 的 version）。"""
    package = HERE / "package.json"
    if not package.is_file():
        return ""
    try:
        return str(json.loads(package.read_text(encoding="utf-8")).get("version", ""))
    except (json.JSONDecodeError, OSError):
        return ""


def version_tuple(text: str) -> tuple:
    """把 ``v0.3.7`` / ``0.3.7`` 这类字符串变成可比较的元组。"""
    numbers = re.findall(r"\d+", text or "")
    return tuple(int(n) for n in numbers) if numbers else ()


def http_json(url: str) -> object:
    request = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.loads(response.read().decode("utf-8"))


def latest_tag() -> tuple:
    """上游最新 release：(tag, 发布时间)。没有 release 就退回 tags 接口。"""
    try:
        data = http_json(API_LATEST)
        tag = str(data.get("tag_name", "")).strip()
        if tag:
            return tag, str(data.get("published_at", ""))
    except urllib.error.HTTPError as error:
        info(f"releases/latest 返回 {error.code}，改用 tags 接口")
    except (urllib.error.URLError, TimeoutError) as error:
        fail(f"连不上 GitHub API：{error}")
    request = urllib.request.Request(
        f"https://api.github.com/repos/{UPSTREAM_REPO}/tags?per_page=1",
        headers={"User-Agent": UA},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        tags = json.loads(response.read().decode("utf-8"))
    if not tags:
        fail("上游既没有 release 也没有 tag")
    return str(tags[0]["name"]), ""


def download_zip(ref: str) -> Path:
    """下 codeload 的源码 zip；已缓存且非空就复用。"""
    downloads = SCRATCH / "sync" / "downloads"
    downloads.mkdir(parents=True, exist_ok=True)
    target = downloads / f"hiwara-{ref}.zip"
    if target.is_file() and target.stat().st_size > 1_000_000:
        info(f"复用缓存 {target}（{target.stat().st_size:,} 字节）")
        return target

    url = CODELOAD.format(ref=ref)
    info(f"下载 {url}")
    request = urllib.request.Request(url, headers={"User-Agent": UA})
    temp = target.with_suffix(".part")
    total = 0
    with urllib.request.urlopen(request, timeout=120) as response, temp.open("wb") as out:
        while True:
            chunk = response.read(262_144)
            if not chunk:
                break
            out.write(chunk)
            total += len(chunk)
            if total % (262_144 * 40) < 262_144:
                print(f"\r    已下载 {total:,} 字节", end="", flush=True)
    print(f"\r    已下载 {total:,} 字节")
    if total < 1_000_000:
        temp.unlink(missing_ok=True)
        fail(f"下载的东西只有 {total} 字节，不像源码包（检查 {ref} 是否存在）")
    temp.replace(target)
    return target


def force_rmtree(path: Path) -> None:
    """删目录，先摘掉只读位。

    git 会把自己的对象文件设成只读（``.git/objects/xx/...``），Windows 上
    直接 ``shutil.rmtree`` 会 ``PermissionError: [WinError 5] 拒绝访问``。
    这里自己走一遍，先在每个目录上 ``chmod`` 再删，不依赖 ``rmtree`` 的
    ``onerror`` / ``onexc`` 回调（3.12 改了名字，两个都写反而更难兼容）。
    """
    if not path.exists():
        return
    for root, dirs, files in os.walk(path, topdown=False):
        for name in files:
            target = Path(root) / name
            try:
                os.chmod(target, 0o700)
            except OSError:
                pass
            try:
                target.unlink()
            except OSError:
                pass
        for name in dirs:
            target = Path(root) / name
            try:
                os.chmod(target, 0o700)
            except OSError:
                pass
            try:
                target.rmdir()
            except OSError:
                pass
    try:
        os.chmod(path, 0o700)
        path.rmdir()
    except OSError:
        shutil.rmtree(path, ignore_errors=True)


def extract(zip_path: Path, ref: str) -> Path:
    """解压并剥掉 codeload zip 里那层 ``hiwara-<ref>/`` 前缀。"""
    sync_dir = SCRATCH / "sync"
    target = sync_dir / f"hiwara-{ref}"
    if target.exists():
        force_rmtree(target)
    target.mkdir(parents=True)
    info(f"解压到 {target}")

    with zipfile.ZipFile(zip_path) as archive:
        names = archive.namelist()
        prefix = names[0].split("/", 1)[0] + "/" if names else ""
        archive.extractall(target)
    inner = target / prefix.rstrip("/")
    if inner.is_dir():
        # 把内容提到 target 顶层，让补丁里的路径（相对上游根）能对上。
        for entry in sorted(inner.iterdir()):
            shutil.move(str(entry), str(target / entry.name))
        inner.rmdir()
    return target


def git(*args: str, cwd: Path) -> subprocess.CompletedProcess:
    result = subprocess.run(
        ["git", *args],
        cwd=str(cwd),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return result


def apply_patch(tree: Path, patch: Path) -> tuple:
    """在 tree 里建仓库并打补丁，返回 (是否干净, 需要人看的文件列表)。"""
    if not patch.is_file():
        fail(f"找不到补丁 {patch}（先跑 make_patch.ps1 生成）")

    for args in (
        ("init", "-q"),
        ("config", "core.autocrlf", "false"),
        ("config", "user.email", "sync@local"),
        ("config", "user.name", "sync"),
        ("add", "-A"),
        ("commit", "-q", "-m", "upstream base"),
    ):
        result = git(*args, cwd=tree)
        if result.returncode != 0:
            fail(f"git {' '.join(args)} 失败：{result.stderr.strip()}")

    result = git("apply", "--3way", "--whitespace=nowarn", str(patch), cwd=tree)
    output = (result.stdout + result.stderr).strip()

    conflicted = []
    if output:
        for line in output.splitlines():
            match = re.search(r"error: (?:patch failed: |cannot apply binary patch |)([^\s:]+)", line)
            if match:
                conflicted.append(match.group(1))
            elif "conflict" in line.lower() or "Applied patch" in line:
                info(line)
    # 打完可能留下冲突标记：Unmerged paths 才是真的要人看的。
    unmerged = git("diff", "--name-only", "--diff-filter=U", cwd=tree)
    for name in unmerged.stdout.split():
        if name not in conflicted:
            conflicted.append(name)
    if result.returncode != 0 and not conflicted:
        conflicted.append("(git apply 未给出具体文件，见上面的输出)")

    clean = result.returncode == 0 and not conflicted
    return clean, conflicted


def copy_tree(src: Path, dst: Path) -> tuple:
    """把 src 覆盖进 dst（只增改、不删），跳过 PROTECTED。返回 (写入数, 跳过数)。"""
    written = 0
    skipped = 0
    protected = {(dst / p).resolve() for p in PROTECTED}
    for path in sorted(src.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(src)
        posix = relative.as_posix()
        if posix.split("/", 1)[0] == ".git":
            continue
        target = (dst / relative).resolve()
        if any(target == p or p in target.parents for p in protected):
            skipped += 1
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)
        written += 1
    return written, skipped


def list_conflict_markers(tree: Path) -> list:
    """找补丁没合干净、留下 ``<<<<<<<`` 的文件。"""
    hits = []
    for path in tree.rglob("*"):
        if not path.is_file() or ".git" in path.parts:
            continue
        if path.suffix not in {".rs", ".ts", ".vue", ".json", ".toml", ".kts", ".md", ".ps1"}:
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        if "<<<<<<< " in text:
            hits.append(path.relative_to(tree).as_posix())
    return hits


# --------------------------------------------------------------------------- #
# 命令
# --------------------------------------------------------------------------- #
def command_list() -> int:
    step("上游最近的发布")
    try:
        data = http_json(API_LIST)
    except (urllib.error.URLError, TimeoutError) as error:
        fail(f"连不上 GitHub API：{error}")
    for item in data if isinstance(data, list) else []:
        print(
            f"  {item.get('tag_name', '?'):<12} "
            f"{item.get('name', ''):<24} "
            f"{item.get('published_at', '')}"
        )
    info(f"本地 hiwara/package.json 是 {read_local_version() or '(读不到)'}")
    return 0


def command_check(ref: str | None) -> int:
    step("版本对照")
    local = read_local_version()
    tag, published = latest_tag() if ref is None else (ref, "")
    info(f"本地：{local or '(读不到 package.json)'}")
    info(f"上游：{tag}  {published}")
    if version_tuple(tag) <= version_tuple(local):
        info("本地已经是最新，不需要同步。")
        return 0
    info("上游更新了，跑 --dry-run 看补丁能不能干净打上。")
    return 0


def command_sync(ref: str | None, apply_changes: bool) -> int:
    local = read_local_version()

    step("1. 确定要同步的上游版本")
    tag, published = latest_tag() if ref is None else (ref, "")
    info(f"本地 {local or '(读不到)'} → 上游 {tag}  {published}")
    if version_tuple(tag) <= version_tuple(local) and not apply_changes:
        info("本地已经是最新，仍会试打一遍补丁确认没漂移。")

    step("2. 取上游源码")
    zip_path = download_zip(tag)
    tree = extract(zip_path, tag)

    step("3. 套用本项目的改动")
    patch = HERE / PATCH_NAME
    clean, conflicted = apply_patch(tree, patch)
    markers = list_conflict_markers(tree)
    if clean:
        info(f"补丁干净打上（{patch.name}，{patch.stat().st_size:,} 字节）")
    else:
        info("补丁**没能**干净打上，以下文件需要人工合：")
        for name in conflicted:
            info(f"  - {name}")
        if markers:
            info("这些文件里还留着冲突标记：")
            for name in markers:
                info(f"  - {name}")
        info(f"待合并的树在：{tree}")
        info("合完把它拷回 hiwara/，再跑 .\\make_patch.ps1 让补丁重新对齐。")

    if not clean:
        info("因为不干净，hiwara/ 保持原样（没有写入任何东西）。")
        return 1

    if not apply_changes:
        info("试打通过。加 --apply 才会真正写进 hiwara/。")
        return 0

    step("4. 同步进 hiwara/")
    written, skipped = copy_tree(tree, HERE)
    info(f"写入 {written} 个文件，跳过 {skipped} 个本机独有路径（node_modules / target / 私钥等）")

    step("5. 收尾")
    info("接下来要做的：")
    info("  npm install --ignore-scripts      # 依赖有变化时才需要")
    info("  .\\make_patch.ps1                  # 让补丁与新的工作副本对齐")
    info("  .\\build_android.ps1               # 重打 APK")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="拉取上游 hiwara 并套用本项目改动同步进 hiwara/",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__.split("用法\n====")[-1] if "用法\n====" in __doc__ else "",
    )
    parser.add_argument("--ref", default=None, help="指定上游 tag（默认取最新 release）")
    parser.add_argument("--check", action="store_true", help="只比较本地与上游版本，不下载")
    parser.add_argument("--list", action="store_true", help="列出上游最近的几个发布")
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="下载并试打补丁，但不动 hiwara/（默认行为）",
    )
    parser.add_argument("--apply", action="store_true", help="补丁干净时真的写进 hiwara/")
    args = parser.parse_args(argv)

    if args.list:
        return command_list()
    if args.check:
        return command_check(args.ref)
    return command_sync(args.ref, apply_changes=args.apply)


if __name__ == "__main__":
    sys.exit(main())
