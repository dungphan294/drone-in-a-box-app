# Bluetooth на iPhone: что невозможно и что реально работает

Проверено 3 ноября 2026. Источники — в конце; утверждения о репозитории (`drone-in-a-box-app`, `dock-ble/esp32_dock`) проверены по коду и на живой плате.

## Короткий ответ

В **Safari на iPhone** управлять доком по Bluetooth нельзя: `navigator.bluetooth` в WebKit не существует, нет флага, который это включает, и PWA/«Add to Home Screen» не помогает. Это закрытый путь, а не «пока не работает».

Но «управлять с айфона по Bluetooth» — можно, причём четырьмя разными способами: два вообще без правки кода (Bluefy как браузер с Web Bluetooth; beacio как Safari-расширение), два с разработкой (нативное iOS-приложение на CoreBluetooth внутри этого же репозитория; либо Capacitor-обёртка вокруг уже собранного wasm-бандла). Плюс nRF Connect — как инструмент проверки, но не как пульт.

## Почему в Safari нельзя

Web Bluetooth — API уровня браузера, доступное только в secure context, и в WebKit его нет вообще. Статус по caniuse: Safari 3.1–26.6 — «Not supported», Safari 27 — «Not supported», Safari 27.1–TP — «Not supported»; Safari on iOS 3.2–26.6, 27.0, 27.1–27.2 — то же самое. WHATWG отслеживает статус реализации со словами «Not supported and no plan to support it in the near future» и ссылкой на WebKit bug 101034. В той же странице отмечено, что это userland-полифилл поверх CoreBluetooth, а не поддержка WebKit.

