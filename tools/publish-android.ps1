# Выпуск Android-версии одной командой: сборка → релизы GitHub и GitVerse →
# подписанный манифест обновлений → пуш.
#
# Примеры:
#   .\tools\publish-android.ps1 -Notes "Исправлено …"            # 0.1.2 → 0.1.3
#   .\tools\publish-android.ps1 -VersionName 0.2.0 -Notes "…"    # вручную
#   .\tools\publish-android.ps1 -DryRun                          # только показать план
#
# Что нужно один раз положить вне репозитория (E:\Work\VSC\_secrets\ratnext\):
#   ratnext.jks, password.txt   — ключ подписи APK и его пароль
#   update-key.pk8              — закрытый ключ подписи манифеста
#   github-token.txt            — PAT GitHub с правом contents:write
#   gitverse-token.txt          — токен GitVerse
# Пути можно переопределить переменными окружения:
#   RAT_SECRETS, RAT_KEYSTORE, RAT_UPDATE_KEY, RAT_GITHUB_TOKEN, RAT_GITVERSE_TOKEN.
#
# Скрипт идемпотентен по тегу: если релиз android-v<версия> уже есть, он
# обновляется, а ассет с тем же именем заменяется.

param(
    [string]$VersionName = '',
    [string]$Notes = '',
    [int]$MinSupported = 0,
    [int]$Rollout = 100,
    [string]$Channel = 'stable',
    [switch]$SkipTests,
    [switch]$NoBuild,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$repoRoot = Split-Path -Parent $PSScriptRoot
$androidDir = Join-Path $repoRoot 'android'
$gradleFile = Join-Path $androidDir 'app/build.gradle.kts'
$distDir = if ($env:RAT_DIST) { $env:RAT_DIST } else { 'E:\Work\VSC\_dist' }
$secrets = if ($env:RAT_SECRETS) { $env:RAT_SECRETS } else { 'E:\Work\VSC\_secrets\ratnext' }

$ghRepo = 'reznikov73/rat-next'
$gvRepo = 'reznikov_a/rat-next'
$gvApi = 'https://api.gitverse.ru'
$gvAccept = 'application/vnd.gitverse.object+json;version=1'

function Step([string]$text) { Write-Host "==> $text" -ForegroundColor Cyan }
function Note([string]$text) { Write-Host "    $text" }
function Fail([string]$text) { throw $text }

function ReadSecret([string]$file, [string]$envName) {
    $fromEnv = [Environment]::GetEnvironmentVariable($envName)
    if ($fromEnv) { return $fromEnv.Trim() }
    $path = Join-Path $secrets $file
    if (-not (Test-Path $path)) { Fail "нет файла с секретом: $path (или переменная $envName)" }
    return (Get-Content $path -Raw).Trim()
}

# --- версия ---------------------------------------------------------------

$gradleText = Get-Content $gradleFile -Raw
$codeMatch = [regex]::Match($gradleText, 'versionCode = (\d+)')
$nameMatch = [regex]::Match($gradleText, 'versionName = "([^"]+)"')
if (-not $codeMatch.Success -or -not $nameMatch.Success) { Fail 'не нашёл versionCode/versionName в build.gradle.kts' }

$currentCode = [int]$codeMatch.Groups[1].Value
$currentName = $nameMatch.Groups[1].Value

if ($VersionName -eq '') {
    $parts = $currentName.Split('.')
    if ($parts.Length -ne 3) { Fail "не разобрать версию '$currentName', укажите -VersionName" }
    $VersionName = "$($parts[0]).$($parts[1]).$([int]$parts[2] + 1)"
}
if ($VersionName -notmatch '^\d+\.\d+\.\d+$') { Fail "версия должна быть вида 1.2.3, а не '$VersionName'" }

$versionCode = $currentCode + 1
$tag = "android-v$VersionName"

Step "Версия $currentName ($currentCode) → $VersionName ($versionCode), тег $tag"
if ($Notes.Trim() -eq '') {
    $Notes = "Версия $VersionName."
    Note 'заметки не заданы — будет короткая строка'
}

# --- подготовка окружения -------------------------------------------------

$keystore = if ($env:RAT_KEYSTORE) { $env:RAT_KEYSTORE } else { Join-Path $secrets 'ratnext.jks' }
if (-not (Test-Path $keystore)) { Fail "нет ключа подписи: $keystore" }
$keyPass = ReadSecret 'password.txt' 'RAT_STORE_PASSWORD'
$updateKey = if ($env:RAT_UPDATE_KEY) { $env:RAT_UPDATE_KEY } else { Join-Path $secrets 'update-key.pk8' }
if (-not (Test-Path $updateKey)) { Fail "нет ключа подписи манифеста: $updateKey" }
$ghToken = ReadSecret 'github-token.txt' 'RAT_GITHUB_TOKEN'
$gvToken = ReadSecret 'gitverse-token.txt' 'RAT_GITVERSE_TOKEN'

$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'C:\Users\rez\AppData\Local\Android\Sdk' }
$env:RAT_KEYSTORE = $keystore
$env:RAT_STORE_PASSWORD = $keyPass
$env:RAT_KEY_ALIAS = if ($env:RAT_KEY_ALIAS) { $env:RAT_KEY_ALIAS } else { 'ratnext' }
$env:RAT_KEY_PASSWORD = $keyPass
$env:GIT_TERMINAL_PROMPT = '0'

