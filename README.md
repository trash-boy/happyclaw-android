# HappyClaw Android

Round 5 completes the native Platform tab alongside the four core workflows: streaming chat, workspace sessions and files, agent profiles, scheduled automations/work items, and platform management. Sign in with a password and optional 2FA, pair by QR code/deep link, or choose **体验全功能 Demo（无需服务器）** for offline streaming and local mutations.

## Build

Use JDK 17 and Android SDK 35. Set `ANDROID_HOME` or configure `sdk.dir` in your untracked `local.properties`.

```sh
./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test lintDebug
```

The wrapper pins Gradle **8.11.1**, generated using the system `gradle wrapper` task, with AGP **8.9.1** and Kotlin **2.1.10**. The app ID is `io.happyclaw.android`; minSdk is 28 and compileSdk/targetSdk are 35. Dependency versions live in `gradle/libs.versions.toml`.

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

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
- WebSocket events are exposed as a Flow. One collection owns the connection; replacing it or calling `disconnect()` cancels the old transport/backoff. Reconnect delays are 1/2/4/8/16 seconds, reset by received frames. `afterSeq` resumes events; runtime JIDs, snapshots, questions, traces, follow-up transitions, and message deletion match Swift. `forceReconnect()` skips backoff only for a connected transport and is throttled to two seconds.
- StreamTurnReducer preserves main-agent thinking/tool/task/commentary state, ignores nested subagent output, rehydrates snapshots idempotently, and resolves historical traces. SessionOrdering puts pins first, then activity, then deterministic IDs.
- The complete Swift feature registry and demo fixtures are available offline. Appearance preferences preserve legacy serif settings, independent light/dark schemes, and code font bounds. Brand halo accents are exposed independently from the theme's primary color.

### Authentication compatibility

Login, 2FA, and pairing send **`X-HappyClaw-Client: ios`**. This deliberately mirrors Swift: stock upstream currently has no native-client handling. The marker lives in exactly one Kotlin constant, `NATIVE_CLIENT_HEADER_VALUE`; change it only when the server contract changes.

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

## Server compatibility (audited against c30fa04)

