# Huawei Stick VPN

Android-приложение (без root) для запуска USB-модемов **Huawei Stick** (например, **E3121**) по OTG через `UsbManager` и маршрутизации трафика через системный `VpnService` (TUN) поверх userspace-стека **PPP**.

## Возможности
- **USB ModeSwitch** (`UsbModeSwitcher.kt`): переключение модема из режима виртуального CD-ROM / Mass Storage в режим последовательных портов (`HuaweiNewMode` / `SCSI Eject`).
- **AT-инициализация и дозвон** (`AtModemDialer.kt`): настройка APN (`AT+CGDCONT`), проверка/ввод SIM PIN, набор `*99#`, определение оператора, уровня сигнала (`CSQ` / dBm) и режима сети (**2G / 3G / HSPA+ / LTE**).
- **Живой мониторинг радиомодуля**: при наличии второго PCUI-порта опрос `AT+CSQ` и `AT^SYSINFO` каждые 5 секунд без разрыва PPP-сессии.
- **Userspace PPP-стек** (`HdlcFramer.kt`, `PppEngine.kt`): RFC 1662 HDLC + FCS-16, LCP, PAP / CHAP-MD5, IPCP и прямой транспорт IPv4-пакетов без NAT и root.
- **Material 3 UI**: динамические цвета (`DynamicColors`), поддержка светлой/тёмной темы и edge-to-edge.
- **Локализация**: русский (если системный язык `ru`, `be` или `uk`) и английский (для всех остальных языков).
- **Целевой SDK**: `minSdk 26` (Android 8.0) → `compileSdk 37` / `targetSdk 37` (Android 17).

> **Примечание о HiLink (например, E3131 в HiLink-режиме)**: HiLink-модемы работают как USB Ethernet (`CDC-ECM` / `RNDIS`, `192.168.8.1`), а не как последовательный PPP-стик. Приложение распознаёт такой режим и сообщает об этом.

## Сборка из исходников
Требуются **JDK 17** и **Android SDK** (`platforms/android-37.0`, `build-tools/36.0.0` или `37.0.0`):

```bash
./gradlew testDebugUnitTest assembleDebug
```

Готовый APK появится в `app/build/outputs/apk/debug/app-debug.apk`.
