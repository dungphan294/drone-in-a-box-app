# Док drone-in-a-box: запуск на MacBook и управление по Bluetooth

Разбор репозиториев `dungphan294/drone-in-a-box-app` (приложение) и
`dungphan294/drone-in-a-box` (прошивка дока) плюс рабочий стенд, который
поднимает док на ESP32.

Рядом с этой папкой лежат клоны:

| папка | что это |
| --- | --- |
| `../drone-in-a-box-app` | приложение (Compose Multiplatform) + `docker/` для запуска |
| `../drone-in-a-box` | прошивка дока (ESP-IDF, ESP32-S3) |

---

## 1. Что приложение умеет и чего не умеет

Приложение — Compose Multiplatform: один UI на Android, iOS, desktop и web.
Модули:

- `wire` — каноническая форма, HMAC-SHA256, BLE-кадр. Без зависимостей.
- `client` — `DockClient`: HTTP-клиент к доку на Ktor.
- `shared` — `DockSession` (опрос, команды, scan, Wi-Fi) и экраны.

**Главное для вопроса про Bluetooth (состояние на сейчас):**

- **BLE-транспорт в приложении реализован** для веб-таргета (`wasmJs`):
  `client/.../DockLink.kt` — общий интерфейс транспорта, `webApp/.../BleJs.kt` —
  мост к Web Bluetooth, `webApp/.../BleConnector.wasmJs.kt` — подпись команд и
  опрос статуса. Кнопка «Connect over Bluetooth» появляется на экране подключения.
- **BLE-транспорт добавлен в страницу самого дока**
  (`drone-in-a-box/firmware/drone_box/components/webserver/index.html`): страница
  умеет и по сети, и по Bluetooth.
- Транспорт приложения был описан, но не реализован — в `README-dock-app.md`
  прямо сказано: «`DockBle` is an `expect class` with no `actual` yet». Теперь
  `actual` есть (для `wasmJs`), а для Android/iOS — по-прежнему нет.

Протокол зафиксирован в трёх местах, и все три сходятся:

| что | где |
| --- | --- |
| UUID и раскладка кадра | `drone-in-a-box-app/wire/.../DockGatt.kt` |
| каноническая форма и HMAC | `drone-in-a-box-app/wire/.../DockCrypto.kt` |
| приём на стороне дока | `drone-in-a-box/firmware/drone_box/components/ble_link/ble_link.c` |

Тест-векторы, которые их связывают, лежат в
`wire/src/commonTest/.../DockCryptoTest.kt`. Клиент из `ble_cli.py` проверяется
по ним же — командой `selftest`. Подпись в странице дока проверяется отдельно:
`node esp32_dock/tools/check_ble_frame.mjs` строит кадр тем же кодом, что и
страница, и сверяет его побайтно с эталоном `ble_cli.py frame`.

---

## 2. Запуск на MacBook

### 2.1 Что уже стоит (проверено на твоём Mac)

| инструмент | состояние | комментарий |
| --- | --- | --- |
| Docker | 29.4.2 ✅ | самый короткий путь к запуску |
| Node | 23.11 ✅ | нужен для Kotlin JS/Wasm |
| Xcode | 26.6 ✅ | если пойдёшь по iOS |
| Java | 11 ❌ | Gradle 9.5.1 требует **17+**, проект рассчитан на **21** |
| Android SDK | нет ❌ | нужен даже для web-сборки (в `:shared` подключён AGP-плагин) |

### 2.2 Путь A — Docker (рекомендую)

Docker-конфигурация уже разложена в клоне приложения: `drone-in-a-box-app/docker/`,
`.dockerignore` на месте.

```bash
cd /Users/bogdangarmash/Documents/SSS/drone-in-a-box-app/docker
docker compose up --build -d
```

Первая сборка долгая: образ тянет JDK 21, Node и Android SDK, потом Gradle
качает Kotlin-тулчейн и зависимости. Дальше всё кэшируется.

Проверка:

```bash
curl http://localhost:8000/api/status          # сам док (mock)
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8080/   # приложение
docker compose logs -f dock                    # команды, которые приходят
```

Приложение открывается на `http://localhost:8080`. Mock-док отвечает на
`http://localhost:8000`.

Остановить: `Ctrl+C`, или `docker compose down`.

### 2.2.1 Три бага, которые пришлось починить в docker-конфигурации

Исходная папка `docker/` (она лежит рядом с репозиторием приложения) готовила
контейнер, в котором приложение **не запускалось**: страница отдавалась, но
навсегда оставалась на спиннере. Причина оказалась не в одной строке, а в трёх
местах, и все три молчали — в консоли браузера не было ни одной ошибки, пока
не включили её чтение:

