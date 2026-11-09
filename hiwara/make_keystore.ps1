<#
.SYNOPSIS
    生成一个本地自签名密钥库，并把 keystore.properties 写到 Tauri 的 Android 工程里。

.DESCRIPTION
    打 release APK 必须签名，而 hiwara 仓库只带了一份 keystore.properties.example。
    Android 的构建脚本（src-tauri\gen\android\app\build.gradle.kts）会读
    src-tauri\gen\android\keystore.properties，里面指向一个 .keystore 文件。

    这个脚本用 JDK 自带的 keytool 造一个，密码随机生成后写进同一个文件，只在本机
    用，不提交（_scratch 已在 .gitignore 里）。

    只在第一次需要 release 包时跑一遍即可；重复执行会覆盖旧签名 —— 覆盖后新 APK
    无法覆盖安装到旧 APK 上，需要先卸载。

.EXAMPLE
    .\make_keystore.ps1

.EXAMPLE
    .\make_keystore.ps1 -Password 'my-secret' -Force
#>
[CmdletBinding()]
param(
    # 密钥库与密钥口令（PKCS12 下两者必须相同）。不给就随机生成。
    [string]$Password,
    # 已存在时是否覆盖
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$AndroidDir = Join-Path $Here 'src-tauri\gen\android'
$KeystorePath = Join-Path $AndroidDir 'android.keystore'
$PropsPath = Join-Path $AndroidDir 'keystore.properties'
$Alias = 'hiwara'

function Write-Step($text) { Write-Host "`n=== $text ===" -ForegroundColor Cyan }
function Write-Ok($text) { Write-Host "  [ok] $text" -ForegroundColor Green }
function Fail($text) { Write-Host "  [x] $text" -ForegroundColor Red; exit 1 }

Write-Step '检查签名材料'

if (-not (Test-Path $AndroidDir)) {
    Fail "找不到 Android 工程目录：$AndroidDir（先跑一次 tauri android init 或 tauri android build）。"
}

if ((Test-Path $KeystorePath) -and -not $Force) {
    Write-Ok "密钥库已存在：$KeystorePath（要重建加 -Force）"
    exit 0
}

# keytool 随 JDK 走；JAVA_HOME 没配就退回到 PATH 上的 java 同目录找。
$keytool = $null
if ($env:JAVA_HOME) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
    if (Test-Path $candidate) { $keytool = $candidate }
}
if (-not $keytool) {
    $javaCmd = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCmd) {
        $candidate = Join-Path (Split-Path -Parent $javaCmd.Source) 'keytool.exe'
        if (Test-Path $candidate) { $keytool = $candidate }
    }
}
if (-not $keytool) { Fail '找不到 keytool，请安装 JDK 并设置 JAVA_HOME。' }
Write-Ok "keytool = $keytool"

if (-not $Password) {
    # 随机口令：32 位字母数字，够用且不用记（会写进 keystore.properties）。
    $chars = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'.ToCharArray()
    $Password = -join (1..32 | ForEach-Object { $chars | Get-Random })
}
if ($Password.Length -lt 6) { Fail '口令至少 6 个字符（keytool 的要求）。' }

Write-Step '生成密钥库'

Remove-Item $KeystorePath -ErrorAction SilentlyContinue
& $keytool -genkeypair `
    -keystore $KeystorePath `
    -storetype PKCS12 `
    -alias $Alias `
    -keyalg RSA `
    -keysize 2048 `
    -validity 10000 `
    -storepass $Password `
    -keypass $Password `
    -dname 'CN=hiwara, OU=personal, O=personal, L=local, ST=local, C=CN'

if ($LASTEXITCODE -ne 0) { Fail 'keytool 生成密钥库失败。' }
Write-Ok "已生成：$KeystorePath"

Write-Step '写入 keystore.properties'

# 注意 key.store 是相对 src-tauri\gen\android 的路径，与 build.gradle.kts 的
# rootProject.file(...) 解析方式一致。
@"
# 本机自签名配置（由 make_keystore.ps1 生成，仅个人使用，不要提交）
key.store=android.keystore
key.store.password=$Password
key.alias=$Alias
key.alias.password=$Password
"@ | Set-Content -Path $PropsPath -Encoding UTF8

Write-Ok "已写入：$PropsPath"
Write-Host "`n现在可以跑 .\build_android.ps1 打 release 包了。" -ForegroundColor Green
Write-Host '提示：这份签名只在这台机器上有，务必备份 android.keystore 与这份口令，否则以后无法覆盖升级。' -ForegroundColor Yellow
