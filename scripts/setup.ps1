#Requires -Version 7.2
[CmdletBinding()]
param([switch]$ToolsOnly, [string]$Keystore = $env:TAVERN_KEYSTORE)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$sdk = Join-Path $root ".sdk"
New-Item -ItemType Directory -Force -Path $sdk | Out-Null
if (-not $IsWindows -or -not [Environment]::Is64BitOperatingSystem) { throw "Use Windows x64 with PowerShell 7." }

function Install-TavernDependency([string]$BaseName,[string]$Expected,[string]$Check) {
    $archive = Join-Path $sdk "$BaseName.zip"
    if (-not (Test-Path -LiteralPath $archive)) {
        $url = "https://github.com/longbridge/nsh/releases/download/v0.9.0/$BaseName.zip"
        Invoke-WebRequest -Uri $url -OutFile "$archive.part" -MaximumRetryCount 3
        Move-Item -LiteralPath "$archive.part" -Destination $archive
    }
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $Expected) {
        throw "SHA-256 mismatch. Delete the corrupted archive and retry: $archive"
    }
    $zip = [IO.Compression.ZipFile]::OpenRead($archive)
    try {
        $items = @($Check)
        if ($BaseName -eq "nsh-windows-x86_64") { $items += "nsh/LICENSE-APACHE" }
        foreach ($file in $items) {
            $item = $zip.GetEntry($file)
            if (-not $item) {throw "File missing from NSH archive: $file"}
            $dest = Join-Path $sdk $file
            if (Test-Path -LiteralPath $dest) {
                $stream = $item.Open()
                try { $hash=(Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
                finally { $stream.Dispose() }
                if ($hash -eq (Get-FileHash -LiteralPath $dest -Algorithm SHA256).Hash) { continue }
            }
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dest) | Out-Null
            [IO.Compression.ZipFileExtensions]::ExtractToFile($item, $dest, $true)
        }
    } finally { $zip.Dispose() }
}
Install-TavernDependency "nsh-windows-x86_64" "2fded0e8d9634a81e4d9cabba297a7e1a17786664f318eb19851c873e856a8c4" "nsh/bin/nsh.exe"
Install-TavernDependency "nsh-embed-android" "aee36e3f63a01d04aee601e3437a744e6c2cc01aa27a85eaaf7c224f50f1e818" "nsh-embed-android/nsh.aar"
if ($ToolsOnly) { return }
if (-not $env:JAVA_HOME) {throw "Set JAVA_HOME to JDK 21."}
$keytool = Join-Path $env:JAVA_HOME "bin/keytool.exe"
if (-not $Keystore) {$Keystore = Join-Path $HOME ".colab-tavern/tavern.p12"}
$Keystore = [IO.Path]::GetFullPath($Keystore)
$aliasName = $env:TAVERN_ALIAS ?? "tavern"
$prior = $env:TAVERN_PASSWORD
try {
    if (-not $prior) {
        $password = Read-Host "个人签名库密码（至少 8 位，升级时仍需使用）" -AsSecureString
        $env:TAVERN_PASSWORD = [Net.NetworkCredential]::new("",$password).Password
        if ($env:TAVERN_PASSWORD.Length -lt 8) {throw "Choose at least 8 characters."}
    }
    if (-not (Test-Path -LiteralPath $Keystore)) {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Keystore) | Out-Null
        & $keytool -genkeypair -keystore $Keystore -storetype PKCS12 -storepass:env TAVERN_PASSWORD -alias $aliasName -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Tavern Personal" -noprompt
        if ($LASTEXITCODE -ne 0) {throw "Could not create the personal signing key."}
    }
    Write-Host "签名库（自行备份） $Keystore"
    Write-Host "Android 包名  io.github.colabtavern.android"
    & $keytool "-J-Duser.language=en" -list -v -keystore $Keystore -storepass:env TAVERN_PASSWORD -alias $aliasName
    if ($LASTEXITCODE -ne 0) {throw "Cannot read certificate."}
} finally { $env:TAVERN_PASSWORD = $prior }