1. **Не тот entry point.** `index.html` из дистрибутива ссылается на
   `webApp.js` -- это имя из dev-сервера webpack. В самом дистрибутиве лежит
   `app-webApp.mjs`. Браузер получал вместо JS файл HTML (nginx отдаёт
   `index.html` на любой ненайденный путь) и молчал.
2. **Не тот MIME-тип.** В `mime.types` nginx нет `.mjs`, поэтому модуль
   отдавался как `application/octet-stream`, а браузер такие ES-модули не
   грузит: «Expected a JavaScript module script».
3. **Не разрешённый bare-импорт.** `app-webApp.import-object.mjs` импортирует
   npm-зависимость `@js-joda/core` по короткому имени. Браузер такое
   разрешить не может -- нужен import map и сам пакет рядом с бандлом.

Что сделано (в `docker/Dockerfile` и `docker/nginx.conf`, обе копии обновлены):

- бандл ищется по файлу, который действительно есть (`app-webApp.mjs`), и
  тег скрипта переписывается в `<script type="module" src="app-webApp.mjs">`;
- в `index.html` добавляется import map на `@js-joda/core`, а ESM-сборка пакета
  копируется в `node_modules/@js-joda/core/dist/` рядом с бандлом;
- в nginx появляется `location ~* \.mjs$` с
  `default_type application/javascript`.

Проверено в браузере: приложение стартует, показывает экран управления и
опрашивает док через прокси `/api/status` каждые ~400 мс.

> ⚠️ **Место на диске.** Сборка тянет Android SDK, Gradle и Kotlin-тулчейн, и
> образы Docker занимают несколько гигабайт. На этом Mac диск был заполнен
> (891 ГБ из 926 ГБ), и во время сборки Docker-движок упал с
> `no space left on device` — после этого `docker ps` перестаёт отвечать, а
> Docker Desktop сидит в состоянии ExitBadState. Лечится так:
>
> ```bash
> df -h /System/Volumes/Data          # сколько свободно
> docker system prune -a --volumes    # почистить образы, кэш и тома
> pkill -9 -f "Docker Desktop"; sleep 10; open -a Docker
> ```
>
> Если движок не оживает — в UI Docker Desktop кнопка «Reset to factory
> defaults» (это снесёт образы, так что сначала почисти диск).

> ⚠️ В `docker-compose.dev.yml` есть `--configure-on-demand`, а `docker/README.md`
> сам же говорит, что для JS/Wasm-таргетов эта опция запрещена (Gradle падает с
> `Unsupported targets: [js, wasmJs]`). Если dev-режим не соберётся — убери этот
> флаг из `command:` и повтори.

### 2.3 Путь B — нативно (без Docker)

Нужно доставить JDK 21, Node (уже есть) и Android SDK.

```bash
brew install openjdk@21
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="$JAVA_HOME/bin:$PATH"

# Android SDK: только command-line tools, платформу и build-tools дотянет сам AGP
mkdir -p ~/Library/Android/sdk/cmdline-tools
cd ~/Library/Android/sdk/cmdline-tools
curl -fsSLO https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip
unzip -q commandlinetools-linux-13114758_latest.zip && mv cmdline-tools latest
export ANDROID_HOME=~/Library/Android/sdk
yes | ~/Library/Android/sdk/cmdline-tools/latest/bin/sdkmanager --licenses
~/Library/Android/sdk/cmdline-tools/latest/bin/sdkmanager "platform-tools"
```

Дальше — из клона приложения:

```bash
cd /Users/bogdangarmash/Documents/SSS/drone-in-a-box-app

# терминал 1 -- mock-док, чтобы было с кем говорить
python3 tools/mock_dock.py

# терминал 2 -- desktop-приложение
./gradlew :desktopApp:run

# или web-версия в браузере
DOCK_URL=http://localhost:8000 ./gradlew :webApp:wasmJsBrowserDevelopmentRun

# или Android на телефон/эмулятор
./gradlew :androidApp:installDebug
```

iOS: открыть `iosApp/iosApp.xcodeproj` в Xcode и запустить схему `iosApp`.

### 2.4 Путь C — вообще без железа

`tools/mock_dock.py` повторяет API дока, его тайминги и dead-man (только
стандартная библиотека Python). Единственное, что нужно, — Python 3.

```bash
cd /Users/bogdangarmash/Documents/SSS/drone-in-a-box-app
python3 tools/mock_dock.py
```

Точка входа — `localhost:8000` с desktop и iOS-симулятора, `10.0.2.2:8000` с
Android-эмулятора.

### 2.5 Как приложение подключается к доку

По умолчанию — `192.168.4.1` (собственная точка доступа дока) или `dock.local`
(если оба в одной сети). Адрес меняется прямо в приложении: Settings →
connection details.

---

## 3. Как приложение говорит с доком

