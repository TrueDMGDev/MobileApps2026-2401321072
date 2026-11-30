# Deckline

## Идея

Deckline е Android приложение за персонализируеми панели за Linux компютри.
Текущият етап **M3.4 (0.7.0, versionCode 8)** добавя native media/audio контроли
върху локално разрешените действия
и Android action widgets върху secure onboarding и M3.2 remote connectivity,
като запазва QR сдвояването с краткоживеещ
еднократен enrollment secret, отделни client credentials, множество устройства
и проверени direct endpoints. Запазени са ръчната TLS връзка и реалните
CPU/RAM/GPU/VRAM/мрежови показатели от M2. Локалното редактиране
остава достъпно офлайн. Action widgets изпълняват само конкретни локално разрешени action IDs.
Media widgets вече поддържат Now Playing, playback, volume, mute, microphone и
избор на input/output. Необходими са отделни локални client permissions;
сдвояването не ги предоставя автоматично. [Настройка и ограничения](agent/MEDIA.md).

## Как работи

Приложението работи офлайн. Потребителят записва име, адрес и порт на компютър,
създава табла и добавя widgets за показатели, действия и мултимедия. Room пази
устройствата, таблата, конфигурациите и подредбата. DataStore пази избраното
работно пространство, темата и fullscreen настройката. Dashboard показва всички
widgets, а Deck показва action и media widgets от същото табло. Редакторът позволява промяна
на заглавие, вид, представяне, икона, цвят и размер според категорията.
Преместването става с достъпни бутони. Изтриването изисква потвърждение.
Записано устройство не означава сдвоено или свързано устройство. Devices → Connection
предлага Pair/Re-pair, Connect, Disconnect, Unpair и информация за агента. Pair първо
показва сертификата и SHA-256 fingerprint. Проверете го независимо в локалния терминал
на компютъра; чак след изрично потвърждение се отваря маскираното поле за token.
Android 17 изисква local network permission за direct LAN връзка. Public relay може да се
използва без него; permission не се заобикаля за локални адреси. Отказът запазва
офлайн редактирането; при траен отказ Connection предлага app settings.

## Архитектура

- Kotlin, XML Views, Material 3, Fragments и Navigation Component.
- MVVM: `WorkspaceViewModel` управлява избора и операциите, `EditorViewModel`
  пази незаписаната форма чрез `SavedStateHandle`. Fragments събират Flow само
  докато view lifecycle е STARTED. ViewModels не пазят View/Activity references.
- Hilt + KSP с вградения Kotlin на AGP; без допълнителен Kotlin Android plugin.
- Room schema 3: Device → Dashboard → Widget + Endpoint + RelayEndpoint, UUID ключове, индекси и каскадно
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
  и primary endpoint при legacy записите. Новите v3 записи пазят relay admission и точните relay metadata шифровано; запазени са
  v1 и v2 четенето с оригиналния AAD. v2 записите добавят удостоверен
  header с remote agent ID и SHA-256 trust digest; списъкът разрешени endpoints
  е шифрован. Старите v1 записи остават четими с оригиналния AAD. Room migration
  1 → 2 запазва всички UUID, табла, widgets и config JSON; token не влиза в Room/DataStore.
  Изтриване, локален Unpair или редакция на primary адрес/порт изтрива credentials.
  Допълнителни endpoints се проверяват отделно без промяна на локалния UUID.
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

1. Devices → Add device → Scan QR code: сканирайте частния QR от `decklined pair`,
   прегледайте name/agent ID и потвърдете. CameraX + offline ZXing не ползват
   Play Services и не записват/изпращат camera frames. Camera и LAN permissions
   се искат само в контекст; ръчната конфигурация остава алтернатива.
   Configure manually приема име, hostname/IP и порт без автоматична връзка.
   Ръчният Pair запазва независимата fingerprint проверка и token въвеждане.
