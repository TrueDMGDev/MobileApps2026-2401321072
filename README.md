# Deckline

## Current scope: M0 — Foundation

Version **0.1.0**, version code **1**, package `com.truedmgdev.deckline`.
The Android app has Dashboard, Deck, Devices and Settings fragments with bottom
navigation, a Material 3 system day/night theme and an About version display.
Each screen clearly states what is unavailable. There is no device connection,
telemetry, dashboard editing, persistence, action execution or media control yet.

The Go CLI supports help, version and validation of local name/address options.
It exits after every command and never opens a network listener. There are no
accounts, credentials or test tokens in M0. No release APK or product screenshots
are published at this stage.

## Architecture

One activity hosts the Navigation Component graph and four XML/ViewBinding
fragments. The static foundation screens share a small presentation base class.
Settings uses a Hilt-injected ViewModel → `AppInfoRepository` → generated
`BuildConfig` metadata. Its state is immutable, so it needs no Flow collection,
network polling or background work. Future dynamic streams must be collected
with the view lifecycle. No Activity or View references are retained by ViewModels.

The domain `AppInfo` model has no Android dependency. Hilt uses KSP and AGP's
built-in Kotlin; there is no separate Kotlin Android plugin or kapt plugin.
Room runtime/compiler dependencies are prepared, but M0 creates no database,
entities or DAOs. These belong to M1. Transport belongs to M2.

The Go command delegates pure option validation to `internal/config`. Defaults
use `127.0.0.1:8765`. Validation accepts numeric IPv4/IPv6 addresses with a port
from 1 to 65535, rejects wildcard/multicast/broadcast addresses, and bounds names
to 1–64 characters without surrounding whitespace or control characters. A LAN
address can be explicitly checked, but this does not provision TLS, grant access
or start a service. Secure networking remains unimplemented.

## Build and run

Keep AGP **9.4.1**, the checked-in Gradle **9.6.0** wrapper, minSdk **24**, and
compile/target SDK **37**. Install Android platform `platforms;android-37.0` and
build tools `36.0.0` in your existing SDK. The checked-in daemon criteria select
**Java 25** even when a different launcher JVM is supplied. Go uses **1.27.4**.
Configure SDK/JDK locations locally; do not put machine paths in version control.

From the repository root, with `JAVA_HOME` and the Android SDK configured:

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug ktlintCheck assembleDebugAndroidTest
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`. Run the `app`
configuration from Android Studio, or install this APK on an emulator/device.
Run Espresso with a connected API 24+ emulator/device:

```sh
./gradlew connectedDebugAndroidTest
```

Go commands, from `agent/` with the Go executable on `PATH`:

```sh
go run ./cmd/decklined --help
go run ./cmd/decklined --version
go run ./cmd/decklined --check-config
go run ./cmd/decklined --check-config --name "My PC" --listen '[::1]:8765'
go test ./...
go vet ./...
gofmt -l .
```

On SteamOS without C development headers, use `CGO_ENABLED=0 go test -cover ./...`
and `CGO_ENABLED=0 go vet ./...`. Race testing requires CGO and working C headers;
CI runs `go test -race -coverprofile=coverage.out ./...` on Ubuntu. Do not change
SteamOS system files to satisfy this optional local check.

## Verification and remaining test plan

Unit tests check packaged build metadata and repository-provided ViewModel state.
Espresso covers all four destinations, Back navigation, activity recreation,
version rendering and light/dark rendering. Go table tests cover CLI modes,
invalid arguments, safe defaults, name bounds and address validation.

`.github/workflows/ci.yml` runs Android build/unit/lint/ktlint, compiles the
Espresso APK, and runs Go formatting, race tests, coverage, vet and CLI build.
It retains reports and debug APKs as workflow artifacts. CI execution is only
confirmed after an actual GitHub run; writing the workflow does not prove it passes.

Later verification plan (not implemented in M0): add CI emulator jobs for API 24
and the current target, CRUD/persistence tests with M1, and auth/transport tests
with M2. By M4, measure Android logic coverage (course target at least 15%),
publish the measured report, add CI emulator execution, and perform accessibility,
landscape, large-font, real-device and profiler checks. Ktlint and Go formatting
checks are already active. `./gradlew ktlintFormat` applies Kotlin formatting.

Manual M0 review:

1. Launch Deckline and visit Dashboard → Deck → Devices → Settings.
2. Confirm clear foundation-only messages and version `0.1.0 (1)` in Settings.
3. Recreate/rotate the activity; confirm the selected destination survives.
4. Press Back from a secondary destination; confirm return to Dashboard.
5. Change the system light/dark theme, rotate, and increase font size. Check text,
   scrolling, labels and system-bar/cutout insets.
6. Run the Go commands above. An invalid address such as `0.0.0.0:8765` must fail;
   a valid config check must say no listener started.

Local planning documents remain excluded by `.git/info/exclude`. Local SDK paths,
signing keys, environment files, agent secrets and build artifacts remain ignored.
The project keeps its GPL-3.0 license. No commits or pushes are automated.
