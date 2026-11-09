# 把 `hiwara/` 纳入整理的记录与后续清单

`hiwara/`（Tauri Android 客户端）是**软件子项目**：登记在 `scripts/sites.py` 的
`SOFTWARE_PROJECTS` 里（`uses_methods=("iwara",)` —— 它把 iwara 那一站验证过的
「种子 IP 池 + 可达性探测换 IP / 浏览器 TLS 指纹 / 边缘主机快照」搬进了 App），
进 `python scripts/check_boundary.py` 的「根目录归属」与「方法层」两项检查，但不进
`SITES`、不打进分享包、没有任何 Python 侧依赖。

第一轮整理时它**正在更新**，所以只做到「登记 + 归属」。2026-11-09 它那轮更新收尾后，
第 0 步（前提条件）与第 1 步（进版本控制）已经落地；第 2 步只挂了 eslint + vue-tsc，
剩下三项检查待补；第 3 步（工具链搬家）是可选项，没做。

## 0. 前提条件（已就位）

- ✅ `scripts/sites.py` 的 `SOFTWARE_PROJECTS` 里有 `hiwara` 一条，字段指向真实的
  `hiwara/sync_upstream.py`、`hiwara/build_android.ps1`、`hiwara/README-site-bridge.md`，
  `uses_methods=("iwara",)` 指向已登记的那张方法卡（[`methods/iwara.md`](methods/iwara.md)）。
- ✅ `scripts/check_boundary.py` 的 `check_projects()` 要求根目录每个目录都有归属，
  `hiwara/` 与 `hiwara-endpoints/` 都已登记 → 谁再往根目录加东西都得先登记。
- ✅ `.gitignore` 已挡掉 `hiwara/` 的构建产物（`dist/`、`node_modules/`、`release/`、
  `src-tauri/target/`、`src-tauri/gen/android/app/build/`、`jniLibs/`、`assets/`、
  `android.keystore`、`keystore.properties`、`*.log`），它们自己的 `.gitignore` 也挡了一层。

## 1. 让 `hiwara/` 进版本控制（已完成）

`git add -An hiwara` 干跑最终 **470 个文件 / 13.99 MB**（第一次统计是 525 个 / 70.71 MB，
差出来的 55 个 / 56.72 MB 是 `hiwara/edit/` 的设计稿，见第 2 节末尾）。

判断标准：`git status --ignored=matching` 里 `hiwara/` 名下只剩生成物。

### 入库前必须钉住的两件事

`hiwara/` 里有大量二进制（113 个 `.png`、6 个 `.psd`、5 个 `.ai`、字体与图标）。
本机 `core.autocrlf=true`，Git 只按文件前 8000 字节里有没有 NUL 来猜文本/二进制 ——
`hiwara/edit/*.ai` 的首个 NUL 出现在 4 万字节处（`logo_1.0.ai` 前 8000 字节内干脆没有），
猜错就会把 PostScript 里内嵌的二进制流按 CRLF↔LF 改写，22 MB 的稿子当场损坏。
所以根 `.gitattributes` 显式钉了 `*.ai`/`*.psd`/`*.xmind`/`*.jar`/`*.ttf`/`*.icns`/
`*.ico`/`*.jpg`/`*.gif` 为 `binary`，另外把 `*.patch` 钉成 `text eol=lf`
（`make_patch.ps1` 生成补丁、`sync_upstream.py` 用它比对，行尾一变 `git apply` 就对不上）。

## 2. 扩 CI（`.github/workflows/hiwara-static-checks.yml`）

现在只跑 `npm run lint` + `npx vue-tsc --noEmit`（本机实测都是 0 error / 0 warning）。
另外三项暂时没挂，理由同时写在那个 workflow 的文件头注释与 `hiwara/doc/TASKS.md` 的 E 段。
按这个顺序补：

| 检查 | 卡点 | 建议时机 |
| --- | --- | --- |
| `npm run format:check` | 存量文件从没格式化过（本机实测 **121 个**不合规；`TASKS.md` 记 123、workflow 注释记 119，量级一致） | 先一次性 `npm run format` 单独提交，再挂 `push` |
| `cargo clippy` | 本地已做到 0 warning（`cargo clippy --target aarch64-linux-android --all-targets` EXIT=0），但 CI 要 Android NDK + 现编 BoringSSL，托管 runner 装工具链十几分钟 | 有自建 runner 时挂 `push`，或先用 `workflow_dispatch` |
| `cargo test` | 49 项里有一批落盘测试依赖 `std::env::temp_dir()`，只在 Windows host 验过 | 先在 `ubuntu-latest` 上单跑一次确认，再挂 `push` |

不要把它扩成「构建 APK」：APK 构建依赖 `_scratch/toolchain`（4.7 GB），CI 里装不划算。

### `hiwara/edit/` 刻意不入库

`hiwara/edit/` 是 55 个 `.ai` / `.psd` 设计稿（56.72 MB，占全部待入库体积的 80%）。
三条理由把它挡在 `.gitignore` 里：

1. 已核对与 `_scratch/hiwara-main.zip` 里同名文件**逐字节一致**（55 个 MD5 全等，无本地改动）；
2. `hiwara/make_patch.ps1` 的 `$excludeDirs` 本来就把 `edit` 排除在补丁之外；
3. 代码里没有任何地方引用它（`git grep -n "edit/" -- hiwara` 零命中）。

要用的时候重取即可（`hiwara/sync_upstream.py` 拉的上游 zip 里就带着），不必让 git
历史永久背着这 57 MB。

## 3. 工具链位置（`_scratch/toolchain`）

`hiwara/build_android.ps1` 支持用环境变量 `HIWARA_TOOLCHAIN` 指向别处（默认
`_scratch/toolchain`）。如果打算把工具链搬出项目目录：

1. 设 `HIWARA_TOOLCHAIN=<新路径>`，跑一次 `hiwara/build_android.ps1` 确认能出包；
2. 同步 `scripts/sites.py` 里 `INFRA_DIRS["_scratch"]` 的说明（那句说明是这个目录
   存在的**唯一**书面理由）；
3. `.gitignore` 与 `.dockerignore` 的 `_scratch/` 条目此时可以改成「可整目录删除」。

`_scratch/` 里除 `toolchain/`、`tmp/`、`hiwara-pristine/`、`hiwara-out/`、`sync/` 之外的
东西都是死物（2026-10 的 pixiv 登录 / warp / clash 探针、三个旧源码包、上游 zip 副本）。
删除属不可逆操作，需要单独确认后再动手。

## 4. 不建议做的事

- **别把 `hiwara/` 塞进 `SITES`**：`make_share_packages.py` 与 `tests/test_packaging.py`
  断言「分享包数 == `len(SITES) + 4`」，塞进去会直接炸。而且 `SITES` 的语义是**验证
  载体**，`hiwara/` 是落点，本来就不同类。
- **别把 `hiwara/` 的文档搬进根 `README.md`**：它有自己的 `hiwara/README-site-bridge.md`
  （跟版流程、补丁生成、打包步骤），根 README 只留一段「它是什么、在哪、怎么更新」。
- **别把 `hiwara-endpoints/` 并进来**：它有自己的 `.git` 与远端（`H-60656/hiwara-endpoints`），
  没有 `.gitmodules` 的目录跟踪只会长成一个半吊子 submodule。它登记在 `EXTERNAL_PROJECTS`。
