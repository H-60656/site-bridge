<#
.SYNOPSIS
    从「上游干净副本 + 当前工作副本」重新生成 hiwara-upstream.patch。

.DESCRIPTION
    上游发新版时，跟着走这套流程：

        1. 把新版源码解压到 ..\hiwara-pristine（覆盖旧的干净副本）
        2. 用 git apply 试打旧补丁：
               cd ..\hiwara-pristine
               git init; git config core.autocrlf false
               git apply --whitespace=nowarn ..\hiwara\hiwara-upstream.patch
           冲突少就直接提交，冲突多就在这份工作副本上手工合并，
           合并完把它当作新的 ..\hiwara 工作副本。
        3. 跑本脚本，重新生成补丁（会自动校验能否逐字节还原工作副本）

    本脚本做的事：在一个临时 git 仓库里先提交上游基线，再把工作副本覆盖上去，
    用 git diff --cached --binary 算出补丁。之所以不直接 diff 两个目录，是因为
    git 能正确处理二进制文件与文件新增/删除，也能让补丁本身可以被 git apply 消费。

    **行尾是关键**：上游仓库是 LF，Windows 上编辑过的文件很容易变成 CRLF，
    那样 diff 里会混进成百上千行「只有行尾不同」的噪音。脚本会先把文本文件
    统一归一到 LF 再比对；补丁应用端也必须 `git config core.autocrlf false`。

.PARAMETER Pristine
    上游干净副本目录。默认 ..\hiwara-pristine。

.PARAMETER Work
    改造后的工作副本目录。默认本脚本所在目录。

.PARAMETER Output
    补丁输出路径。默认 <Work>\hiwara-upstream.patch。

.PARAMETER KeepTemp
    保留临时 git 仓库，便于排查。

.EXAMPLE
    .\make_patch.ps1

.EXAMPLE
    .\make_patch.ps1 -Pristine D:\hiwara-0.3.8 -Verify:$false
