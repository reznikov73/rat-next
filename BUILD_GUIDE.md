# Rat Next — полная сборка: инструкция для агента

Назначение: любой агент, читая этот файл, может собрать **всё** без дополнительных
вопросов. Проверено на этой машине 2026-12-28 (портатив, Linux-relay, установщик и
debug-APK — собраны; подписанный release-APK ждёт секретов владельца).

Дополнение к [docs/BUILD_RELEASE_SKILL.md](docs/BUILD_RELEASE_SKILL.md) — там же правила
коммитов. Источники: [README.md](README.md), [docs/updates.md](docs/updates.md),
[linux/README.md](linux/README.md), [android/README.md](android/README.md).

Репозиторий: `E:\Work\GIGA\github\Rat`. Все пути ниже — от его корня.

---

## 0. Что собирается (карта артефактов)

| № | Артефакт | Чем собирается | Куда падает |
|---|---|---|---|
| 1 | Бинарники Windows (5 exe + 7 DLL) | cargo release | `target\release\` |
| 2 | Портативный комплект + zip | `scripts\build-portable.ps1` | `dist\rat-next-<дата>\`, `dist\rat-next-<дата>.zip` (~91 МБ) |
| 3 | Установщик Windows | `scripts\build-installer.ps1` | `dist\rat-next-setup-<дата>.exe` |
| 4 | APK Android debug | `gradlew assembleDebug` | `android\app\build\outputs\apk\debug\app-debug.apk` (~1 МБ) |
| 5 | APK Android release (подписанный) | `gradlew assembleRelease` + ключ | `android\app\build\outputs\apk\release\app-release.apk` |
| 6 | Выпуск Android (релизы + автообновление) | `tools\publish-android.ps1` | GitHub `reznikov73/rat-next` + GitVerse `reznikov_a/rat-next`, манифест `updates\android\latest.json` |
| 7 | Relay под Linux | cargo musl-кросс | `target\x86_64-unknown-linux-musl\release\rat-relay` (~1 МБ) → `dist\linux\rat-relay-linux-x86_64-<дата>.zip` |

**Порядок имеет значение:** сначала портатив (шаг 2), потом установщик (шаг 3) —
build-installer берёт `README.txt` из последней папки `dist\rat-next-*`.

---

## 1. Окружение (активировать в каждой сессии)

### 1.1 Rust (для всего, что cargo)

```powershell
. .\scripts\devshell.ps1
```

- **Обязательно dot-source** (точка и пробел в начале) — иначе переменные умрут вместе со скриптом.
- Что делает: `CARGO_HOME=E:\dev\Rust\cargo`, `RUSTUP_HOME=E:\dev\Rust\rustup`, PATH + `E:\dev\Rust\cargo\bin`, активация MSVC x64 через `E:\dev\VSBuildTools\VC\Auxiliary\Build\vcvars64.bat` (даёт link.exe). Без него сборка падает «линкер не найден».
- Проверка: `cargo --version` → 1.99.x; в выводе devshell — «cargo + MSVC x64 активированы».
- FFmpeg: `crates\session\build.rs` ждёт shared-сборку в
  `E:\dev\Tools\ffmpeg-shared\ffmpeg-master-latest-win64-gpl-shared` (include/lib/bin).
  Если папки нет — задать `$env:FFMPEG_DIR = '<путь к сборке ffmpeg>'`.

### 1.2 Android (для gradlew)

```powershell
$env:JAVA_HOME    = 'C:\Program Files\Java\jdk-17.0.2'
$env:ANDROID_HOME = 'C:\Users\Administrator\AppData\Local\Android\Sdk'
```

- В PATH по умолчанию лежит **Java 11 (BellSoft) — не годится**: AGP 8.10.1 требует JDK 17+.
  JDK 24 Gradle 8.11.1 тоже не поддерживает — использовать именно JDK 17.
- SDK: platforms `android-34`/`android-35` (нужен 35), build-tools 34/35/37, лицензия принята — есть в `C:\Users\Administrator\AppData\Local\Android\Sdk`.
- `local.properties` создавать не нужно (env достаточно).
- **Агентам с запретом системных путей** (скоуп только `E:\Work` / `E:\Android` / `E:\dev`) —
  те же инструменты скопированы в разрешённые пути (2026-12-28), использовать их:
  `JAVA_HOME='E:\dev\Java\jdk-17.0.2'`, `ANDROID_HOME='E:\Android\Sdk'` и обязательно
  `GRADLE_USER_HOME='E:\dev\.gradle'` (иначе gradle полезет в кэш `C:\Users\…\.gradle`).
  Кэш `E:\dev\.gradle` прогрет — зависимости качаются только при обновлении AGP.

### 1.3 Если агент работает из Git Bash, а не PowerShell

Скрипты `.ps1` запускать обёрткой (работает из любой оболочки):

```bash
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/check.ps1
```

Cargo — одной строкой через `-Command` с dot-sourced devshell (окружение живёт в процессе):

```bash
powershell -NoProfile -Command ". .\scripts\devshell.ps1; cargo build --release -p rat -p rat-relay -p rat-elevate --features rat/ffmpeg"
```

Gradle — с экспортом переменных (`.bat` из bash исполняется через cmd):

```bash
export JAVA_HOME='C:\Program Files\Java\jdk-17.0.2'
export ANDROID_HOME='C:\Users\Administrator\AppData\Local\Android\Sdk'
cd android && ./gradlew.bat --no-daemon assembleDebug
```

Не вставлять внутрь `-Command "…"` несколько команд с `$LASTEXITCODE` и пустые строки — PowerShell падает parse-ошибкой ещё до запуска cargo (проверено). Нужен сложный сценарий — записать во временный `.ps1` и запустить файлом.

---

## 2. Проверки перед выпуском — обязательно

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\check.ps1
```

