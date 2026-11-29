<#
.SYNOPSIS
    Установка свежего debug-APK на телефон и подготовка к отладке.

.DESCRIPTION
    Подключается по adb, при необходимости собирает APK, ставит его поверх старого,
    заново включает службу доступности (после переустановки она слетает),
    запускает приложение и делает контрольный скриншот.

.EXAMPLE
    .\tools\install-phone.ps1
    .\tools\install-phone.ps1 -Serial 127.0.0.1:5555        # BlueStacks
    .\tools\install-phone.ps1 -SkipBuild
#>
[CmdletBinding()]
param(
    [string]$Serial = '192.168.5.148:5555',
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$pkg = 'ru.ratnext.mobile'
$svc = "$pkg/$pkg.agent.RatAccessibilityService"
$apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'

function Adb { & adb -s $Serial @args 2>&1 }

Push-Location $root
try {
    if ($Serial -match ':\d+$') {
        Write-Host "подключение к $Serial…"
        & adb connect $Serial | Out-Null
    }
    $state = (& adb devices | Select-String ([regex]::Escape($Serial))) -join ''
    if ($state -notmatch '\sdevice\s*$') {
        throw "устройство $Serial не в сети. Включите Wi-Fi на телефоне (та же сеть) или подключите USB-кабелем, затем повторите."
    }

    if (-not $SkipBuild) {
        Write-Host 'сборка…'
        $env:ANDROID_HOME = 'C:\Users\rez\AppData\Local\Android\Sdk'
        & .\gradlew.bat --no-daemon -q assembleDebug
        if ($LASTEXITCODE -ne 0) { throw "сборка упала: $LASTEXITCODE" }
    }

    Write-Host 'установка…'
    $result = Adb install -r $apk
    $result | Select-Object -Last 1 | Out-Host
    if ($result -notmatch 'Success') { throw "установка не удалась: $($result -join ' ')" }

    Write-Host 'служба доступности…'
    Adb shell settings put secure accessibility_enabled 0 | Out-Null
    Adb shell settings put secure enabled_accessibility_services $svc | Out-Null
    Adb shell settings put secure accessibility_enabled 1 | Out-Null
    Start-Sleep -Seconds 2

    Adb shell am start -S -n "$pkg/.ui.MainActivity" | Out-Null
    Start-Sleep -Seconds 3

    $version = (Adb shell dumpsys package $pkg | Select-String 'versionName=' | Select-Object -First 1) -replace '\s+', ' '
    Write-Host "установлено:$version"

    $shot = Join-Path $root 'shot_after_install.png'
    Adb shell screencap -p /sdcard/_shot.png | Out-Null
    Adb pull /sdcard/_shot.png $shot | Select-Object -Last 1 | Out-Host
    Adb shell rm -f /sdcard/_shot.png | Out-Null
    Write-Host "скриншот: $shot"
}
finally {
    Pop-Location
}
