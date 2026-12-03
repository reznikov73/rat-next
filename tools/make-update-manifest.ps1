# Генератор подписанного манифеста обновлений Rat Next Android.
#
# Делает два файла в папке назначения:
#   latest.json      — сам манифест (тот же JSON, что читает приложение);
#   latest.json.sig  — подпись ECDSA P-256 (SHA256withECDSA) по «сырым» байтам
#                      latest.json, в base64.
#
# Приложение сначала проверяет подпись над телом ответа встроенным публичным
# ключом (android/update-pubkey.txt), и только потом разбирает JSON. Поэтому
# подменить поле в манифесте, не имея закрытого ключа, нельзя.
#
# Пример:
#   .\tools\make-update-manifest.ps1 -Apk ..\_dist\rat-next-android-0.1.1.apk `
#       -VersionCode 2 -VersionName 0.1.1 -Notes "Что нового" `
#       -ApkBaseUrl https://github.com/reznikov73/rat-next/releases/download/android-v0.1.1
#
# Закрытый ключ по умолчанию: E:\Work\VSC\_secrets\ratnext\update-key.pk8
# (переопределяется -KeyPath или переменной окружения RAT_UPDATE_KEY).

param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [Parameter(Mandatory = $true)][int]$VersionCode,
    [Parameter(Mandatory = $true)][string]$VersionName,
    [string]$Notes = '',
    [string]$Channel = 'stable',
    [int]$Rollout = 100,
    [int]$MinSupported = 0,
    [string]$ApkBaseUrl = '',
    [string]$OutDir = 'updates/android',
    [string]$KeyPath = ''
)

$ErrorActionPreference = 'Stop'

if ($KeyPath -eq '') {
    $KeyPath = if ($env:RAT_UPDATE_KEY) { $env:RAT_UPDATE_KEY } else { 'E:\Work\VSC\_secrets\ratnext\update-key.pk8' }
}

$apkFile = Get-Item -LiteralPath $Apk
if (-not (Test-Path $KeyPath)) { throw "нет закрытого ключа: $KeyPath" }

$apkName = $apkFile.Name
$url = if ($ApkBaseUrl.Trim() -ne '') {
    $ApkBaseUrl.TrimEnd('/') + '/' + $apkName
} else {
    # По умолчанию — ссылка на ассет релиза GitHub с тем же именем файла.
    "https://github.com/reznikov73/rat-next/releases/download/android-v$VersionName/$apkName"
}

$hash = (Get-FileHash -LiteralPath $apkFile.FullName -Algorithm SHA256).Hash.ToLowerInvariant()

$manifest = [ordered]@{
    versionCode             = $VersionCode
    versionName             = $VersionName
    apkUrl                  = $url
    sha256                  = $hash
    size                    = $apkFile.Length
    notes                   = $Notes
    channel                 = $Channel
    rollout                 = $Rollout
    minSupportedVersionCode = $MinSupported
    publishedAt             = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
}

# JSON без BOM, с LF: подпись считается по ровно этим байтам.
$json = ($manifest | ConvertTo-Json -Depth 4) -replace "`r`n", "`n"
$jsonBytes = [System.Text.Encoding]::UTF8.GetBytes($json)

$ec = [System.Security.Cryptography.ECDsa]::Create()
$ec.ImportPkcs8PrivateKey([IO.File]::ReadAllBytes($KeyPath), [ref]0)
$signature = $ec.SignData(
    $jsonBytes,
    [System.Security.Cryptography.HashAlgorithmName]::SHA256,
    [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
$ec.Dispose()

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
[IO.File]::WriteAllBytes((Join-Path $OutDir 'latest.json'), $jsonBytes)
[IO.File]::WriteAllText((Join-Path $OutDir 'latest.json.sig'), [Convert]::ToBase64String($signature))

Write-Output "манифест: $(Join-Path $OutDir 'latest.json')"
Write-Output "версия: $VersionName ($VersionCode), sha256: $hash"
Write-Output "apk: $url"
