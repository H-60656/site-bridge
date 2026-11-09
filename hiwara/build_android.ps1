<#
.SYNOPSIS
    一键把 hiwara 前端 + Tauri 壳打成**完全自治**的 Android APK（装到手机就能直接用）。

.DESCRIPTION
    这个脚本是给「不想记一长串环境变量」的人用的。它做五件事：
      1) 摆好工具链环境变量（Rust / NDK / Android SDK / JDK / 国内镜像）
      2) 备好 BoringSSL 交叉编译所需的 cmake / nasm / ninja / libclang（缺则自动下载）
      3) 检查 NDK 是否已挂进 SDK（tauri CLI 只认 $ANDROID_HOME\ndk\<version>），
         并把 clang 内建头补进 NDK sysroot（bindgen 找 stddef.h 用）
      4) 前端 vite build（产物进 dist/）
      5) tauri android build --apk --target aarch64 armv7（universal 包，不分 ABI）

    产物会收集到 <仓库>\release\ 下。

    跑这个脚本必须在**有完整文件权限的普通终端**里（不要在受限沙箱里跑）：
    vite/esbuild 与 gradle 都要拉子进程，受限环境会报 spawn EPERM。

    说明：网络层用 wreq（BoringSSL）而非 reqwest（rustls），因为同一套请求头下
    rustls 拿不到 200（Cloudflare 的 bot 评分看 ClientHello 特征，回 403 而不是断连接），
    BoringSSL 握手稳定能过。代价是要在本机现编 BoringSSL，因此多出第 2 步的四个
    工具依赖。

.PARAMETER Target
    要编译的 ABI，默认 aarch64 与 armv7（universal 双架构，覆盖绝大多数手机）。
    只想要单个架构就传 -Target aarch64。

.PARAMETER SplitPerAbi
    加上它则每个 ABI 出一个独立 APK（文件小，但要分别装）。默认不打散。

.PARAMETER Debug
    打 debug 包。默认打 release 包。

.PARAMETER SkipFrontend
    跳过前端 vite build（dist/ 已是最新时用，省 40 秒）。

.EXAMPLE
    .\build_android.ps1

.EXAMPLE
    .\build_android.ps1 -Target aarch64 -Debug
