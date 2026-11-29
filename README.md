# Rat Next

Удалённый доступ к рабочему столу Windows и экрану Android: агент, вьюер оператора
и relay-сервер. Ядро на Rust, мобильный клиент на Kotlin.

`relay` сводит агента и оператора по шестизначному ID, `agent` отдаёт экран и принимает
ввод, `viewer` показывает картинку, `android` делает то же самое с телефона — и умеет
работать в обратную сторону, отдавая экран телефона на ПК.

| Windows-агент | Relay | Android-клиент |
| --- | --- | --- |
| служба с автозапуском, захват экрана, ввод | сводит по ID, локальная сеть и интернет | вьюер и агент в одном приложении |

## Экран телефона на ПК и ПК на телефоне

<p align="center">
  <img src="docs/screenshots/android-connect.png" width="240" alt="Экран подключения">
  <img src="docs/screenshots/android-agent.png" width="240" alt="Телефон как агент">
</p>

<p align="center">
  <img src="docs/screenshots/android-session.png" width="820" alt="Сессия: рабочий стол ПК на телефоне">
</p>

<p align="center">
  <img src="docs/screenshots/android-files.png" width="400" alt="Файловый менеджер">
  <img src="docs/screenshots/android-dialogs.png" width="400" alt="Диалоги">
</p>

## Что умеет

**Агент Windows** (`bins/rat`)

- захват экрана (DXGI) и кодирование H.264 аппаратным энкодером (QSV), 1080p ~29 fps;
- работа службой `RatNext`: доступна с загрузки, видит экран входа, UAC и блокировку,
  умеет вводить пароль и разблокировать машину;
- ввод мыши и клавиатуры, включая окна с повышенными правами (при службе от SYSTEM);
- буфер обмена в обе стороны, `Ctrl+Alt+Del`, переключение мониторов на лету;
- файловый канал: список дисков и каталогов, чтение, запись, создание, переименование, удаление.

**Relay** (`bins/relay`)

- сводит агента и оператора по ID: `CONNECT <id>` → `OK` / `ERR OFFLINE`;
- локальный режим по адресу `IP:55140` и интернет-режим через relay;
- сборка под Windows и Linux, готовые unit-файлы в `linux/`.

**Android** (`android/`)

- клиент оператора: H.264 через `MediaCodec`, тачпад и прямой тап, жест-колесо,
  экранная клавиатура с кириллицей, масштаб 1–4×, переключение мониторов;
- файловый менеджер, буфер обмена, `Ctrl+Alt+Del`;
- автопереподключение с индикатором, чипсы последних подключений;
- обратная роль: телефон как агент — отдаёт свой экран и принимает управление
  через службу доступности;
- первый экран всегда в портрете, сессия — в ландшафте; на экране подключения
  снимок экрана запрещён (`FLAG_SECURE`).

## Как это устроено

```
crates/     общее ядро
  proto       схема управляющего протокола (protobuf v0)
  common      утилиты, конфиг, ошибки
  transport   QUIC/ICE/relay-транспорт
  crypto      E2E-крипто (Noise, идентичности, PAKE)
  mux         мультиплексирование каналов
bins/       agent, agent-helper, relay, signaling, viewer
android/    мобильный клиент и агент (Kotlin, без AndroidX)
spikes/     исследовательские спайки вне cargo workspace
docs/       проектные документы, включая docs/ARCHITECTURE_DESIGN_v1.1.md
```

Один mux-поток, внутри — каналы: `Control` (protobuf и meta), `Input`, `Cursor`,
`Video` (Annex-B H.264), `Files`. Кадр:

```
[ver u8 = 1][channel u8][flags u8][seq u32 BE][len u32 BE][payload]
```

Координаты ввода нормированы `0..65535`, поэтому клиент не зависит от разрешения экрана.

## Быстрый старт

**Relay** на сервере (Windows или Linux):

```
rat-relay.exe            # или systemctl start rat-relay, см. linux/
```

**Агент** на управляемой машине:

```
rat.exe --install-service          # служба, доступна с загрузки
# либо разово:
rat.exe --relay 193.7.203.222:8889 --device-id 123456
```

**Оператор**: `rat.exe`, вьюер → «+ Добавить машину» → ID агента.

**Android**: взять APK из Releases, установить, ввести адрес relay и ID машины,
«Подключиться». Дальше хватает тапа по чипу последнего подключения.

## Сборка

Rust (Windows, подготовленная машина):

```
. .\scripts\devshell.ps1
cargo build --workspace
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\check.ps1   # fmt + clippy + build + test
```

Установщик Windows: `scripts\build-installer.ps1` → `dist\rat-next-setup-<дата>.exe`
(нужен Inno Setup 6).

Android (JDK 17+ и Android SDK, platform 35):

```
cd android
$env:ANDROID_HOME = "C:\Users\<user>\AppData\Local\Android\Sdk"
.\gradlew.bat assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk
```

## Обновления без магазина

Приложение проверяет новую версию само: тянет подписанный манифест из `updates/android/latest.json`, проверяет подпись ECDSA P-256 вшитым публичным ключом, сверяет SHA-256 и сертификат APK с установленным и отдаёт файл системе через `PackageInstaller`. Строка «Обновление …» на экране подключения — ручная проверка, автопроверка идёт раз в сутки.

Выпуск новой версии: поднять `versionCode`, собрать `assembleRelease`, положить APK в релиз `android-v<версия>`, затем `pwsh -File tools\make-update-manifest.ps1 -Apk … -VersionCode N -VersionName X.Y.Z` и закоммитить `updates/android/latest.json` с подписью. Подробности — `docs/updates.md`.

## Безопасность

В текущей версии протокола **нет шифрования и аутентификации**: relay передаёт байты
как есть, агент принимает любого, кто знает ID. Для домашней сети и пилота это то же
поведение, что у настольного вьюера, но наружу так выставлять нельзя.

Перед реальным использованием нужен один из вариантов:

1. включить E2E-слой из проектного документа (`Noise_XX` + SPAKE2/PIN, `crates/crypto`);
2. либо закрыть relay приватным каналом (VPN/WireGuard), пока шифрование не готово.

## Статус

- **P0** — каркас, схема v0, спайки (`quic_echo`, `dxgi_capture`, `ui_egui`, `ui_iced`,
  `ice_str0m`, `encode_qsv`); UI-кит — egui.
- **P1** — локальный видео-луп «экран → QSV H.264 → декод → показ»: 1080p, ~29 fps, e2e ~70 мс.
- **Android MVP** — клиент и агент, версия 0.1.0: подключение по ID, видео, ввод,
  файлы, автопереподключение, трансляция экрана телефона.

Дальше: звук, терминал (сначала на агенте), запись сессий, шифрование канала,
CI-сборка APK.

## Документация

- `docs/ARCHITECTURE_DESIGN_v1.1.md` — проектный документ, читать первым;
- `android/README.md` — мобильный клиент: протокол, сборка, ограничения;
- `android/docs/agent-mode-protocol.md` — протокол агентского режима и каналов.
