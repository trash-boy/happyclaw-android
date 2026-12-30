# HappyClaw Android

Round 12 adds a capability-gated credential vault, native bearer sessions, device pairing, session hydration, and server version diagnostics. Earlier rounds completed the native Platform tab alongside the four core workflows: streaming chat, workspace sessions and files, agent profiles, scheduled automations/work items, and platform management. Sign in with a password and optional 2FA, pair by QR code/deep link, or choose **体验全功能 Demo（无需服务器）** for offline streaming and local mutations.

## Build

Use JDK 17 and Android SDK 35. Set `ANDROID_HOME` or configure `sdk.dir` in your untracked `local.properties`.

```sh
./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test lintDebug
```

The wrapper pins Gradle **8.11.1**, generated using the system `gradle wrapper` task, with AGP **8.9.1** and Kotlin **2.1.10**. The app ID is `io.happyclaw.android`; minSdk is 28 and compileSdk/targetSdk are 35. Dependency versions live in `gradle/libs.versions.toml`.

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

### Jituo car updates

`-Pjituo=true` alone builds a local car variant with version code 2 and no update service. Startup checks and **检查更新** require a valid HTTPS manifest URL. Phone builds omit the package-install permission and ignore the Jituo properties.

Run the release preflight with the same properties as the release build. It checks the car flag, HTTPS URL without credentials, and an explicit code above 2. Also compare the code against the last published release, which the offline task cannot inspect.

```sh
./gradlew :app:validateJituoRelease :app:assembleRelease -Pjituo=true \
  -PjituoUpdateUrl="$MANIFEST_URL" -PjituoVersionCode="$VERSION_CODE" -PjituoVersionName="$VERSION_NAME"
```

Sign the APK with the same signing certificates as the installed app. Publish the final signed APK (at most 200 MiB) over HTTPS before publishing the manifest. Set `versionCode` (integer) and `versionName` (string) to the APK values, `apkUrl` to its HTTPS URL, `sha256` to the 64 hexadecimal digits from `shasum -a 256` on the signed file, and `notes` to the release text. The client checks the file digest, package name, strictly newer version code and complete current signer set before requesting permission to install.

#### Testing Jituo updates on a device

The Android device runner defaults to `-Pjituo=true`, which exercises the unconfigured car build. To exercise downloads and permission denial, supply the runner with a device-reachable HTTPS test manifest and the version code of the **installed** test build. For example, for an installed build at version 3 and a candidate at version 4, set

```sh
export STUDIO_ANDROID_CAR_GRADLE_ARGS="-Pjituo=true -PjituoVersionCode=3 -PjituoUpdateUrl=${MANIFEST_URL:?Set the HTTPS test manifest URL}"
```

The manifest and candidate APK must both specify version 4. Sign the candidate with the same key as the runner's debug APK. With installation from this source disabled, accept the update, then return from Settings without granting permission. Check that the three recovery actions appear and no browser opens. Choose **重新授权**, grant permission and confirm the installer opens without another download.

### Optional live E2E regression

`LiveE2ETest` ports the read coverage of Apple's `LiveE2ETests.swift`. JUnit skips the whole class when any of `HAPPYCLAW_E2E_URL`, `HAPPYCLAW_E2E_USERNAME`, or `HAPPYCLAW_E2E_PASSWORD` is missing/blank, keeping ordinary builds offline. Export the username/password securely in your shell, then run:

```sh
HAPPYCLAW_E2E_URL=https://your-host/happyclaw ./gradlew :core:kit:test --tests '*LiveE2ETest*' -i
```

The URL may include a reverse-proxy path prefix. Login supports bearer responses and cookie-only `__Host-happyclaw_session` responses for both HTTP and WebSocket authentication. For an account with 2FA, also export `HAPPYCLAW_E2E_2FA` with a current TOTP/recovery code. Gradle explicitly forwards these variables (plus `HAPPYCLAW_E2E_ALLOW_WRITES`) to the test JVM and disables up-to-date/build-cache reuse whenever the URL variable is present.

The suite requires an existing workspace/session and model option. It reads auth status/me, workspaces/sessions, messages/cursor pagination, available historical turn traces, follow-ups, context/files, model options/selection, memory listing/search, profiles, automations/available runs, work items, skills, MCP, plugins, channels, usage and monitor. WebSocket must receive `Connected` within 15 seconds; an initial `active_run_snapshot` is observed when available, then the connection is closed. Context usage may be unavailable on idle sessions, as in Swift. Output contains only endpoint names, counts and HTTP status codes; failure reports omit server bodies and transport error details.