#>
param(
    [ValidateSet('aarch64', 'armv7', 'x86_64', 'i686')]
    [string[]]$Target = @('aarch64', 'armv7'),
    [switch]$SplitPerAbi,
    [switch]$Debug,
    [switch]$SkipFrontend
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# 路径常量。
#
# 这个仓库里的分工是：`hiwara/` 是**源码子项目**（进 git），
# `_scratch/` 是**本机构建缓存**（不进 git，见根 .gitignore），
# 工具链、临时目录、NDK 增量缓存全在 `_scratch/` 下。
# 想放到别处就设环境变量 HIWARA_TOOLCHAIN 指向那个目录。
# ---------------------------------------------------------------------------
$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $Here                  # ...\site-bridge
$Scratch = Join-Path $RepoRoot '_scratch'
$Toolchain = if ($env:HIWARA_TOOLCHAIN) {
    [System.IO.Path]::GetFullPath($env:HIWARA_TOOLCHAIN)
} else {
    Join-Path $Scratch 'toolchain'
}
$CargoHome = Join-Path $Toolchain 'cargo'
$RustupHome = Join-Path $Toolchain 'rustup'
$NdkDir = Join-Path $Toolchain 'android-ndk-r27c'
$TmpDir = Join-Path $Scratch 'tmp'
$ReleaseDir = Join-Path $Here 'release'
$NasmDir = Join-Path $Toolchain 'nasm-2.16.03'
$NinjaDir = Join-Path $Toolchain 'ninja'
$LibclangDir = Join-Path $Toolchain 'libclang'
$ToolchainFile = Join-Path $Toolchain 'android-toolchain.cmake'

function Write-Step($text) { Write-Host "`n=== $text ===" -ForegroundColor Cyan }
function Write-Ok($text) { Write-Host "  [ok] $text" -ForegroundColor Green }
function Write-Warn($text) { Write-Host "  [!] $text" -ForegroundColor Yellow }
function Fail($text) { Write-Host "  [x] $text" -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 1. 环境变量
# ---------------------------------------------------------------------------
Write-Step '准备工具链环境'

$env:CARGO_HOME = $CargoHome
$env:RUSTUP_HOME = $RustupHome
$env:PATH = "$CargoHome\bin;$env:PATH"

# Android SDK / JDK：没显式配过就用本机默认位置
if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
}
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
if (-not (Test-Path $env:ANDROID_HOME)) {
    Fail "找不到 Android SDK：$env:ANDROID_HOME。请安装 Android Studio 或设置 ANDROID_HOME。"
}

if (-not $env:JAVA_HOME) {
    foreach ($candidate in @(
            'C:\Program Files\Java\jdk-21.0.12',
            'C:\Program Files\Java\jdk-17.0.11',
            'C:\Program Files\Android\Android Studio\jbr'
        )) {
        if (Test-Path $candidate) { $env:JAVA_HOME = $candidate; break }
    }
}
if (-not $env:JAVA_HOME -or -not (Test-Path $env:JAVA_HOME)) {
    Fail '找不到 JDK：请设置 JAVA_HOME（Android Gradle Plugin 需要 JDK 17 以上）。'
}

# 临时目录指到工作区内：默认的 %TEMP% 有时会让 esbuild 删不掉自己的临时文件。
New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null
$env:TMP = $TmpDir
$env:TEMP = $TmpDir

# 国内镜像（Rust 用 rsproxy，crates 走 hiwara 自带的 .cargo/config.toml 中科大镜像）
$env:RUSTUP_DIST_SERVER = 'https://rsproxy.cn'
$env:RUSTUP_UPDATE_ROOT = 'https://rsproxy.cn/rustup'

Write-Ok "ANDROID_HOME = $env:ANDROID_HOME"
Write-Ok "JAVA_HOME    = $env:JAVA_HOME"
Write-Ok "CARGO_HOME   = $env:CARGO_HOME"

# ---------------------------------------------------------------------------
# 1b. BoringSSL(wreq) 交叉编译所需的本机工具
#
# 网络层现在用 wreq（BoringSSL 系）而不是 reqwest（rustls）—— 同一套请求头下
# rustls 拿不到 200（Cloudflare 的 bot 评分看 ClientHello 特征，回 403 而不是断连接），
# BoringSSL 握手稳定能过。代价是要在本机现编 BoringSSL，多出四个依赖：
#   cmake / nasm / ninja / libclang —— Windows 上一个都不预装。
# 这四样不放系统 PATH，全部堆在 _scratch\toolchain 下，脚本自己前置。
# ---------------------------------------------------------------------------
Write-Step '准备 BoringSSL 编译工具（cmake / nasm / ninja / libclang）'

# cmake 用 Visual Studio BuildTools 自带的那份，省一次下载。
$vsCmakeBin = $null
foreach ($vsRoot in @(
        'C:\Program Files (x86)\Microsoft Visual Studio\18\BuildTools',
        'C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools',
        'C:\Program Files\Microsoft Visual Studio\2022\BuildTools'
    )) {
    $candidate = Join-Path $vsRoot 'Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin'
    if (Test-Path (Join-Path $candidate 'cmake.exe')) { $vsCmakeBin = $candidate; break }
}
if (-not $vsCmakeBin) {
    $sysCmake = Get-Command cmake -ErrorAction SilentlyContinue
    if ($sysCmake) { $vsCmakeBin = Split-Path -Parent $sysCmake.Source }
}
if (-not $vsCmakeBin) {
    Fail '找不到 cmake。装 Visual Studio 生成工具（含 C++ CMake 工具）或把 cmake.exe 放进 PATH。'
}

if (-not (Test-Path (Join-Path $NasmDir 'nasm.exe'))) {
    Write-Warn "找不到 nasm：$NasmDir\nasm.exe，正在下载..."
    New-Item -ItemType Directory -Force -Path $Toolchain | Out-Null
    $nasmZip = Join-Path $TmpDir 'nasm.zip'
    # BoringSSL 的汇编优化必须有 nasm，否则 configure 阶段就报
    # No CMAKE_ASM_NASM_COMPILER could be found。
    curl.exe -sS -L -o $nasmZip 'https://www.nasm.us/pub/nasm/releasebuilds/2.16.03/win64/nasm-2.16.03-win64.zip'
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $nasmZip)) { Fail '下载 nasm 失败。' }
    Expand-Archive -Path $nasmZip -DestinationPath $Toolchain -Force
    if (-not (Test-Path (Join-Path $NasmDir 'nasm.exe'))) { Fail "nasm 解压后仍找不到：$NasmDir\nasm.exe" }
}
Write-Ok "nasm   $NasmDir"