| endpoint | зачем | частота |
| --- | --- | --- |
| `GET /api/status` | состояние | **каждые 400 мс** |
| `POST /api/cmd?c=X` | команда | по нажатию |
| `GET /api/net` | где док в сети | раз в 5 опросов |
| `GET /api/scan` | список сетей | по запросу |
| `POST /api/wifi` | подключить док к сети | по запросу |
| `GET /api/pair` | забрать ключ дока | окно пары 60 с |
| `GET /api/nonce` | маркер для подписи | при подписи |

**Dead-man.** Опрос `/api/status` — это не просто обновление картинки. Пока
опрос идёт, док держит мотор. Если опрос пропал, док сам останавливает
привод через ~1.5 с (`BOARD_SESSION_TIMEOUT_MS`). Поэтому фон приложение
убивает мотор — это by design, а не баг.

Команды: `h` home, `t` top, `+`/`-` шаг, `e` extend, `r` retract, `s` STOP,
`0`–`9` скорость, `d` переключить затухание.

---

## 4. Bluetooth: честная картина

### 4.1 Спецификация (из кода, не из догадок)

**Service** `5f6d8c20-9a1e-4b7c-8d3f-1a2b3c4d5e01`

| характеристика | UUID | права | смысл |
| --- | --- | --- | --- |
| pairing | `…5e02` | read (только в окне пары) | отдаёт 32-байтный ключ дока |
| provision | `…5e03` | write, подписанный | SSID и пароль Wi-Fi в виде `ssid\0password` |
| command | `…5e04` | write, подписанный | одна байтовая команда |
| status | `…5e05` | read + notify | JSON состояния |

**Кадр подписанной записи:**

```
nonce (8 байт, little-endian) ‖ HMAC-SHA256 (32 байта) ‖ payload
```

Подпись считается по канонической форме — длина-префиксованной, полями по
порядку `method`, `path`, `payload`, `nonce`:

```
"3:BLE" + "8:/ble/cmd" + "1:e" + "1:7"
```

Полный байт-в-байт вид: `"3:BLE8:/ble/cmd1:e1:7"`. Для HTTP-варианта вместо
payload идёт строка запроса: `"4:POST8:/api/cmd3:c=e1:7"`.

Длина-префиксы — не формальность: если бы поля склеивались разделителем,
перестановка `path` и `query` дала бы ту же подпись для другого запроса.

**Ключ** — 32 случайных байта, рождаются на доке при первом включении, живут в
NVS, наружу уходят только через окно пары (нажатие кнопки BOOT, 60 секунд).

**Nonce** — док держит маркер (high-water) и отвергает всё, что `<= маркера`,
а также всё, что опережает маркер больше чем на 1 000 000. Клиент обязан
держать свой счётчик рядом с маркером дока: маркер берётся из `GET /api/nonce`
(это не секрет).

**Статус** (notify) — тот же JSON, что отдаёт HTTP:

```json
{"dir":"s","speed":100,"dutyA":0,"dutyB":0,"level":-1,"levels":5,
 "moving":false,"slowDecay":true,"levelText":"Level: unknown","event":"ready"}
```

### 4.2 Три маршрута «управлять по Bluetooth»

**Маршрут A — ESP32 сам становится доком. Рекомендую.**

В папке `esp32_dock/` лежит прошивка: BLE GATT-сервер ровно с этими UUID и
форматом кадра + HTTP API дока + управление DRV8825. Ключ генерируется на
ESP32, окно пары открывается кнопкой BOOT.

После этого:
- мобильное приложение работает как обычно — по Wi-Fi, адрес дока указываешь
  в настройках подключения;
- по Bluetooth управляешь чем угодно, что умеет GATT-клиент: `ble_cli.py` с
  MacBook, nRF Connect с телефона, свой код.

**Маршрут B — ESP32 как BLE→HTTP мост.**

Если у тебя уже есть настоящий док с прошивкой из `drone-in-a-box`, скетч
можно превратить в мост: принять подписанный BLE-кадр и переслать его как
`POST /api/cmd` на реальный док по Wi-Fi. Логика подписи та же, отличается
только последний шаг.

**Маршрут C — дописать BLE-транспорт в само приложение.** ✅ Сделано для веба.

Приложение умеет говорить с доком по BLE напрямую. Что было нужно:

1. Интерфейс транспорта в `client` (`DockLink.kt`), чтобы `DockSession` не знал,
   по сети он говорит или по Bluetooth. ✅
2. `actual` для веб-таргета: Web Bluetooth через `@JsFun`-мост. В Kotlin/Wasm нет
   `JsPromise` (это только Kotlin/JS), поэтому мост сделан на колбэках: JavaScript
   отдаёт одну строку — `"ok:<значение>"` или `"err:<имя>: <текст>"`. ✅
