# Deckline

## Идея

Deckline е Android приложение за персонализируеми панели за Linux компютри.
Текущият етап **M1 (0.2.0, versionCode 1)** реализира локалната организация на
устройства, табла и widgets. Връзката с Linux агента, реалните показатели,
командите и управлението на музика остават за следващите етапи.

## Как работи

Приложението работи офлайн. Потребителят записва име, адрес и порт на компютър,
създава табла и добавя widgets за показатели, действия и мултимедия. Room пази
устройствата, таблата, конфигурациите и подредбата. DataStore пази избраното
работно пространство, темата и fullscreen настройката. Dashboard показва всички
widgets, а Deck показва действията от същото табло. Редакторът позволява промяна
на заглавие, вид, представяне, икона, цвят и размер според категорията.
Преместването става с достъпни бутони. Изтриването изисква потвърждение.
Записано устройство не означава свързано устройство: M1 не прави мрежови заявки
и не показва измислени стойности. Мултимедийните и командните контроли са
неактивни. Записаните данни се запазват след затваряне на приложението.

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
- Widget renderer е отделен от storage и от бъдещия transport. Metric widgets
  поддържат осем вида показатели и numeric/bar/gauge/graph представяне, но M1
  рисува само празни presentation tracks и състояние Unavailable. Няма пробни данни.
- Settings предлага System/Light/Dark и immersive fullscreen (по подразбиране
  включен). Activity управлява системните ленти с WindowInsetsControllerCompat,
  transient swipe behavior, safe cutout/IME insets и нормален edge-to-edge режим.
  Портретът използва bottom navigation, landscape — navigation rail и адаптивна решетка.
- Размерът на widget е compact (`span=1`) или full width (`span=2`, през всички
  колони). Deck е филтриран изглед на същите action widgets; няма втори набор данни.

## Потребителски поток

1. Devices → Add device: въведете име, hostname/IP и порт. Адресът се проверява
   синтактично, без DNS, discovery или опит за свързване. Записът става активен.
2. Dashboard → Dashboards → Add dashboard. Създайте едно или повече табла за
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

Go CLI остава от M0 и не отваря listener. От `agent/`:

```sh
go run ./cmd/decklined --help
go run ./cmd/decklined --version
go run ./cmd/decklined --check-config
CGO_ENABLED=0 go test ./...
CGO_ENABLED=0 go vet ./...
gofmt -l .
```

SteamOS няма C headers за локален `go test -race`. Не променяйте системните
файлове заради това; race проверката е запазена в Ubuntu CI. `./gradlew ktlintFormat`
форматира Kotlin файловете.

## Тестови акаунти

Няма акаунти, пароли или токени в M1. Въведени устройства са само локални профили.
Не са реализирани pairing, TLS provisioning или authentication. Базата не съдържа
полета за тайни. Локалните config/secrets, SDK paths и signing keys остават ignored.
UI тестовете създават записи с уникални тестови имена и почистват собствените си
записи; не изчистват цялото потребителско workspace.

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