if (-not (Test-Path (Join-Path $NinjaDir 'ninja.exe'))) {
    Write-Warn "找不到 ninja：$NinjaDir\ninja.exe，正在下载..."
    New-Item -ItemType Directory -Force -Path $NinjaDir | Out-Null
    $ninjaZip = Join-Path $TmpDir 'ninja.zip'
    # 用 Ninja 而不是 VS 生成器：btls-sys 走 VS 生成器时会报
    # VCTargetsPath / BaseOutputPath 属性缺失。
    curl.exe -sS -L -o $ninjaZip 'https://github.com/ninja-build/ninja/releases/download/v1.12.1/ninja-win.zip'
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $ninjaZip)) { Fail '下载 ninja 失败。' }
    Expand-Archive -Path $ninjaZip -DestinationPath $NinjaDir -Force
    if (-not (Test-Path (Join-Path $NinjaDir 'ninja.exe'))) { Fail "ninja 解压后仍找不到：$NinjaDir\ninja.exe" }
}
Write-Ok "ninja  $NinjaDir"

if (-not (Test-Path (Join-Path $LibclangDir 'libclang.dll'))) {
    Fail @"
找不到 libclang.dll：$LibclangDir\libclang.dll

bindgen（btls-sys 用它生成 BoringSSL 绑定）必须要 libclang。系统、VS、NDK 都不带。
下载一份 pip 的 wheel 并解出 DLL：
  curl.exe -sS -L -o `$env:TMP\libclang.whl https://mirrors.tuna.tsinghua.edu.cn/pypi/web/packages/.../libclang-18.1.1-py2.py3-none-win_amd64.whl
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  [System.IO.Compression.ZipFile]::OpenRead(`$env:TMP\libclang.whl) | ForEach-Object {
      `$e = `$_.Entries | Where-Object { `$_.FullName -like '*clang/native/libclang.dll' }
      [System.IO.Compression.ZipFileExtensions]::ExtractToFile(`$e, "$LibclangDir\libclang.dll", `$true)
      `$_.Dispose()
  }
"@
}
Write-Ok "libclang $LibclangDir"

$env:PATH = "$NasmDir;$NinjaDir;$vsCmakeBin;$env:PATH"
$env:LIBCLANG_PATH = $LibclangDir
$env:CMAKE_GENERATOR = 'Ninja'

# 以下四项是 BoringSSL 交叉编译的「必须这么写」清单，逐条对应一个实测失败：
#   ANDROID_NDK_HOME      —— btls-sys 的 build 脚本 expect 它存在
#   CMAKE_TOOLCHAIN_FILE  —— 外部给了它，btls-sys 就不再自己塞
#                            -DCMAKE_C_COMPILER_TARGET / -DCMAKE_SYSTEM_VERSION，
#                            那些参数会让 CMake 误判成 Windows 目标
#                            （ld.lld: unable to find library -lshell32）
#   CMAKE_GENERATOR=Ninja —— 见上
#   CC_/CXX_/AR_/LINKER   —— cargo 交叉编译时按 target 名找这些变量
$env:ANDROID_NDK_HOME = $NdkDir
$env:ANDROID_NDK_ROOT = $NdkDir
$env:CMAKE_TOOLCHAIN_FILE = $ToolchainFile

