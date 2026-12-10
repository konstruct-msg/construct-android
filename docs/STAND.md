# Стенд Android↔iOS

Как прогнать живой обмен между эмулятором Android и симуляторами iOS на одной машине (macOS).
Юнит-тесты не заменяют стенд: два дефекта варианта B (2026-09-28) нашёл только он.

## Что нужно

- Android SDK с эмулятором и AVD (проверено на `Medium_Phone_API_36.1`):
  `~/Library/Android/sdk/emulator/emulator -list-avds`.
- Для iOS-стороны — `construct-ios` рядом (локально `~/Code/construct-messenger`) и его стенд: `docs/TWO_SIM_STAND.md`,
  `scripts/two_sims.sh` в том репозитории.
- Обе стороны ходят в production-сервер; отдельного тестового сервера нет.

## Android

Быстрая проверка одной стороны без iOS — `scripts/verify.sh --device` (или `--boot`): установит
поверх данных, запустит и прочитает logcat. Ниже — ручные шаги для живого обмена.

```bash
ADB=~/Library/Android/sdk/platform-tools/adb

# эмулятор (оставить работать в отдельном терминале)
~/Library/Android/sdk/emulator/emulator -avd Medium_Phone_API_36.1 -no-snapshot-save -no-boot-anim

# дождаться загрузки
until [ "$($ADB shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 3; done

# установить поверх (-r сохраняет данные — так проверяется обновление)
./gradlew :app:assembleDebug && $ADB install -r app/build/outputs/apk/debug/app-debug.apk

# запустить и читать лог
$ADB logcat -c
$ADB shell monkey -p com.construct.messenger -c android.intent.category.LAUNCHER 1
$ADB logcat -d | grep -E 'MessageProcessor|CfeTimerBridge|MessagingRuntime|SessionManager|SendMessage'
```

Нажатия без рук: `$ADB shell uiautomator dump /sdcard/ui.xml`, найти `bounds` нужного узла,
`$ADB shell input tap X Y`; текст — `$ADB shell input text '...'`.

## Входящий Android share — отдельный UID и настоящий grant

Только тестовое устройство. Нужны разблокированный аккаунт/готовый store; сам тест PIN не
отключает. Оба APK должны быть подписаны сертификатом уже установленного приложения:
обычный debug key не обновит release. Не удалять приложение ради подписи. На эмуляторе
достаточно стандартных debug APK. `connectedAndroidTest` на живом телефоне не применять:
Gradle может удалить приложение после теста; устанавливать и запускать явно.

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
$ADB install -r app/build/outputs/apk/debug/app-debug.apk
$ADB install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$ADB shell am instrument -w -r \
  -e class com.construct.messenger.share.IncomingShareFilesInstrumentedTest \
  com.construct.messenger.test/androidx.test.runner.AndroidJUnitRunner
# Opt-in: создаёт self-chat при необходимости и оставляет canary сообщения на сервере.
$ADB shell am instrument -w -r -e shareStand true \
  -e class com.construct.messenger.share.IncomingShareFlowInstrumentedTest \
  com.construct.messenger.test/androidx.test.runner.AndroidJUnitRunner
```

Fixture Activity/provider работают под другим UID test APK, реально выдают/отзывают read grant.
Первый класс проверяет actual byte cap, seek, own-provider rejection и cleanup. Второй ждёт
picker, отзывает grants, проверяет отсутствие отправки, подтверждает обычной кнопкой composer;
затем ждёт две строки, скачивает и открывает три blob, проверяет PDF байтами и декодирование
фото/видео, проверяет удаление snapshots. Тест не выбирает чужой чат. У `am instrument` смотреть
`OK (...)`/failure details, не один shell exit code. Это **не Android↔iOS stand**.
Смерть процесса, rotation, PIN и исходные browser/gallery/Files проверять дополнительно;
полная матрица — vault TODO 304. Simple `am start` с чужим URI без grant этого не заменяет.

## Камера из чата — настоящие JPEG и MP4

На эмуляторе с фронтальной или задней камерой запустить `ChatCameraInstrumentedTest` теми же
командами сборки и установки двух APK, что выше. Аккаунт не нужен: тест читает JPEG и MP4 с аудио
из приватных URI и проверяет, что после закрытия камеры незаконченная запись не осталась на диске.

На Redmi: открыть обычный чат → «+» → «Камера». После получения доступа к камере снять фото;
после получения доступа к микрофону записать и остановить обычное видео. Оба должны быть
видны в черновике, не в ленте; удалить один или добавить подпись и нажать «Отправить» для
другого. Проверить кадр/звук у получателя. Выйти из камеры во время записи: в черновике и
в системной галерее нового файла не должно быть.

## Поворот во время записи видеосообщения

На `emulator-5554` запустить `VideoNoteRotationInstrumentedTest` из собранного test APK.
Аккаунт не нужен. Тест открывает обычный экран записи, просит WindowManager повернуть дисплей,
проверяет один читаемый MP4 с видео и звуком и ждёт поворота после выхода из записи.
На телефоне дополнительно проверить отмену и паузу: ориентация сохраняется до закрытия
экрана записи, а после закрытия снова подчиняется настройкам телефона.

## Локальный адрес чата после импорта истории (#262)

Пока UI импорта не подключён, `LocalChatAddressTest` проверяет на настоящем хранилище,
что лента открывает чат с локальным UUID. `LocalChatAddressInstrumentedTest` ловит
создание и замену чата после начала наблюдения на эмуляторе. Тесты отправки, приёма и
SENDER_SYNC проверяют запись под тем же ID.

На ветке стенда с core `0.96.0+69b90d5859cc` `HistoryFlowAInstrumentedTest` прогоняет через
JNI тестовый phase-3 CTHF без вложений: короткие чтения, отпечаток из QR, запись в открытый
SQLCipher, повтор после открытия базы, отказ при ошибочном отпечатке или лишних байтах после
конца потока. Запуск — через `am instrument` на `emulator-5554`, без логина и сети. Это проверка
Android-стороны, не экспортированный iOS-файл и не сквозной стенд.

### Живой Flow A — только отдельный профиль и opt-in APK

На iOS взять расходный аккаунт с одним текстом от/к отдельному тестовому собеседнику и без
локальных вложений (файл phase 3 без `MEDIA_BLOB`). iOS показывает QR Flow A, Android принимает.
Приватный файл QR передаётся между участниками вне логов и аргументов команд. Стендовый тест
вызывает обычный `AuthRepository.linkDevice`, держит отпечаток конкретной привязки в памяти и
после связывания ждёт CTHF, запечатанный на это устройство. В релизном или обычном debug APK
этого тестового входа нет; пользовательский импорт из интерфейса не добавлен.

```bash
ADB=~/Library/Android/sdk/platform-tools/adb
U=10  # отдельный свежий пользователь эмулятора; не user 0
P=com.construct.messenger.historys1
C=com.construct.messenger.history.HistoryFlowALiveStandTest
./gradlew -PHISTORY_FLOW_A_STAND=true :app:assembleDebug :app:assembleDebugAndroidTest
$ADB -s emulator-5554 install -r --user "$U" app/build/outputs/apk/debug/app-debug.apk
$ADB -s emulator-5554 install -r -t --user "$U" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$ADB -s emulator-5554 shell am start-user -w "$U"
$ADB -s emulator-5554 shell am switch-user "$U"
$ADB -s emulator-5554 shell "run-as $P --user $U mkdir -p files/history-flow-a-stand"
$ADB -s emulator-5554 shell -T "run-as $P --user $U sh -c 'umask 077; cat > files/history-flow-a-stand/offer'" < "$QR_FILE"
$ADB -s emulator-5554 shell am instrument --user "$U" -w -r -e historyFlowA true \
  -e peerId "$TEST_PEER_UUID" -e marker "$TEST_MARKER" \
  -e class "$C#linkFromAppleAndImportIntoTheRunningAndroidApp" "$P.test/androidx.test.runner.AndroidJUnitRunner"