3. Dead-man перенесён на BLE: чтение характеристики `status` раз в 400 мс и есть
   heartbeat. ✅
4. Android/iOS: `actual` для BLE по-прежнему нет — там нужен `BluetoothGatt` и
   CoreBluetooth соответственно.

---

## 4.3 Как это сделал коллега и что в этом не хватало

Коллега в `drone-in-a-box` уже встроил **веб-страницу дока в прошивку**:

```cmake
idf_component_register(SRCS "webserver.c" ... EMBED_FILES "index.html")
```

`index.html` (17 КБ) лежит в flash, `esp_http_server` отдаёт его на `/`, рядом
живёт JSON-API (`/api/status`, `/api/cmd`, `/api/pair`, `/api/scan`, `/api/wifi`),
и телефон открывает `http://192.168.4.1/` в браузере и рулит доком по Wi-Fi.

То есть «приложение, загруженное на ESP32» — это **не** Compose-приложение
(его wasm-бандл весит 12.7 МБ и в 4 МБ flash не влезает никак), а страница дока
из прошивки. Проверено: у коллеги `ESP32-S3` с 16 МБ flash, NimBLE и разметка
`partitions.csv` на 4 МБ приложения.

Чего в этом не хватало для управления по Bluetooth:

| чего нет | почему это важно | что сделано |
| --- | --- | --- |
| в странице нет BLE-транспорта | страница ходит в док только по HTTP | добавлен Web Bluetooth-транспорт в `index.html`: выбор дока, подпись команд, опрос статуса |
| BLE-транспорта нет и в приложении | `DockBle` — `expect class` без `actual` | реализован `actual` для `wasmJs` |
| чтение статуса по BLE не держит dead-man | `on_status_read` в `ble_link.c` не трогал сессию, и привод останавливался через 1.5 с | добавлен `session_touch(LINK_BLE)` в `on_status_read` |
| нет https | **браузер не отдаёт `navigator.bluetooth` вне «безопасного контекста»** | в прошивку добавлен HTTPS-сервер (`esp_https_server`) + локальный CA |

Последний пункт — главный. Браузер даёт Web Bluetooth только на https с
доверенным сертификатом (или на localhost). По обычному `http://192.168.4.1/`
кнопки «Connect over Bluetooth» не будет вообще: API будет `undefined`.

Отсюда два рабочих пути:

1. **Доверенный сертификат.** Док отдаёт свой CA на `/ca.crt` (по обычному http
   его можно скачать), телефон ставит этот CA в доверенные, дальше страница
   приходит по https и браузер даёт Bluetooth. Так и сделано в прошивке коллеги
   (`components/webserver`: `server.crt`, `server.key`, `ca.crt`, `esp_https_server`).
2. **Chrome на Android: «Insecure origins treated as secure».** Флаг
   `chrome://flags/#unsafely-treat-insecure-origin-as-secure`, в список origins
   добавить `http://192.168.4.1`. Страница остаётся на http, кнопка появляется.
   Способ для стенда: ни сертификатов ставить, ни HTTPS поднимать.

### Про память: почему на ESP32-D0WD-V3 HTTPS не поднимается

SSL-контекст mbedTLS занимает **41 КБ** (два буфера по `MBEDTLS_SSL_MAX_CONTENT_LEN`
плюс состояние) — это замерено на живой плате, а не взято из документации. После
Wi-Fi-точки доступа и Bluedroid-BLE на ESP32-D0WD-V3 (4 МБ) свободно около
**57 КБ**, и рукопожатие рядом с BLE-стеком не помещается. Поэтому в стенде
TLS-сервер включается только если свободно ≥ 68 КБ, а на этой плате он не
включается и печатает об этом в лог. На ESP32-S3 (512 КБ SRAM, NimBLE) места
хватает с запасом — там HTTPS и есть штатный режим.

#### Два рычага, которые стоит различать

Блокер HTTPS здесь — **память, а не место на диске**. Флешка (SD) RAM не
добавляет, поэтому «воткнул карту — и HTTPS поднялся» не сработает. Но есть
второй рычаг: в mbedTLS 3.6.6 (ESP32 core 3.3.12) публичного сеттера длины
буферов нет, а поля конфига приватные — пишется
`conf.MBEDTLS_PRIVATE(in_buf_len) = 2048;` (и `out_buf_len`) **до**
`mbedtls_ssl_setup()`. Если с 16 КБ ужать до 2–4 КБ, контекст должен упасть
примерно до 15 КБ вместо 41 КБ и влезть в 57 КБ. Проверяется тем же замером
свободной кучи, что уже печатается при старте.