if (-not (Test-Path $ToolchainFile)) {
    Fail "找不到 $ToolchainFile（按 TARGET 环境变量推断 ANDROID_ABI，供 universal 双架构共用）。"
}

$llvmBin = Join-Path $NdkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$abiEnv = @{
    'aarch64' = @{
        rust   = 'aarch64-linux-android'
        cc     = 'aarch64-linux-android24-clang.cmd'
        cxx    = 'aarch64-linux-android24-clang++.cmd'
        linker = 'CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER'
    }
    'armv7'   = @{
        rust   = 'armv7-linux-androideabi'
        cc     = 'armv7a-linux-androideabi24-clang.cmd'
        cxx    = 'armv7a-linux-androideabi24-clang++.cmd'
        linker = 'CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER'
    }
    'x86_64'  = @{
        rust   = 'x86_64-linux-android'
        cc     = 'x86_64-linux-android24-clang.cmd'
        cxx    = 'x86_64-linux-android24-clang++.cmd'
        linker = 'CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER'
    }
    'i686'    = @{
        rust   = 'i686-linux-android'
        cc     = 'i686-linux-android24-clang.cmd'
        cxx    = 'i686-linux-android24-clang++.cmd'
        linker = 'CARGO_TARGET_I686_LINUX_ANDROID_LINKER'
    }
}
foreach ($abi in ($abiEnv.Keys | Where-Object { $Target -contains $_ })) {
    $info = $abiEnv[$abi]
    $upper = ($info.rust -replace '-', '_')
    Set-Item -Path "env:CC_$upper" -Value (Join-Path $llvmBin $info.cc)
    Set-Item -Path "env:CXX_$upper" -Value (Join-Path $llvmBin $info.cxx)
    Set-Item -Path "env:AR_$upper" -Value (Join-Path $llvmBin 'llvm-ar.exe')
    Set-Item -Path "env:$($info.linker)" -Value (Join-Path $llvmBin $info.cc)
}
Write-Ok 'BoringSSL 交叉编译环境已就绪'


# ---------------------------------------------------------------------------
# 2. 依赖自检
# ---------------------------------------------------------------------------
Write-Step '检查构建依赖'

foreach ($tool in @('node', 'npm', 'cargo', 'rustc')) {
    $cmd = Get-Command $tool -ErrorAction SilentlyContinue
    if (-not $cmd) { Fail "缺少 $tool，请先安装（Rust 走 rustup，见 README-windows.md）。" }
    Write-Ok "$tool $((& $tool --version 2>&1) -split "`n" | Select-Object -First 1)"
}

if (-not (Test-Path $NdkDir)) {
    Fail "找不到 NDK：$NdkDir。请下载 android-ndk-r27c-windows.zip 解压到 $Toolchain\android-ndk-r27c。"
}

# tauri CLI 只在 $ANDROID_HOME\ndk\<任意版本目录> 里找 NDK，不会用 NDK_HOME。
# 所以这里在 SDK 目录下建一个指向我们 NDK 的目录联结（junction），一次就够。
$ndkRevision = (Select-String -Path (Join-Path $NdkDir 'source.properties') -Pattern 'Pkg\.Revision\s*=\s*(.+)').Matches.Groups[1].Value.Trim()
$sdkNdkRoot = Join-Path $env:ANDROID_HOME 'ndk'
$sdkNdkPath = Join-Path $sdkNdkRoot $ndkRevision
if (-not (Test-Path $sdkNdkPath)) {
    New-Item -ItemType Directory -Force -Path $sdkNdkRoot | Out-Null
    try {
        New-Item -ItemType Junction -Path $sdkNdkPath -Target $NdkDir | Out-Null
        Write-Ok "已把 NDK 挂进 SDK：$sdkNdkPath -> $NdkDir"
    }
    catch {
        Fail "无法创建 NDK 联结：$_。可用管理员终端执行：mklink /J `"$sdkNdkPath`" `"$NdkDir`""
    }
}
else {
    Write-Ok "NDK 已在 SDK 内：$sdkNdkPath"
}
$env:NDK_HOME = $sdkNdkPath