fmt → clippy (`-D warnings`) → build (весь workspace) → test. Длительность ~8 мин
(473 с на 2026-12-28). Успех: **«ALL CHECKS PASSED»**, код 0. Не passed — дальше не идти.

---

## 3. Бинарники Windows (release)

build-installer/build-portable собирают сами (шаги 4–5). Вручную:

```powershell
. .\scripts\devshell.ps1
# состав для установщика:
cargo build --release -p rat -p rat-relay -p rat-elevate --features rat/ffmpeg
# полный состав для портатива:
cargo build --release -p rat -p rat-agent -p rat-viewer -p rat-relay -p rat-elevate --features rat/ffmpeg,rat-agent/ffmpeg,rat-viewer/ffmpeg
```

Результат: `target\release\{rat, rat-agent, rat-viewer, rat-relay, rat-elevate}.exe`
+ 7 DLL FFmpeg (`avcodec-63, avdevice-63, avfilter-12, avformat-63, avutil-61, swresample-7, swscale-10`) —
DLL копирует сам `build.rs` из FFmpeg shared, ничего делать не надо.

**Грабля №1 — занятые exe** («failed to remove», os error 32, Access denied):

```powershell
Get-Process rat,rat-agent,rat-viewer,rat-relay,rat-elevate -ErrorAction SilentlyContinue
sc.exe stop RatNext; sc.exe stop RatNextRelay   # если крутятся службы
```

Копии из `E:\Program Files\Rat Next` сборку **не блокируют** — не убивать (деструктивно).
Если основной файл занят, свежий бинарь лежит в `target\release\deps\`.

---

## 4. Портативный комплект («папка переноса») — делать ПЕРВЫМ

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-portable.ps1
```

- Сам проверяет занятые процессы, собирает release (5 exe, все ffmpeg-фичи) и наполняет
  `dist\rat-next-<дата>\`: 5 exe + 7 DLL + `README.txt` + 4 «Запустить ….cmd» = 17 файлов. ~7 мин (423 с).
- `device.json` / `machines.json` **не кладутся** — приложение создаёт их само (ID из отпечатка машины).
- Zip:

```powershell
$d = Get-Date -Format 'yyyy-MM-dd'
Compress-Archive -Path "dist\rat-next-$d\*" -DestinationPath "dist\rat-next-$d.zip" -Force
```

---

## 5. Установщик Windows (Inno Setup 6)

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-installer.ps1
```

