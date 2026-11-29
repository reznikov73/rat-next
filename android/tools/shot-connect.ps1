<#
.SYNOPSIS
    Скриншот первого экрана (подключение) с телефона или эмулятора.

.DESCRIPTION
    Ставит свежий debug-APK (ключ -Install), запускает MainActivity в портрете,
    ждёт отрисовку и складывает скриншот в корень проекта как shot_connect_<время>.png.
    На экране подключения трансляции нет, поэтому MediaProjection кадр не чернит.

.EXAMPLE
    .\tools\shot-connect.ps1
    .\tools\shot-connect.ps1 -Install -Name before_fix
#>
[CmdletBinding()]
param(
    [string]$Serial = '192.168.5.148:5555',
    [switch]$Install,
    [string]$Name,
    [int]$WaitSec = 4
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    if ($Install) {
        Write-Host 'сборка…'
        $env:ANDROID_HOME = 'C:\Users\rez\AppData\Local\Android\Sdk'
        & .\gradlew.bat --no-daemon -q assembleDebug
        if ($LASTEXITCODE -ne 0) { throw "сборка упала: $LASTEXITCODE" }
        & adb -s $Serial install -r app\build\outputs\apk\debug\app-debug.apk | Select-Object -Last 1
    }

    & adb -s $Serial shell am start -S -n ru.ratnext.mobile/.ui.MainActivity | Out-Null
    Start-Sleep -Seconds $WaitSec

    $stamp = if ($Name) { $Name } else { Get-Date -Format 'HHmmss' }
    $out = Join-Path $root "shot_connect_$stamp.png"
    & adb -s $Serial shell screencap -p /sdcard/_shot.png
    & adb -s $Serial pull /sdcard/_shot.png $out | Select-Object -Last 1
    & adb -s $Serial shell rm -f /sdcard/_shot.png
    Write-Host "скриншот: $out"
}
finally {
    Pop-Location
}
