<#
.SYNOPSIS
    把改造后的 hiwara 工程打成一份可直接构建的源码包（zip）。

.DESCRIPTION
    打出来的是**源码 + 构建脚本**，不含 APK。收到的人解压后依次跑：
        .\make_keystore.ps1     # 只第一次需要
        .\build_android.ps1     # 出 APK

    默认排除：node_modules、dist、Rust 的 target/、gradle 的 build/ 与 .gradle/、
    release/（产物目录）、edit/（设计源文件，几十 MB 且与构建无关）、
    以及本机生成的签名文件（收到包的人自己生成，避免共用一份密钥）。

.PARAMETER Output
    输出的 zip 路径。默认 <父目录>\hiwara-site-bridge-src-<日期>.zip。

.PARAMETER IncludeEdit
    把 edit/ 里的设计源文件也打进去（会让包大 57 MB）。

.PARAMETER IncludeDist
    把已构建好的 dist/ 也打进去（收到包的人可以用 -SkipFrontend 跳过 vite build）。

.PARAMETER IncludeKeystore
    把本机已生成的 android.keystore / keystore.properties 也打进去。
    方便自己换机器继续用同一份签名，但**不要**把这个包发给别人。

.EXAMPLE
    .\make_source_package.ps1

.EXAMPLE
    .\make_source_package.ps1 -IncludeDist -Output D:\hiwara-src.zip