Три шага внутри: (1) release `rat`+`rat-relay`+`rat-elevate` с `rat/ffmpeg`;
(2) payload `dist\payload\` = 3 exe + 7 DLL + README.txt (из последнего `dist\rat-next-*`,
иначе из `scripts\portable\README.txt`) + иконка `rat-next.ico` (ищется в `target\release\build`);
(3) компиляция `scripts\installer.iss` через ISCC с `/DDateStamp=<дата> /DPayloadDir=…`.

- ISCC ищется по порядку: `E:\dev\Tools\InnoSetup6\ISCC.exe` (копия Inno Setup 6 в разрешённом
  пути, 2026-12-28 — главный вариант для агентов с запретом системных путей), затем
  `%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe`, затем `C:\Program Files (x86)\Inno Setup 6\ISCC.exe`.
- Результат: `dist\rat-next-setup-<ГГГГ-ММ-ДД>.exe`.
- Если окружение запрещает даже `E:\dev\Tools\InnoSetup6` — **не обходить**, сообщить
  владельцу; шаги 1–2 (сборка и payload) безопасны и остаются сделаны.

---

## 6. Android debug

```powershell
cd android
$env:JAVA_HOME    = 'C:\Program Files\Java\jdk-17.0.2'
$env:ANDROID_HOME = 'C:\Users\Administrator\AppData\Local\Android\Sdk'
.\gradlew.bat --no-daemon assembleDebug
```

APK: `app\build\outputs\apk\debug\app-debug.apk` (~1 МБ). Первый запуск может качать
зависимости (dl.google.com / Maven Central) — на этой машине всё уже в кэше
`C:\Users\Administrator\.gradle`. Версия задаётся в `android\app\build.gradle.kts`
(`versionName "0.1.5"`, `versionCode 6` на 2026-12-28).

Установка на устройство (если нужно): `adb -s <serial> install -r app\build\outputs\apk\debug\app-debug.apk`.

Агентам с запретом системных путей: та же команда с переменными из §1.2
(`JAVA_HOME='E:\dev\Java\jdk-17.0.2'`, `ANDROID_HOME='E:\Android\Sdk'`,
`GRADLE_USER_HOME='E:\dev\.gradle'`). Проверено 2026-12-28: clean-сборка debug-APK
проходит целиком из разрешённых путей (58 с), APK байт-в-байт совпадает.

---

## 7. Android release (подписанный APK)

Подпись берётся из окружения или из `android\keystore.properties` (в .gitignore):

```powershell
$env:RAT_KEYSTORE       = 'E:\Work\VSC\_secrets\ratnext\ratnext.jks'
$env:RAT_STORE_PASSWORD = (Get-Content 'E:\Work\VSC\_secrets\ratnext\password.txt' -Raw).Trim()
$env:RAT_KEY_ALIAS      = 'ratnext'
$env:RAT_KEY_PASSWORD   = $env:RAT_STORE_PASSWORD
.\gradlew.bat --no-daemon -q assembleRelease
```

APK: `app\build\outputs\apk\release\app-release.apk`. Без ключа release собирается
**неподписанным** (не ошибка — сборка не падает). Проверка подписи:

```powershell
$apksigner = Get-ChildItem "$env:ANDROID_HOME\build-tools" -Directory |
  Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'apksigner.bat' } |
  Where-Object { Test-Path $_ } | Select-Object -First 1