Про «формальную позицию WebKit oppose» источники расходятся: одно исследование (WalkFit issue #105, июль 2026) утверждает, что WebKit подал formal oppose в ноябре 2025 и Interop 2026 отклонил предложение; другое (Clyde DeSouza, ноябрь 2026) пишет, что публичной позиции WebKit нет вовсе. На практику вывод не меняется: статус в caniuse и WHATWG остаётся «not supported / no plan», флагов нет. Спор касается только формулировки, а не доступности API.

Смена браузера не помогает по причине, отличной от «Apple так хочет»: правило App Store требует, чтобы все браузеры на iOS использовали WebKit, поэтому Chrome, Firefox, Brave, Edge и Arc на iPhone наследуют тот же пробел. Это касается и PWA: обзорные таблицы прямо пишут «If your app needs Bluetooth, NFC, or USB connections, build a native app. There's no workaround».

Через DMA Apple в ЕС и позволяет альтернативные движки (BrowserEngineKit, iOS 17.4+, только для ЕС), но на середину 2026 года ни один браузер с альтернативным движком не выпущен. Ближайшее — исследовательский прототип Edge на Blink, показанный Microsoft в июне 2026 (быстрее Safari на 28.6% по Speedometer 3.1), который сам Microsoft называет исследовательским прототипом, а не продуктом; про Web Bluetooth в нём не упоминается. На этот сценарий закладываться нельзя.

## Что работает сегодня

### 1. Bluefy — браузер с Web Bluetooth (ноль кода)

Bluefy (App Store id1492822055, PNN Soft) — отдельный браузер для iOS с собственным Bluetooth-стеком, в котором страницы получают настоящий `navigator.bluetooth`. Это самый распространённый обход в iOS-разработке ESP32: инструкции randomnerdtutorials по Web BLE на ESP32 прямо предлагают Bluefy вместо Safari, и публичные проекты (например, веб-управление BLE-обогревателем, photoboot-PWA) строят iOS-историю именно на нём.

Документация Bluefy требует, чтобы сайт работал по HTTPS: Web Bluetooth доступен только в secure context.

Для нашего дока это значит: страницу надо брать с MacBook по HTTPS (docker-стенд `https://192.168.178.229:8443`, сертификат выпущен на этот IP), а не с самого дока по `http://192.168.4.1/` — там не secure context, и `navigator.bluetooth` не появится даже в Bluefy.

### 2. beacio / iOSWebBLE — Safari-расширение (ноль кода в приложении)

beacio (App Store id6761301368; в отдельном листинге того же id значится как iOSWebBLE — судя по всему, переименование одного продукта) — Safari Web Extension с сопутствующим приложением, который внедряет в Safari полноценный W3C `navigator.bluetooth`: `requestDevice`, `gatt.connect`, `getPrimaryService`, `getCharacteristic`, `readValue`, `writeValue`, `startNotifications`.

Для сайтов, написанных под стандартный API, App Store обещает работу без изменений кода — то есть наша страница и wasm-мост подходят как есть. У beacio есть и SDK `@beacio/core` (npm, ~4 КБ gzip) с `beacio.requestDevice()` и хелпером `isIOSSafari()` для показа баннера установки.

Требования: iOS 26.2+ для beacio, iOS 26.0+ для варианта iOSWebBLE. У iOSWebBLE дополнительно есть опциональный CDN-скрипт `webble.js`, который транслирует `navigator.bluetooth` в `navigator.webble` — но для стандартного API он не нужен.

Включение: Настройки → Apps → Safari → Extensions → beacio → «Разрешить на каждом сайте».

Риск: продукт новый (июнь 2026), зрелость и App Store-условия в сторонних обзорах помечены как непроверенные. Это «попробовать и проверить», а не «положиться на продакшен».

### 3. Нативное iOS-приложение на CoreBluetooth (1–2 дня)

Самый правильный путь, и репозиторий к нему готов лучше, чем кажется:

- `wire/src/commonMain/.../DockCrypto.kt` — HMAC-SHA256 и каноническая форма подписи **на чистом Kotlin в commonMain**, без expect/actual. То есть на iOS криптография работает как есть, без платформенных зависимостей, и остаётся покрыта юнит-тестами с теми же векторами, что и в прошивке.
- `shared/src/commonMain/.../DockLink.kt` — интерфейс транспорта (status/send/scan/joinWifi). Комментарий в коде прямо предусматривает, что «новый транспорт — это новый класс, а не новая сессия».
- `shared/src/commonMain/.../BleConnector.kt` — обычный интерфейс, а не expect/actual, поэтому для iOS это новый класс в `shared/src/iosMain`, а не переделка общего кода.
- `shared/build.gradle.kts` уже содержит `iosArm64()` и `iosSimulatorArm64()`; в `shared/src/iosMain` лежат `MainViewController.kt` и `Platform.ios.kt`. То есть iOS-таргет компилируется, а BLE-коннектора для него просто ещё нет.
- `iosApp/` и `iosApp.xcodeproj` с таргетом `DockApp` на месте, Xcode 26.6 / iOS SDK 26.5 на машине установлены.

Что придётся дописать: реализация `BleConnector` на `platform.CoreBluetooth` (Kotlin/Native поставляет cinterop-биндинги CoreBluetooth — проверяется первой сборкой), cinterop-зависимость в `shared/build.gradle.kts`, `NSBluetoothAlwaysUsageDescription` в `iosApp/DockApp/Info.plist` (сейчас там только `CFBundleDisplayName` и `UILaunchScreen` — без этой строки приложение упадёт при первом обращении к BLE), и — важное — свой выбор устройства: на iOS нет системного диалога выбора BLE-устройства, поэтому вместо браузерного picker'а нужен свой: скан с фильтрацией по имени `dock-` + список найденных устройств в `ConnectScreen`. Интерфейс `BleConnector.request(hexKey, onResult)` под это подходит: request() открывает скан, onResult возвращает готовый `DockLink`.

Оценка: 1–2 дня работы с нюансами cinterop и сборкой фреймворка Kotlin в Xcode.

### 4. Capacitor-обёртка (≈1 день)

Если хочется оставить существующий веб-бандл Compose Multiplatform и получить CoreBluetooth без Kotlin/Native: обёртка `@capacitor-community/bluetooth-le` (актуальная версия 8.3.0) даёт на iOS нативную реализацию поверх CoreBluetooth — `requestDevice` с фильтрами по сервису, `getDevices` через `retrievePeripherals` (тихий реконнект), `read`, `write`, `writeWithoutResponse`, `startNotifications`, `onDisconnect`. Плагин имеет и web-реализацию поверх Web Bluetooth, так что один и тот же код работает в браузере и в обёртке.

Нюанс: wasm-мост сейчас ходит в `navigator.bluetooth` напрямую, а в WKWebView API плагина отдельное (`BleClient`) — значит в `BleJs.kt` понадобится ветка «есть Capacitor → используем плагин, иначе Web Bluetooth». Плюс `NSBluetoothAlwaysUsageDescription` и, если нужен BLE в фоне, `bluetooth-central` в `UIBackgroundModes`.

Плюс Capacitor: BLE работает без secure context, то есть без CA и без HTTPS — а это снимает отдельный класс проблем с iPhone.

### 5. nRF Connect for Mobile — инструмент проверки, не пульт

nRF Connect for Mobile (iOS 16+) умеет сканировать, подключаться, читать и писать характеристики, включая кастомные 128-bit UUID — наш `5f6d8c20-…` отобразится как Unknown Service/Characteristic, но пишется без проблем.

Ограничения именно для нашего протокола: кадр команды подписан (nonce ‖ HMAC-SHA256 ‖ payload), значит его надо заранее посчитать (`ble_cli.py frame --key <64hex> --cmd e --nonce N`) и вставить hex руками; аутентификацию придётся пройти отдельно — чтение ключа с характеристики `pairing` требует открытого окна пары (BOOT, 60 с) и, так как доступ `ESP_GATT_PERM_READ_ENCRYPTED`, на iPhone при этом всплывёт системный запрос на сопряжение — его надо принять.

Главное ограничение — dead-man. В стенде `SESSION_TIMEOUT_MS = 1500`: сессию продлевает только чтение статуса (`onRead` → `g_last_ble_ms`) или запись команды. Уведомления (notify) сессию **не** продлевают. То есть при работе из nRF Connect привод остановится сам через ~1.5 с после команды. Для проверки «док отвечает, подпись принимается» — годится; для реального управления — нет.

## Специфика дока, которая важна при выборе пути

Формат BLE-кадра: `nonce(8, little-endian) ‖ HMAC-SHA256(32) ‖ payload`, подпись над канонической формой `3:BLE ‖ 8:/ble/cmd ‖ 1:<payload> ‖ <len>:<nonce>`. Тот же формат, что у HTTP-варианта, поэтому один и тот же ключ и одна и та же HMAC-реализация работают на обоих транспортах.

Характеристики стенда: `pairing` — READ (шифрованный), `provision` — WRITE, `command` — WRITE **с ответом**, `status` — READ|NOTIFY. Это удачно для браузерных путей: Web Bluetooth-вызов `writeValue` (с ответом) попадает в наш `command`, а `readValue` — в `status`. Функции с write-without-response, о которых в сторонних обзорах Bluefy пишут как о непроверенной, нам не нужны.

Dead-man 1.5 с касается любого пути: пока кто-то не читает статус, привод стоит. В веб-варианте это делает опрос страницы каждые 400 мс; в iOS-приложении то же самое делает `DockLink.status()`. Отдельно: iOS сворачивает таймеры в фоновых вкладках и при сворачивании приложения, поэтому экран должен гореть, а приложение — быть на переднем плане. На iPhone это дополнительный аргумент в пользу нативного приложения с `bluetooth-central` в `UIBackgroundModes`, если управление должно продолжаться при заблокированном экране.

## Рекомендация

Если цель — «проверить, что док реально управляется с айфона по Bluetooth» и не хочется ждать разработки: Bluefy + существующий docker-стенд по HTTPS с установленным CA. Ноль кода, 15 минут. beacio — вариант, если принципиально остаться в штатном Safari.

Если цель — рабочее приложение, которым пользоваться дальше: нативный iOS-клиент на CoreBluetooth в этом же репозитории. Интерфейсы уже подготовлены (`DockLink`, `BleConnector`), криптография платформенно-независима, Xcode и iOS-таргеты на месте. Это единственный вариант, который не зависит от чужого App Store, не требует CA и продолжает работать при заблокированном экране.

Ещё один вариант, который стоит держать в голове независимо от BLE: страница дока, отдаваемая самим доком, уже работает по Wi-Fi без ключа (`DOCK_REQUIRE_AUTH 0`, в странице `REQUIRE_AUTH=false`), поэтому с айфона управлять доком можно уже сегодня — просто не по Bluetooth.

## Закрытые пути (не тратить на них время)

- Safari на iOS: `navigator.bluetooth` отсутствует, флагов нет.
- Chrome / Firefox / Brave / Edge / Arc на iOS: обязаны использовать WebKit.
- PWA и «Add to Home Screen»: тот же WebKit, тот же результат.
- Ожидание WebKit или альтернативного движка в ЕС: ни одного выпущенного продукта, прототип Blink — исследовательский.
- Classic Bluetooth (BT Classic / SPP) в браузере: Web Bluetooth — только BLE/GATT, SPP не входит в API; на iPhone нет и этого.

## Источники

- caniuse, Web Bluetooth: https://caniuse.com/web-bluetooth
- WHATWG bluetooth, implementation status (Safari; упоминание iOSWebBLE-полифилла): https://github.com/whatwg/bluetooth/blob/main/implementation-status.md
- OpenPWA, Web Bluetooth API — статус по браузерам (Chromium-only; PWA без Bluetooth на iOS): https://openpwa.net/reference/capabilities/web-bluetooth/
- beacio, App Store (Safari Web Extension, W3C API, iOS 26.2+): https://apps.apple.com/us/app/beacio/id6761301368
- iOSWebBLE, App Store (тот же продукт/листинг, iOS 26.0+, webble.js): https://apps.apple.com/dk/app/ioswebble/id6761301368
- beacio, документация и SDK `@beacio/core`: https://beacio.com/docs-md/is-web-bluetooth-supported-in-safari.md
- Bluefy, App Store (Web Bluetooth API, требование HTTPS): https://apps.apple.com/us/app/bluefy-web-ble-browser/id1492822055
- Bluefy, описание продукта: https://bluefy.app/
- randomnerdtutorials, ESP32 Web BLE — рекомендация Bluefy для iOS: https://randomnerdtutorials.com/esp32-web-ble-sensor-visualization/
- capacitor-community/bluetooth-le (iOS CoreBluetooth, NSBluetoothAlwaysUsageDescription, background modes): https://github.com/capacitor-community/bluetooth-le/
- nRF Connect for Mobile, App Store (чтение/запись характеристик, iOS 16+): https://apps.apple.com/us/app/nrf-connect-for-mobile/id1054362403
- Apple, alternative browser engines в ЕС (BrowserEngineKit, iOS 17.4+): https://developer.apple.com/support/alternative-browser-engines/
- The Register, июнь 2026 — прототип Edge на Blink и отсутствие выпущенных альтернативных движков: https://www.theregister.com/software/2026/06/17/apples-webkit-performance-tax-leaves-ios-browsers-stuck-in-the-slow-lane-says-microsoft/5257384
- Исследование с расхождением по позиции WebKit (WalkFit issue #105, июль 2026): https://github.com/ronaldlokers/WalkFit/issues/105
