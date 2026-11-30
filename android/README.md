# OpenChat Android

Native **Kotlin + Gradle** Android client for OpenChat. Connects to the same **WebSocket relay** (`server/server.js`, `OpenChat/WebSocketNetwork.cs`) with the same JSON protocol.

## Server URL
Default `wss://openchat-server-r300.onrender.com`, editable in **Settings**. (`wss://://onrender.com` is invalid and is sanitized.)

## Protocol
`register`, `message`, `file`, `voice`, `delete`, `peers`, `registered`, `from`, `forwardedFrom/forwardedFromChat`, `replyTo*`. `@username`, personal relay. `org.json`, **OkHttp** WebSocket. Voice recorded via `MediaRecorder`, played via `MediaPlayer`. Files base64.

## Build
CI: `.github/workflows/build-apk.yml` → `gradle assembleDebug` → **`actions/upload-artifact@v4`** `app-debug.apk`.
Local: Android SDK + JDK17, `cd android && gradle assembleDebug` (add Gradle wrapper or use installed `gradle`).

## UI
Telegram-dark; onboarding `@username`; add friend by `@username`; chat list; messages; send text + file + voice; server URL setting.