# bindgen 生成 BoringSSL 绑定时会编译 openssl/base.h，那里要 <stddef.h>。
# btls-sys 只给 clang 加 `--sysroot <ndk>/.../sysroot`，**从不加**
# `-isystem <clang resource dir>/include`，而 NDK 的 sysroot/usr/include 里没有
# stddef.h（它在 lib/clang/<ver>/include 下）。所以把内建头复制进 sysroot。
# 这一步只需在 NDK 首次解压后做一次；已存在就跳过。
$clangResDir = Join-Path $NdkDir 'toolchains\llvm\prebuilt\windows-x86_64\lib\clang'
$sysrootInc = Join-Path $NdkDir 'toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\include'
if ((Test-Path $clangResDir) -and (Test-Path $sysrootInc)) {
    if (-not (Test-Path (Join-Path $sysrootInc 'stddef.h'))) {
        Write-Warn 'NDK sysroot 缺少 clang 内建头（stddef.h），正在补齐...'
        $clangInc = Get-ChildItem $clangResDir -Directory |
            Sort-Object { [int]($_.Name -replace '\D', '') } -Descending |
            ForEach-Object { Join-Path $_.FullName 'include' } |
            Where-Object { Test-Path (Join-Path $_ 'stddef.h') } |
            Select-Object -First 1
        if (-not $clangInc) { Fail "在 $clangResDir 下找不到含 stddef.h 的 clang 版本目录。" }
        $copied = 0
        Get-ChildItem $clangInc -File | ForEach-Object {
            $dst = Join-Path $sysrootInc $_.Name
            if (-not (Test-Path $dst)) { Copy-Item $_.FullName $dst; $copied++ }
        }
        Write-Ok "已把 $copied 个 clang 内建头复制进 NDK sysroot"
    }
    else {
        Write-Ok 'NDK sysroot 的 clang 内建头已就绪'
    }
}

# Rust 的 Android 目标必须装过，否则 cargo 会报 "target may not be installed"
$installedTargets = & rustup target list --installed 2>&1
foreach ($abi in $Target) {
    $rustTarget = switch ($abi) {
        'aarch64' { 'aarch64-linux-android' }
        'armv7' { 'armv7-linux-androideabi' }
        'x86_64' { 'x86_64-linux-android' }
        'i686' { 'i686-linux-android' }
    }
    if ($installedTargets -notmatch [regex]::Escape($rustTarget)) {
        Write-Warn "缺少 Rust 目标 $rustTarget，正在安装..."
        & rustup target add $rustTarget
        if ($LASTEXITCODE -ne 0) { Fail "安装 Rust 目标 $rustTarget 失败。" }
    }
    Write-Ok "Rust 目标 $rustTarget"
}