2. Dashboard → More → Dashboards → Add dashboard. Създайте едно или повече табла за
   текущото устройство. Оттам можете да ги избирате, преименувате и подреждате.
3. Add widget → изберете Metric, Action или Media и настройте свойствата.
   При Action изберете Choose authorized action от свързания агент след локален grant.
   Запазва се stable action ID; label/icon/accent/size се редактират локално.
4. Edit layout включва бутони Edit/Delete/Move up/Move down. Done връща нормалния
   преглед. Dashboard показва всички категории, Deck — само действията.
5. Избирайте устройство и табло директно от бутоните над решетката. Изборът се
   запазва поотделно за всяко устройство. Смяната отменя старата foreground връзка,
   възстановява последното табло и свързва само избрания paired компютър.
   Неизбраните устройства са „Not currently monitored“, а не предполагаемо online.
   След изтриване се избира налично табло/устройство или празно състояние.
6. Settings → Immersive fullscreen и Theme. Системните ленти могат временно да се
   покажат с edge swipe; приложението не е kiosk и не блокира Android Back.
7. Затворете и отворете приложението отново: записаните данни, подредба и настройки
   трябва да останат. Незавършена форма се пази при нормална activity recreation;
   Cancel/Back умишлено я затваря без запис.

## M3.2: self-hosted relay

`relay/` съдържа самостоятелен Go broker с versioned WSS protocol 1 и локална operator
регистрация/revocation. Agent и Android отварят outbound WSS; през bounded binary stream
се изпълнява оригиналният pinned agent TLS handshake, HTTPS и telemetry WSS. Broker не
дешифрира application traffic. Relay admission и agent registration са отделни от
операционния token; няма публична administration или произволно IP/port forwarding.

Agent `relay configure` приема private bundle и само свой конфигуриран API listener.
`pair` генерира compact relay QR v2; `--direct-only` запазва JSON v1. Android показва
agent и relay identity преди потвърждение. За съществуващ профил се изисква изрично
re-pair потвърждение и същият agent ID; local UUID, dashboards и widgets се запазват.
Старият client credential може да бъде отнет с `clients revoke` след успешна замяна.

Devices → Connection preference избира Automatic / Direct only / Relay only. Automatic
пробва до два verified LAN endpoints с кратки timeouts, после verified relay. Certificate,
agent-ID, authentication и API failures прекратяват fallback. Активният път LAN/Relay
се показва отделно от HTTPS/WSS. Foreground network changes преоценяват връзката с debounce
и ограничение срещу oscillation; Disconnect остава в сила до изричен Connect.
Room migration 2→3 не пренаписва съществуващи encrypted records. Допълнителни relay
endpoints се добавят/проверяват с QR и могат да се премахнат независимо.

[Relay инструкции](relay/README.md), [protocol и threat model](relay/PROTOCOL.md),
[ръчни LXC/NPM стъпки](relay/packaging/MANUAL-LXC.md). Използвайте собствен HTTPS
relay origin. Public authenticated WSS и genuine mobile-data acceptance не следват от локалните
TLS fixture тестове и изискват отделна проверка. Няма автоматична инсталация или промени
по DNS, VPN, firewall, router, Proxmox или NPM. M3.3 действията използват същия pinned TLS канал; media остава за M3.4.

## M3.1: сдвояване, endpoints и граници

`decklined pair` работи само при стартиран
агент и показва QR в частен интерактивен терминал. Кодът изтича след 120 s,
използва се еднократно и може да бъде отменен с Ctrl+C. Всеки, който получи активния
QR, може да опита да го използва. Не записвайте QR/secret/token в screenshot, лог,
Git или chat. Android първо проверява certificate digest от QR, валидност и SAN,
преди да изпрати enrollment secret. Pairing успех се показва след Keystore запис
и authenticated info със същия agent ID. При изгубен отговор/неуспешен secure запис
проверете локално `clients list`, revoke orphan client и генерирайте нов QR.