Флешка же — это про **объём**: 4 МБ flash не вмещают wasm-бандл Compose-приложения
(12.7 МБ), а 4 ГБ SD — вмещают. Плюс доставка обновлённой страницы и
сертификатов на док без пересборки прошивки. Распиновка SD по VSPI ESP32:
MOSI 23, MISO 19, SCK 18, CS 5 — со скетчем не конфликтует (он занимает
27/26/25/0). Внимание: CS на GPIO5 — это strapping-пин, подтяжку модуля
убирать нельзя.


---

## 4.4 Как проверить с телефона

### Страница берёт ключ сам — одной кнопкой

Раньше ключ для BLE можно было получить только чтением характеристики
`pairing`, а она зашифрованная: на iOS это поднимает системный диалог
сопряжения, на Android — тоже лишний шаг. Теперь в странице:

* карточка **«Pair this browser»** не прячется, пока API открыт — кнопка
  **Pair** всегда на виду и берёт ключ по сети (нужен открытый BOOT, 60 с);
* `bleReadKey()` сначала берёт уже сохранённый в `localStorage` ключ и только
  потом лезет в BLE, поэтому при ключе «в кармане» системного сопряжения не
  просит вообще.

Побочный эффект: кнопка «Pair» на странице при API без подписи бессмысленна
(сеть и так открыта), но нужна для Bluetooth -- команды по BLE подписаны всегда.

### Android: обычный Chrome

Подготовка один раз:

```bash
# 1. CA, которым подписан сертификат дока (или стенда) -- его ставит телефон
cd /Users/bogdangarmash/Documents/SSS/dock-ble/esp32_dock
cp tls/ca.crt ~/Desktop/dock-ca.crt
```

На телефоне (Android, Chrome): открыть `http://<адрес дока>/ca.crt`, скачать файл,
затем **Настройки → Безопасность → Шифрование и учётные данные → Установить
сертификат → CA-сертификат** и указать скачанный файл. Chrome пользовательским CA
доверяет. После перезапуска Chrome адрес страницы считается безопасным.

Дальше:

1. Телефон в той же сети, что и док (или подключён к его точке доступа
   `drone-in-a-box`, пароль `liftmotor`).
2. Открыть `https://192.168.4.1/` (или `https://dock.local/`).
3. Нажать **Pair** (если док ещё не отдавал ключ: сначала **BOOT** на доке,
   окно пары 60 с), потом **Connect over Bluetooth**, в списке выбрать
   `dock-0b50`.
4. Жми Home / Step ± / Top / STOP — команды уходят по BLE.

Если https по какой-то причине не подходит (старая плата, не хватило памяти),
путь 2: `chrome://flags/#unsafely-treat-insecure-origin-as-secure` → добавить
`http://192.168.4.1` → перезапустить Chrome → открыть `http://192.168.4.1/`.

### iPhone: в Safari Web Bluetooth не существует

Ни Safari, ни любой другой браузер на iOS не отдаёт `navigator.bluetooth` --
все браузеры на iOS обязаны использовать WebKit, а в нём этого API нет и флага
тоже нет. Проверено: caniuse (Safari on iOS 3.2–27.2 — «Not supported»),
WHATWG implementation-status («not supported and no plan»), WebKit bug 101034.
PWA и «Add to Home Screen» не помогают -- это тот же WebKit.

Что остаётся на iPhone:

* **Bluefy** (App Store id1492822055) -- отдельный браузер со своим
  Bluetooth-стеком, страницы в нём получают настоящий Web Bluetooth. Ноль
  правок в коде. Короткий путь:
  1. **BOOT** на доке (окно пары 60 с).
  2. Телефон подключить к Wi-Fi `drone-in-a-box`, пароль `liftmotor`.
  3. В Bluefy открыть `http://192.168.4.1/`.
  4. **Pair** → **Connect over Bluetooth** → выбрать `dock-0b50`.

  Bluefy по документации требует https (Web Bluetooth живёт только в secure
  context), поэтому на `http://` карточка «Bluetooth» может не появиться --
  это видно сразу. Тогда тот же путь, но через https: на телефоне открыть
  `https://Bogdans-MacBook-Pro-2.local:8443/ca.crt` (это наше приложение,
  отдаваемое Docker-стендом), установить профиль, включить доверие в
  **Основные → Об этом устройстве → Доверие сертификатах**, и открыть в
  Bluefy `https://Bogdans-MacBook-Pro-2.local:8443/`. CA дока и CA стенда --
  один и тот же файл, так что на телефон ставится один сертификат.
* **beacio / iOSWebBLE** (App Store id6761301368) -- Safari-расширение,
  внедряющее `navigator.bluetooth` в штатный Safari. Требует iOS 26.2+
  (iOSWebBLE -- 26.0+). Сайт под стандартным API работает без правок.