$ghHeaders = @{
    Authorization          = "Bearer $ghToken"
    Accept                 = 'application/vnd.github+json'
    'X-GitHub-Api-Version' = '2022-11-28'
}

function Invoke-Gh([string]$method, [string]$uri, $body) {
    $call = @{ Method = $method; Uri = $uri; Headers = $ghHeaders; ErrorAction = 'Stop' }
    if ($null -ne $body) {
        $json = if ($body -is [string]) { $body } else { $body | ConvertTo-Json -Depth 5 }
        $call.Body = [System.Text.Encoding]::UTF8.GetBytes($json)
        $call.ContentType = 'application/json; charset=utf-8'
    }
    return Invoke-RestMethod @call
}

function Invoke-Gv([string]$method, [string]$uri, $body) {
    $headers = @{ Authorization = $gvToken; Accept = $gvAccept }
    $call = @{ Method = $method; Uri = $uri; Headers = $headers; ErrorAction = 'Stop' }
    if ($null -ne $body) {
        $json = if ($body -is [string]) { $body } else { $body | ConvertTo-Json -Depth 5 }
        $call.Body = [System.Text.Encoding]::UTF8.GetBytes($json)
        $call.ContentType = 'application/json; charset=utf-8'
    }
    return Invoke-RestMethod @call
}

function Get-Assets($release) {
    if ($null -eq $release) { return @() }
    $prop = $release.PSObject.Properties['assets']
    if ($null -eq $prop -or $null -eq $prop.Value) { return @() }
    return @($prop.Value)
}

if ($DryRun) {
    Step 'DryRun: дальше были бы такие шаги'
    Note '1. правка build.gradle.kts (versionCode/versionName)'
    Note '2. gradlew assembleRelease с подписью'
    Note "3. APK → $distDir\rat-next-android-$VersionName.apk"
    Note '4. коммит версии и пуш в main (GitHub + GitVerse)'
    Note "5. релиз $tag на GitHub и GitVerse, загрузка APK"
    Note '6. make-update-manifest.ps1 → updates/android/latest.json + .sig'
    Note '7. коммит манифеста, пуш в main и тег в GitVerse'
    exit 0
}

# --- сборка ---------------------------------------------------------------