Дублираща се проверена agent identity изисква изрично потвърждение за замяна на
credential към съществуващия local profile; таблата/widgets се запазват. Името не
е идентичност. Local UUID, remote agent ID, TLS certificate, client ID, endpoint
и token са отделни понятия, описани в [agent/API.md](agent/API.md).

Devices → Connection endpoints позволява проверка на допълнителен host/port/label,
избор на preferred endpoint и премахване на secondary endpoint. Сертификатът трябва
да покрива адреса. Изпращането на credential се пази от exact certificate pin;
непознат сертификат/agent ID или authentication failure прекратява fallback.
Пробват се само verified endpoints от шифрования allow-list. Активният адрес се
показва в Devices. Agent `--also-listen` позволява допълнителни конкретни адреси;
`configure` при спрян агент запазва stable ID и сменя certificate SAN/trust, което
изисква изрично re-pairing. Няма wildcard default. За relay/WAN transport вижте секцията M3.2 по-горе.

Local Unpair премахва Android credential/trust, но пази таблата/widgets; Delete
изтрива и локалния workspace. Нито едното не отнема credential на агента. Legacy
shared token се отнема отделно с `revoke-token` след миграция на всички legacy клиенти.

Новата roadmap последователност е M3.2 Relay, M3.3 Actions, M3.4 Media, M3.5 Focus
Mode/installation, M4 final release. Нито една от тези функции не е реализирана в M3.1.

## Стъпки за стартиране

Запазени toolchains: AGP **9.4.1**, Gradle wrapper **9.6.0**, minSdk **24**,
compile/target SDK **37**, SDK platform `platforms;android-37.0`, build tools
`36.0.0`, daemon JVM **25**, Go **1.27.4**. Конфигурирайте SDK и `JAVA_HOME`
локално; машинни пътища не се записват в Git.

```sh
./gradlew assembleDebug testDebugUnitTest logicCoverage lintDebug ktlintCheck assembleDebugAndroidTest
ANDROID_SERIAL=EMULATOR_SERIAL ./gradlew connectedDebugAndroidTest
```

Използвайте Android Studio JDK. Gradle-managed instrumentation се изпълнява **само на emulator**
с изричен `ANDROID_SERIAL`. На личния телефон се ползват `adb -s SERIAL install -r` и direct
`am instrument -e class …` само за одитирани, изолирани тестове. Никога uninstall, `pm clear`,
изтриване на production Keystore alias или подмяна на production preferences/databases.
Property `android.injected.androidTest.leaveApksInstalledAfterRun=true` остава като допълнителна
защита и не е разрешение за physical Gradle cleanup. Проверявайте version, workspace и hashes
на шифрованите credentials преди/след update. Screenshot helper ползва PixelCopy само за
Deckline window; не снимайте secure pairing/QR/camera екрани или целия физически дисплей.
Offline UI CRUD сценарият се изпълнява на emulator, защото променя selection preferences.
Отключете тестовото устройство.
Първото влизане във fullscreen може да покаже стандартен Android tutorial.
UI тестовете разпознават само този конкретен tutorial и не затварят произволни
permission dialogs. Те не променят глобалните настройки на телефона.

Unit coverage: `app/build/reports/jacoco/logicCoverage/html/index.html` и XML в
същата директория. Измерваният scope включва domain, всички data класове и
ViewModels в ui/, ui/settings/ и ui/devices/. UI rendering и генерираните Room/Hilt
класове са извън този JVM report. Room поведението
се проверява отделно с instrumented tests. Точните резултати от конкретния run се
предават в review report, а не се приемат за доказани само от наличието на тестове.

CI изпълнява Android build/unit/coverage/lint/ktlint, компилира UI тестовете и
изпълнява Go format/race/coverage/vet/build поотделно за agent и relay. CI emulator execution остава за M4.
Не се твърди успешен remote CI run без наблюдаван резултат.

