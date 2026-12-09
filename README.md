# drone-in-a-box-app

Two projects in one repository, with separate toolchains:

| folder | what it is | how to build |
| --- | --- | --- |
| `kmp/` | the dock remote control: Compose Multiplatform for Android, iOS, desktop and web | `cd kmp && ./gradlew ...` |
| `esp-idf/` | the dock firmware (ESP-IDF, ESP32-S3), the Arduino dock stand and the docs | `cd esp-idf/firmware/drone_box && idf.py build` |

`kmp/` is a self-contained Gradle project: open that folder in Android Studio.
`esp-idf/` has no Gradle in it. The wire format is shared, and
`esp-idf/tools/check-wire-format.sh` checks that both sides agree.
