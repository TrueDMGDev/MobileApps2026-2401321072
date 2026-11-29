# Deckline

## Идея

Deckline е Android приложение за персонализируеми панели за Linux компютри.
Текущият етап **M2 (0.3.0, versionCode 3)** добавя защитена ръчна връзка с
Linux агента и реални CPU/RAM/GPU/VRAM/мрежови показатели. Локалното редактиране
остава достъпно офлайн. Командите и управлението на мултимедия остават неактивни.

## Как работи

Приложението работи офлайн. Потребителят записва име, адрес и порт на компютър,
създава табла и добавя widgets за показатели, действия и мултимедия. Room пази
устройствата, таблата, конфигурациите и подредбата. DataStore пази избраното
работно пространство, темата и fullscreen настройката. Dashboard показва всички
widgets, а Deck показва действията от същото табло. Редакторът позволява промяна
на заглавие, вид, представяне, икона, цвят и размер според категорията.
Преместването става с достъпни бутони. Изтриването изисква потвърждение.
Записано устройство не означава сдвоено или свързано устройство. Devices → Connection
предлага Pair/Re-pair, Connect, Disconnect, Unpair и информация за агента. Pair първо
показва сертификата и SHA-256 fingerprint. Проверете го независимо в локалния терминал
на компютъра; чак след изрично потвърждение се отваря маскираното поле за token.
Android 17 изисква local network permission при опит за връзка. Отказът запазва
офлайн редактирането; при траен отказ Connection предлага app settings.

## Архитектура

- Kotlin, XML Views, Material 3, Fragments и Navigation Component.
- MVVM: `WorkspaceViewModel` управлява избора и операциите, `EditorViewModel`
  пази незаписаната форма чрез `SavedStateHandle`. Fragments събират Flow само
  докато view lifecycle е STARTED. ViewModels не пазят View/Activity references.
- Hilt + KSP с вградения Kotlin на AGP; без допълнителен Kotlin Android plugin.
- Room schema 1: Device → Dashboard → Widget, UUID ключове, индекси и каскадно
  изтриване. Операциите за подредба са транзакционни. Няма destructive fallback.
  Експортираната схема е в `app/schemas/`.
- Entities са отделени от domain моделите. Repository валидира входа, пази
  конфигурациите като versioned JSON и предоставя последователни Flow snapshots.
  Няма достъп до базата на main thread. Неизвестни конфигурации се показват като
  неподдържани и могат да бъдат изтрити.
- Отделен ConnectionRepository управлява една връзка към избраното устройство,
  чрез OkHttp 4.12.0 / Retrofit 3.0.0, Hilt, coroutines и StateFlow. WSS е предпочитан;
  HTTPS polling се използва само при недостъпен streaming endpoint. Колекцията спира
  във фонов режим. При смяна на устройство старите заявки се отменят и history се нулира.
- Certificate pin е конкретният проверен leaf сертификат за конкретния HTTPS endpoint.
  Проверява се hostname/IP SAN; redirects и cleartext са изключени. Няма trust-all,
  глобален hostname bypass или HTTP logging interceptor.
- Token, сертификат и stable agent ID са в versioned AES-256-GCM записи в
  noBackupFilesDir, с Android Keystore key и уникален nonce. AAD свързва device UUID
  и endpoint. Room остава schema 1 без промяна или destructive migration; token не е
  в Room/DataStore. Изтриване, Unpair или редакция на адрес/порт изтрива credentials.
- Metric widgets показват реални numeric/bar/gauge/graph стойности с единици.
  History е ограничена до 120 snapshots, с прекъсване при липси и интервали над 2.5 s.
  След около 5 s без свеж sample стойностите са явно stale/unavailable; няма измислени
  нули. Проценти имат диапазон 0–100; температурата има визуална скала 0–110 °C
  (не хардуерен лимит); network gauge/graph използва адаптивна скала в B/s.
  BAR няма fill за throughput без фиксиран максимум. GPU ID се спазва, без скрит fallback.
  Value-only RecyclerView payload updates избягват пълно преизграждане на картите.
- Settings предлага System/Light/Dark и immersive fullscreen (по подразбиране
  включен). Activity управлява системните ленти с WindowInsetsControllerCompat,
  transient swipe behavior, safe cutout/IME insets и нормален edge-to-edge режим.
  Портретът използва bottom navigation, landscape — navigation rail и адаптивна решетка.
- Размерът на widget е compact (`span=1`) или full width (`span=2`, през всички
  колони). Deck е филтриран изглед на същите action widgets; няма втори набор данни.