* **Родственное iOS-приложение на CoreBluetooth** -- рабочий путь, сделано и
  проверено на живом телефоне. Адаптер:
  `drone-in-a-box-app/shared/src/iosMain/kotlin/com/dronebox/app/BleConnector.ios.kt`.
  Он сканирует периферии, показывает свой список выбора (на iOS нет системного
  диалога выбора BLE), подключается, берёт ключ (введённый вручную -- приоритет,
  иначе с `pairing` при открытом BOOT) и подписывает команды тем же кодом из
  `wire/`, что и браузер.

  Сборка и запуск:

  ```bash
  cd drone-in-a-box-app
  open iosApp/iosApp.xcodeproj     # схема iosApp, цель -- телефон, cmd+R
  ```

  Права: `NSBluetoothAlwaysUsageDescription`, `NSBluetoothPeripheralUsageDescription`
  и `UIBackgroundModes: bluetooth-central` -- в `iosApp/DockApp/Info.plist` и
  `iosApp/iosApp/Info.plist`.

  Подпись -- `Personal Team` (`DEVELOPMENT_TEAM = 8ZFZQDAW66`): бесплатная,
  профиль живёт **7 дней**, после этого приложение надо переустановить.
  Установка через `devicectl` сбрасывает доверие профиля, поэтому ставить и
  запускать лучше из Xcode: он доверие делает сам.

  **Как телефон находит док.** Приложение узнаёт док по имени из рекламного
  пакета, и это работает только если имя лежит именно в **первом** пакете:
  телефон сообщает о периферии, когда видит этот пакет, и iOS сохраняет то,
  что увидел в первый раз. Библиотека ESP32 кладёт имя в рекламный пакет сама
  -- пока не задать свои данные рекламы. Когда имя уехало в scan response,
  iOS видел безымянную периферию и док не находился, хотя advertising шёл
  нормально. Поэтому: **имя** -- в рекламный пакет, **UUID сервиса** -- в scan
  response (вместе они не влезают в 31 байт), а сканирование в приложении
  идёт с `AllowDuplicates`, чтобы iOS дополнял первое, неполное наблюдение.

Подробный разбор вариантов -- `ios-bluetooth-options.md` в этой папке.

### Проверка, что команды дошли

```bash
python3 esp32_dock/tools/capture_log.py --selftest   # ждать: BLE:   e -> ...
```


---

## 5. Прошивка ESP32

```bash
cd /Users/bogdangarmash/Documents/SSS/dock-ble/esp32_dock

# страница и сертификаты -- в прошивку (страница берётся из репозитория коллеги)
python3 tools/embed_web.py
python3 tools/embed_tls.py

# сертификаты (один раз): CA + ключ дока, ключ стенда на MacBook
bash tools/make_certs.sh
bash tools/make_stand_certs.sh

# собрать (проверено: esp32, esp32s3, esp32c3)
arduino-cli compile --fqbn esp32:esp32:esp32:PartitionScheme=min_spiffs \
    --build-path build/esp32classic .

# прошить
arduino-cli upload --fqbn esp32:esp32:esp32:PartitionScheme=min_spiffs \
    --build-path build/esp32classic -p /dev/cu.usbserial-0001 .

# монитор
arduino-cli monitor -p /dev/cu.usbserial-0001 --config baudrate=115200
```

Страница в прошивке — **одна на всех**: `tools/embed_web.py` берёт
`drone-in-a-box/firmware/drone_box/components/webserver/index.html` и делает из
неё `web_page.h`. Правится она там, в репозитории коллеги.

Проверка, что страница подписана так же, как ждёт док:

```bash
node esp32_dock/tools/check_ble_frame.mjs
# страница: 0100000000000000e3659a09...
# эталон  : 0100000000000000e3659a09...
# совпадают побайтно
```

> Каталог сборки держи **отдельным для каждого чипа** (`--build-path build/esp32classic`).
> Иначе артефакты разных плат смешиваются в общем кэше arduino-cli: bootloader
> от C3 попадает в сборку ESP32, и заливка падает с «not an ESP32 image».

Что поправить под себя в начале файла:

| параметр | по умолчанию | смысл |
| --- | --- | --- |
| `PIN_STEP`, `PIN_DIR`, `PIN_EN` | 27, 26, 25 | DRV8825; **EN активен по низкому уровню** |
| `STEPS_PER_STROKE` | 1600 | шагов на полный ход — замерь |
| `TRAVEL_MS` | 10000 | полный ход на 100 % — замерь секундомером |
| `LEVELS` | 5 | число уровней |
| `DOCK_AP_SSID` / `DOCK_AP_PASS` | `drone-in-a-box` / `liftmotor` | точка доступа дока |
| `STEPS_FULL` | 1600 × 16 | микрошаги — сверить с перемычкой DRV8825 |

После прошивки док поднимает точку доступа `drone-in-a-box` (адрес
`192.168.4.1`), вещает BLE под именем `dock-XXXX` и печатает ключ в консоль.