This port performs no server mutations beyond authentication, including when `HAPPYCLAW_E2E_ALLOW_WRITES=1`: it never sends chat, creates resources, changes model selection or logs out/revokes the session. Swift's resource CRUD, negative-password probe and chat/follow-up write scenarios are excluded from this read-only regression.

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
- WebSocket events are exposed as a Flow. One collection owns the connection; replacing it or calling `disconnect()` cancels the old transport/backoff. Reconnect delays are 1/2/4/8/16 seconds, reset by received frames. `afterSeq` resumes events; runtime JIDs, snapshots, questions, traces, follow-up transitions, and message deletion match Swift. `forceReconnect()` cancels an in-flight handshake or an established connection and retries immediately, throttled to once every two seconds. During backoff it does nothing. Use `redialNow()` to wake a sleeping retry. The app calls `reconnect()` to choose between interrupting the current socket and waking backoff in one step, so it never cancels the handshake it just started.
- StreamTurnReducer preserves main-agent thinking/tool/task/commentary state, ignores nested subagent output, rehydrates snapshots idempotently, and resolves historical traces. SessionOrdering puts pins first, then activity, then deterministic IDs.
- The complete Swift feature registry and demo fixtures are available offline. Appearance preferences preserve legacy serif settings, independent light/dark schemes, and code font bounds. Brand halo accents are exposed independently from the theme's primary color.

### Authentication compatibility

Login, 2FA, and pairing send **`X-HappyClaw-Client: android`**, accepted by the native server contract alongside `ios`. The marker lives in one Kotlin constant, `NATIVE_CLIENT_HEADER_VALUE`. JSON `session_token` takes precedence over Set-Cookie; older servers retain the signed cookie fallback. The same credential authenticates HTTP and WebSocket upgrades.

Authenticated HTTP and `/ws` use **`Authorization: Bearer <token>`**. For stock servers without a bearer response, the Swift-compatible `cookie:` credential fallback handles both session-cookie names, cleared alternate cookies, and comma-joined Set-Cookie headers. There is no ambient cookie jar or token query parameter.

The Android credential store encrypts the complete credential record using an AES-256-GCM key in Android Keystore, with a new IV per write and authenticated record metadata. Backups are disabled. Diagnostic callers record method/path/status/duration metadata; credentials, headers, and message bodies are never logged. Invalid ciphertext, missing/invalidated keys, short records, wrong preference types, and malformed JSON discard the record and return no credentials. An invalidated key is removed so a subsequent login can create a fresh key. AppContainer supplies pooled HTTP transport; authenticated disk state is scoped by server and username rather than using a shared HTTP disk cache.

### Transport adaptation

OkHttp supplies HTTP pooling and RFC 6455 ping/pong handling. Its 20-second ping interval also defines the missed-pong watchdog; Swift uses a separate eight-second pong deadline. Tests exercise an actual peer that never responds to pings. An Android `ConnectivityManager` callback implements the injected `NetworkMonitor`: network recovery retries offline session validation without retiring the shell, and requests WebSocket reconnect/resync for an authenticated session.

## App state, shell, and appearance

`AppContainer` owns one `AppStore`; `AppViewModel` exposes its StateFlows and commands to screens. Each identity has a cancellable coroutine lifetime. Retiring an identity closes the transport and cancels pending writers before the next identity starts. Late login/restore/refresh results cannot resurrect an account after logout or overwrite Demo fixtures.

Startup restores encrypted credentials, paints account-scoped workspace/session/agent/automation snapshots, then revalidates `/api/auth/me`. Offline and 503 failures retain credentials and the authenticated shell even when no snapshot exists. The shell shows an offline/retry state, and retries `/me` when connectivity returns; pending retries coalesce and preserve session drafts/history. HTTP 401s and WebSocket 401 handshakes clear the session and return to login. Logout revokes the captured server session when reachable and clears local credentials/snapshots. Demo creates neither HTTP nor WebSocket clients, exposes ported fixtures, and leaves saved real-server credentials intact on exit.

The shell uses Navigation Compose with five tab graphs: 对话、工作区、智能体、自动化、平台. Each tab retains its navigation state. Phones use a bottom bar; widths of at least 600 dp use a NavigationRail. Platform contains working account and appearance destinations. Selecting a workspace session opens the chat tab. Agents and automations load lazily; bootstrap fetches workspaces/sessions, hydrates the selected chat, and starts WebSocket immediately. Old servers without bundled sessions fall back to per-workspace loads; one failing workspace does not hide healthy workspaces.

