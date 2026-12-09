# ESP32 Navigation Display

A DIY navigation display project pairing a Waveshare ESP32-S3-Touch-LCD-1.28 with an Android companion app. The app will fetch routes, track location and heading, and send compact route-rendering data over BLE; the ESP32 acts as a wireless renderer.

## Workspace layout

- `firmware/` — PlatformIO ESP32-S3 firmware
- `android-app/` — Android Kotlin/Compose companion app
- `docs/BLE_PROTOCOL.md` — BLE GATT and route-payload contract
- C:\Users\KEN\Documents\esp32-nav-project\android-app\app\build\outputs\apk\debug\app-debug.apk

## Build milestones

1. **Static screen test** — Bring up the display and render a static navigation screen.
2. **BLE test with nRF Connect** — Validate the BLE service and route payload manually.
3. **Android companion app** — Add routing, live location/heading, and BLE transmission.
4. **Power & polish** — Optimize power use and finish the enclosure and user experience.