# ---------------------------------------------------------------------------
# 3. 前端依赖 + 构建
# ---------------------------------------------------------------------------
Write-Step '检查前端依赖'
Push-Location $Here
try {
    if (-not (Test-Path (Join-Path $Here 'node_modules'))) {
        Write-Warn 'node_modules 不存在，执行 npm install（--ignore-scripts：跳过 postinstall 也行）...'
        npm install --no-audit --no-fund --ignore-scripts
        if ($LASTEXITCODE -ne 0) { Fail 'npm install 失败。' }
    }
    else {
        Write-Ok 'node_modules 已存在'
    }

    # esbuild 的 postinstall 被跳过时，vite 找不到二进制；显式指一下。
    $esbuildExe = Join-Path $Here 'node_modules\@esbuild\win32-x64\esbuild.exe'
    if (Test-Path $esbuildExe) {
        $env:ESBUILD_BINARY_PATH = $esbuildExe
        Write-Ok 'ESBUILD_BINARY_PATH 已设置'
    }

    if (-not $SkipFrontend) {
        Write-Step '构建前端（vite build）'
        npx vite build
        if ($LASTEXITCODE -ne 0) { Fail 'vite build 失败。' }
        Write-Ok '前端产物已写入 dist/'
    }
    else {
        Write-Warn '按参数跳过前端构建，直接使用现有 dist/'
    }

    # -----------------------------------------------------------------------
    # 4. 打 APK
    # -----------------------------------------------------------------------
    Write-Step '编译 Android APK（首次会下载 gradle 与 maven 依赖，可能十几分钟）'

    # 注意：不能用 $args —— 那是 PowerShell 的自动变量，赋值会污染整个脚本。
    $tauriArgs = @('tauri', 'android', 'build', '--apk')
    if ($SplitPerAbi) { $tauriArgs += '--split-per-abi' }
    $tauriArgs += '--target'
    $tauriArgs += $Target

    # release 包必须能签名，否则 gradle 会在 signingConfig 处直接失败。
    #
    # 关键细节：app/build.gradle.kts 里的 signingConfigs 块在 **配置阶段** 就会执行
    # `storeFile = rootProject.file(keystoreProperties["key.store"] as String)`，
    # keystore.properties 不存在时这行会抛 `null cannot be cast to non-null type
    # kotlin.String` —— debug 包也一样挂。所以签名材料不是可选项。
    if (-not (Test-Path (Join-Path $Here 'src-tauri\gen\android\keystore.properties'))) {
        Write-Warn '缺少 keystore.properties，自动生成一份本地自签名（仅个人使用）。'
        & (Join-Path $Here 'make_keystore.ps1')
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path (Join-Path $Here 'src-tauri\gen\android\keystore.properties'))) {
            Fail '自动生成签名失败，请手动执行 .\make_keystore.ps1 后重试。'
        }
    }
    else {
        Write-Ok '签名配置已就绪'
    }
    if ($Debug) { $tauriArgs += '--debug' }

    Write-Host "  > npx $($tauriArgs -join ' ')" -ForegroundColor DarkGray
    & npx @tauriArgs
    if ($LASTEXITCODE -ne 0) { Fail 'tauri android build 失败。' }
}
finally {
    Pop-Location
}

# ---------------------------------------------------------------------------
# 5. 收集产物
# ---------------------------------------------------------------------------
Write-Step '收集 APK'
$apkRoot = Join-Path $Here 'src-tauri\gen\android\app\build\outputs\apk'
if (-not (Test-Path $apkRoot)) { Fail "找不到输出目录：$apkRoot" }

New-Item -ItemType Directory -Force -Path $ReleaseDir | Out-Null
$apks = Get-ChildItem -Path $apkRoot -Recurse -Filter *.apk |
    Where-Object { $_.FullName -notmatch '\\debug\\' -or $Debug }

if (-not $apks) { Fail "在 $apkRoot 下没有找到任何 apk。" }

$version = (Get-Content (Join-Path $Here 'src-tauri\tauri.conf.json') -Raw | ConvertFrom-Json).version
foreach ($apk in $apks) {
    $archShort = switch -Regex ($apk.Directory.Name) {
        'arm64' { 'arm64' }
        'armeabi|armv7|^arm$' { 'arm32' }
        'x86_64' { 'x64' }
        '^x86$' { 'x86' }
        default { 'universal' }
    }
    $name = "hiwara_${version}_android_${archShort}.apk"
    Copy-Item -Path $apk.FullName -Destination (Join-Path $ReleaseDir $name) -Force
    Write-Ok "$name  ($([math]::Round($apk.Length / 1MB, 1)) MB)"
}

Write-Host "`n完成。APK 在：$ReleaseDir" -ForegroundColor Green
Write-Host '把 APK 装到手机即可直接使用：DNS 覆写、TLS 栈、视频转发全部在 App 内完成，不需要电脑配合。' -ForegroundColor Green