Login supports normalized server addresses, username/password, 2FA/recovery codes, Chinese errors, and theme preview. Passwords and verification codes are excluded from saved instance state. Password submission retains the field through failed login attempts and clears it only after authentication succeeds. `happyclaw://pair?server=<encoded-http(s)-url>&code=<one-time-code>` works at cold launch and through `onNewIntent`. Both external links and scans show the full destination server for explicit confirmation before redemption. Google ML Kit's `play-services-code-scanner:16.1.0` supplies QR scanning without a CAMERA permission; it requires Google Play services and its downloadable scanner module. See the [Google code scanner setup](https://developers.google.com/ml-kit/vision/barcode-scanning/code-scanner).

Appearance applies live and persists through DataStore: all seven palettes, system/light/dark modes, independent day/night palettes, six brand accent choices, four Android font families, five text scales, code wrapping, and code font size. Native Android font fallbacks replace Apple's SF fonts. Brand accents remain separate from reading-palette primary colors, matching the Apple design tokens. Chat uses the maintained [multiplatform-markdown-renderer](https://github.com/mikepenz/multiplatform-markdown-renderer) Material 3 library (0.30.0, compatible with the existing Kotlin/Compose toolchain) for GFM Markdown and code blocks; code wrapping/font size and HappyClaw colors apply to chat.

## Core workflows

- **Chat:** all kit socket events feed per-session `StreamTurnReducer`s. Text/thinking deltas publish at 50ms intervals; terminal events and snapshots flush pending deltas first. Replayed runs are idempotent, stale run terminals cannot stop a newer run, and synthetic replies reconcile with persisted messages in either arrival order. Tail refreshes preserve older paginated history and newer WebSocket arrivals. The screen includes thinking/tool/task details, multi-question AskUserQuestion forms, queue/steer sends and follow-up edit/reorder/cancel/interrupt actions, stop, message deletion/trace updates, cached historical traces with retry, a session switcher/inspector, context ring, and model search/filter/effort/default/favorites. Failed sends keep their draft/images for retry. Session drafts remain isolated in memory.
- **Attachments and autocomplete:** Android Photo Picker selects up to ten images. Images at most 4MB and 3072px retain their original bytes; larger images are resized and encoded as JPEG at 92%, matching the Apple codec policy. Messages display images and fetch originals through authenticated HTTP. Picker results capture identity/session before asynchronous loading. Slash completion combines `/clear`, `/fresh`, and server-backed enabled skills; `@` completion uses server-backed workspace files and inserts quoted paths.
- **Workspaces:** searchable workspaces and their sessions, workspace/session pinning and ordering, session creation (also automatic on send when no session exists), execution mode/agent/folder info, directory navigation, and SAF document upload with file-list refresh.
- **Agents:** searchable profile list, built-in/model/workspace/tag metadata, and selectable IDENTITY/SOUL/AGENTS/TOOLS prompts. The Apple screen has no direct create/edit form: Agent Builder creates profiles through chat, and Android follows that behavior.
- **Automations:** searchable automations and work-item segments, cron/interval/once create/edit forms, timezone and silent mode, pause/resume, run-now, and confirmed deletion that keeps existing sessions. Creates use fresh run sessions. Edits send `expectedRevision`, and pause/resume reloads the authoritative revision. Create/edit/delete extend the current Apple list/action screen using the server's REST schemas.
- **Demo:** fixtures include messages, files, context, models, profiles, automations, and work items. Replies simulate thinking, memory search, and incremental Markdown at the Apple timings (380ms / 420ms / 220ms). Stop, logout, and identity changes cancel simulation; local session, pin, file, model, favorite, automation, and follow-up mutations never contact a server.

## Tests and deliberate exclusions

The required command runs the app, kit, domain and design JVM tests plus Android lint. Live E2E tests are skipped without credentials. Platform fake-service tests port the Apple initial-load/count/TTL cases, memory validation/conflicts and workspace isolation, identity cancellation, pending-detail retention, ledger event races and offline mutations. MockWebServer verifies detail/version/action routes, bearer auth, encoded IDs, revision conflicts, plugin toggles and billing payloads. Workflow tests port Apple reply reconciliation, run-finish/progress races, reconnect union merges, pagination, stream coalescing, follow-ups, historical trace retry/cache, draft/image retention, demo streaming/cancellation, and identity isolation. Fake-service tests cover each tab's loads and supported mutations, metadata endpoint failures, network-driven offline restore retry, and Unauthorized expiration. MockWebServer additionally verifies automation creation schedules, expected revision/escaping, authenticated deletion, and conflict propagation.