if (-not $NoBuild) {
    Step 'Правлю версию в build.gradle.kts'
    $patched = [regex]::Replace($gradleText, 'versionCode = \d+', "versionCode = $versionCode")
    $patched = [regex]::Replace($patched, 'versionName = "[^"]+"', "versionName = `"$VersionName`"")
    Set-Content -Path $gradleFile -Value $patched -Encoding utf8 -NoNewline

    Step 'Собираю подписанный release APK'
    Push-Location $androidDir
    try {
        & .\gradlew.bat --no-daemon -q assembleRelease
        if ($LASTEXITCODE -ne 0) { Fail 'сборка не удалась' }
    } finally {
        Pop-Location
    }
    $built = Join-Path $androidDir 'app/build/outputs/apk/release/app-release.apk'
    if (-not (Test-Path $built)) { Fail "нет APK: $built" }
    New-Item -ItemType Directory -Path $distDir -Force | Out-Null
    $apk = Join-Path $distDir "rat-next-android-$VersionName.apk"
    Copy-Item $built $apk -Force
} else {
    $apk = Join-Path $distDir "rat-next-android-$VersionName.apk"
    if (-not (Test-Path $apk)) { Fail "нет готового APK: $apk" }
}

$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item -LiteralPath $apk).Length
Step "APK: $apk ($size байт)"
Note "sha256 $hash"

# Проверка подписи APK: без сертификата релиз уйдёт «никакой».
$apksigner = Get-ChildItem -Path (Join-Path $env:ANDROID_HOME 'build-tools') -Directory |
    Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'apksigner.bat' } |
    Where-Object { Test-Path $_ } | Select-Object -First 1
if ($apksigner) {
    $verify = & $apksigner verify --print-certs $apk 2>&1
    if ($LASTEXITCODE -ne 0) { Fail "APK не подписан: $verify" }
    $certMatch = $verify | Select-String -Pattern 'certificate DN: (.*)' | Select-Object -First 1
    if (-not $certMatch) { Fail "не удалось прочитать сертификат APK: $verify" }
    Note "сертификат: $($certMatch.Matches.Groups[1].Value)"
}

# --- коммит версии и пуш --------------------------------------------------

function Push-WithToken([string]$remote, [string]$refspec = 'main') {
    # Credential helper на этой машине зависает, поэтому пушим разовым URL.
    if ($remote -eq 'origin') {
        & git -C $repoRoot push "https://x-access-token:$ghToken@github.com/$ghRepo.git" $refspec --no-progress --force
    } else {
        & git -C $repoRoot push "https://$($gvRepo.Split('/')[0]):$gvToken@gitverse.ru/$gvRepo.git" $refspec --no-progress --force
    }
    if ($LASTEXITCODE -ne 0) { Fail "git push $remote $refspec не удался" }
}

Step 'Коммичу версию'
& git -C $repoRoot add -- android updates
& git -C $repoRoot commit -q -m "android: $VersionName"
if ($LASTEXITCODE -ne 0) { Note 'нечего коммитить — продолжаю' }

Step 'Пушу main в GitHub и GitVerse'
Push-WithToken 'origin'
Push-WithToken 'gitverse'

$commit = (& git -C $repoRoot rev-parse HEAD).Trim()

Step 'Ставлю тег и пушу его в оба репозитория'
& git -C $repoRoot tag -f $tag $commit
if ($LASTEXITCODE -ne 0) { Fail 'не удалось поставить тег' }
Push-WithToken 'origin' "refs/tags/$tag"
Push-WithToken 'gitverse' "refs/tags/$tag"

# --- релизы ---------------------------------------------------------------

function Publish-GitHub {
    $release = $null
    try {
        $release = Invoke-Gh 'GET' "https://api.github.com/repos/$ghRepo/releases/tags/$tag" $null
    } catch { $release = $null }

    $payload = @{
        tag_name         = $tag
        target_commitish = 'main'
        name             = "Rat Next для Android $VersionName"
        body             = $Notes
        draft            = $false
        prerelease       = $Channel -ne 'stable'
    }
    if ($release) {
        Note "релиз уже есть (id $($release.id)) — обновляю"
        $release = Invoke-Gh 'PATCH' "https://api.github.com/repos/$ghRepo/releases/$($release.id)" $payload
    } else {
        $release = Invoke-Gh 'POST' "https://api.github.com/repos/$ghRepo/releases" $payload
    }

    $assetName = "rat-next-android-$VersionName.apk"
    foreach ($old in (Get-Assets $release)) {
        if ($old.name -eq $assetName) {
            Invoke-Gh 'DELETE' "https://api.github.com/repos/$ghRepo/releases/assets/$($old.id)" $null | Out-Null
        }
    }
    $uploaded = Invoke-RestMethod -Method Post `
        -Uri "https://uploads.github.com/repos/$ghRepo/releases/$($release.id)/assets?name=$assetName" `
        -Headers $ghHeaders -InFile $apk -ContentType 'application/vnd.android.package-archive' `
        -TimeoutSec 300
    if ($uploaded.state -ne 'uploaded') { Fail "ассет GitHub не загрузился: $($uploaded.state)" }
    Note "GitHub: $($release.html_url) (ассет $($uploaded.size) байт)"
}

function Publish-GitVerse {
    # Ассет принимается только multipart-ом с полями attachment и name.
    $releases = Invoke-Gv 'GET' "$gvApi/repos/$gvRepo/releases" $null
    $release = @($releases) | Where-Object { $_.tag_name -eq $tag } | Select-Object -First 1
    $payload = @{
        tag_name         = $tag
        target_commitish = 'main'
        name             = "Rat Next для Android $VersionName"
        body             = $Notes
    }
    if ($release) {
        Note "релиз уже есть (id $($release.id)) — обновляю"
        $release = Invoke-Gv 'PATCH' "$gvApi/repos/$gvRepo/releases/$($release.id)" $payload
        foreach ($old in (Get-Assets $release)) {
            if ($old.name -eq "rat-next-android-$VersionName.apk") {
                Invoke-Gv 'DELETE' "$gvApi/repos/$gvRepo/releases/$($release.id)/assets/$($old.id)" $null | Out-Null
            }
        }
    } else {
        $release = Invoke-Gv 'POST' "$gvApi/repos/$gvRepo/releases" $payload
    }

    $resp = & curl.exe -s -w '|HTTP:%{http_code}' -X POST "$gvApi/repos/$gvRepo/releases/$($release.id)/assets" `
        -H "Authorization: $gvToken" -H "Accept: $gvAccept" `
        -F "attachment=@$apk" -F "name=rat-next-android-$VersionName.apk"
    if ($resp -notmatch '\|HTTP:20\d') { Fail "ассет GitVerse не загрузился: $resp" }
    Note "GitVerse: $($release.html_url)"
}

Step 'Публикую релиз на GitHub'
Publish-GitHub
Step 'Публикую релиз на GitVerse'
Publish-GitVerse

# --- манифест -------------------------------------------------------------

Step 'Генерирую подписанный манифест'
& pwsh -NoProfile -File (Join-Path $repoRoot 'tools/make-update-manifest.ps1') `
    -Apk $apk -VersionCode $versionCode -VersionName $VersionName -Notes $Notes `
    -Channel $Channel -Rollout $Rollout -MinSupported $MinSupported `
    -ApkBaseUrl "https://github.com/$ghRepo/releases/download/$tag" `
    -OutDir (Join-Path $repoRoot 'updates/android') -KeyPath $updateKey
if ($LASTEXITCODE -ne 0) { Fail 'манифест не сгенерирован' }

Step 'Коммичу манифест'
& git -C $repoRoot add updates/android/latest.json updates/android/latest.json.sig
& git -C $repoRoot commit -q -m "android: манифест обновления $VersionName ($versionCode)"
if ($LASTEXITCODE -ne 0) { Note 'манифест не изменился — продолжаю' }

Step 'Пушу main после манифеста'
Push-WithToken 'origin'
Push-WithToken 'gitverse'

Write-Host ''
Step "Готово: $VersionName ($versionCode)"
Note "APK: $apk"
Note "sha256: $hash"
Note "GitHub: https://github.com/$ghRepo/releases/tag/$tag"
Note "Манифест: https://raw.githubusercontent.com/$ghRepo/main/updates/android/latest.json"
Note 'Обновление появится у устройств в течение суток (или сразу — по кнопке).'