#>
param(
    [string]$Pristine,
    [string]$Work,
    [string]$Output,
    [switch]$KeepTemp,
    [bool]$Verify = $true
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $Here                  # ...\site-bridge
if (-not $Work) { $Work = $Here }
$Work = [System.IO.Path]::GetFullPath($Work)
if (-not $Pristine) {
    # 上游干净副本是本机构建缓存，放 _scratch（不进 git）。
    $Pristine = Join-Path (Join-Path $RepoRoot '_scratch') 'hiwara-pristine'
}
$Pristine = [System.IO.Path]::GetFullPath($Pristine)
if (-not $Output) { $Output = Join-Path $Work 'hiwara-upstream.patch' }
$Output = [System.IO.Path]::GetFullPath($Output)

function Write-Step($text) { Write-Host "`n=== $text ===" -ForegroundColor Cyan }
function Write-Ok($text) { Write-Host "  [ok] $text" -ForegroundColor Green }
function Write-Warn($text) { Write-Host "  [!] $text" -ForegroundColor Yellow }
function Fail($text) { Write-Host "  [x] $text" -ForegroundColor Red; exit 1 }

if (-not (Test-Path $Pristine)) { Fail "找不到上游干净副本：$Pristine" }
if (-not (Test-Path (Join-Path $Pristine 'package.json'))) { Fail "上游副本不像 hiwara 源码（缺 package.json）：$Pristine" }
if (-not (Test-Path (Join-Path $Work 'package.json'))) { Fail "工作副本不像 hiwara 源码（缺 package.json）：$Work" }

$upVersion = (Get-Content (Join-Path $Pristine 'package.json') -Raw | ConvertFrom-Json).version
Write-Host "上游基线版本：$upVersion" -ForegroundColor Gray

# ---------------------------------------------------------------------------
# 排除规则：构建产物、本机密钥、自动生成物都不该进补丁
# ---------------------------------------------------------------------------
$excludeDirs = @(
    'node_modules', 'dist', 'target', 'build', '.gradle', 'release',
    'edit', '__pycache__', '.git', 'jniLibs'
)
$excludeFiles = @(
    '^android\.keystore$',
    '^keystore\.properties$',
    '^tauri\.properties$',
    '^tauri\.settings\.gradle$',
    '^tauri\.build\.gradle\.kts$',
    '^proguard-tauri\.pro$',
    '\.log$'
)
# 补丁文件自己不能进补丁（否则每生成一次就自我膨胀一轮）
$excludeFiles += '^' + [regex]::Escape((Split-Path -Leaf $Output)) + '$'
$excludePathFragments = @(
    '\gen\android\app\src\main\assets\',
    '\gen\android\app\src\main\jniLibs\',
    '\gen\android\app\src\main\java\com\qisato\hiwara\generated\',
    '\gen\schemas\',
    '\android\.tauri\'
)

function Test-Excluded([string]$rel, [string]$name) {
    $parts = $rel -split '\\'
    for ($i = 0; $i -lt $parts.Count - 1; $i++) {
        if ($excludeDirs -contains $parts[$i]) { return $true }
    }
    foreach ($frag in $excludePathFragments) {
        if (("\$rel") -like "*$frag*") { return $true }
    }
    foreach ($pattern in $excludeFiles) {
        if ($name -match $pattern) { return $true }
    }
    return $false
}

# ---------------------------------------------------------------------------
# 行尾归一：文本文件统一成 LF（上游约定），二进制文件原样
# ---------------------------------------------------------------------------
$binaryExt = @(
    '.png', '.jpg', '.jpeg', '.gif', '.webp', '.ico', '.icns', '.bmp',
    '.ttf', '.otf', '.woff', '.woff2', '.eot',
    '.mp3', '.mp4', '.webm', '.wav',
    '.zip', '.gz', '.7z', '.jar', '.so', '.a', '.dll', '.exe', '.dylib',
    '.keystore', '.jks', '.pdf'
)
function Test-Binary([string]$path) {
    $ext = [System.IO.Path]::GetExtension($path).ToLowerInvariant()
    if ($binaryExt -contains $ext) { return $true }
    # 读前 8KB，含 NUL 就当二进制
    $fs = [System.IO.File]::OpenRead($path)
    try {
        $n = [math]::Min(8192, $fs.Length)
        if ($n -le 0) { return $false }
        $buf = New-Object byte[] $n
        [void]$fs.Read($buf, 0, $n)
        foreach ($b in $buf) { if ($b -eq 0) { return $true } }
        return $false
    }
    finally { $fs.Dispose() }
}

function Copy-Tree([string]$from, [string]$to) {
    $copied = 0
    $normalized = 0
    Get-ChildItem -Path $from -Recurse -File -Force | ForEach-Object {
        $rel = $_.FullName.Substring($from.Length).TrimStart('\')
        if (Test-Excluded $rel $_.Name) { return }

        $dest = Join-Path $to $rel
        $destDir = Split-Path -Parent $dest
        if (-not (Test-Path $destDir)) { New-Item -ItemType Directory -Force -Path $destDir | Out-Null }

        if (Test-Binary $_.FullName) {
            Copy-Item -LiteralPath $_.FullName -Destination $dest -Force
            $copied++
            return
        }

        # 文本：读全文 → 行尾归一为 LF → 保留原 BOM 情况写回
        $bytes = [System.IO.File]::ReadAllBytes($_.FullName)
        $hasBom = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
        $offset = if ($hasBom) { 3 } else { 0 }
        $text = [System.Text.Encoding]::UTF8.GetString($bytes, $offset, $bytes.Length - $offset)
        $fixed = $text -replace "`r`n", "`n"
        if ($fixed -ne $text) { $normalized++ }
        $enc = New-Object System.Text.UTF8Encoding($hasBom)
        [System.IO.File]::WriteAllText($dest, $fixed, $enc)
        $copied++
    }
    return @{ Copied = $copied; Normalized = $normalized }
}

# ---------------------------------------------------------------------------
# 1. 建临时仓库并提交上游基线
# ---------------------------------------------------------------------------
Write-Step '准备临时 git 仓库（提交上游基线）'

$Temp = Join-Path ([System.IO.Path]::GetTempPath()) ("hiwara-patchgen-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Force -Path $Temp | Out-Null
Write-Host "  temp: $Temp" -ForegroundColor Gray

$stat = Copy-Tree $Pristine $Temp
Write-Ok ("基线复制 {0} 个文件（行尾归一 {1} 个）" -f $stat.Copied, $stat.Normalized)

Push-Location $Temp
try {
    git init -q 2>&1 | Out-Null
    git config core.autocrlf false
    git config user.name patchgen
    git config user.email patchgen@local
    git add -A 2>&1 | Out-Null
    git commit -q -m "baseline v$upVersion" 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail '提交上游基线失败' }
}
finally { Pop-Location }
Write-Ok '基线已提交'

# ---------------------------------------------------------------------------
# 2. 用工作副本覆盖，算 diff
# ---------------------------------------------------------------------------
Write-Step '覆盖工作副本并计算补丁'

$stat2 = Copy-Tree $Work $Temp
Write-Ok ("工作副本覆盖 {0} 个文件（行尾归一 {1} 个）" -f $stat2.Copied, $stat2.Normalized)

Push-Location $Temp
try {
    git add -A 2>&1 | Out-Null
    $diff = git diff --cached --binary
    if ($LASTEXITCODE -ne 0) { Fail '计算 diff 失败' }
}
finally { Pop-Location }

if (-not $diff) { Fail '工作副本与上游基线完全一致，没什么可打包的' }

$shortstat = (git -C $Temp diff --cached --shortstat) -join ''
[System.IO.File]::WriteAllText($Output, ($diff -join "`n") + "`n", (New-Object System.Text.UTF8Encoding($false)))

$size = (Get-Item $Output).Length
Write-Ok ("{0}  {1:N0} 字节" -f (Split-Path -Leaf $Output), $size)
Write-Host "  $shortstat" -ForegroundColor Gray

# ---------------------------------------------------------------------------
# 3. 校验：干净副本上 apply 能否逐字节还原工作副本
# ---------------------------------------------------------------------------
if ($Verify) {
    Write-Step '校验补丁'

    $Check = Join-Path ([System.IO.Path]::GetTempPath()) ("hiwara-patchcheck-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
    New-Item -ItemType Directory -Force -Path $Check | Out-Null
    [void](Copy-Tree $Pristine $Check)

    Push-Location $Check
    try {
        git init -q 2>&1 | Out-Null
        git config core.autocrlf false
        git apply --whitespace=nowarn $Output 2>&1 | ForEach-Object { Write-Host "  $_" -ForegroundColor Gray }
        if ($LASTEXITCODE -ne 0) { Fail 'git apply 失败 —— 补丁打不上，检查行尾设置' }
    }
    finally { Pop-Location }
    Write-Ok 'git apply 成功'

    # 逐文件比对（只比参与补丁的文件）
    $patchedFiles = @()
    foreach ($line in ($diff -split "`n")) {
        if ($line -match '^diff --git a/(.+?) b/(.+)$') { $patchedFiles += $Matches[2] }
    }
    $patchedFiles = $patchedFiles | Sort-Object -Unique

    $mismatch = @()
    foreach ($rel in $patchedFiles) {
        $a = Join-Path $Check ($rel -replace '/', '\')
        $b = Join-Path $Work ($rel -replace '/', '\')
        if (-not (Test-Path $a)) { $mismatch += "$rel (补丁后缺失)"; continue }
        if (-not (Test-Path $b)) { $mismatch += "$rel (工作副本缺失)"; continue }
        if ((Get-FileHash $a -Algorithm MD5).Hash -ne (Get-FileHash $b -Algorithm MD5).Hash) {
            $mismatch += "$rel (内容不同)"
        }
    }

    if ($mismatch.Count -eq 0) {
        Write-Ok ("PATCH VERIFIED: {0} 个改动文件逐字节还原工作副本" -f $patchedFiles.Count)
    }
    else {
        Write-Warn "有 $($mismatch.Count) 个文件对不上："
        $mismatch | Select-Object -First 20 | ForEach-Object { Write-Host "    $_" -ForegroundColor Yellow }
        Write-Warn '多半是某个文件的行尾不是 LF，或者被排除规则漏掉了'
    }

    Remove-Item -LiteralPath $Check -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $KeepTemp) {
    Remove-Item -LiteralPath $Temp -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "`n完成：$Output" -ForegroundColor Green