Voice dictation is intentionally omitted: `VoiceDictation` is a TODO provider boundary and the composer exposes no mic button. Agent profile editing remains in Agent Builder as in Apple. The round does not add workspace CRUD beyond the requested session creation/pinning, cloud draft sync, passkeys, push notifications, biometrics, or server bookmarks. Chat drafts/images are in-memory and do not survive process death. Automation forms cover agent execution with fresh sessions; advanced server-only script/precheck/session-binding policies are not exposed.

Validation is local Gradle builds and JVM tests only. No adb commands, device/emulator interaction, or live HappyClaw server validation was performed for Round 5. Photo Picker, SAF, image decoding, and Compose layout are compiled but require a separately authorized UI validation round.

## Apple → Android feature parity

Status describes native UI and actions in this repository, not unimplemented Web admin tools.

| Apple feature | Android status |
| --- | --- |
| PlatformHubView / FeatureRegistry destinations | Complete: categorized searchable list, loaded counts, account link, refresh, per-domain errors |
| Workspace memory | Complete: workspace-scoped list, search/kind filter, create, full-content detail/edit, revision conflicts, forget confirmation, version pagination |
| Work items | Complete: pending list/search, authoritative detail cache, approve/stop confirmations, open linked session, WebSocket updates |
| Skills | Complete: list/search, enable/disable, failure retention |
| MCP servers | Complete: list/search, transport/status/tool counts, enable/disable |
| Plugins | Complete: list/search and server-supported enable/disable (Apple currently displays status only) |
| Channel accounts | Complete: provider/status/mount counts and search; read-only as in Apple |
| Usage / billing summary | Complete: aggregate/model token counts, cache rate/cost, wallet, plan, auto-renew status and quota progress; no billing purchase/admin actions |
| Monitor / diagnostics | Complete: health/version/uptime/session/container counts, connection mode/status, bounded redacted log, copy and confirmed clear |
| Pending inbox | Complete: live/settled questions across sessions, approvals, unread automation failures, running sessions; history, mark read, cancel run and session links |
| Web↔App capability map | Complete: all registry entries with Web routes/source files, API prefixes and Android destination; explicitly marks Apple-only voice |
| Account / server settings | Linked existing account, server, pairing, connection status and confirmed sign-out |
| Appearance | Linked existing seven themes, independent day/night palettes, typography, accents and code controls; uses native Material 3 styling |
| Voice input / offline ASR | Intentionally hidden: Apple-only, excluded from this round |
| Chat / workspaces / agents / automations | Existing native workflows retained; see “Core workflows” and exclusions above |
| Apple services (APNs, iCloud, passkeys, biometrics) | Not ported; existing Android provider boundaries remain |

Platform endpoints share the round-4b server capability cache. A 404 displays **当前服务端版本不支持**, with separately cached detail/version/action capabilities so an absent optional detail route does not hide a supported list. Other errors stay visible beside cached data. Successful domains use 30s freshness (45s for capability lists); failed domains can retry independently. Account retirement cancels outstanding work before clearing state; memory results also check their workspace. All Platform pages, including history and diagnostics, have offline demo data, and local demo mutations survive refresh.

The polish pass adds lifecycle-aware Flow collection, saved search/form/answer state, stable lazy-list keys, resource-backed UI copy and a terracotta adaptive vector launcher icon. IO and image decoding remain off the main dispatcher; jobs are owned by composition, session or application lifetime.

Known limits: no device/layout/instrumentation validation in this round; live server behavior is covered by fakes and MockWebServer rather than a connected instance. Draft/image persistence and the advanced Web automation policies listed above remain outside this platform round.


## Round 7 visual design and JVM snapshots

The UI follows Apple’s floating-control / warm-paper hierarchy using native Material 3 tonal surfaces. Windows at least 840dp wide show a 320dp session pane beside chat; phones retain the session sheet. The composer keeps the entire control surface above the IME. User messages are right-aligned accent bubbles; assistant prose uses the reading canvas, optional serif typography, task disclosures and copyable code blocks. Rounded action icons include descriptions and long-press/hover tooltips. All seven palettes and independent day/night preferences remain available.

`app/src/debug/kotlin/io/happyclaw/android/DesignPreviews.kt` exposes six production-screen previews, each in light/dark and 390dp phone/1100dp tablet sizes. Chat includes a streaming turn, thinking/tool steps, code, context usage and the running composer. The previews use ported offline fixtures and a fixed clock. Production Demo continues to support the same screens and interactions offline; its initial response also includes a code block.

