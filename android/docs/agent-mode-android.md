# Режим «телефон как агент» на Android: практические ограничения

**Объект:** приложение `ru.ratnext.mobile` (сейчас — вьюер), режим «телефон отдаёт экран и принимает ввод».
**Диапазон:** API 26–36 (`minSdk 26`, текущий `targetSdk 35`), целевой аппарат realme GT3 (RMX3709), Android 16 / SDK 36, экран 1240×2772.
**Дата проверки:** 2026-11-29. **Метод:** только документация и публичные источники; на телефон ничего не устанавливалось, код не менялся.
**Легенда:** ✅ — подтверждено официальной документацией; ⚠️ — вторичный источник (форум, issue, документация проекта-аналога); ❓ — не подтверждено, требует проверки на устройстве.

---

## 0. Сводка: шесть препятствий и обходы

| # | Препятствие | Что происходит | Обход |
|---|---|---|---|
| 1 | FGS типа `mediaProjection` обязателен с targetSdk 34, и порядок вызовов жёсткий | `SecurityException` при `createVirtualDisplay()` до `startForeground()`; `MissingForegroundServiceTypeException` без типа в манифесте | consent → `startForeground(id, notif, TYPE_MEDIA_PROJECTION)` → `getMediaProjection()` → `registerCallback()` → `createVirtualDisplay()` |
| 2 | Токен MediaProjection одноразовый, согласие — на каждую сессию | повторный `createVirtualDisplay()` или повторный `getMediaProjection()` с тем же Intent → `SecurityException` | одна сессия = один `VirtualDisplay`; менять размер через `VirtualDisplay.resize()`, а не новым захватом |
| 3 | Экран блокируется / пользователь жмёт чип «стоп» → сессия умирает | `onStop()`, после него `createVirtualDisplay()` уже не работает; восстановление требует нового диалога согласия | держать экран включённым, обрабатывать `onStop()` и просить согласие заново (автовосстановление невозможно) |
| 4 | SPS/PPS не приходят перед каждым IDR по умолчанию | вьюер не может войти в поток; после потери пакета картинка «рассыпается» до следующего IDR | `KEY_PREPEND_HEADER_TO_SYNC_FRAMES=1` (может не поддержаться → fallback на кэш csd) + `PARAMETER_KEY_REQUEST_SYNC_FRAME` по запросу |
| 5 | AccessibilityService не умеет произвольные клавиши и требует ручного включения | нет `sendKeyEvent` для VK; на Android 13+ сайдлоад-APK блокируется «restricted settings» | текст — `ACTION_SET_TEXT`/`ACTION_PASTE`, системные действия — `performGlobalAction`, клавиши — только через IME-сервис (`AccessibilityInputConnection`, API 33+) |
| 6 | Прошивка realme/ColorOS убивает фон и выключает сервисы | FGS умирает, accessibility-сервис отключается, «заморозка приложений» режет фон | ручная настройка: автозапуск, «разрешить фоновую активность», отключить оптимизацию батареи и «заморозку»; в коде — корректный `onStop()` + быстрый ре-коннект |

---

## 1. MediaProjection и foreground service

### 1.1 Что требует система (targetSdk 34+)

✅ Официальный гайд по MediaProjection даёт манифест целиком:

```xml
<manifest ...>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <application ...>
        <service
            android:name=".MyMediaProjectionService"
            android:foregroundServiceType="mediaProjection"
            android:exported="false">
        </service>
    </application>
</manifest>
```

