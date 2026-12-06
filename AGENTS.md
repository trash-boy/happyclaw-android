# HappyClaw Android — Agent Instructions

Native Android client for self-hosted [HappyClaw](https://github.com/riba2534/happyclaw) instances.
Goal: **feature parity with the Apple client** in `../happyclaw-apple` (Swift/SwiftUI), which itself mirrors HappyClaw Web.

## Reference sources (read-only — never modify)
- `../happyclaw-apple` — the Apple client. Port behavior, models, endpoints, state logic and tests from here.
  - `ARCHITECTURE.md`, `Packages/HappyClawCore/Sources/HappyClawCore/FeatureRegistry.swift` (feature map)
  - `Packages/HappyClawKit` → networking, models, WebSocket, stream reducer, session ordering
  - `Packages/HappyClawFeatures` → AppStore state + screens
  - `Packages/HappyClawDesignSystem` → color tokens / palettes
- `../happyclaw` — the server (TypeScript). It is the source of truth for API/WS payload shapes when the Swift client is ambiguous.

## Tech stack (fixed)
- Kotlin 2.x, Gradle Kotlin DSL + version catalog (`gradle/libs.versions.toml`), Gradle wrapper committed.
- AGP 8.x, compileSdk/targetSdk 35, minSdk 28, JDK 17.
- Jetpack Compose + Material 3 (dynamic color off by default; use HappyClaw palettes), Navigation Compose.
- Coroutines + Flow, ViewModel; manual DI (an `AppContainer`), no Hilt.
- OkHttp (HTTP + WebSocket), kotlinx.serialization (`ignoreUnknownKeys = true`, lenient defaults).
- DataStore for preferences; Android Keystore-backed encryption (or EncryptedSharedPreferences) for the bearer token / credentials.
- Tests: JUnit4 + kotlinx-coroutines-test + OkHttp MockWebServer for the data layer.

## Module layout (mirror the Apple 4-layer DAG)
```
:core:kit        pure Kotlin/JVM — API client, WS client, models, StreamTurnReducer, SessionOrdering  (no Android deps)
:core:domain     pure Kotlin/JVM — FeatureRegistry, Fixtures (Demo data), AppearancePreferences model
:core:design     Android library — palettes/tokens (all 7 themes + accents), Compose theme, shared components
:app             Android app — AppStore/ViewModels, navigation shell, feature screens, secure storage
```
Dependency rule: `kit` ← `domain` ← `design`/`app`. `kit` and `domain` must not depend on Android.

## Protocol essentials (verify against Swift + server)
- Login sends header `X-HappyClaw-Client` exactly like the Swift client (value `ios` today — upstream server has no native-client handling yet, so mirror Swift). Keep the value in ONE constant `NATIVE_CLIENT_HEADER_VALUE` with a comment; document this in README.
- Authenticated HTTP and `/ws` use `Authorization: Bearer <token>`.
- Support 2FA flow, server URL normalization (same rules as Swift), WS keep-alive + pong watchdog + reconnect with backoff.
- Demo mode (`--demo` equivalent: a button on login) must work fully offline using ported fixtures.

## Coding rules
- Prefer porting logic faithfully over inventing. Keep Chinese UI strings as in the Apple app (put them in `strings.xml`).
- No secrets, no hard-coded server URLs. Never log tokens.
- Every non-trivial pure-logic port (`StreamTurnReducer`, `SessionOrdering`, URL normalization, model decoding) gets unit tests, porting the Swift test cases where they exist.
- Before finishing any task run: `./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test` and make it pass. Do not mark work done with failing builds/tests; report honestly what is unfinished.
- Keep commits out of your work — the reviewer commits.
- Never run adb or touch connected devices/emulators; local Gradle + JVM tests only.
