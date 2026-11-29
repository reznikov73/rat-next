# Сторож relay-сессии rat.exe.
#
# Зачем: rat.exe держит TCP к relay и не читает его, пока нет сессии. Если сеть
# тихо рвёт соединение (сон ПК, NAT), процесс этого не замечает: в его журнале
# по-прежнему «зарегистрирован», а relay уже считает ID офлайн и отвечает
# вьюеру «ERR OFFLINE». Лечится перезапуском агента.
#
# Правило: если в rat.log последняя запись про интернет — «зарегистрирован»,
# сессия не идёт, и с этой записи прошло больше IdleMinutes, перезапускаем.
#
# Запуск вручную:   pwsh -File tools\rat-watchdog.ps1 -Once
# Постоянно:        положить в Планировщик задач с повтором раз в 5 минут
#
# ВНИМАНИЕ: скрипт завершает процесс rat.exe. Во время активной трансляции
# он этого не делает (видит «сессия началась» без «сессия завершена»).

param(
    [string]$Exe = 'E:\Program Files\Rat Next\rat.exe',
    [string]$LogPath = 'E:\Program Files\Rat Next\rat.log',
    [int]$IdleMinutes = 10,
    [switch]$Once
)

function Get-RelayState {
    param([string]$Path, [int]$TailLines = 400)

    if (-not (Test-Path $Path)) { return $null }
    $lines = Get-Content $Path -Tail $TailLines

    $lastRegister = $null
    $lastSessionStart = $null
    $lastSessionEnd = $null

    foreach ($line in $lines) {
        if ($line -match '^(\d+)\s+\[internet\] зарегистрирован') { $lastRegister = [int64]$Matches[1] }
        if ($line -match '^(\d+)\s+\[internet\] сессия началась') { $lastSessionStart = [int64]$Matches[1] }
        if ($line -match '^(\d+)\s+\[internet\] сессия завершена') { $lastSessionEnd = [int64]$Matches[1] }
    }

    [pscustomobject]@{
        LastRegister = $lastRegister
        SessionOpen  = ($lastSessionStart -ne $null) -and (($lastSessionEnd -eq $null) -or ($lastSessionStart -gt $lastSessionEnd))
    }
}

$state = Get-RelayState -Path $LogPath
if ($null -eq $state -or $null -eq $state.LastRegister) {
    Write-Output 'нет данных о регистрации в журнале — ничего не делаю'
    exit 0
}

$ageMin = ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() - $state.LastRegister) / 60.0
Write-Output ('регистрация была {0:N1} мин назад, сессия открыта: {1}' -f $ageMin, $state.SessionOpen)

if ($state.SessionOpen) { Write-Output 'сессия идёт — не трогаю'; exit 0 }
if ($ageMin -lt $IdleMinutes) { Write-Output 'свежая регистрация — не трогаю'; exit 0 }

Write-Output 'регистрация устарела — перезапускаю агента'
Get-Process rat -ErrorAction SilentlyContinue | ForEach-Object {
    taskkill /PID $_.Id /T /F 2>&1 | Out-Null
}
Start-Sleep -Seconds 2
Start-Process -FilePath $Exe
Start-Sleep -Seconds 6
Get-Content $LogPath -Tail 4