Источник: [Media projection — Foreground service permission](https://developer.android.com/media/grow/media-projection) (страница не показывает дату обновления в извлечённом тексте; проверено 2026-11-29).

✅ Если тип не указан ни в манифесте, ни в вызове — система бросает `MissingForegroundServiceTypeException` при `startForeground()` ([Foreground service types are required](https://developer.android.com/about/versions/14/changes/fgs-types-required), Android 14).

✅ Там же — runtime-предусловия именно для `mediaProjection`:

> «Call the `createScreenCaptureIntent()` method before starting the foreground service. Doing so shows a permission notification to the user; the user must grant the permission before you can create the service. After you have created the foreground service, you can call `MediaProjectionManager.getMediaProjection()`.»

То есть согласие запрашивается **до** старта FGS, а `getMediaProjection()` — **после** старта FGS.

### 1.2 Рабочий порядок вызовов

1. Activity: `createScreenCaptureIntent(...)` → `startActivityForResult` → пользователь жмёт «Начать сейчас».
2. `startForegroundService(intent)` во FGS.
3. В сервисе: `startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`.
4. `MediaProjectionManager.getMediaProjection(resultCode, data)` — ровно один раз на этот Intent.
5. `mediaProjection.registerCallback(cb, handler)` — **до** создания дисплея.
6. `mediaProjection.createVirtualDisplay(name, w, h, dpi, VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoderSurface, null, null)`.

Проект не использует AndroidX (см. `app/build.gradle.kts`, комментарий «AndroidX не используется намеренно»), поэтому `ServiceCompat.startForeground()` недоступен: на API 29+ вызывается трёхаргументный `startForeground(id, notif, type)`, на API 26–28 — обычный `startForeground(id, notif)`.

### 1.3 Что именно падает при нарушении порядка

| Нарушение | Исключение | Уровень |
|---|---|---|
| `createVirtualDisplay()` без FGS с типом `mediaProjection` | `SecurityException: Media projections require a foreground service of type ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` | ⚠️ текст сообщения подтверждён [StackOverflow 61276730](https://stackoverflow.com/questions/61276730/media-projections-require-a-foreground-service-of-type-serviceinfo-foreground-se) и [livekit/client-sdk-flutter#582](https://github.com/livekit/client-sdk-flutter/issues/582); само требование — ✅ в гайде |
| В манифесте нет `android:foregroundServiceType` | `MissingForegroundServiceTypeException` в `startForeground()` | ✅ [fgs-types-required](https://developer.android.com/about/versions/14/changes/fgs-types-required) |
| `targetSdk ≥ 34`, `Callback` не зарегистрирован | `IllegalStateException` | ✅ [MediaProjection#createVirtualDisplay](https://developer.android.com/reference/android/media/projection/MediaProjection) (Last updated 2026-08-03) |
| `createVirtualDisplay()` после `stop()` или после `onStop()` | `SecurityException` | ✅ там же |
| `createVirtualDisplay()` второй раз на том же `MediaProjection` | `SecurityException` | ✅ там же |
| `getMediaProjection()` дважды с одним Intent | `SecurityException` | ✅ там же |
| `getMediaProjection()` до старта FGS | документировано как неверный порядок; конкретное исключение не описано | ❓ |

Важное следствие: **`IllegalStateException` и `SecurityException` — это разные ошибки разных причин.** «Забыл callback» даёт `IllegalStateException` даже при корректном FGS; «забыл/опоздал FGS» даёт `SecurityException` с текстом про foreground service.

### 1.4 POST_NOTIFICATIONS на 33+: обязателен ли

✅ Обязателен **для видимости уведомления в шторке**, но не для запуска FGS:

> «If the user denies the notification permission, they still see notices related to foreground services in the Task Manager but don't see them in the notification drawer.» — [Notification runtime permission](https://developer.android.com/develop/ui/views/notifications/notification-permission) (Last updated 2026-03-30)

То же продублировано в [Android 13 behavior changes (all apps)](https://developer.android.com/about/versions/13/behavior-changes-all) (Last updated 2026-09-01): «If the user denies the notification permission, they don't see notices related to foreground services in the notification drawer. However, users still see notices related to foreground services in the Task Manager».

Практика: без `POST_NOTIFICATIONS` сессия работает, но пользователь не видит, что его экран транслируется, и не может остановить запись из шторки — для «агента» это плохой UX и риск. Запрашивать разрешение нужно в контексте (перед первым подключением), на API < 33 — не запрашивать вовсе.

### 1.5 Матрица версий

| API | FGS-тип | Что обязательно |
|---|---|---|
| 26–28 | нет понятия типа | `startForeground(id, notif)`; `NotificationChannel` (26+) |
| 29–33 | `foregroundServiceType` существует | тип передаётся в `startForeground`, но система не требует его для targetSdk < 34 |
| 34–36 | обязателен | `<service android:foregroundServiceType="mediaProjection">` + `FOREGROUND_SERVICE_MEDIA_PROJECTION` + тип в вызове; `Callback` до `createVirtualDisplay` |

---

## 2. Android 15 / 16: что изменилось в MediaProjection

### 2.1 Согласие на каждую сессию, одноразовый токен

✅ «Your app must request user consent before each media projection session. A session is a single call to `createVirtualDisplay()`. A `MediaProjection` token must be used only once to make the call.» — [Media projection](https://developer.android.com/media/grow/media-projection).

✅ На Android 14+ `createVirtualDisplay()` бросает `SecurityException`, если Intent от `createScreenCaptureIntent()` передан в `getMediaProjection()` больше одного раза или если `createVirtualDisplay()` вызван дважды на одном экземпляре ([MediaProjection](https://developer.android.com/reference/android/media/projection/MediaProjection), Last updated 2026-08-03).

Для API < 34 поведение мягче: в случаях 2 и 3 из таблицы исключения не бросаются, вместо этого «recording doesn't begin until the user re-grants consent in the dialog» (там же).

### 2.2 `MediaProjection.Callback.onStop()` — обязателен

✅ «The callback must be registered before invoking `createVirtualDisplay(...)`… The client must implement `Callback.onStop()` to properly handle MediaProjection clean up any resources it is holding» ([registerCallback](https://developer.android.com/reference/android/media/projection/MediaProjection)).

✅ `onStop()` вызывается, когда сессию остановили: другой сессией, пользователь через системный UI, **или при блокировке экрана**. «After this callback any call to `MediaProjection.createVirtualDisplay` will fail, even if no such `VirtualDisplay` was ever created for this MediaProjection session.» — [MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback) (Last updated 2026-08-03).

Практика: в `onStop()` — освободить `VirtualDisplay`, `Surface`, остановить энкодер, снять FGS, показать «трансляция остановлена» с кнопкой повторного согласия. Никакого «тихого» перезапуска: без нового диалога сессия не начнётся.

### 2.3 Блокировка экрана и статус-чип (Android 15 QPR1+)

✅ «For apps running on devices with Android 15 QPR1 or higher, a status bar chip that is large and prominent alerts users to any in‑progress screen projection. Users can tap the chip to stop their screen from being shared, cast, or recorded. Also, screen projection automatically stops when the device screen is locked.» — [Android 15 behavior changes (all apps)](https://developer.android.com/about/versions/15/behavior-changes-all).

Это не «опция», а поведение по умолчанию: «By default, your app includes the status bar chip and automatically suspends screen projection when the lock screen activates» (там же).

Следствие для агента: **блокировка экрана = конец сессии**. Демонстрация должна держать экран включённым; после разблокировки — новый диалог согласия.

### 2.4 `MediaProjectionConfig` — принудительно весь экран

✅ API 34. `createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())` ограничивает пользователя захватом дисплея по умолчанию; `createConfigForUserChoice()` эквивалентен обычному `createScreenCaptureIntent()` и позволяет выбрать приложение/область — [MediaProjectionConfig](https://developer.android.com/reference/android/media/projection/MediaProjectionConfig).

Для «телефон как агент» нужен именно `createConfigForDefaultDisplay()`: иначе пользователь может случайно выбрать «одно приложение», и вьюер получит не весь экран.

### 2.5 `canDetachSurface` — такого API нет

✅ Отрицательный результат, проверено по справочнику: у `MediaProjection` только `createVirtualDisplay`, `registerCallback`, `stop`, `unregisterCallback`; у `Callback` — `onCapturedContentResize`, `onCapturedContentVisibilityChanged`, `onStop`. Метода `canDetachSurface()` нет ни там, ни у `VirtualDisplay`.

Эквивалент «отцепить поверхность» — `VirtualDisplay.setSurface(null)`: «Detaching the surface that backs a virtual display has a similar effect to turning off the screen» ([VirtualDisplay](https://developer.android.com/reference/android/hardware/display/VirtualDisplay)).

### 2.6 Смена разрешения: есть ли ограничение частоты

✅ `VirtualDisplay.resize(width, height, densityDpi)` существует с API 21: «This is really just a convenience to allow applications using virtual displays to adapt to changing conditions without having to tear down and recreate the display» ([VirtualDisplay](https://developer.android.com/reference/android/hardware/display/VirtualDisplay)).

✅ `onCapturedContentResize(width, height)` (API 34) вызывается «immediately after capture begins or when the size of the captured region changes» и предназначен ровно для того, чтобы сделать `virtualDisplay.resize(...)` + новый `Surface` ([MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)).

**Ограничения частоты в документации нет** — ни счётчика, ни троттлинга, ни квоты. Это отрицательный результат: я искал в справочниках `MediaProjection`, `MediaProjection.Callback`, `VirtualDisplay`, `MediaProjectionConfig` и в behavior changes 14/15/16. Практический вывод: троттлинг нужен свой (дебаунс 300–500 мс), потому что каждое изменение размера — это ещё и пересоздание энкодера (см. §3.6), а не потому что система запрещает.

### 2.7 Android 16 (API 36)

✅ Изменений в MediaProjection **нет**. Проверены три страницы целиком: [behavior-changes-16](https://developer.android.com/about/versions/16/behavior-changes-16), [behavior-changes-all (16)](https://developer.android.com/about/versions/16/behavior-changes-all), [features (16)](https://developer.android.com/about/versions/16/features) — ни одного упоминания `MediaProjection`, `createVirtualDisplay`, screen capture. Новое в 16 касается уведомлений, predictive back, доступности, камеры, JobScheduler.

Значит на realme GT3 (Android 16) действует ровно модель Android 15: чип, авто-стоп при блокировке, одноразовый токен.

---

## 3. MediaCodec H.264: SPS/PPS, формат, IDR

### 3.1 Как получить SPS/PPS

✅ «Encoders (or codecs that generate compressed data) will create and return the codec specific data before any valid output buffer in output buffers marked with the codec-config flag.» — [MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), раздел *Codec-specific Data*.

✅ Для H.264: `csd-0` = SPS, `csd-1` = PPS, и каждый параметр-сет «must start with a start code of `"\x00\x00\x00\x01"`» (таблица CSD там же).

То есть оба пути валидны:
- поймать первый выходной буфер с `BUFFER_FLAG_CODEC_CONFIG` (флаг = 2) и разобрать его на NAL;
- либо взять `MediaFormat` из `getOutputFormat()` — многие энкодеры кладут туда `csd-0`/`csd-1` (⚠️ документацией не гарантировано, проверять `containsKey("csd-0")`).

У буферов с `BUFFER_FLAG_CODEC_CONFIG` «no meaningful timestamps» — их нельзя отдавать в протокол как кадр.

### 3.2 Формат выходных буферов: Annex-B или AVCC

✅ Каждый выходной буфер — ровно один access unit: «buffers do not start or end on arbitrary byte boundaries, but rather on frame/access unit boundaries» ([MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), *Compressed Buffers*).

✅ Параметр-сеты и codec-specific data обязаны начинаться с 4-байтового старт-кода `00 00 00 01` (там же, таблица CSD).

⚠️ Вывод: поток на выходе — **Annex-B byte stream** (NAL с старт-кодами), а не length-prefixed AVCC. Документация не пишет слово «Annex-B» для выходных кадров явно; вывод сделан из обязательных старт-кодов в CSD + «prepend headers to sync frames (e.g. SPS and PPS to IDR frames)» + поведения всех проверенных аппаратных энкодеров. Практическая страховка: парсер должен принимать и `00 00 00 01`, и `00 00 01` (3-байтовый старт-код встречается у некоторых вендоров — ровно на этом уже споткнулся текущий протокол, см. `HANDOFF.md`, §2.3: `crates/session/src/frame.rs:25` ищет только 4-байтовые старт-коды).

Конвертация в AVCC (4-байтовая длина вместо старт-кода) нужна только если её требует контейнер/протокол. Текущему протоколу Rat Next она не нужна: агент шлёт Annex-B, клиент ищет NAL type 5.

### 3.3 Заставить энкодер выдавать SPS/PPS перед каждым IDR

✅ Ключ существует и называется ровно так:

> «`KEY_PREPEND_HEADER_TO_SYNC_FRAMES` — An optional key describing whether encoders prepend headers to sync frames (e.g. SPS and PPS to IDR frames for H.264). … The value is an integer, with 1 indicating to prepend headers to every sync frames, or 0 otherwise. The default value is 0.» — [MediaFormat](https://developer.android.com/reference/android/media/MediaFormat), constant value `"prepend-sps-pps-to-idr-frames"`.

⚠️ Важное предупреждение там же: «A video encoder may not support this feature; the component will fail to configure in that case.» То есть `configure()` может упасть — нужен fallback: держать последние `csd-0`/`csd-1` и вставлять их перед первым IDR вручную (или перед каждым IDR, если протокол этого требует).

Второй, более надёжный путь — не полагаться на in-band, а отдавать SPS/PPS отдельным сообщением протокола при подключении вьюера. У Rat Next сейчас такого сообщения нет: клиент ждёт IDR и csd приходит «в полосе» (для libx264 на Windows это работает, `HANDOFF.md` §2.1).

### 3.4 `KEY_I_FRAME_INTERVAL` и IDR по требованию

✅ `KEY_I_FRAME_INTERVAL` — «frequency of key frames expressed in seconds between key frames… A negative value means no key frames are requested after the first frame. A zero value means a stream containing all key frames is requested.» И там же: «Most encoders will convert this value of the number of non-key-frames between key-frames, using the frame rate information; therefore, if the actual frame rate differs (e.g. input frames are dropped or the frame rate changes), the time interval between key frames will not be the configured value» ([MediaFormat](https://developer.android.com/reference/android/media/MediaFormat)).

Отсюда: `KEY_I_FRAME_INTERVAL = 1` — это «примерно раз в секунду», а не «IDR по команде». На экранном контенте частота кадров переменная (кадр появляется только при изменении картинки), поэтому интервал будет плавать. Для «дай IDR сейчас» есть отдельный механизм:

✅ `MediaCodec.setParameters(Bundle)` с `PARAMETER_KEY_REQUEST_SYNC_FRAME` = `Integer 0` — «Request that the encoder produce a sync frame "soon"» ([MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), constant value `"request-sync"`).

Практическая схема:
- `KEY_I_FRAME_INTERVAL = 5…10` (страховочный GOP, чтобы поток не разваливался навсегда);
- при подключении вьюера и при потере пакетов — `setParameters(request-sync)`;
- «soon» не значит «немедленно»: IDR появится на ближайшем кадре, который энкодер получит. Если экран статичен, кадра не будет — поэтому нужен `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (§3.5).

`KEY_I_FRAME_INTERVAL = 1` как единственный механизм — плохая идея: это +100 % ключевых кадров при 1 fps и всё равно непредсказуемо при VFR.

### 3.5 Поверхность, минимальная задержка

✅ `createInputSurface()` вызывается **после** `configure()` и даёт `Surface`, который скармливается энкодеру вместо входных буферов; этот же Surface можно отдать в `createVirtualDisplay()` как выход — тогда кадр идёт из композитора в энкодер без копирования через CPU ([MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), *Initialization*).

Ключи, которые реально влияют на задержку (все — `MediaFormat`):

| Ключ | Значение | Смысл |
|---|---|---|
| `KEY_REPEAT_PREVIOUS_FRAME_AFTER` | µs, long | «the frame previously submitted to the encoder will be repeated (once) if no new frame became available since» — только surface-режим. Без него на статичном экране кадров нет вообще |
| `KEY_LATENCY` | кадры, int | «desired encoder latency in frames»; может игнорироваться — проверять в output format |
| `KEY_PRIORITY` | 0 = realtime | «codec shall support the given performance configuration (e.g. framerate) at realtime»; подсказка, не гарантия |
| `KEY_MAX_FPS_TO_ENCODER` | fps | surface-режим: энкодер сам дропает лишние кадры |
| `KEY_MAX_B_FRAMES` | 0 | B-кадры добавляют задержку и ломают «IDR по требованию» |
| `KEY_BITRATE_MODE` | CBR/VBR | на Android 12+ есть «minimum quality floor» для VBR до 1080p — битрейт будет выше заданного (см. §5.1) |

⚠️ `MediaCodec` прямо предупреждает: при VBR и разрешении >320×240 до 1920×1080 система включает «minimum quality floor» (VMAF ~70) и кодек может выдать битрейт выше запрошенного ([MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), *Minimum Quality Floor for Video Encoding*). Для канала с фиксированной полосой это надо учитывать: CBR предсказуемее.

### 3.6 Смена разрешения и «сброс энкодера»

✅ Прямая цитата: «Going back to Flushed state is only supported for decoders, and may not work for encoders (the behavior is undefined)» ([MediaCodec](https://developer.android.com/reference/android/media/MediaCodec), *States*).

Значит `flush()` для энкодера — не инструмент. При смене размера:
1. `virtualDisplay.setSurface(null)` (или сразу новый Surface);
2. `encoder.stop()` / `release()`;
3. новый `configure()` с новыми `width/height`, `createInputSurface()`;
4. `virtualDisplay.resize(w, h, dpi)` + `virtualDisplay.setSurface(newSurface)`;
5. `request-sync`, чтобы вьюер получил IDR с новыми SPS/PPS.

Это подтверждает и `onCapturedContentResize`, который предлагает именно «create a new Surface with the updated size» ([MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)).

⚠️ «Зелёные полосы» — отдельный, более частый дефект: он связан не с flush, а с выравниванием размера. scrcpy документирует: «The size is rounded to a multiple of the alignment required by the encoder, a power-of-2 value (1, 2, 4, 8 or 16) that the video width and height must be multiples of» ([doc/video.md](https://github.com/Genymobile/scrcpy/blob/master/doc/video.md)). В issue-трекере: «it's a problem with device encoders not supporting non-multiple of 16 textures (scrcpy only forces multiple of 8)» ([scrcpy#55](https://github.com/Genymobile/scrcpy/issues/55)). Для realme GT3 (1240×2772) это критично: 1240 = 8×155 (ок для /8, не ок для /16), 2772 = 4×693 (не кратно 8). **Выравнивать до 8 или 16 обязательно, иначе зелёный край почти гарантирован.**

---

## 4. AccessibilityService как инжектор ввода

### 4.1 Включение — только руками пользователя

✅ Сервис объявляется в манифесте с `BIND_ACCESSIBILITY_SERVICE` и конфигом `res/xml/accessibility_service_config.xml`; `android:canPerformGestures="true"` обязателен, если нужны жесты ([Create an accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service)).

✅ На Android 13+ сайдлоад-приложение (а debug-APK — всегда сайдлоад) не может включить accessibility, пока пользователь не откроет «Настройки → Приложение → ⋮ → Разрешить ограниченные настройки»: официальная справка — [Learn about restricted settings](https://support.google.com/android/answer/12623953). Это не обходится кодом: `AccessibilityService` умеет только `disableSelf()`, включить себя не может.

Практика для демо: две ручные операции на устройстве — «Разрешить ограниченные настройки» и «Включить службу». Без них инжекция ввода не работает вообще, а приложение об этом узнает только по `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` (чтение разрешено).

### 4.2 Жесты

✅ `dispatchGesture(GestureDescription, GestureResultCallback, Handler)`:

> «Dispatch a gesture to the touch screen. Any gestures currently in progress, whether from the user, this service, or another service, will be cancelled.» — [AccessibilityService#dispatchGesture](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) (API 24+)

✅ Ограничения `GestureDescription` (все — API 24):

| Параметр | Как задаётся | Предел |
|---|---|---|
| число штрихов | `GestureDescription.Builder.addStroke()` | `getMaxStrokeCount()` |
| суммарная длительность | `StrokeDescription(path, startTime, duration)` | `getMaxGestureDuration()` |
| `startTime` | мс от начала жеста | ≥ 0 |
| `duration` | мс | > 0 |

✅ Мультитач — это несколько штрихов в одном `GestureDescription`; drag — один штрих с `willContinue=true` и продолжением через `continueStroke(path, startTime, duration, willContinue)` ([Create an accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service), раздел *Continued gestures*).

Практические выводы для агента:
- тап = один штрих длительностью ~`ViewConfiguration.getTapTimeout()` (пример из docs: `new StrokeDescription(path(point), 0, ViewConfiguration.getTapTimeout())`);
- свайп = один штрих с линейным путём и длительностью 100–300 мс;
- drag с удержанием = `willContinue` + серия `continueStroke` (каждый вызов — отдельный цикл через систему);
- **каждый новый `dispatchGesture` отменяет предыдущий**, поэтому «поток» мелких move-событий (как мышь) невозможен: жест надо собирать целиком и отправлять одним вызовом. Для удалённого управления это означает дискретность: либо тап, либо заранее известный свайп.

### 4.3 Клавиши: чего нет и что есть

✅ Чего нет: `dispatchGesture` не умеет клавиши; `AccessibilityService` не имеет `sendKeyEvent` для произвольных VK. Единственный «keycode» в глобальных действиях — `GLOBAL_ACTION_KEYCODE_HEADSETHOOK` (ответить/сбросить звонок, play/pause) ([AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService), константы `GLOBAL_ACTION_*`).

✅ Что есть:

| Задача | API | Ограничение |
|---|---|---|
| Back / Home / Recents / шторка / quick settings / питание / блокировка / скриншот | `performGlobalAction(GLOBAL_ACTION_*)` | фиксированный список, без параметров |
| D-pad (стрелки, центр, menu) | `GLOBAL_ACTION_DPAD_*` | по одному нажатию за вызов |
| Ввод текста в поле | `AccessibilityNodeInfo.ACTION_SET_TEXT` + `ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE` | только `isEditable()`-узлы; «will also put the cursor at the end of text» |
| Вставка из буфера | `ACTION_PASTE` / `ACTION_CUT` / `ACTION_COPY` | нужен фокус в поле и непустой клипборд |
| Клик/долгий клик/скролл по узлу | `ACTION_CLICK`, `ACTION_LONG_CLICK`, `ACTION_SCROLL_FORWARD/BACKWARD` | узел должен рекламировать действие |
| Полноценная клавиатура (любые VK, sendKeyEvent) | IME-сервис: `InputMethod` + `InputMethod.AccessibilityInputConnection` (API 33+) | отдельный компонент с `BIND_INPUT_METHOD`; на API < 33 недоступно |

✅ `ACTION_SET_TEXT` описан как «Action that sets the text of the node… This action will also put the cursor at the end of text» ([AccessibilityNodeInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo)).

⚠️ Про `INJECT_EVENTS`: обычное приложение не может инжектить `KeyEvent` в чужие окна — это системное разрешение. Косвенное подтверждение из scrcpy: без дополнительной опции прошивка отвечает «Injecting input events requires the caller (or the source of the instrumentation, if any) to have the INJECT_EVENTS permission», и лечится это включением «USB debugging (Security settings)» — то есть shell-правами, а не API ([scrcpy README](https://github.com/Genymobile/scrcpy/blob/master/README.md)).

Итог: **произвольные VK через AccessibilityService недоступны.** Максимум — текст в редактируемые поля, фиксированный набор глобальных действий и (на 33+) собственная IME.

### 4.4 Secure-окна, пароли, локскрин

✅ `FLAG_SECURE`: «treat the content of the window as secure, preventing it from appearing in screenshots or from being viewed on non-secure displays»; на Android 15+ `View.setContentSensitivity()` помечает окно secure во время media projection ([WindowManager.LayoutParams#FLAG_SECURE](https://developer.android.com/reference/android/view/WindowManager.LayoutParams)).

✅ Дополнительно Android 15 скрывает от «удалённых зрителей» поля паролей и контент уведомлений при screen sharing ([Android 15 behavior changes (all apps)](https://developer.android.com/about/versions/15/behavior-changes-all), раздел *Screenshare Protection*). Это значит: даже при активном захвате часть экрана вьюер увидит пустой/замазанной — и это не баг приложения.

✅ Поля паролей помечены `AccessibilityNodeInfo.isPassword()` — текст такого узла недоступен для чтения/установки через `ACTION_SET_TEXT` предсказуемым образом (документация не гарантирует поведение; сам флаг описан).

❓ Чего в документации нет: явного запрета инжектить жесты в secure-окна. Жест идёт через input pipeline и до secure-окна, скорее всего, доходит (как обычный тап пользователя), но прочитать состояние и попасть в конкретный узел нельзя. Проверять на устройстве.

❓ Локскрин: MediaProjection останавливается (§2.3), а жесты в keyguard-окно документацией не описаны; ожидать управление экраном блокировки не стоит.

### 4.5 Задержка

❓ Цифр в документации нет. Что известно точно: каждый `dispatchGesture` — это binder-вызов в system_server + инжекция через `InputManager`, а любой новый жест отменяет предыдущий (§4.2). Отсюда инженерный вывод (не измерение): на один жест — единицы-десятки миллисекунд, и последовательность «тап-тап-тап» быстрее ~50–100 мс не собрать. Для сравнения, весь путь видео у scrcpy — 35–70 мс (§5.2), то есть ввод может оказаться узким местом, а не видео.

---

## 5. Скорость: 30 fps 1080p и известные дефекты

### 5.1 Что гарантирует платформа

✅ CDD (Android 16, Last updated: December 2, 2025), §5.2.2 H.264:

> «If device implementations report support of H.264 encoding for 720p or 1080p resolution videos through the media APIs, they: [C-2-1] MUST support the encoding profiles in the following table.»

Таблица: 1920×1080, **30 fps**, **10 Mbps**; 1280×720 — 30 fps, 4 Mbps; SD high — 30 fps, 2 Mbps; SD low — 20 fps, 384 Kbps.
Источник: [Android 16 CDD](https://source.android.com/docs/compatibility/16/android-16-cdd).

То есть 1080p30 — не «подвиг», а нормативный минимум для аппарата, который заявляет H.264-энкод 1080p. Проверять на конкретном телефоне всё равно нужно: `MediaCodecInfo.CodecCapabilities` / `VideoCapabilities.isSizeSupported()` и `getAchievableFrameRatesFor()`.

✅ Для устройств с media performance class (Android 14/15) CDD требует ещё жёстче: 6 одновременных аппаратных энкодер-сессий, из них 4 при 1080p30, «no more than 1 frame dropped per second», и «codec initialization latency of 40 ms or less for a 1080p or smaller video encoding session… under load» ([CDD 16, §2.2.7.1](https://source.android.com/docs/compatibility/16/android-16-cdd)). Требование условное — зависит от того, объявляет ли realme GT3 `MEDIA_PERFORMANCE_CLASS` (❓ проверить `Build.VERSION.MEDIA_PERFORMANCE_CLASS`).

### 5.2 Эмпирика

⚠️ scrcpy (тот же путь «VirtualDisplay → MediaCodec surface → H.264», но через shell, а не MediaProjection):

- «performance: 30~120fps, depending on the device»;
- «quality: 1920×1080 or above»;
- «low latency: 35~70ms» — это полный путь устройство→USB→ПК→декод→показ, не только энкодер.

Источник: [scrcpy README](https://github.com/Genymobile/scrcpy/blob/master/README.md) (v4.1, проверено 2026-11-29).

✅ Важная поправка к «30 fps»: поток с экрана принципиально VFR — «The frame rate is intrinsically variable: a new frame is produced only when the screen content changes» ([scrcpy doc/video.md](https://github.com/Genymobile/scrcpy/blob/master/doc/video.md)). 30 fps — это потолок, а не постоянная величина; для стабильности вьюера нужен `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (§3.5) либо джиттер-буфер на клиенте.

⚠️ Локальный замер на этом же аппарате (но в обратную сторону): декодирование 1080p-потока на realme GT3 даёт **29–31 fps**, RTT 84–112 мс (`HANDOFF.md`, §2.4). Это подтверждает, что декодер и сеть 1080p30 тянут; **замера кодирования на телефоне нет** — установка запрещена условиями задачи; это единственная непроверенная цифра в разделе.

### 5.3 Известные дефекты и что с ними делать

| Дефект | Причина | Лечение |
|---|---|---|
| Зелёная полоса/мусор по краю кадра | размер не кратен alignment энкодера (1/2/4/8/16) | выравнивать w/h вниз до 8 или 16 перед `configure()`; 1240×2772 → 1232×2768 при alignment 8 |
| Картинка рассыпается после потери пакета | нет in-band SPS/PPS и редкий IDR | `KEY_PREPEND_HEADER_TO_SYNC_FRAMES=1` + `request-sync` по запросу вьюера |
| Чёрный экран на старте | вьюер ждёт IDR, а энкодер на статике кадров не выдаёт | `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (например 100 000 µs) + `request-sync` сразу после старта |
| «Замирание» после смены разрешения | старый энкодер сконфигурирован под старый размер, `flush()` для энкодера не определён | полный цикл stop/release/configure/createInputSurface + `resize` + `request-sync` (§3.6) |
| Рассинхрон по времени | у CSD-буферов нет таймстемпов; VFR | свои PTS от `System.nanoTime()`, `BUFFER_FLAG_CODEC_CONFIG` не считать кадром |
| Битрейт выше заданного | minimum quality floor для VBR до 1080p (Android 12+) | CBR (`KEY_BITRATE_MODE`) или запас полосы |

---

## 6. realme / ColorOS: убийство фона и accessibility

⚠️ Профиль realme на dontkillmyapp (community-проект, страница без даты, проверено 2026-11-29) — [dontkillmyapp.com/realme](https://dontkillmyapp.com/realme):

- «App battery management» (Settings → Battery → Power saving settings): `Allow auto-launch`, `Allow foreground activity`, `Allow background activity`, `Optimize battery use`;
- «App quick freeze» — «Casts a 'freeze' spell the apps from this list — they cannot receive or send notifications and cannot run on the background»;
- «Super power saving mode… will disrupt background processes»;
- прямая цитата про разработчика: **«No known solution on dev end yet.»**

Практические следствия:

1. **FGS может быть убит прошивкой.** Для MediaProjection это не «перезапуск», а `onStop()` + потеря сессии: восстановление требует диалога согласия, то есть действия пользователя. Демонстрация не должна рассчитывать на самовосстановление.
2. **Accessibility-сервис может быть выключен** прошивкой (агрессивная экономия, «заморозка», «пауза неиспользуемых приложений»). Приложение обязано проверять фактическое состояние сервиса перед каждой сессией, а не один раз при старте.
3. Настройки, которые нужно попросить пользователя сделать руками (и показать экраны настроек через `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` / `ACTION_ACCESSIBILITY_SETTINGS`): автозапуск, фоновая активность, без оптимизации батареи, исключение из «заморозки», «разрешить ограниченные настройки», включение службы доступности.

⚠️ Про ColorOS и accessibility есть только вторичные руководства (например, [dam-it.io](https://dam-it.io/guides/accessibility-service-keeps-turning-off-oppo-fix): «ColorOS stops background apps… switch on Allow auto launch. Lock the app in your recents»), официальной документации OPPO/realme по этому поведению найти не удалось. Уровень доверия — низкий, но риск реальный и проверяется на устройстве за минуту.

❓ Отдельно не проверено: не отключает ли ColorOS accessibility-службу при обновлении прошивки/после перезагрузки на этой конкретной версии realme UI 6 (Android 16). Это первое, что стоит посмотреть на аппарате.

---

## 7. Что это значит для rat-next-android

Кода не менял; ниже — следствия для будущей реализации.

1. **Манифест:** новый сервис с `foregroundServiceType="mediaProjection"`, permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`; отдельный `AccessibilityService` с `canPerformGestures="true"`, `canRetrieveWindowContent="true"` и своим `accessibility_service_config.xml`.
2. **Версии:** ветка API 26–28 (без типа FGS), 29–33 (тип в вызове), 34+ (тип обязателен + callback). `targetSdk` сейчас 35 — требование FGS уже действует; переход на 36 для MediaProjection ничего не меняет (§2.7), но принесёт edge-to-edge/predictive back.
3. **Протокол:** нужен запрос IDR от вьюера (`request-sync`) — сейчас в протоколе такого сообщения нет, и это уже воспроизведённый дефект (`HANDOFF.md`, §2.1, «риск № 2»). Плюс сообщение «параметры потока» (w/h/sps/pps) при смене размера, иначе клиент будет ждать IDR вслепую.
4. **Разрешение:** стартовать с 1920×1080 (или 1280×720), выровнять по 8/16, не гнаться за нативными 1240×2772 — это и битрейт, и alignment, и нагрузка.
5. **UI-честность:** экран должен объяснять три вещи, которые пользователь делает руками: согласие на захват, «разрешить ограниченные настройки», включение службы доступности. Иначе демо выглядит «сломанным».

---

## 8. Источники

Официальная документация (все проверены 2026-11-29):

| Тема | URL | Дата страницы |
|---|---|---|
| MediaProjection: FGS, согласие, onStop, чип | https://developer.android.com/media/grow/media-projection | не отображается |
| MediaProjection (API ref, исключения) | https://developer.android.com/reference/android/media/projection/MediaProjection | Last updated 2026-08-03 |
| MediaProjection.Callback (onStop, resize) | https://developer.android.com/reference/android/media/projection/MediaProjection.Callback | Last updated 2026-08-03 |
| MediaProjectionConfig (API 34) | https://developer.android.com/reference/android/media/projection/MediaProjectionConfig | не отображается |
| VirtualDisplay (resize, setSurface) | https://developer.android.com/reference/android/hardware/display/VirtualDisplay | не отображается |
| FGS types required (Android 14) | https://developer.android.com/about/versions/14/changes/fgs-types-required | не отображается |
| Android 14 behavior changes (all apps) | https://developer.android.com/about/versions/14/behavior-changes-all | не отображается |
| Android 15 behavior changes (all apps): чип, авто-стоп, screenshare protection | https://developer.android.com/about/versions/15/behavior-changes-all | не отображается |
| Android 15 behavior changes (targeting) | https://developer.android.com/about/versions/15/behavior-changes-15 | не отображается |
| Android 16 behavior changes (targeting) | https://developer.android.com/about/versions/16/behavior-changes-16 | не отображается |
| Android 16 behavior changes (all apps) | https://developer.android.com/about/versions/16/behavior-changes-all | не отображается |
| Android 16 features | https://developer.android.com/about/versions/16/features | не отображается |
| POST_NOTIFICATIONS и FGS | https://developer.android.com/develop/ui/views/notifications/notification-permission | Last updated 2026-03-30 |
| Android 13 behavior changes (all apps) | https://developer.android.com/about/versions/13/behavior-changes-all | Last updated 2026-09-01 |
| MediaCodec (CSD, флаги, состояния, quality floor) | https://developer.android.com/reference/android/media/MediaCodec | не отображается |
| MediaFormat (KEY_PREPEND_HEADER_TO_SYNC_FRAMES, KEY_I_FRAME_INTERVAL и др.) | https://developer.android.com/reference/android/media/MediaFormat | не отображается |
| AccessibilityService (dispatchGesture, GLOBAL_ACTION_*) | https://developer.android.com/reference/android/accessibilityservice/AccessibilityService | не отображается |
| GestureDescription (лимиты) | https://developer.android.com/reference/android/accessibilityservice/GestureDescription | не отображается |
| StrokeDescription (startTime/duration) | https://developer.android.com/reference/android/accessibilityservice/GestureDescription.StrokeDescription | не отображается |
| AccessibilityNodeInfo (ACTION_SET_TEXT и др.) | https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo | не отображается |
| Create an accessibility service (конфиг, жесты) | https://developer.android.com/guide/topics/ui/accessibility/service | не отображается |
| FLAG_SECURE | https://developer.android.com/reference/android/view/WindowManager.LayoutParams | не отображается |
| Android 16 CDD (§5.2.2 H.264, §2.2.7.1 performance class) | https://source.android.com/docs/compatibility/16/android-16-cdd | Last updated: December 2, 2025 |
| Restricted settings (сайдлоад + accessibility) | https://support.google.com/android/answer/12623953 | не отображается |

Вторичные источники:

| Тема | URL | Оценка |
|---|---|---|
| Текст `SecurityException` про FGS | https://stackoverflow.com/questions/61276730/media-projections-require-a-foreground-service-of-type-serviceinfo-foreground-se | ⚠️ совпадает в нескольких независимых трекерах |
| Тот же текст в реальном баге | https://github.com/livekit/client-sdk-flutter/issues/582 | ⚠️ |
| scrcpy: 30–120 fps, 35–70 мс, INJECT_EVENTS | https://github.com/Genymobile/scrcpy/blob/master/README.md | ⚠️ тот же путь кодирования, но shell вместо MediaProjection |
| scrcpy: alignment 1/2/4/8/16, VFR | https://github.com/Genymobile/scrcpy/blob/master/doc/video.md | ⚠️ |
| scrcpy: non-multiple-of-16 и «зелёный» край | https://github.com/Genymobile/scrcpy/issues/55 | ⚠️ |
| realme: auto-launch, quick freeze, «no known solution» | https://dontkillmyapp.com/realme | ⚠️ community, без даты |
| ColorOS выключает accessibility | https://dam-it.io/guides/accessibility-service-keeps-turning-off-oppo-fix | ⚠️ низкое доверие |

Локальные факты проекта: `HANDOFF.md` §2.1 (риск № 2 — нет запроса IDR), §2.3 (`frame.rs:25` — только 4-байтовые старт-коды), §2.4 (realme GT3, 29–31 fps декодирования, RTT 84–112 мс), `app/build.gradle.kts` (`minSdk 26`, `targetSdk 35`, без AndroidX), `app/src/main/AndroidManifest.xml` (сейчас только INTERNET и ACCESS_NETWORK_STATE).

---

## 9. Непроверенное и что проверить на устройстве

| # | Вопрос | Как проверить |
|---|---|---|
| 1 | Поддерживает ли энкодер realme GT3 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` | `configure()` с ключом = 1; при исключении — fallback на кэш csd |
| 2 | Заявлен ли `MEDIA_PERFORMANCE_CLASS` и какие `VideoCapabilities` у `video/avc` | `MediaCodecList`, `getCapabilitiesForType("video/avc")`, `isSizeSupported(1920,1080)`, `getAchievableFrameRatesFor` |
| 3 | Реальный fps и задержка кодирования 1080p30 на этом аппарате | `surface` + счётчик выходных буферов за 10 с; сравнить с 30 |
| 4 | Отключает ли realme UI 6 accessibility-службу после перезагрузки/обновления | включить, перезагрузить, проверить `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` |
| 5 | Убивает ли прошивка FGS при выключенном экране | 10 минут с погашенным экраном, лог `onStop()`/`onDestroy()` |
| 6 | Доходят ли жесты до secure-окон (банк, пароли) | `dispatchGesture` в тестовое приложение с `FLAG_SECURE` |
| 7 | Есть ли троттлинг `resize()` на практике | 20 ресайзов подряд с интервалом 100 мс, смотреть на ошибки энкодера |
| 8 | Точный формат выходных буферов на этом вендоре (3- или 4-байтовые старт-коды) | дамп первых 32 байт каждого буфера |

---

## 10. Итог одной фразой

Технически «телефон как агент» на Android 16 реализуем: MediaProjection + surface-энкодер дают 1080p30 аппаратно, AccessibilityService даёт тапы и свайпы, — но система сознательно ставит три «человеческих» барьера (согласие на каждую сессию, остановка при блокировке, ручное включение службы доступности) и один технический (нет произвольных клавиш). Демо должно строиться вокруг этих барьеров, а не против них.
