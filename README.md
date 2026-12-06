# HappyClaw Android

Round 1: the native Android foundation and data layer for self-hosted HappyClaw. The app currently shows a themed placeholder with an offline **体验演示模式** button. Feature screens and a login form belong to later rounds.

## Build

Use JDK 17 and Android SDK 35. Set `ANDROID_HOME` or configure `sdk.dir` in your untracked `local.properties`.

```sh
./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test
```

The wrapper pins Gradle **8.11.1**, generated using the system `gradle wrapper` task, with AGP **8.9.1** and Kotlin **2.1.10**. The app ID is `io.happyclaw.android`; minSdk is 28 and compileSdk/targetSdk are 35. Dependency versions live in `gradle/libs.versions.toml`.

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

## Modules

| Module | Main files and responsibilities |
| --- | --- |
| `:core:kit` | `Models.kt`, `PlatformModels.kt`, `WorkflowModels.kt`, `Serialization.kt`; `HappyClawApiClient.kt`, `HappyClawApiPlatform.kt`; `HappyClawWebSocketClient.kt`, `SocketEvents.kt`; `StreamModels.kt`, `StreamTurnReducer.kt`, `SessionOrdering.kt`; pairing, diagnostics, and platform interfaces |
| `:core:domain` | `FeatureRegistry.kt`, `WebFeatureDescriptor.kt`, `HappyClawFixtures.kt`, `AppearanceEnums.kt`, `AppearancePreferences.kt` |
| `:core:design` | `HappyClawTheme.kt`: all seven palettes in both modes, every semantic color token, Material 3 ColorSchemes, spacing metrics, and six brand-accent choices |
| `:app` | `MainActivity.kt`, `AppContainer.kt`, `KeystoreCredentialStore.kt`, manifest and Chinese string resources |

`kit` and `domain` are JVM modules with no Android dependencies. Dependencies flow from `kit` to `domain`, then to `design`/`app`. The app uses manual DI, ViewModel/Flow, Navigation Compose, and DataStore; dynamic color is disabled.

## Ported behavior

The reference is `../happyclaw-apple`, with server payloads checked in `../happyclaw` where needed. Reference repositories are read-only.

- All 45 public types from `Models.swift` and `PlatformModels.swift`, plus stream, workflow, hydration, pairing, and diagnostic types. Decoding ignores unknown keys and supports SQLite boolean integers, JSON-string or array attachments, session `latest_message` fallbacks, legacy platform aliases, and unknown memory kinds.
- Every public method from `HappyClawAPIClient.swift` and `HappyClawAPIClient+Platform.swift`: authentication/2FA/logout, workspace/session CRUD and pins, messages and original attachments, multipart files, traces, follow-up actions, hydration, model selection/options, agents, automations, work items, memory, skills, MCP, plugins, channels, usage, and monitor. QR pairing redemption and server capability probing are also available. Kotlin platform extensions are imported from `io.happyclaw.kit`.
- Server URL normalization follows Swift's AppStore: trim whitespace and trailing slashes, preserve explicit HTTP(S), default local/IP/IPv6/non-443-port addresses to HTTP and public hostnames to HTTPS. Reverse-proxy prefixes and exactly-once path encoding are preserved.
- Identical in-flight GETs share a cancellable coroutine transport. Short-TTL reads and ETags have a 64-entry bound; writes invalidate the corresponding domain. Cache generations prevent older requests from repopulating invalidated data. Changing credentials clears memory/ETag caches. GETs retry once for transient transport errors; message sends retry with the same `clientMessageId`. Other writes do not retry.
- WebSocket events are exposed as a Flow. One collection owns the connection; replacing it or calling `disconnect()` cancels the old transport/backoff. Reconnect delays are 1/2/4/8/16 seconds, reset by received frames. `afterSeq` resumes events; runtime JIDs, snapshots, questions, traces, follow-up transitions, and message deletion match Swift. `forceReconnect()` skips backoff only for a connected transport and is throttled to two seconds.
- StreamTurnReducer preserves main-agent thinking/tool/task/commentary state, ignores nested subagent output, rehydrates snapshots idempotently, and resolves historical traces. SessionOrdering puts pins first, then activity, then deterministic IDs.
- The complete Swift feature registry and demo fixtures are available offline. Appearance preferences preserve legacy serif settings, independent light/dark schemes, and code font bounds. Brand halo accents are exposed independently from the theme's primary color.

### Authentication compatibility

Login, 2FA, and pairing send **`X-HappyClaw-Client: ios`**. This deliberately mirrors Swift: stock upstream currently has no native-client handling. The marker lives in exactly one Kotlin constant, `NATIVE_CLIENT_HEADER_VALUE`; change it only when the server contract changes.

Authenticated HTTP and `/ws` use **`Authorization: Bearer <token>`**. For stock servers without a bearer response, the Swift-compatible `cookie:` credential fallback handles both session-cookie names, cleared alternate cookies, and comma-joined Set-Cookie headers. There is no ambient cookie jar or token query parameter.

The Android credential store encrypts the complete credential record using an AES-256-GCM key in Android Keystore, with a new IV per write and authenticated record metadata. Backups are disabled. Diagnostic callers record method/path/status/duration metadata; credentials, headers, and message bodies are never logged. AppContainer supplies pooled HTTP transport and a 120 MiB HTTP disk cache.

### Transport adaptation

OkHttp supplies HTTP pooling and RFC 6455 ping/pong handling. Its 20-second ping interval also defines the missed-pong watchdog; Swift uses a separate eight-second pong deadline. Tests exercise an actual peer that never responds to pings. Android connectivity/lifecycle monitoring plugs into `NetworkMonitor` and `forceReconnect()` in a later feature round.

## Tests and deliberate exclusions

The final verification runs **98 tests**: **88 kit**, **8 domain**, and **2 design**. Cases are ported/adapted from Swift's API, WebSocket, PlatformModels, StreamSteps, SessionOrdering, FeatureRegistry, and color-token tests, with regression coverage for invalidation races and malformed responses. HTTP/WS integration tests use MockWebServer; the watchdog test uses a local RFC 6455 peer. The design tests retain Swift's WCAG text-contrast thresholds across all fourteen palettes.

Deliberately excluded: LiveE2ETests, Apple Keychain/NWPathMonitor implementations, on-device/Doubao/server audio transcription integrations, Passkey implementation, APNs, iCloud/cloud sync, SwiftUI components, and feature screens. `CredentialStore`, `NetworkMonitor`, `SpeechRecognizer`, and `PasskeyProvider` define Android integration points. Workflow payload models from the Apple Passkey/push source are included because chat messages depend on them.

Known validation limits: Android Keystore, persistence, and the placeholder UI have compiled successfully but have not been exercised on a device/emulator. No live HappyClaw server was contacted. Full interactive demo workflows will be wired when the corresponding feature screens are implemented; this round exposes fixtures through the offline placeholder.