Go агентът и точният локален provisioning/startup workflow са описани в
[agent/README.md](agent/README.md), а versioned nullable API contract — в
[agent/API.md](agent/API.md). Agent работи като обикновен потребител, по подразбиране
само на loopback; LAN адресът трябва да бъде избран и разрешен изрично.

SteamOS няма C headers за локален `go test -race`. Не променяйте системните
файлове заради това; race проверката е запазена в Ubuntu CI. `./gradlew ktlintFormat`
форматира Kotlin файловете.

## Тестови акаунти

Няма акаунти или cloud service. Новите клиенти получават отделен token чрез
еднократния QR enrollment. `clients list` показва public client ID/name/time,
а `clients revoke CLIENT_ID` отнема само този credential и неговите WSS streams.
Старият M2 token от init/rotate-token остава legacy shared access и е тайна. Не го поставяйте в URL, command arguments, Git, screenshot или chat.
Приложението не съхранява raw token в базата и изключва credentials от backup/transfer.
Pairing dialog използва FLAG_SECURE и не запазва token полето при recreation.
UI тестовете създават собствени записи и ги почистват. Opt-in LanAcceptanceTest
и M31AcceptanceTest оставят ясно означени acceptance табла и изискват човешко
сдвояване. M31AcceptanceTest е изключен от unattended runs с HumanAcceptance
annotation; отделният emulator enrollment fixture прехвърля secret само в паметта
през временен ADB socket, а не през shell arguments или файлове.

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


### M3.2.1 secure onboarding

Recommended agent commands: `decklined setup`, `config show/get/set/validate`,
`relay connect/disconnect/reconnect/status`, and `doctor`. Local setup works offline.
A relay administrator issues a short-lived single-use invitation; the agent redeems
it over verified HTTPS, with independently protected lost-response recovery. No
account, SSH access, credential-bundle transfer or manual JSON editing is needed by
the agent user. Existing identity, paired clients and local dashboards are preserved.

See the [complete CLI and onboarding guide](agent/ONBOARDING.md),
[invitation security model](relay/PROTOCOL.md#operator-invitations-and-recovery), and
[manual existing-relay upgrade](relay/packaging/UPGRADE.md). Public authenticated
relay connectivity and genuine mobile-data pairing remain separate acceptance gates.
No public deployment is performed by development commands.

## M3.3: programmable action widgets

Agent 0.6.0 advertises `actions.v1`. Local CLI definitions and exact per-client grants
are required; telemetry access alone never permits execution. Supports local argv
commands, GIO applications/URLs, session-dependent system actions and X11 shortcuts
(Wayland shortcuts are unavailable). Sensitive power actions start disabled and
require server-bound confirmation. Android preserves stable widget IDs and reports
execution/unknown/offline states without automatic retries or transport replay.
Room remains schema 3; identities, credentials and preferences are retained.
Android 0.6.0 keeps monitoring with agent 0.5.1 and labels actions unsupported.

See [action CLI, permission model, limits and manual upgrade](agent/ACTIONS.md)
and [API contracts](agent/API.md#m33-actions-capability-agent-060).
Controlled acceptance uses temporary marker scripts and isolated relay fixtures;
no action was executed on the owner's desktop and no public relay was upgraded.

## M3.4 media/audio

Decklined 0.7.0 използва MPRIS през session D-Bus и `/usr/bin/pactl` JSON
(PulseAudio/PipeWire). Не изпълнява shell за media/audio. Volume е 0–100%, mute е
отделна изрична операция; промяна на slider не unmute-ва микрофона. Настройките
на widgets остават в Room schema 3 без destructive migration. Android 0.7.0
разпознава липсващите media/audio capabilities на agent 0.6.0. Relay 0.5.1 остава
непроменен и не интерпретира команди. Контролирани fixtures се използват за тестове;
реални playback/audio операции и public media acceptance изискват owner review.
Потребителят потвърди реално изпълнение на script през M3.3; това потвърждение не
се представя като доказателство за други непроверени сценарии.