Audited against HappyClaw server commit [c30fa04](https://github.com/riba2534/happyclaw/commit/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f) (package 1.0.0, Nov 2026), which is 314 commits behind upstream main [2eabc316](https://github.com/riba2534/happyclaw/commit/2eabc316069f268acd8a1bf99bf151a9bbc52cff) at audit time. No API-affecting differences from the commit.

### HTTP contract matrix

`w` = encoded workspace JID; `s` = session ID; `r` = runtime JID `w#agent:s`. All authenticated requests retain Swift's cookie fallback as well as bearer support for servers that explicitly issue a bearer token. Route absence is capability-cached; a JSON resource/ACL 404 remains an ordinary error. No commit-number feature checks are used.

| Endpoint / method | Android expectation before audit | Deployed behavior | Action |
| --- | --- | --- | --- |
| `GET /api/auth/status` | `initialized`, optional deployment fields | Same | Keep; live read |
| `POST /api/auth/login` | `user` plus `session_token` or Set-Cookie; `X-HappyClaw-Client: ios` | Returns `user` and signed session cookies; header has no special handling | Keep constant and cookie extraction; live login/me/WS verify fallback |
| `POST /api/auth/login/2fa` | `{challenge,code}` and same login outcome | Absent here; present on current main with matching fields | Add `twoFactor` capability; retain challenge-driven flow for newer servers |
| `POST /api/auth/pair-codes/redeem` | `{code,device_name}`, user and credential | Absent here and on audited main | Add `pairing` capability; fail clearly on missing bridge; requires server support |
| `GET /api/auth/passkey/apple-bridge` | Optional HTML bridge probe | Absent here | Keep optional unauthenticated probe; no Android passkey implementation |
| `GET /api/auth/me`, `POST /api/auth/logout` | User/deployment response; clear credential after logout | Signed Cookie required; Bearer ignored | Existing fallback works; bearer support would require server changes |
| `GET /api/groups?include_sessions=1` | Keyed `groups`, optional `sessions_by_group` | `groups` only; parameter ignored | Keep per-workspace session fallback; both reads covered live |
| `POST /api/groups` | Name, `execution_mode`, optional `agent_profile_id`; jid/group response | Matches; server owns folder generation | Keep; no live mutation |
| `PATCH /api/groups/w` | Name or `is_pinned`; `pinned_at` | Matches | Keep |
| `DELETE /api/groups/w` | Owner deletion; HTTP error propagation | Matches; may refuse dirty worktrees with 409 | Keep refusal; never force deletion |
| `GET /api/groups/w/agents` | Conversation list | Includes conversation **and spawn tasks** | Prefer formal sessions; filter legacy fallback to conversation/null kinds |
| `GET /api/groups/w/sessions` | Previously unused | Formal conversation-only list with origin/title metadata | Add `sessions` capability and legacy `/agents` fallback |
| `POST /api/groups/w/sessions` | Optional trimmed name; `session`/`agent` envelope | Matches; owner-only, workspace parent required | Keep |
| `PATCH /api/groups/w/sessions/s` | Name or `pinned`; `pinned_at` | Native-thread/root titles cannot be renamed; pinning still allowed | Preserve `title_source`, thread/root and automation origin; disable only rename for managed titles |
| `DELETE /api/groups/w/sessions/s` | Session deletion | Matches; dirty worktree may return 409 | Keep refusal; no forced deletion |
| `POST /api/groups/w/stop` | `{agentId:s}` | Matches | Keep |
| `POST /api/groups/w/reset-session` | `{agentId:s}` | Matches | Keep |
| `POST /api/groups/w/clear-history` | `{agentId:s}` | Matches | Keep |
| `GET /api/groups/w/messages` | `agentId`, limit, timestamp `before`; messages + hasMore | Also supports `beforeSequence`/`afterSequence`; newest-first ingest order; timestamp ties possible | Preserve 64-bit `ingest_sequence`; use sequence cursor in app, retaining timestamp fallback; live cursor check |
| `POST /api/messages` | chatJid, UUID agentId, content, up to ten images, queue/steer, reusable UUID clientMessageId | Matches; idempotency, disposition/runId; `/clear` and `/fresh` handled before input pipeline | Keep; request contracts verified without sending live messages |
| `GET /api/groups/r/messages/m/attachments/i/original` | Authenticated image bytes | Matches, virtual JID required for session rows | Keep; live read when sample has an original |
| `GET /api/groups/w/files` | agentId and path; file records | Matches; agentId selects session worktree root | Keep |
| `POST /api/groups/w/files` | Multipart files/path; expected object records in response | Returns `{success:true,files:["name"]}`; agentId query selects worktree | Decode string and object responses; carry selected session through upload so list and write share a root; mock-only upload verification |
| `GET /api/groups/r/turn-traces/t` | Snake-case trace and steps | Matches | Keep; live sampled trace |
| `GET /api/follow-ups?chatJid=r` | items with delivery metadata; attachments may be JSON strings | Matches | Keep normalization and capability; live queue read |
| `POST /api/follow-ups/m/action` | chatJid, steer/cancel/edit/move_up/move_down/interrupt_and_run, expectedRunId/content | All six actions supported; steer/interrupt require a run, conflicts return 409 | Keep; do not hide deployed follow-up actions |
| `GET /api/groups/w/context-usage?agentId=s` | Nullable usedTokens/contextWindow/percentage | Matches | Keep; live read; also consume context WS updates |
| `GET /api/groups/w/model-selection?agentId=s` | Selection, default, connections/options and effort metadata | Matches and already includes model choices | Keep picker independent of workspace-only catalog capability |
| `PUT /api/groups/w/model-selection` | agentId, nullable modelConfigId/model/effort | Matches; server owns model validation and runner draining | Keep; no live model mutation |
| `GET /api/groups/w/model-options` | Workspace-only options | Absent here; current main adds route in `dc396d86` | Keep capability probe for newer servers; optional session argument falls back to selection's options without reprobing missing catalog |
| `GET /api/groups/w/sessions/s/hydrate` | Bundled messages/model/follow-ups/context | Absent here and on audited main | Add `sessionHydration` capability; helper composes supported standalone reads; app already uses standalone reads |
| `GET /api/agent-profiles` | Profiles with prompt/model/built-in metadata | Matches existing aliases (`is_default`, `model`) | Keep; live read |
| `GET /api/automations` | automations list | Matches (optional workspace filter) | Keep; live list |
| `POST /api/automations`, `PATCH /api/automations/a` | name/prompt/silentWhenIdle/schedule, workspaceJid/sessionMode=fresh on create, expectedRevision on edit | Matches schemas; conflict response is 409 | Keep |
| `DELETE /api/automations/a?sessions=keep` | Delete schedule, retain sessions | Matches, 204 | Keep |
| `POST /api/automations/a/pause`, `/resume`, `/run` | Owner action; authoritative list refresh after revision changes | Matches; run returns 202 | Keep |
| `GET /api/automations/a/runs` | runs list and startedAt/summary aliases | Matches; bounded limit, no cursor contract | Keep server default; live sampled list |
| `POST /api/automations/a/runs/read`, `/runs/r/cancel` | runIds or cancel action; empty success body | Matches, 204 | Keep; no live mutations |
| `GET /api/work-items?needs=me` | items/workItems envelope, subject/summary aliases | Matches; pending human stages only | Keep; live list |
| `GET /api/work-items/i`, `POST /api/work-items/i/approve`, `/stop` | item envelope | Matches; missing/unauthorized item is JSON 404 | Keep; resource 404 no longer disables detail/actions globally; live detail conditional on available item |
| `GET /api/memory/workspaces/w/items` | items list | Cursor-paginated, default 50; nextCursor | Follow opaque cursors and deduplicate; reject repeated cursor instead of looping |
| `GET /api/memory/workspaces/w/items/search?q=...` | hits containing item | Matches; bounded search, no cursor | Keep; live search |
| `GET /api/memory/workspaces/w/items/i`, `/items/i/versions` | item; versions and nextCursor | Matches; versions accept opaque cursor | Keep; live detail/version and next-page read when available |
| `POST /api/memory/workspaces/w/items`, `PATCH /items/i`, `DELETE /items/i` | kind/title/content, expectedRevision, optional reason | Matches; optimistic conflicts preserved | Keep |
| `GET /api/skills`, `PATCH /api/skills/i` | skills list; enabled boolean | Matches; only user skills are mutable, project entries can return JSON 404 | Keep; missing skill cannot poison toggle capability |
| `GET /api/mcp-servers`, `PATCH /api/mcp-servers/i` | Flat list with id; toggle by id | System/user IDs can collide; sourceKey/readonly and `?source=system|user` define scope | Preserve scoped IDs/read-only state, send source query, prevent readonly toggles |
| `GET /api/plugins`, `PATCH /api/plugins/enabled/i` | Flat plugins list; full ID toggle | List is `marketplaces[].plugins[]`; fullId still used by toggle | Flatten catalog with marketplace names; retain flat-response compatibility |
| `GET /api/channel-accounts` | Accounts/status, optional pairedCount | Account list/status matches; pairedCount omitted | Preserve unknown count instead of displaying invented zero |
| `GET /api/usage/stats` | summary and per-model breakdown | Matches aliases, logical run counts, input/cache/output/cost rows | Keep; live aggregation |
| `GET /api/status` | health/uptime/activity/version | Matches activity; claudeCodeVersions are engine versions, not backend revision | Retain diagnostics; engine versions do not identify the backend revision |
| `GET /api/billing/my/balance`, `/subscription`, `/quota` | balance_usd, plan/subscription.auto_renew, warningPercent | Matches; null plan allowed | Keep; add live coverage for all three reads |

Public source anchors: [auth routes](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/routes/auth.ts), [auth middleware](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/middleware/auth.ts), [groups](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/routes/groups.ts), [sessions](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/routes/agents.ts), [schemas](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/schemas.ts), [files](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/routes/files.ts), and the matching named modules under `src/routes/` for Platform/Automation.

### WebSocket contract matrix

The deployed `/ws` authenticates signed cookies and handles RFC 6455 ping/pong. It does **not** implement `afterSeq`, event sequence envelopes, or `ws_resume_ack`. Android keeps those optional newer/bridge protocols but refreshes the selected session on every connection, so reconnection does not rely on replay support.

| Event / transport | Android expectation before audit | Deployed behavior | Action |
| --- | --- | --- | --- |
| `/ws`, ping/pong | Bearer or cookie fallback; OkHttp keepalive/watchdog/backoff | Signed Cookie, protocol pong; JSON ping also gets JSON pong | Existing cookie fallback and OkHttp watchdog verified live/unit tests; no token query parameter |
| `ws_resume_ack`, `seq`, `afterSeq` | Optional replay acknowledgment | Not emitted/implemented | Keep optional parsing; REST resync on Connected is required and retained |
| `new_message` | chatJid/agentId plus message; raw runtime address possible | Matches; snake-case source/delivery/automation/channel/attachments | Keep runtime routing and integer-bool/string-attachment normalization |
| `message_deleted` | Exact message ID and messageChatJid | Matches | Keep exact-session removal |
| `message_trace` | messageId/turnId/messageChatJid | Matches | Keep trace association |
| `agent_reply` | Text, optional runId | Matches but deployed event omits runId | Keep null-tolerant reply reconciliation |
| `stream_event` | eventType, text/thinking/tools/tasks/questions, nested flags | Matches; **runId is on envelope** | Preserve envelope runId; discard stale frames from another known active attempt before delta buffering |
| `active_run_snapshot` | runs + queuedChatJids | Matches; also optional usageLimitWaits | Keep active/queued reconciliation; extra wait metadata remains outside current UI |
| `stream_snapshot` | Partial text, thinking/duration, tools, progress, turnId | Matches; server also offers recentEvents/traceEvents/taskStates/todos/contextAudit | Keep supported process summary; extra detailed Web inspector fields are ignored |
| `follow_up_update` | Queue items and optional release/cancel transition | Matches | Keep queue edits/reordering/promotion and timeline updates |
| `run_started`, `run_finished` | Exact chat/run identity | Matches | Keep idempotency and stale terminal guards; refresh after finish |
| `runner_state` | idle/running by runtime JID | Matches | Keep |
| `agent_status` | Previously ignored | Session name/status/kind, removed sentinel, worktree, titleGenerating | Consume title/status updates and removal, exclude spawn tasks; detailed worktree inspector remains Web-only |
| `context_usage` | Previously ignored | Workspace + agentId and nullable context values | Consume per-session updates/clear values |
| `work_item_updated` | item payload | Matches | Keep authoritative merge |
| `automation_changed`, `automation_run_updated` | automationId, deleted or run | Matches | Keep authoritative merges/cache invalidation |
| `agent_error` | Optional error/message | No such output type here; runtime failure arrives via stream/run state | Retain compatibility parser for other servers |

The remaining server events (`typing`, `usage_limit_wait`, `task_state`, `group_created`, `billing_update`, `channel_account_status`, `whatsapp_status`, terminal and Docker progress, `ws_error`, JSON `pong`) have no consumer in the current Android feature surface. They are intentionally ignored, not renamed variants of the events above. REST refresh still supplies Platform state. This round does not add Web terminal/admin UI, usage-limit scheduling UI, or push presence.

Message/source contracts preserve unknown kinds, automation origin, source JIDs and channel context; retired scheduled tasks remain readable. See the pinned [message/session/WS types](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/types.ts) and [broadcast implementations](https://github.com/riba2534/happyclaw/blob/c30fa04ac29ceaf940ab331b6e4fde5164c8ae8f/src/web.ts).

Client changes:

- Prefer formal sessions, filter spawn tasks in the legacy fallback, preserve title/origin metadata, and respect managed-title rename restrictions.
- Preserve message ingest sequences for pagination, retain stream run IDs for stale-frame checks, and consume session/context WebSocket updates.
- Decode string upload results and keep uploads scoped to the selected session.
- Cache missing optional routes, preserve resource/ACL errors, and fall back to session model choices and standalone hydration reads.
- Follow memory cursors, flatten plugin catalogs, preserve MCP source/read-only scope and unknown channel counts, and recognize WeChat/DingTalk sources.

Needs server changes:

- Issue native bearer credentials and verify them in both HTTP middleware and WebSocket upgrades.
- Implement native pairing redemption and Apple bridge routes.
- Expose a backend revision endpoint.
- Upgrade for TOTP/2FA and sessionless model options. Cookie auth, session model choices, standalone hydration and normal chat work with the audited commit.

Validation: local contract fixtures and MockWebServer cover payloads, fallbacks, uploads and mutations. Run `./gradlew assembleDebug testDebugUnitTest :core:kit:test :core:domain:test lintDebug :app:verifyPaparazziDebug`; live E2E coverage is optional and requires separately supplied credentials.
