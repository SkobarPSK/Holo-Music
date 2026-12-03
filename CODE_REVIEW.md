# Holo Music — обзор кода (read-only)

Дата: 2026-11-02. Версия: **1.0.6** (`versionCode 28`).  
Пакет: `com.github.skobarpsk.holomusic`.  
Код не изменялся в рамках этого обзора. Ссылки в формате `файл:строка`.

## Что уже закрыто (относительно предыдущих review)

- `compileSdk` / `targetSdk` 33 — `READ_MEDIA_AUDIO` компилируется.
- Gradle Wrapper (`gradlew`, `gradle/wrapper/`) на месте.
- try-with-resources заменён на явный `try/finally` (minSdk 16).
- `MediaButtonReceiver`: `android:exported="false"`, проверка `getRepeatCount()`, раздельные PLAY/PAUSE.
- `PlayerService`: `foregroundServiceType="mediaPlayback"`, permission `FOREGROUND_SERVICE_*`.
- `POST_NOTIFICATIONS` объявлен.
- Кэш библиотеки учитывает `filter_signature` (excluded extensions + min duration) — смена фильтров инвалидирует кэш без ручного «Пересканировать».
- Shuffle / repeat хранятся в `SortPrefs` и восстанавливаются после kill процесса.
- Избранное: пункт в контекстном меню `SongActions`.
- `lastRestoredPositionMs` сбрасывается при ошибке/skip — позиция не «протекает» на следующий трек.
- `SongActions`: защита от `path == null`, bitrate через `double` (нет div-by-zero).
- `PlaylistTrackPickerActivity` применяет `filterByFolders`.
- `PlaylistDetailActivity`: батч `getSongsByIds` + авто-чистка missing id из `PlaylistStore`.
- Стартовый раздел: если default скрыт — открывается первый видимый.
- `Mp3TagIO.read`: лимит `MAX_TAG_BYTES`.
- `NowPlayingActivity.refreshUi`: сброс UI при `currentSong == null`.
- `DrawerContainer`: guard на `drawerWidth <= 0`.
- `MediaScanner.getAllSongs`: `SecurityException` ловится.
- `SafStorageHelper`: `primary` → `/storage/emulated/0`.
- `addToQueueEnd` при пустой очереди только наполняет очередь, не стартует play.
- Мёртвый `getSongsForArtist(artistId)` удалён.
- Имя пакета приведено к задуманному: `com.github.skobarpsk.holomusic` (раньше ошибочно `skobsrpsk`).

## 1. Оставшиеся замечания по сборке / политикам

- **`MANAGE_EXTERNAL_STORAGE` объявлен безусловно** (`AndroidManifest.xml`). Для Google Play это по-прежнему проблематично (нужна декларация use-case). Для F-Droid / self-signed сборок допустимо. Имеет смысл ограничить `maxSdk` или вынести в product flavor.
- **`package=` в манифесте отсутствует** (только `namespace` в Gradle) — это нормально для AGP 7+; дублирования больше нет.
- **Deprecated `MediaStore.Audio.Media.DATA`** ещё используется. На target 33 работает, но при дальнейшем росте targetSdk понадобится миграция на `ContentUris` / `openFileDescriptor`.

## 2. Логика / UX (некритично)

- **`SettingsEqualizerActivity`**: на каждой смене трека (`onTrackChanged`) полосы/пресеты пересобираются (`bandContainer.removeAllViews()` + inflate заново) — дёргано, теряется фокус. Лучше обновлять значения существующих SeekBar без пересоздания view.
- **`primaryArtistName`** режет по запятой/разделителям («Tyler, The Creator» → «Tyler»). Осознанный компромисс для чистого списка артистов — не баг.
- **`Mp3TagIO` rename**: `renameTo` не сохраняет mtime/права исходного файла; сжатые/зашифрованные фреймы v2.4 переносятся «как есть».
- **Пустые состояния / «deny + don’t ask again»** для разрешений по-прежнему можно улучшить (не везде есть явный empty-state и deep-link в настройки приложения).

## 3. Надёжность (низкий приоритет)

- **`PlaylistStore`**: авто-чистка missing id выполняется при открытии детали плейлиста. Если пользователь никогда не открывает плейлист, «мёртвые» id остаются до этого момента — приемлемо.
- **`QueuePersist`**: пустые path-строки пропускаются; индекс корректируется. Крайние случаи проверены ранее — ок.
- Параллельный restore очереди и media-button на очень холодном старте теоретически всё ещё может «потерять» одно нажатие, пока restore не завершится (есть проверки `restoreInProgress` — риск ниже, чем раньше).

## 4. Рекомендации на будущее

- Product flavors: `play` без `MANAGE_EXTERNAL_STORAGE`, `fdroid`/debug — с ним.
- EQ: не пересоздавать band views, только `setProgress`.
- При targetSdk 34+: `foregroundServiceType` уже есть; проверить notification permission UX.
- Заменить deprecated `getColor()` / `DATA` по мере поднятия min/target.

## 5. Что не проверено

Локального Android SDK / android.jar в среде review нет — реальную компиляцию и lint не запускали. Выводы по API основаны на уровнях SDK и чтении исходников. После переименования пакета `skobsrpsk` → `skobarpsk` затронуты только Java/Gradle/Manifest; resources (`res/`) не менялись.

---

**Итог:** для 1.0.6 критические и большинство средних дефектов закрыты. Оставшееся — политики магазина (`MANAGE_EXTERNAL_STORAGE`), polish EQ и постепенная миграция deprecated MediaStore API.

## Исправление 2026-11-11: seek «чужой» позиции на новом треке

- **Симптом:** после restore очереди (kill процесса / пауза давно) тап по любому другому треку в библиотеке мог стартовать не с начала, а с `lastRestoredPositionMs` предыдущего трека.
- **Причина:** `playQueue()` чистил `QueuePersist` и static-очередь, но instance-поле `lastRestoredPositionMs` сбрасывалось только в `playAtIndex` / next / error — не в `ACTION_START_QUEUE`.
- **Фикс:** в `onStartCommand` для `ACTION_START_QUEUE` и в `playNext` (пустая очередь) принудительно `lastRestoredPositionMs = 0` (и сброс `pendingPlayAfterRestore`). Resume после restore по кнопке Play по-прежнему использует сохранённую позицию.