# После "Flow A linked" второй оператор экспортирует на это Android-устройство. Во втором терминале:
$ADB -s emulator-5554 shell -T "run-as $P --user $U sh -c 'umask 077; cat > files/history-flow-a-stand/source.part && mv files/history-flow-a-stand/source.part files/history-flow-a-stand/snapshot.cthf'" < "$CTHF_FILE"
```

`TEST_MARKER` — одна оговорённая строка без пробелов для командной строки. Тест сверяет её и
UUID тестового контакта после чтения ленты, повторяет импорт и сверяет хеш исходного файла.
Проверка после перезапуска не требует QR или повторного импорта:

```bash
$ADB -s emulator-5554 shell am force-stop --user "$U" "$P"
$ADB -s emulator-5554 shell am instrument --user "$U" -w -r -e historyFlowA true \
  -e accountId "$LINKED_TEST_ACCOUNT_UUID" -e peerId "$TEST_PEER_UUID" -e marker "$TEST_MARKER" \
  -e class "$C#reopenTheImportedChatAfterRestart" "$P.test/androidx.test.runner.AndroidJUnitRunner"
```

`-e sendReply true` к проверке после перезапуска добавлять только по договорённости: это
реальная отправка отдельному тестовому собеседнику. После неё на iOS проверить получение,
на Android запустить ту же проверку с `-e expectReply true` вместо `sendReply`.

На Redmi Note 8 Pro (`begonia`) по отдельному согласию владельца разрешён тот же стендовый
пакет рядом с основным приложением. В каждой команде использовать серийный номер Redmi вместо
`emulator-5554`, текущего пользователя телефона вместо `U` (не создавать и не переключать
профиль) и `-e redmiStand true` для теста. Проверить имя APK и `targetPackage` test APK до
установки. На MIUI запуск Activity из `am instrument` может зависнуть до появления окна.
После старта теста открыть **стендовое** приложение обычным лаунчером или командой:

```bash
$ADB -s "$SERIAL" shell am start -W --user "$U" -a android.intent.action.MAIN \
  -c android.intent.category.LAUNCHER -n "$P/com.construct.messenger.MainActivity"
```

При отказе установки или заблокированном экране остановиться: не менять настройки и не трогать
основной `com.construct.messenger`. Для физического устройства заново связать
его и экспортировать файл именно на его ключи. Если в новом файле уже есть синхронизированный
ответ Android, указать проверенное число сообщений через `-e expectedMessages N` — не
принимать частичный импорт как полный.

Превью, поиск, вызовы и пользовательский выбор файла требуют отдельных проверок.

## Сценарии, которые стоит прогонять после изменений в сессиях

| Сценарий | Ожидаемое |
|---|---|
| Установка поверх старой версии | сессии восстановились, сброса нет |
| Обычный обмен в обе стороны | по одному пузырю, квитанции доходят |
| Получатель удалил чат, автор пишет | получатель шлёт DECRYPTION_ERROR → автор выводит состояние и переотправляет → чат вернулся |
| Ручной сброс + перезапуск, затем отправка | новое состояние открывается сразу, без ошибки |
| Второе устройство того же аккаунта (A2 в плане) | копия исходящего появляется по одному разу |

В логе не должно быть `not acted on` по действиям, которые план считает исполненными, и
повторяющихся DECRYPTION_ERROR по одному сообщению.