Paparazzi 1.3.5 records 24 JVM screenshots with the existing AGP 8.9.1, Kotlin 2.1.10 and JDK 17 toolchain:

```sh
./gradlew :app:recordPaparazziDebug
./gradlew :app:verifyPaparazziDebug
./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test lintDebug
```

Golden PNGs live in `app/src/test/snapshots/images`; the generated review report is `app/build/reports/paparazzi/debug/index.html`. Review intentional visual changes before recording new goldens. Screenshot tests share real screen composables, supply no network service, and require no emulator/device. They supplement local logic tests; they do not validate physical keyboard/IME behavior, Photo Picker or device haptics.

The HappyClaw logo is copied from the MIT-licensed Web `public/icons/icon-192.png`; the copyright and license notice ships in `app/src/main/assets/happyclaw-brand-LICENSE.txt`. References in sibling repositories remain read-only.

## Server compatibility

Capabilities are detected from requests, with no version-number checks. A missing optional route (plain 404) is negatively cached for the current client/account. JSON resource or permission 404s remain ordinary errors. Required auth/chat routes still report failures.

| Endpoint / method | Current native contract | Older server fallback |
| --- | --- | --- |
| `POST /api/auth/login`, `POST /api/auth/login/2fa` | `X-HappyClaw-Client: android`; successful auth returns `user` and `session_token`; 2FA first returns a challenge without a token | Extract signed Set-Cookie credentials; show 2FA only when challenged |
| Authenticated HTTP and `/ws` | `Authorization: Bearer <session_token>`; credential saved in Keystore-backed storage | Use Cookie for credentials extracted from Set-Cookie; no token in URLs |
| `POST /api/auth/pair-codes/redeem` | `{code, device_name}`; device model; returns the same auth outcome | `pairing` capability hides scanning for the unsupported server; ordinary password login remains available |
| `GET /api/groups?include_sessions=1` | Workspace and optional session bundle | Fetch per-workspace sessions; formal `/sessions` falls back to conversation-only `/agents` |
| `GET /api/groups/w/sessions/s/hydrate?limit=50` | One response for messages, hasMore, modelSelection, followUps, contextUsage | Cache missing `sessionHydration`; compose standalone messages/model/follow-up/context reads; keep older-message pagination separate |
| `GET /api/version` | Optional `{version, revision, dirty, builtAt}`; display version and first seven revision characters in Settings and Diagnostics | Cache missing `serverVersion`; omit version row |
| `GET /api/credentials` | `{apps}` with masked entries only; Platform key destination | Cache missing `credentials`; hide vault destination; guests do not see it |
| `POST /api/credentials/apps` | `{name, slug, url, notes}`; `{app}` | Requires credential capability |
| `GET /api/credentials/apps/a`, `PATCH /api/credentials/apps/a`, `DELETE /api/credentials/apps/a` | Masked detail; application field updates; confirmed deletion | Resource 404s do not disable the vault |
| `POST /api/credentials/apps/a/entries` | `{key, value, expose_to_agents, env_var_name}` | Requires credential capability |
| `PATCH /api/credentials/apps/a/entries/e`, `DELETE /api/credentials/apps/a/entries/e` | Optional value preserves existing password when omitted; null env clears mapping; confirmed deletion | Resource 404s remain ordinary errors |
| `POST /api/credentials/apps/a/entries/e/reveal` | Empty JSON body; `{value}`; audited on server | No reveal cache; errors never expose response bodies in UI |
| `PUT /api/credentials/apps/a` | `{entries: {KEY: VALUE}}`; complete replacement, omitted keys deleted | Explicit warning before submission; up to 200 keys; quotes, comments, embedded equals supported |
| `GET /api/credentials/audit?before=id` | `{items, nextCursor}`; descending cursor pages, action/key/actor/time only | Requires credential capability; no values retained |
| `GET /api/credentials/apps/a/sources`, `POST /api/credentials/apps/a/sources/s/sync` | Linked file metadata and manual sync; entry source/missing badges; `409 SOURCE_CHANGED` reloads file-owned values | Independent `credentialSources` capability; retain ordinary vault functions |
| `POST /api/credentials/apps/a/login`, `GET .../login/session?after=seq`, `POST .../answer`, `POST .../cancel` | Helper presence enables re-login; QR data/image, captcha and text/password/code/choice prompts; result keys plus refreshed expiry | Independent `credentialLogin` capability; server method IDs selected before starting, with a default start for legacy helpers |
| Model options, follow-ups, traces, memory, work items, automation actions, skills, MCP, plugins, channels, usage, monitor | Optional routes tracked independently by `ServerCapability` | Keep healthy features available when another route is missing |