### 5.1 Что пришлось починить в самой прошивке

Пять багов, каждый найден на живой плате, а не по коду:

1. **Ключ был нулевым.** `Preferences.getString("key", hex)` возвращает `String`
   и в буфер ничего не пишет — `hex` оставался пустым, и `g_key` становился
   32 нулевыми байтами. Теперь ключ читается из `String` и печатается в консоль.
2. **Спаривание не происходило.** Без `BLESecurityCallbacks` стек Bluedroid
   отвечает на запрос центрального устройства о шифровании отказом по
   умолчанию: соединение есть, характеристики видны, а чтение зашифрованного
   `status` висит до таймаута. Собственные колбэки решают это — macOS спаривается
   без диалога, «Just Works».
3. **HTTP-сервер не отвечал по адресу точки доступа.** Arduino'овский `WebServer`
   — это сырой lwIP-сокет, он садится на netif по умолчанию, а это STA
   (не поднят). Сервер переписан на **ESP-IDF `esp_http_server`** — тот же
   сервер, что в настоящей прошивке дока.
4. **Default netif.** Точка доступа в lwIP называется `ap` (не `ap0`) и имеет
   адрес 192.168.4.1. Скетт переключает default netif и на уровне esp_netif,
   и на уровне lwIP (`netif_set_default`).
5. **Падение с assert.** `netif_find()` требует блокировки ядра TCP/IP — без
   `LOCK_TCPIP_CORE()` чип уходит в перезагрузку прямо во время старта.

### 5.2 Самотест из консоли

Пишешь в монитор `T` — док отвечает реальным HTTP-ответом своего же API:

```
SELFTEST: softAPIP=192.168.4.1 localIP=0.0.0.0
SELFTEST: ответ от 127.0.0.1:
HTTP/1.1 200 OK
Content-Type: application/json
{"dir":"s","speed":100,...,"event":"ready"}
```

Через `192.168.4.1` плата к самой себе подключиться не может — lwIP не
заворачивает локальный трафик на адрес собственной точки доступа обратно в
стек. Поэтому HTTP-путь проверяется **внешним клиентом** (телефоном).

> ⚠️ Место на диске. Сборка Arduino-ядра занимает ~7 ГБ, и на этом Mac диск был
> заполнен (891 ГБ из 926 ГБ) — сборка падала с «no space left on device».
> Если что-то падает с такой ошибкой, чисти `~/Library/Arduino15/staging`
> и `~/Library/Caches/arduino`.

---

## 6. BLE-клиент для MacBook

```bash
cd /Users/bogdangarmash/Documents/SSS/dock-ble
python3 -m pip install --user bleak

python3 ble_cli.py selftest        # проверить криптографию по векторам репозитория
python3 ble_cli.py scan            # что видно рядом
python3 ble_cli.py pair            # забрать ключ (окно пары открыто на доке)
python3 ble_cli.py status          # текущее состояние
python3 ble_cli.py watch           # живой поток статуса
python3 ble_cli.py cmd h           # команда
```

Про `nonce`: клиент хранит счётчик в `~/.config/dock_ble/state.json` и растёт
строго вверх. Если док сбросили (маркер обнулился), а клиент этого не знает —
подписи будут отвергнуты. Лечится синхронизацией:

```bash
curl http://192.168.4.1/api/nonce     # маркер дока
python3 ble_cli.py --nonce-base 12345 cmd e
```

Ключ хранится в `~/.config/dock_ble/key` с правами 600.

---

### Второй привод: шаговый двигатель NEMA 17 на IN1-IN4

У дока два привода. Подъёмник -- двухканальный исполнитель на A/B (GPIO 4 и 5,
ШИМ 20 кГц, 8 бит), как в прошивке коллеги. Шаговый двигатель NEMA 17-03 --
отдельный, на IN1-IN4 (GPIO 15, 16, 17, 18), как в примере Arduino
`Stepper motor(200, 15, 16, 17, 18)`.

Прошивка повторяет полушаговый порядок обмоток библиотеки Stepper, но шаг делает
по таймеру, а не внутри блокирующего `step()`: цикл дока должен оставаться
живым, в нём dead-man и BLE.

| Команда | Что делает |
| --- | --- |
| `v` / `V` | ход вперёд / назад, пока не придёт STOP |
| `n` / `N` | ровно один шаг вперёд / назад |
| `y` | текущее место -- ноль |
| `z` | остановить только шаговый двигатель |
| `s` | STOP: останавливает **оба** привода |

В статусе видно `stepperSteps`, `stepperMoving`, `stepperDir`.

