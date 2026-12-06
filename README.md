# HappyClaw Android

Round 2: native Android state, authentication, navigation, and appearance for self-hosted HappyClaw. Sign in with a password and optional 2FA, pair by QR code/deep link, or choose **体验全功能 Demo（无需服务器）** to browse offline fixtures. The five tabs are real navigation destinations; chat, workspace, agent, and automation views remain lightweight previews this round.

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
| `:app` | Application-owned `AppStore`, service/socket boundaries, account-scoped disk snapshots, ViewModel, adaptive navigation shell, password/2FA/pairing login, DataStore appearance settings, and Keystore credentials |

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

The Android credential store encrypts the complete credential record using an AES-256-GCM key in Android Keystore, with a new IV per write and authenticated record metadata. Backups are disabled. Diagnostic callers record method/path/status/duration metadata; credentials, headers, and message bodies are never logged. Invalid ciphertext, missing/invalidated keys, short records, wrong preference types, and malformed JSON discard the record and return no credentials. An invalidated key is removed so a subsequent login can create a fresh key. AppContainer supplies pooled HTTP transport; authenticated disk state is scoped by server and username rather than using a shared HTTP disk cache.

### Transport adaptation

OkHttp supplies HTTP pooling and RFC 6455 ping/pong handling. Its 20-second ping interval also defines the missed-pong watchdog; Swift uses a separate eight-second pong deadline. Tests exercise an actual peer that never responds to pings. Android connectivity/lifecycle monitoring plugs into `NetworkMonitor` and `forceReconnect()` in a later feature round.

## App state, shell, and appearance

`AppContainer` owns one `AppStore`; `AppViewModel` exposes its StateFlows and commands to screens. Each identity has a cancellable coroutine lifetime. Retiring an identity closes the transport and cancels pending writers before the next identity starts. Late login/restore/refresh results cannot resurrect an account after logout or overwrite Demo fixtures.

Startup restores encrypted credentials, paints account-scoped workspace/session/agent/automation snapshots, then revalidates `/api/auth/me`. Offline and 503 failures retain credentials; a cached shell stays browsable with a reconnect banner. HTTP 401s and WebSocket 401 handshakes clear the session and return to login. Logout revokes the captured server session when reachable and clears local credentials/snapshots. Demo creates neither HTTP nor WebSocket clients, exposes ported fixtures, and leaves saved real-server credentials intact on exit.

The shell uses Navigation Compose with five tab graphs: 对话、工作区、智能体、自动化、平台. Each tab retains its navigation state. Phones use a bottom bar; widths of at least 600 dp use a NavigationRail. Platform contains working account and appearance destinations. Selecting a workspace session opens the chat tab. Agents and automations load lazily; bootstrap fetches only workspaces/sessions and starts WebSocket immediately.

Login supports normalized server addresses, username/password, 2FA/recovery codes, Chinese errors, and theme preview. Passwords and verification codes are excluded from saved instance state. `happyclaw://pair?server=<encoded-http(s)-url>&code=<one-time-code>` works at cold launch and through `onNewIntent`. Both external links and scans show the full destination server for explicit confirmation before redemption. Google ML Kit's `play-services-code-scanner:16.1.0` supplies QR scanning without a CAMERA permission; it requires Google Play services and its downloadable scanner module. See the [Google code scanner setup](https://developers.google.com/ml-kit/vision/barcode-scanning/code-scanner).

Appearance applies live and persists through DataStore: all seven palettes, system/light/dark modes, independent day/night palettes, six brand accent choices, four Android font families, five text scales, code wrapping, and code font size. Native Android font fallbacks replace Apple's SF fonts. Brand accents remain separate from reading-palette primary colors, matching the Apple design tokens. The preview demonstrates text, bubbles, and code; a full Markdown/table/diff renderer belongs to the chat feature round.

## Tests and deliberate exclusions

The required verification command passes **132 tests**: **33 app**, **89 kit**, **8 domain**, and **2 design**, with zero failures/skips. App tests cover login, 2FA retry/cancellation, invalid URL rejection, restore and transient/503/401 behavior, cached offline restore, identity mismatch, HTTP/WS expiration, Demo's zero-transport path, logout, late-response isolation, pairing confirmation, session selection, appearance persistence, corrupt credential recovery, and account-scoped snapshot persistence. Tests adapt Swift's restore/keychain and late-response cases using a fake service; kit HTTP/WS tests use MockWebServer, including a rejected 401 handshake.

Deliberately excluded: full chat/stream-to-screen reduction and editing workflows, passkeys (TODO plus `PasskeyProvider` interface), server bookmarks, cloud sync, biometric app lock, push notifications, speech, and other feature screens. Apple-specific iCloud/APNs integrations are not exposed as Android settings. Connectivity/lifecycle-driven reconnect remains a later integration; transport keep-alive, watchdog, and backoff work in the kit layer.

Known validation limits: no live HappyClaw server was contacted. Keystore hardware, DataStore process restart, QR scanner interaction, and adaptive UI have compiled and have JVM seam coverage where practical, but device smoke testing was blocked by `INSTALL_FAILED_USER_RESTRICTED` when installing the debug APK on the connected phone. No device UI or successful scanner run is claimed.