& $apksigner verify --print-certs app\build\outputs\apk\release\app-release.apk
```

⚠ На этой машине папка `E:\Work\VSC\_secrets\ratnext\` **отсутствует** (2026-12-28).
Подписать/выпустить не выйдет — секреты кладёт владелец (или задаёт `RAT_SECRETS`/`RAT_*`).

---

## 8. Полный выпуск Android — одна команда (релизы + автообновление)

```powershell
pwsh -File tools\publish-android.ps1 -Notes "Что нового в этой версии"
```

- Сначала **обязательно** `-DryRun` (показывает план без действий). Опции:
  `-VersionName 0.2.0` (иначе последняя цифра versionName +1; формат строго X.Y.Z),
  `-NoBuild` (взять готовый APK из `%RAT_DIST%`), `-Channel beta`, `-Rollout 100`.
- Требует 5 секретов в `E:\Work\VSC\_secrets\ratnext\` (или переменные `RAT_SECRETS`,
  `RAT_KEYSTORE`, `RAT_UPDATE_KEY`, `RAT_GITHUB_TOKEN`, `RAT_GITVERSE_TOKEN`,
  `RAT_STORE_PASSWORD`): `ratnext.jks`, `password.txt`, `update-key.pk8`,
  `github-token.txt` (PAT с правом `contents:write`), `gitverse-token.txt`.
  **Нет секретов — не запускать.**
- Что делает: поднимает versionCode/versionName → подписанный assembleRelease →
  apksigner verify → коммит `android: <версия>` → push main в GitHub и GitVerse (разовым
  URL с токеном — credential helper на этой машине зависает) → тег `android-v<версия>` →
  релизы с APK на обеих площадках → `tools\make-update-manifest.ps1` пишет
  `updates\android\latest.json` + `latest.json.sig` (ECDSA P-256 отдельным ключом) →
  коммит манифеста → push. Повторный запуск с той же версией безопасен (релиз
  обновляется, ассет заменяется).
- Готовый APK дополнительно копируется в `%RAT_DIST%` (по умолчанию `E:\Work\VSC\_dist`)
  как `rat-next-android-<версия>.apk`.
- Токены и пароли **в вывод, логи и коммиты не светить**. `apkUrl` в манифесте — только HTTPS.

Ручной порядок (если скрипт недоступен) — в [docs/updates.md](docs/updates.md).

---

## 9. Relay под Linux

Агент и вьюер на Linux **не собираются** (DXGI/SendInput — Windows-only); Linux — только relay.

Кросс-сборка с этой машины:

```powershell
. .\scripts\devshell.ps1
rustup target add x86_64-unknown-linux-musl    # один раз; на 2026-12-28 уже добавлен
cargo build --release -p rat-relay --no-default-features --target x86_64-unknown-linux-musl
```

Артефакт: `target\x86_64-unknown-linux-musl\release\rat-relay` (~1 МБ, без расширения).
Упаковка (как в прогоне 2026-12-28):

```powershell
New-Item -ItemType Directory -Force -Path dist\linux\pkg | Out-Null
Copy-Item target\x86_64-unknown-linux-musl\release\rat-relay dist\linux\pkg\
Copy-Item linux\README.md dist\linux\pkg\
Compress-Archive -Path dist\linux\pkg\* -DestinationPath ("dist\linux\rat-relay-linux-x86_64-{0}.zip" -f (Get-Date -Format yyyy-MM-dd)) -Force
```

На самом сервере Linux: `cargo build --release -p rat-relay --no-default-features`;
установка — `linux/install-linux-shortcut.sh`, unit — `linux/rat-relay.service`,
управление — `~/bin/rat-relay-control` (start/stop/log/…). Сборка без gcc — `linux/cc-wrapper.sh`.

---

## 10. Чек-лист результата

- [ ] `scripts\check.ps1` → ALL CHECKS PASSED
- [ ] `dist\rat-next-<дата>\` — 17 файлов (5 exe + 7 DLL + README.txt + 4 cmd)
- [ ] `dist\rat-next-<дата>.zip` (~91 МБ)
- [ ] `dist\rat-next-setup-<дата>.exe` — установлен Inno Setup
- [ ] `android\app\build\outputs\apk\debug\app-debug.apk`
- [ ] release APK подписан (apksigner verify) — при наличии ключа
- [ ] `dist\linux\rat-relay-linux-x86_64-<дата>.zip` (~0,5 МБ)
- [ ] манифест `updates\android\latest.json` обновлён — только при выпуске версии (шаг 8)

Имена датированы **машинной датой** (на этой машине может отличаться от календарной) —
не путаться в названиях папок.

---

## 11. Типовые грабли (сводка)

1. **Занятые exe** → os error 32: закрыть копии из `target\release`, `sc.exe stop RatNext RatNextRelay`; копии из `E:\Program Files\Rat Next` не блокируют — не убивать.
2. **`.ps1` с кириллицей** под PowerShell 5.1 — только UTF-8 **с BOM** (без BOM парсер ломается).
3. **Java 11 в PATH** — перед gradlew всегда задавать `JAVA_HOME` на JDK 17.
4. **ANDROID_HOME не задан** → «SDK location not found» — задать (§1.2).
5. **git push** может зависнуть (credential helper): `$env:GIT_TERMINAL_PROMPT='0'`; пуш разовым URL с токеном — как в `tools\publish-android.ps1`.
6. **`dist\` в .gitignore** — артефакты и логи не коммитятся; в коммит идут только исходники/скрипты/доки.
7. **FFMPEG не найден** — проверить `E:\dev\Tools\ffmpeg-shared\…` или задать `FFMPEG_DIR` (§1.1).
8. **devshell не dot-source** — линкер не найден. Всегда `. .\scripts\devshell.ps1` перед cargo.
9. **Системные пути запрещены настройками доступа** (агент со скоупом только `E:\`) — инструменты
   скопированы в разрешённые пути: ISCC → `E:\dev\Tools\InnoSetup6`, JDK 17 → `E:\dev\Java\jdk-17.0.2`,
   Android SDK → `E:\Android\Sdk`, кэш gradle → `E:\dev\.gradle` (`GRADLE_USER_HOME`). Новый
   запрещённый путь — не обходить: просить владельца положить копию в разрешённый корень.
10. **gradlew из Git Bash** — переменные задавать явным `export` перед запуском; inline
    `JAVA_HOME=… ./gradlew.bat` переменные теряет (проверено 2026-12-28), pipe `| tail`
    съедает весь вывод до конца сборки. Фоновый запуск `.bat` может отчитаться кодом 1
    при успешной сборке — верить логу (BUILD SUCCESSFUL), не коду возврата.

---

## 12. Завершение работы (правило репозитория)

1. `git add` изменённых **исходников/скриптов/доков** (`dist\`, `target\`, логи — не добавлять).
2. Коммит с русским сообщением (что сделано и зачем).
3. `$env:GIT_TERMINAL_PROMPT='0'; git push origin main` (упал из-за сети — повторить).
4. Проверка: `git status` чистый, `git log` — локальная ветка = origin/main.

Работа не считается законченной без коммита и пуша в `origin/main`.