#>
[CmdletBinding()]
param(
    [string]$Output,
    [switch]$IncludeEdit,
    [switch]$IncludeDist,
    [switch]$IncludeKeystore
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $Here                  # ...\site-bridge
$ProjectName = Split-Path -Leaf $Here

function Write-Step($text) { Write-Host "`n=== $text ===" -ForegroundColor Cyan }
function Write-Ok($text) { Write-Host "  [ok] $text" -ForegroundColor Green }
function Write-Warn($text) { Write-Host "  [!] $text" -ForegroundColor Yellow }
function Fail($text) { Write-Host "  [x] $text" -ForegroundColor Red; exit 1 }

if (-not $Output) {
    # 产物落在 _scratch（不进 git），别把几十 MB 的 zip 丢在仓库根目录。
    $scratch = Join-Path $RepoRoot '_scratch'
    if (-not (Test-Path $scratch)) { New-Item -ItemType Directory -Force -Path $scratch | Out-Null }
    $stamp = Get-Date -Format 'yyyyMMdd'
    $Output = Join-Path $scratch "hiwara-site-bridge-src-$stamp.zip"
}
$Output = [System.IO.Path]::GetFullPath($Output)

# ---------------------------------------------------------------------------
# 收集要打包的文件
# ---------------------------------------------------------------------------
Write-Step '扫描源文件'

# 目录名黑名单：这些目录整体跳过（递归任意层级）
$excludeDirs = @(
    'node_modules',
    'dist',
    'target',
    'build',
    '.gradle',
    'release',
    '__pycache__',
    '.idea'
)
if (-not $IncludeEdit) { $excludeDirs += 'edit' }

# 文件级排除
$excludeFilePatterns = @(
    '^android\.keystore$',
    '^keystore\.properties$',
    '^tauri\.properties$',            # tauri CLI 自动生成
    '\.log$'
)
if ($IncludeKeystore) {
    $excludeFilePatterns = $excludeFilePatterns | Where-Object { $_ -notmatch 'keystore' }
}
if ($IncludeDist) { $excludeDirs = $excludeDirs | Where-Object { $_ -ne 'dist' } }

# 额外排除：构建中途产生的中间资产副本（gen/android/app/src/main/assets 下）
# assets/tauri.conf.json 是 tauri CLI 每次构建时从 src-tauri/tauri.conf.json 复制的，
# 带进包里只会造成「改了 src-tauri 的配置但没生效」的困惑。
$excludePathFragments = @(
    '\gen\android\app\src\main\assets\_up_\',
    '\gen\android\app\src\main\assets\',
    '\gen\android\app\src\main\jniLibs\',
    '\gen\android\app\src\main\java\com\qisato\hiwara\generated\'
)

$files = Get-ChildItem -Path $Here -Recurse -File -Force | Where-Object {
    $full = $_.FullName
    $rel = $full.Substring($Here.Length).TrimStart('\')

    # 目录黑名单
    $parts = $rel -split '\\'
    $hitDir = $false
    for ($i = 0; $i -lt $parts.Count - 1; $i++) {
        if ($excludeDirs -contains $parts[$i]) { $hitDir = $true; break }
    }
    if ($hitDir) { return $false }

    # 路径片段黑名单
    foreach ($frag in $excludePathFragments) {
        if ($full -like "*$frag*") { return $false }
    }

    # 文件名黑名单
    foreach ($pattern in $excludeFilePatterns) {
        if ($_.Name -match $pattern) { return $false }
    }

    return $true
}

$totalBytes = ($files | Measure-Object Length -Sum).Sum
Write-Ok ("{0:N0} 个文件，共 {1:N1} MB" -f $files.Count, ($totalBytes / 1MB))

# ---------------------------------------------------------------------------
# 安全检查：确认没有把签名或缓存打进去
# ---------------------------------------------------------------------------
Write-Step '安全检查'

$leaks = $files | Where-Object {
    $_.Name -match '^android\.keystore$|^keystore\.properties$' -or
    $_.FullName -match '\\node_modules\\|\\target\\'
}
if ($leaks) {
    if ($IncludeKeystore -and ($leaks | Where-Object { $_.Name -match 'keystore' })) {
        Write-Warn '按参数把签名文件打进了包里 —— 只用于自己换机器，别发给别人。'
    }
    $unexpected = $leaks | Where-Object { $_.Name -notmatch 'keystore' }
    if ($unexpected) {
        Write-Warn "意外包含 $($unexpected.Count) 个构建缓存文件，已自动剔除"
        $files = $files | Where-Object { $unexpected.FullName -notcontains $_.FullName }
    }
}

$mustHave = @(
    'package.json',
    'vite.config.ts',
    'build_android.ps1',
    'make_keystore.ps1',
    'make_patch.ps1',
    'sync_upstream.py',
    'README-site-bridge.md',
    'hiwara-upstream.patch',
    'src\core\api\endpoint.ts',
    'src\core\api\local.ts',
    'src-tauri\src\dns.rs',
    'src-tauri\src\library.rs',
    'src-tauri\src\proxy.rs',
    'src-tauri\src\resolver.rs',
    'src-tauri\src\snapshot.rs',
    'src-tauri\src\storage.rs',
    'src-tauri\src\stream_proxy.rs',
    'src-tauri\tauri.conf.json'
)
foreach ($rel in $mustHave) {
    if (-not (Test-Path (Join-Path $Here $rel))) {
        Fail "关键文件缺失：$rel"
    }
}
Write-Ok "关键文件齐全（$($mustHave.Count) 项）"

# ---------------------------------------------------------------------------
# 打包
# ---------------------------------------------------------------------------
Write-Step "打包到 $Output"

if (Test-Path $Output) { Remove-Item $Output -Force }
$outDir = Split-Path -Parent $Output
if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }

# PowerShell 5.1 把压缩类型拆在两个程序集里：ZipFile / ZipFileExtensions 在
# System.IO.Compression.FileSystem，而 ZipArchiveMode / CompressionLevel 在
# System.IO.Compression。只加载前者会报 "Unable to find type
# [System.IO.Compression.ZipArchiveMode]"，所以两个都要显式加载。
# （pwsh 7 里两个类型同属一个程序集，多加载一次也无害。）
foreach ($asm in 'System.IO.Compression', 'System.IO.Compression.FileSystem') {
    try { Add-Type -AssemblyName $asm -ErrorAction Stop } catch { Fail "加载程序集 $asm 失败：$($_.Exception.Message)" }
}
$zip = [System.IO.Compression.ZipFile]::Open($Output, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($file in $files) {
        $rel = $file.FullName.Substring($Here.Length).TrimStart('\').Replace('\', '/')
        # 顶层加一层目录名，解压后不会散在地上
        $entryName = "$ProjectName/$rel"
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $file.FullName, $entryName, [System.IO.Compression.CompressionLevel]::Optimal
        ) | Out-Null
    }
}
finally {
    $zip.Dispose()
}

$zipSize = (Get-Item $Output).Length
Write-Ok ("{0}  {1:N1} MB" -f (Split-Path -Leaf $Output), ($zipSize / 1MB))

Write-Host "`n完成：$Output" -ForegroundColor Green
Write-Host @'

这是**完全自治**版：装好 APK 就能直接用，不需要电脑配合。
DoT 解析、Cloudflare 的 TLS 栈适配、视频字节转发全部在 App 内的 Rust 层完成。

收到包的人这样用：
  1. 解压
  2. 装好 Node 20+、Rust（rustup）、Android SDK + NDK r27c、JDK 17+
     —— cmake / nasm / ninja / libclang 由 build_android.ps1 自动准备
  3. .\make_keystore.ps1      （生成签名，只第一次）
  4. .\build_android.ps1      （出 APK，产物在 release\ 下，约 72 MB）

首次全量约 30~40 分钟（BoringSSL 要从 C++ 源码编两个 ABI）。
细节、四个必踩的坑、以及怎么跟上游版本，见包里的 README-site-bridge.md。
'@ -ForegroundColor Gray
