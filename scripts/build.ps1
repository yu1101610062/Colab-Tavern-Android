#Requires -Version 7.2
[CmdletBinding()]
param([string]$Keystore = $env:TAVERN_KEYSTORE)
$ErrorActionPreference="Stop"
$root = Split-Path -Parent $PSScriptRoot
if (-not $Keystore) { $Keystore = Join-Path $HOME ".colab-tavern/tavern.p12" }
if (-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) {throw "Run scripts/setup.ps1 first."}
$Keystore = (Resolve-Path -LiteralPath $Keystore).Path
if (-not $env:JAVA_HOME -or -not $env:ANDROID_HOME) {throw "Set JAVA_HOME and ANDROID_HOME."}
$priorPassword = $env:TAVERN_PASSWORD
$priorStore = $env:TAVERN_KEYSTORE
Push-Location $root
try {
    & "$PSScriptRoot/setup.ps1" -ToolsOnly
    if (-not $priorPassword) {
        $password = Read-Host "个人签名库密码" -AsSecureString
        $env:TAVERN_PASSWORD = [Net.NetworkCredential]::new("",$password).Password
    }
    $env:TAVERN_KEYSTORE = $Keystore
    & .\gradlew.bat --no-daemon --no-configuration-cache :app:testDebugUnitTest :app:assembleRelease
    if ($LASTEXITCODE -ne 0) {throw "Android build failed."}
    $out = "app/build/outputs/apk/release/app-release.apk"
    & (Join-Path $env:ANDROID_HOME "build-tools/37.0.0/apksigner.bat") verify --print-certs $out
    if ($LASTEXITCODE -ne 0) {throw "APK signature verification failed."}
    Write-Host "个人安装包 $((Resolve-Path -LiteralPath $out).Path)"
} finally {
    $env:TAVERN_PASSWORD = $priorPassword
    $env:TAVERN_KEYSTORE = $priorStore
    Pop-Location
}
