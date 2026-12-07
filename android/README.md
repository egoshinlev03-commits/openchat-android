# OpenChat для Android

Kotlin-клиент OpenChat, синхронизированный с обновлённым десктоп-клиентом
(`OpenChat/App.cs`) и relay-сервером `wss://openchat-server-r300.onrender.com`.
Пакет `com.opencchat.app`, `minSdk 24`, `compileSdk/targetSdk 34`, Java/Kotlin 17.

## Стадии

### Стадия 1 — сеть, модели, авторизация

- `Network.kt` — WebSocket-клиент на OkHttp: `AUTH_REGISTER`, `AUTH_LOGIN`,
  `AUTH_TOKEN` (автологин), heartbeat каждые 15 с, `watch` / `check_user` /
  `user_status`, приём и отправка `message`, `file`, `voice`, `group_create`,
  `MESSAGE_REACTION`, `delete`, `peers`.
- `Models.kt` — `Message`, `ChatData`, `LinkPreviewData`, `UserPresence`,
  `AuthResult`, `ReactionUpdate`; группы, реакции, `linkPreview`, `waveform`.
- `SecurePrefs.kt` — токен в `EncryptedSharedPreferences`.
- `LastSeen.kt` / `Moods.kt` — присутствие (`isOnline` + `lastSeenUtc`, Unix ms)
  и статус-настроения.
- `Theme.kt` — 5 схем как на ПК, акцент `#3390EC`, градиентные аватары.
- `MediaUtils.kt` — картинки до 1920 px, документы до 20 МБ.
- `LinkPreviewService.kt` — OpenGraph-превью; превью едет в том же пакете, что
  и текст (одно сообщение = один пузырь).
- `CatPattern.kt` — фон чата «кот в окне».

### Стадия 2 — список чатов, настройки, LAN

- Переработанный список чатов: 👥-бейдж групп, кольцо присутствия,
  превью последнего сообщения, счётчик непрочитанных.
- Настройки: профиль, тема, звук, сервер, выход; юзернейм после регистрации
  не меняется.
- LAN-радар: BottomSheet со списком устройств рядом
  (`LanNetwork.kt`: UDP `45678`, TCP JSON, срок жизни пира 30 с).
- Создание группы: BottomSheet с выбором контактов, рассылка `group_create`
  каждому участнику.

### Стадия 3 — экран переписки

- Пузыри с кликабельными ссылками и карточкой `LinkPreview`.
- Долгое нажатие → меню → «Реакция»: выбор эмодзи, максимум одна реакция
  на пользователя, частицы-эмодзи над списком (`Animations.emojiBurst`).
- Голосовые: `WaveformView` (полосы + прогресс), play/pause/resume через
  `MediaPlayer`, тикер обновляет прогресс, состояние переживает перепривязку
  элементов списка.
- Профиль чата/группы: BottomSheet с `TabLayout` + `ViewPager2`
  (**Медиа | Файлы | Голос | Ссылки**), миниатюры изображений, открытие
  файлов/голосовых/ссылок; открывается по аватару, имени, статусу и через
  меню «Профиль».
- Входящие/исходящие изображения показываются превью прямо в пузыре.

## Сборка

Нужны Android SDK 34 и JDK 17.

```powershell
# из папки OpenChat/android
gradle wrapper --gradle-version 8.6   # один раз, если нет gradlew
.\gradlew assembleDebug
```

Либо открыть папку `android/` в Android Studio (Gradle Sync → Run).
Готовый APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Сеть

- Интернет: `wss://openchat-server-r300.onrender.com` (старый r369 в
  настройках автоматически мигрирует на r300).
- LAN: предпочитается для обнаруженных устройств, иначе WebSocket.
  Порт UDP `45678`, TCP — динамический, лимит файла по LAN 8 МБ.

## Ограничения

- Пакет `group_create` форвардит и ставит в очередь обновлённый
  `server/server.js`; для работы между сетями требуется redeploy сервера.
- Приложение собирается и проверяется только статически: в текущем окружении
  нет Android SDK/эмулятора, поэтому финальную сборку нужно выполнить в
  Android Studio.