`w`, `s`, `a`, and `e` denote encoded workspace/session/application/entry identifiers. All vault responses are treated as no-store; revealed values never enter disk snapshots, SavedStateHandle, or rememberSaveable. Vault windows and editors use FLAG_SECURE. Reveals auto-hide after 30 seconds, on backgrounding, and on navigation. Copy requires a revealed value, marks clips sensitive on API 33+, and attempts to clear only the unchanged clip after 60 seconds where Android permits background clipboard access.

The login scanner accepts pairing QR links through the existing Google code scanner. `happyclaw://pair?server=<encoded-http(s)-url>&code=<one-time-code>` also works through the exported intent filter. Both paths show the destination for confirmation before redeeming. Demo vault data remains entirely offline and screenshots always use masked entries.

WebSocket reconnect retains keepalive, pong watchdog and backoff. Replay acknowledgments and event sequence metadata remain optional; REST refresh on connection does not depend on server replay support. Session/model selection, stream run identity, message ingest sequence pagination, and legacy payload aliases retain their existing compatibility behavior.

Validation uses local MockWebServer contracts, coroutine virtual-time store tests, and Paparazzi phone/tablet light/dark goldens. Run `./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test lintDebug :app:verifyPaparazziDebug`. No device or emulator is required.

Vault apps with expired or expiring entries appear first. App and entry badges include dates, and the Platform tile counts entries needing renewal. Login events use owner-only `credential_login` WebSocket pushes with sequence deduplication; REST long polling fills gaps, handles disconnections, and resumes from the retained cursor after rotation or backgrounding. The session stays in the account-owned in-memory VaultStore and is cleared when the account retires. Answers never enter saved state or snapshots; submitted and backgrounded inputs are cleared. QR codes are generated locally with ZXing or decoded from image data URIs, and HTTP(S) QR links can open on the current device. Demo mode includes offline QR and SMS login flows. Paparazzi covers both flows, expiry, and sources in both appearances and window sizes.

Vault timestamps use relative labels or localized dates in the device's time zone. Entry editing offers an expiry reminder switch when the server returns `expiry_alert` and `expiry_alert_effective`; unrelated edits omit this preference to preserve automatic refresh-token pairing. Automatically renewed entries show a muted hint and retain their expiry date; expiry badges and renewal ordering use server flags. Login helpers decode public `methods: [{id,label}]` without requiring admin-only `command`/`args`. Re-login offers server-labeled segmented buttons before starting and POSTs the selected ID as `{method}`; omitted/empty methods retain the legacy direct start. DataStore remembers only the last successfully started method per server/account/app, falling back to the first available method if removed. Retry returns to the method picker. Login failures display message, code and hint. Phone prompts use a phone keyboard and masked echoed status; SMS/verification prompts use a numeric keyboard with the Android SMS OTP autofill hint (availability depends on the autofill provider). Cookie prompts offer masked multiline input and a paste button. Answers are never persisted or echoed, and submission shows “已提交，等待…”.

### Markdown workspace images

Markdown images and file links follow Web's `markdownImageSrc.ts` rules: relative paths use the message workspace's authenticated `/api/groups/:jid/files/download/:base64url` endpoint and `agentId` selects the session's worktree/custom working directory. Server URL prefixes are retained. Spaces and Chinese filenames are decoded without changing reserved URI escapes. Links discard query strings/fragments; image sources retain them as part of the filename, matching Web. Root-relative/absolute paths (including `/workspace/group/...`) are not mapped to workspace files by Web, so Android rejects them; paths escaping the workspace are rejected before requesting. HTTP(S) images load directly without workspace credentials, and image data URIs decode inline.

Inline and full-screen images have loading/error/retry states, a 20 MiB download limit, bounded bitmap decoding (2048 pixels per edge / 4 million pixels), a shared 24 MiB memory cache and a 64 MiB disk cache partitioned by server/session (15-minute disk TTL). Tap an image or relative image link for pinch zoom, save to Photos, or share through a temporary FileProvider URI. Android 9 requests storage permission only when saving; newer Android versions use MediaStore without storage permission. Other relative file links use the same authenticated preview as the file browser. No credentials are added to image URLs or forwarded to external image hosts.