**Про ток и момент.** NEMA 17 рассчитан на 1--1.5 А на фазу. Если в схеме
ULN2000/ULN2003 (около 0.5 А на канал), двигатель будет слабым, может
остановиться под нагрузкой и греть драйвер. Тогда нужен нормальный драйвер
(A4988 / DRV8825 / TMC2209) -- но у него другой интерфейс: STEP/DIR/EN вместо
IN1--IN4. Такой режим уже есть в стенде: `-DDOCK_DRIVER_DRV8825`.

**Про разрешение и момент.** Полушаг (400 положений на оборот) даёт плавное
движение, но момент примерно на 30 % ниже, чем у полного шага (200 положений).
Груз поднимать лучше в полном шаге.

---

## 7. Что проверено, а что нет

Проверено на живом железе (ESP32-D0WD-V3, MAC `8c:94:df:4d:0b:50`, порт
`/dev/cu.usbserial-0001`):

- прошивка залита и поднимается: HTTP-сервер, BLE-реклама `dock-0b50`, GATT-сервис
  с четырьмя характеристиками, ключ в NVS (`bfc7c81…bc92`);
- чтение зашифрованного status и запись подписанного кадра (41 байт: nonce 8 ‖
  HMAC 32 ‖ payload) — док отвечает статусом, nonce растёт;
- страница отдаётся самой платой: `SELFTEST: страница: 24535 байт, HTTP 200 OK,
  Bluetooth есть` — в HTML, который лежит в flash, есть карточка Bluetooth;
  (24 535 байт — после правки: карточка «Pair this browser» остаётся видимой,
  а ключ для BLE берётся из `localStorage` прежде зашифрованного чтения
  `pairing` — чтобы на iPhone не появлялся системный диалог сопряжения);
- HTTPS-сервер на 443 принимает соединения (`SELFTEST: порт 443 принял соединение`);
  полное рукопожатие проверить с самой платы нельзя — клиентский SSL-контекст
  занимает столько же 41 КБ и рядом с серверным не помещается;
- TLS-сервер на этой плате **не поднимается**: после Wi-Fi и Bluedroid-BLE
  свободно 57 КБ, SSL-контекст требует 41 КБ плюс рукопожатие, и порог (68 КБ)
  не пройден. На плате с запасом (S3) — поднимется;
- криптография клиента совпадает с эталоном репозитория — `ble_cli.py selftest`,
  13 проверок (10 векторов из `DockCryptoTest.kt` + логика nonce), все зелёные;
- **подпись страницы дока совпадает с эталоном побайтно**:
  `node esp32_dock/tools/check_ble_frame.mjs` строит кадр тем же кодом, что и
  страница, и сверяет с `ble_cli.py frame` (тот самый эталон, который принимает
  живая плата);
- **iPhone: управление по Bluetooth работает.** Нативное приложение собрано
  через Xcode, подписано `Personal Team`, поставлено на телефон (`iPhone 17
  Pro Max`), запущено; док найден по рекламе, ключ получен, команды уходят по
  BLE. Главное, что пришлось понять про рекламу: имя должно быть в **первом**
  рекламном пакете, иначе iOS сохраняет первое, неполное наблюдение и не
  находит док;
- Docker-стенд: `http://localhost:8080` и `https://localhost:8443` отдают
  приложение, `/ca.crt` — CA, `/api/status` через прокси — JSON mock-дока;
  MIME-типы бандла по https правильные (`application/wasm`, `application/javascript`);
- веб-таргет приложения собирается (`docker build --target build`), страница
  приложения рисуется, консоль браузера чистая;
- API дока и dead-man — на реально запущенном `tools/mock_dock.py`:
  `GET /api/status`, `GET /api/net`, `GET /api/nonce` отвечают ожидаемым JSON,
  `POST /api/cmd?c=h` уходит в homing на 13 000 мс, повторный `+` во время
  движения отклоняется («Move in progress»), а через 3 с без опроса док сам
  останавливает привод и пишет «web client stopped responding».

Не проверено:

- **сценарий с телефона целиком**: окно выбора BLE-устройства — нативный диалог
  браузера, инструментом не управляется. Это остаётся за тобой;
- **HTTPS на доке**: прошивка коллеги (ESP-IDF, `esp_https_server`) с HTTPS
  написана, но здесь не собрана — ESP-IDF на этом Mac не установлен;
- мотор: DRV8825 не подключён, пины STEP/DIR/EN = 27/26/25, EN активен по низкому
  уровню; команды до привода доходят (их видно в логе), сам привод не проверен.

---

## 8. Полезное

```bash
# команды дока по HTTP (mock или настоящий)
curl "http://localhost:8000/api/cmd?c=h"
curl "http://localhost:8000/api/cmd?c=t"
curl "http://localhost:8000/api/status"

# тесты проекта
cd ../drone-in-a-box-app
./gradlew :wire:allTests :client:jvmTest :shared:jvmTest
```