## Потребителски поток

1. Devices → Add device: въведете име, hostname/IP и порт. Адресът се проверява
   синтактично, без DNS, discovery или опит за свързване. Записът става активен.
2. Dashboard → More → Dashboards → Add dashboard. Създайте едно или повече табла за
   текущото устройство. Оттам можете да ги избирате, преименувате и подреждате.
3. Add widget → изберете Metric, Action или Media и настройте свойствата.
   Action reference е ID от бъдещата allowlist на агента, не shell команда.
4. Edit layout включва бутони Edit/Delete/Move up/Move down. Done връща нормалния
   преглед. Dashboard показва всички категории, Deck — само действията.
5. Избирайте устройство и табло директно от бутоните над решетката. Изборът се
   запазва. След изтриване се избира налично табло/устройство или празно състояние.
6. Settings → Immersive fullscreen и Theme. Системните ленти могат временно да се
   покажат с edge swipe; приложението не е kiosk и не блокира Android Back.
7. Затворете и отворете приложението отново: записаните данни, подредба и настройки
   трябва да останат. Незавършена форма се пази при нормална activity recreation;
   Cancel/Back умишлено я затваря без запис.

## Стъпки за стартиране

Запазени toolchains: AGP **9.4.1**, Gradle wrapper **9.6.0**, minSdk **24**,
compile/target SDK **37**, SDK platform `platforms;android-37.0`, build tools
`36.0.0`, daemon JVM **25**, Go **1.27.4**. Конфигурирайте SDK и `JAVA_HOME`
локално; машинни пътища не се записват в Git.

```sh
./gradlew assembleDebug testDebugUnitTest logicCoverage lintDebug ktlintCheck assembleDebugAndroidTest
./gradlew connectedDebugAndroidTest
```

Използвайте Android Studio JDK. При повече от едно свързано устройство задайте
`ANDROID_SERIAL` за избрания emulator/device. Отключете тестовото устройство.
Първото влизане във fullscreen може да покаже стандартен Android tutorial.
UI тестовете разпознават само този конкретен tutorial и не затварят произволни
permission dialogs. Те не променят глобалните настройки на телефона.

Unit coverage: `app/build/reports/jacoco/logicCoverage/html/index.html` и XML в
същата директория. Измерваният scope включва domain, data repositories/codecs и
ViewModels; изключва UI rendering и генерираните Room/Hilt класове. Room поведението
се проверява отделно с instrumented tests. Точните резултати от конкретния run се
предават в review report, а не се приемат за доказани само от наличието на тестове.

CI изпълнява Android build/unit/coverage/lint/ktlint, компилира UI тестовете и
изпълнява Go format/race/coverage/vet/build. CI emulator execution остава за M4.
Не се твърди успешен remote CI run без наблюдаван резултат.

Go агентът и точният локален provisioning/startup workflow са описани в
[agent/README.md](agent/README.md), а versioned nullable API contract — в
[agent/API.md](agent/API.md). Agent работи като обикновен потребител, по подразбиране
само на loopback; LAN адресът трябва да бъде избран и разрешен изрично.

SteamOS няма C headers за локален `go test -race`. Не променяйте системните
файлове заради това; race проверката е запазена в Ubuntu CI. `./gradlew ktlintFormat`
форматира Kotlin файловете.

## Тестови акаунти

Няма акаунти или cloud service. Token се създава локално от decklined init/rotate-token
и е тайна. Не го поставяйте в URL, command arguments, Git, screenshot или chat.
Приложението не съхранява raw token в базата и изключва credentials от backup/transfer.
Pairing dialog използва FLAG_SECURE и не запазва token полето при recreation.
UI тестовете създават собствени записи и ги почистват; opt-in LanAcceptanceTest
оставя ясно означени acceptance табла за човешки преглед и изисква ръчно сдвояване.

## Скрийншотове

Тестовите screenshots и review artifacts се пазят извън repository и се предоставят
с review report. Публични screenshots за предаване ще се добавят след човешки
преглед. Няма измислени screenshots или live показания.

## APK

Debug APK: `app/build/outputs/apk/debug/app-debug.apk` след `assembleDebug`.
В момента няма публикуван signed release APK. Release signing и окончателният
`apk/app-release.apk` остават за M4 и изискват човешки преглед.

Проектът е GPL-3.0. Използвана е AI помощ (Codex) за разработката и тестовете;
студентът преглежда, разбира и управлява всички реални Git промени. Локалните
planning документи остават excluded. Няма автоматично staging, commits, branch
промени, push или merge.
