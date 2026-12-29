# Rawline Provider Edition — Engineering Handoff

> **Repositories**
> - **Android**: `https://github.com/RawlineProviderEdition/RawlineProviderEdition` (default branch: `stable`, fork of `ttrroyy/RawlineMobile`)
> - **iOS**: `https://github.com/RawlineProviderEdition/RawlineProviderEditioniOS` (default branch: `dev`, fork of `ttrroyy/RawlineIOS`)
> - **Desktop (planned)**: fork of `ttrroyy/Rawline` (not yet provisioned under `RawlineProviderEdition` org)

---

## 1. Overview & Tech Stack

Rawline Provider Edition is a hardened multi-platform VPN client fork of Rawline (`sing-box` + `Xray` + native censorship-resistant transports) adding persistent provider-managed subscription enforcement (`hide-url: 1`), INCY/Happ autorouting, pre-tunnel bootstrap DoH server address resolution, locked subscription request identity, and Happ/INCY `serverDescription` rendering.

### Shared Core vs. Native Bridges
- **Shared Core (`ttrroyy/Rawline` `core/`)**: Go (`1.27.2`) embedding `sing-box` (`v1.15.0-beta.5`), `Xray-core` (`26.12.22`), and native transports (`aivpn`, `cottendns`, `csqtt`, `freeturn`, `mrtt`, `olcrtc`, `openflux`, `openfluxkey`, `qwdtt`, `slipstream`, `soar`, `sstp`, `wdttplus`).
  - **Android bridge**: `gomobile` (`v0.1.13`) builds `app/libs/RawlineCore.aar` (`app.rawline.core.mobile.Mobile`, JNI `librawline.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`). Native carriers (`qwdtt`, `freeturn`, `olcrtc`, Rust `csqtt`/`slipstream`/`aivpn`, etc.) run as isolated helper binaries (`lib*.so` in `jniLibs`) spawned by `CarrierProcess`.
  - **iOS bridge**: `gomobile` (`v0.1.13`) builds `Frameworks/RawlineCore.xcframework` combining `ttrroyy/Rawline/core` + `go/rlios` + in-process Go carriers (patched via `go/patches/carrierpatch.py` so `main()` runs in-process without spawning subprocesses, forbidden on iOS). Rust transports compile to static/dynamic XCFrameworks (`AivpnCore`, `RlCsqtt`, `RlCsqttCompat`, `RlCsqttr`, `RlCsqtt26`, `RlSlipstream`).

### Platform Stacks
- **Android (`RawlineProviderEdition`, `app.rawline.mobile`, v1.2.6 / `VERSION_CODE=122`)**:
  - Kotlin + Java, AndroidX / ViewBinding / Material, Room (KSP), OkHttp, Coroutines, `compileSdk=35`, `minSdk=24`, `targetSdk=35`, JDK 17, NDK `28.2.13676358`.
  - Pinned core refs in `nb4a.properties` (`THRONE_CORE_REF`, `THRONE_AAR_REF`, `THRONE_QWDTT_REF`).
- **iOS (`RawlineProviderEditioniOS`, `app.rawline.ios`, v0.1.0)**:
  - Swift 5 / SwiftUI (`iOS 16.0+`), `NetworkExtension` (`NEPacketTunnelProvider` in `RawlineTunnel.appex`), WidgetKit (`RawlineWidget.appex`), XcodeGen (`project.yml`), Go `1.27.2`, Rust, Xcode `27.1.0` (CircleCI `m4pro.medium`).
  - Pinned core refs in `core.properties` (`RAWLINE_CORE_REF`, `QWDTT_REF`, `GO_VERSION`, `GOMOBILE_VERSION`).
- **Planned Desktop Target (`ttrroyy/Rawline` fork)**:
  - C++20 + Qt6 (`Widgets`, `Network`, `LinguistTools`, Linux `DBus`) built via CMake (`>= 3.20`) + Go `core/` backend daemon/RPC + `updater/` (Windows / macOS / Linux).

### Local Build & Test Commands
**Android (`RawlineProviderEdition`):**
```bash
# Unit tests + debug APK (requires RawlineCore.aar + staged native carriers via scripts/)
python3 scripts/stage_native_transports.py
./gradlew app:testOssDebugUnitTest app:assembleOssDebug app:assembleOssDebugAndroidTest
# Go SSTP / core-patch tests
go test ./...
```

**iOS (`RawlineProviderEditioniOS`):**
```bash
# Go format, vet (host + darwin/arm64), and unit tests
cd go/rlios && test -z "$(gofmt -l .)" && go vet ./... && GOOS=darwin GOARCH=arm64 go vet ./... && go test -count=1 ./...

# Swift policy & renewal tests (macOS)
swiftc Shared/MaxRenewal.swift tests/max-renewal/main.swift -o /tmp/max-renewal && /tmp/max-renewal
swiftc Shared/AppGroup.swift Shared/Models.swift Shared/ProviderPolicy.swift App/ManagedBackupPolicy.swift tests/provider-policy/main.swift -o /tmp/provider-policy && /tmp/provider-policy

# Build frameworks & unsigned IPA (macOS with Xcode + XcodeGen + Rust + Go)
bash scripts/build_core_ios.sh "$PWD/Frameworks"
bash scripts/build_aivpn_ios.sh "$PWD/Frameworks"
for lib in csqtt csqtt-compat csqttr csqtt26 slipstream; do bash scripts/build_rust_ios.sh "$lib" "$PWD/Frameworks"; done
bash scripts/fetch_rulesets.sh
xcodegen generate
xcodebuild -project Rawline.xcodeproj -scheme Rawline -configuration Release -sdk iphoneos -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO RAWLINE_BUILD_COMMIT_HASH="$(git rev-parse --short=7 HEAD)" build
```

---

## 2. File Map

### Android (`RawlineProviderEdition`)
- `nb4a.properties` — Package ID, version, and pinned upstream `RawlineCore`/`AAR`/`qWDTT` commits.
- `.github/actions/android-build/action.yml` & `.github/actions/rawline-core/action.yml` — Composite CI build pipeline (NDK, AAR, carriers, Gradle signing).
- `.github/workflows/{ci,preview,release,upstream-sync}.yml` — CI tests, preview builds, signed per-ABI GitHub Releases, automated upstream sync.
- `scripts/` — Core patching (`prepare_mobile_core.py`, `patch_mobile_*.py`), native transport builders (`build_olcrtc.sh`, `build_freeturn.sh`, `build_qwdtt145.sh`, `stage_native_transports.py`).
- `core-patches/` — Go patches applied to `RawlineCore` (mobile API, obfuscators, local SOCKS UDP isolation, TrustTunnel fallback, WARP, `providergeo`).
- `carriers/` — Thin Go CLI wrappers + patches for `olcrtc`, `freeturn`, `qwdtt`, `sstp`, etc.
- `app/src/main/java/io/nekohasekai/sagernet/policy/` — `ManagedSubscriptionPolicy.kt`, `ManagedRuntimePolicy.kt`, `SubscriptionAccessPolicy.kt` (managed locks, fail-closed checks).
- `app/src/main/java/io/nekohasekai/sagernet/group/` — Subscription HTTP fetch (`SubscriptionClient.kt`, `SubscriptionFetch.kt`), `RequestIdentity.kt` (locked UA/HWID), `SubscriptionMetadata.kt`, `ProviderRouteStore.kt`, `SubscriptionRefresh.kt`, `SubscriptionReconcile.kt`.
- `app/src/main/java/io/nekohasekai/sagernet/route/` — `IncyAutoroutingFetcher.kt` (HTTPS/SSRF-validated INCY fetch), `ProviderRouting.kt`, `ProviderRouteProfiles.kt`, `ProviderGeoAssets.kt`, `RouteProfile.kt`, `RuleSets.kt`.
- `app/src/main/java/io/nekohasekai/sagernet/bg/proto/BootstrapDohResolver.kt` — Pre-tunnel bootstrap DoH resolution (`server-address-resolve-*`, explicit `okhttp3.Dns`, SNI/Host preservation).
- `app/src/main/java/io/nekohasekai/sagernet/outbound/config/` — `ProfileProvider.kt`, `VpnAppGuard.kt` (per-app guard), config assembly for sing-box/Xray/XHTTP.
- `app/src/main/java/io/nekohasekai/sagernet/database/backup/ManagedBackupPolicy.kt` — Backup export/restore isolation for managed subscriptions.
- `app/src/main/java/io/nekohasekai/sagernet/ui/` — Main UI (`MobileHomeFragment.kt`, `MobileOrbArtwork.kt`, `MobileGlass.kt`, `SubscriptionInfoCard.kt`, `ProviderRouteActivity.kt`, `ManagedSettingsUi.kt`, `RouteQuickSwitch.kt`).
- `app/src/main/java/io/nekohasekai/sagernet/update/` — Self-updater (`UpdateChecker.kt`, `ApkSignatureV2Verifier.kt`, `UpdateManager.kt`, `UpdateInstaller.kt`).

### iOS (`RawlineProviderEditioniOS`)
- `project.yml` & `core.properties` — XcodeGen spec (App, Tunnel, Widget targets) and pinned Go/Core commits.
- `.circleci/config.yml` — Primary fast cached iOS CI (`m4pro.medium`, Xcode `27.1.0`, cached `RawlineCore` + Rust frameworks, produces `Rawline-unsigned.ipa`).
- `.github/workflows/{ios,upstream-sync}.yml` — GitHub Actions Go/config checks, backup macOS build, upstream sync.
- `scripts/` & `go/patches/` — `prepare_core_ios.sh`, `build_core_ios.sh`, `build_rust_ios.sh`, `build_aivpn_ios.sh`, `carrierpatch.py` (in-process carrier rewrite), `patch_memory_ios.py` (50 MB NE jetsam tuning), `patch_core_ios.py`.
- `third_party/rawlinemobile/carriers/olcrtc/protect_bridge.go` — Exposes `SetSocketProtector` so `go/rlios` can bind `olcrtc` probe sockets via `IP_BOUND_IF`/`IPV6_BOUND_IF`.
- `go/rlios/` — iOS Go core facade:
  - `config.go` & `groups.go` — Builds sing-box + Xray (`xhttp`/REALITY loopback SOCKS bridge) + carrier `RunConfig`; enforces `strict_route`, `block_quic`, `bypass_lan`, managed locks.
  - `incy_autorouting.go` — Remote INCY/Happ autorouting parser & hardened HTTPS fetcher (SSRF/redirect/size guard, active VPN FakeIP/NAT64 handling).
  - `server_address_resolve.go`, `server_address_patcher.go`, `bootstrap_doh_darwin.go` — Pre-tunnel bootstrap DoH + `IP_BOUND_IF`/`IPV6_BOUND_IF` physical interface binding.
  - `server_description.go` — Parses/strips/sanitizes `?serverDescription=<base64>`.
  - `urltest_core.go`, `probe_socks.go`, `probe_iface.go`, `carrier_more_core.go` — App-process ping/IPTest runner, loopback SOCKS5 readiness wait, physical interface pinning for sing-box/Xray/`olcrtc`.
  - `tunnel_core.go` & `provider_geo_core.go` — PacketTunnel lifecycle and provider geo `.dat` fetcher.
  - `provider_edition_test.go` — Unit tests for managed policy, autorouting, FakeIP/VPN dial selection, `waitProbeSOCKS`, bootstrap DoH, `serverDescription`.
- `Shared/` — Shared App/Extension Swift models: `AppGroup.swift` (dynamic App Group & `.appex` discovery for re-signed IPAs), `Models.swift`, `ProviderPolicy.swift` (`ManagedLedger`, `ManagedSubscriptionPolicy`, `ManagedRuntimePolicy`, `RequestIdentity`, `SecureDefaultsMigration`).
- `App/` — SwiftUI app layer: `VPNController.swift` (NE tunnel launch with inline config fallback & log IPC), `ProfileStore.swift` (subscriptions, ping, connection check), `ProbeNetwork.swift` (`NWPathMonitor` -> `RliosSetProbeInterface`), `ManagedBackupPolicy.swift`, `Diagnostics.swift`, `Views.swift`, `Subscriptions.swift`.
- `App/Mobile/` — Mobile UI screens & theme: `MobileHome.swift`, `MobileHomeLive.swift`, `MobileRouting.swift`, `ProviderRouteDetailView.swift`, `MobileSettings.swift`, `MobileTheme.swift`, `OrbView.swift`.
- `Tunnel/PacketTunnelProvider.swift` — `NEPacketTunnelProvider` reading inline/cached `active-config.json`, copying bundled `.srs` when `!hasSharedContainer`, handling IPC (`log`, `clear-log`, `stats`, etc.).
- `tests/provider-policy/main.swift` — Standalone Swift tests for policy, UA formatting, `strict_route`, managed names, and `AppGroup` provisioning resolution.

---

## 3. Agreed Architecture & UI/UX Rules

### Provider Edition Invariants (Non-Negotiable)
1. **Permanent Managed Mode (`hide-url: 1`)**: Once a subscription returns `hide-url: 1` (header or `#hide-url: 1` / `//hide-url: 1` body comment), it permanently latches into managed mode in an independent ledger (`managed_subscriptions.json` on iOS, Room/policy on Android). Never downgrades; corrupted ledger fails closed.
2. **Zero URL / Host / Config Leaks**: Managed subscription URLs, hosts, and server configs cannot be viewed, edited, copied, QR-shared, or exported in backups. Managed subscription names sanitize/redact managed domains; diagnostic logs redact managed URLs/hosts automatically.
3. **Provider Routing Priority & Immutability**:
   - Managed subscriptions require valid provider routing (INCY remote autorouting or Happ inline routing); fail closed before tunnel start if unavailable.
   - Users can inspect provider routing read-only (`ProviderRouteDetailView` / `ProviderRouteActivity`), never edit/disable it via Quick Route Switch when a managed server is active.
   - UI shows **only** the routing name from the JSON (`providerRouteDisplayName`), without a `"Маршрутизация провайдера:"` prefix.
4. **Locked Runtime Settings**:
   - Always ON and non-disableable: `block_quic`, `bypass_lan`, `strict_route` (`Строгий маршрут`, iOS enforced in Swift + Go), `subscription_hwid`.
   - Managed connections additionally force `lan_share=false`, `dashboard=false`, `stats=false`, ignore user route profiles, and keep WARP landing proxy allowed.
5. **Locked Request Identity**:
   - **iOS User-Agent**: `Happ/3.0/iOS RWPE-7XLESLA56TXZ44HQ92-<7-char-commit>` (base without commit hash if local unexpanded build).
   - **Android User-Agent**: currently `Happ/3.0 RWPE-7XLESLA56TXZ44HQ92` in `RequestIdentity.kt` (check if Android should also add `/Android` or stay as-is before changing).
   - Strict TLS (`allowInsecureRequests = false`), HWID headers enabled, UA/HWID/insecure-TLS UI toggles hidden/locked.

### UI/UX & Navigation Rules
- **Theme**: Dark glassmorphic UI matching RawlineMobile (`MobileGlass`, `OrbView`, `Geologica` font, round `FlagBadge` icons).
- **Server Rows**: When a server has a Happ/INCY `serverDescription`, show the sanitized description under the server name instead of the protocol subtitle.
- **Connection Check ("Проверить текущее подключение" on iOS)**: Show latency (`Успешно: N мс` / `н/д`) + **country flag and 2-letter code only** — **hide the exit IP address**.
- **Diagnostics placement (iOS)**: `HomeDiagnostics` renders directly under Connect controls / above the server list so VPN startup errors are immediately visible.

### Platform Constraints
- **iOS (`NEPacketTunnelProvider`)**:
  - ~50 MB jetsam memory ceiling: Xray runs lazily (`xrayIdleSeconds = 300`, `bufferSize = 4`), sing-box `oom-killer` service enabled, `UnderNetworkExtension=true`, `olcrtc` calls `UseConstrainedBuffers()`, no subprocesses allowed (all Go carriers linked in-process).
  - Re-signed/sideloaded IPAs often have rewritten bundle IDs or missing `group.app.rawline.ios` entitlements: `AppGroup.swift` dynamically discovers provisioned App Groups from `embedded.mobileprovision` and `.appex` bundle IDs from `PlugIns/`, `VPNController` passes `active-config.json` inline via `startVPNTunnel(options: ["config": ...])` (`<= 2 MB`), `PacketTunnelProvider` falls back to its own container + copies bundled `.srs` from the host `.app` + serves logs over IPC.
  - No per-app split tunneling and no in-app IPA self-updater on consumer iOS.
- **Android (`VpnService`)**:
  - Supports per-app split tunneling (`VpnAppGuard`, `PackageCache`), separate helper processes (`CarrierProcess`), in-app APK self-updater with V2 signature verification (`ApkSignatureV2Verifier`), and bundled GlobalSign Root R46 CA for Android `< 14`.

---

## 4. Current State

### Working Features
- **Android (`stable` @ `53b6132`)**:
  - Full Provider Edition suite: `hide-url: 1` managed mode & backup isolation, INCY/Happ autorouting + `ProviderGeoAssets`, pre-tunnel bootstrap DoH (`BootstrapDohResolver` with explicit `okhttp3.Dns`), `serverDescription`, locked `RequestIdentity`, `VpnAppGuard`, `olcrtc` ktalk TLS fix (GlobalSign Root R46), in-app signed APK self-updater, automated per-ABI signed GitHub Releases, upstream sync workflow (`1.2.6`).
- **iOS (`dev` @ `cd033ff`, CircleCI fully green)**:
  - Full Provider Edition core parity: `hide-url: 1` + `ManagedLedger`, domain redaction, backup isolation, INCY/Happ autorouting (including active-VPN FakeIP/NAT64 DNS handling & `#autorouting:` comments), pre-tunnel bootstrap DoH (`IP_BOUND_IF`/`IPV6_BOUND_IF`), `serverDescription` rendering, clean JSON routing name display, `strict_route` + `block_quic` + `bypass_lan` locked ON.
  - Re-signed/sideloaded IPA tunnel startup (dynamic App Group + `.appex` discovery, inline config handoff, IPC live logs, bundled `.srs` copy).
  - `olcrtc` ping reliability: `waitProbeSOCKS` readiness polling + `SetSocketProtector` (`IP_BOUND_IF`/`IPV6_BOUND_IF`) to bypass active third-party/Rawline VPNs.
  - Connection check hides exit IP while keeping country flag & code; User-Agent set to `Happ/3.0/iOS RWPE-7XLESLA56TXZ44HQ92-<commit>`.
  - Repo renamed to `RawlineProviderEdition/RawlineProviderEditioniOS`; CircleCI `m4pro.medium` pipeline cached & passing (`Rawline-unsigned.ipa` artifact in `build-app`).

### Half-Finished Features & Desktop Prep Status
- **Desktop (`RawlineProviderEditionDesktop`)**: **Not started yet** — no org repo created yet. Upstream `ttrroyy/Rawline` (C++20 / Qt6 / CMake / Go `core/`) is the planned base.
- **Android CI speed / caching**: Currently runs on GitHub Actions with `actions/cache` (subject to 10 GB / 7-day evictions and sequential `./gradlew` loop); CircleCI or Gradle `--build-cache` optimization was discussed but not yet implemented.
- **iOS Distribution**: Builds unsigned `Rawline-unsigned.ipa` on CircleCI (manual sideloading/re-signing); no Apple Developer Team signing or TestFlight workflow configured yet.

### Known Bugs / Watch Items
- **iOS `olcrtc` ping with another VPN on (`f156149`)**: Just shipped and built cleanly (`cd033ff`), **pending real-device verification** by user (suspected files if issues persist: `third_party/rawlinemobile/carriers/olcrtc/protect_bridge.go`, `go/rlios/bootstrap_doh_darwin.go`, `go/rlios/carrier_more_core.go`, `go/rlios/urltest_core.go`, `App/ProbeNetwork.swift`). Note: if a third-party VPN enforces iOS `includeAllNetworks = true`, iOS drops `IP_BOUND_IF` probes for all protocols.
- **iOS `providerRouteDisplayName` / `serverDescription` edge cases**: Verify on-device with live INCY/Happ subscriptions after `cd033ff`.
- **Android `RequestIdentity.kt` User-Agent parity**: Still `Happ/3.0 RWPE-7XLESLA56TXZ44HQ92` (does not yet have `/Android` or commit hash suffix if desired by backend).
- **iOS `docs/PROVIDER_EDITION.md`**: Still mentions old `Happ/3.0 RWPE-...` string and predates `strict_route` lock (minor doc drift).

---

## 5. Env Vars, Signing & External Services (Names Only)

### Android (`RawlineProviderEdition`)
- **GitHub Actions Secrets (Release Signing & Sync)**:
  - `ANDROID_KEYSTORE_BASE64` (alias: `SIGNING_KEYSTORE_B64`) — Base64-encoded release `.jks`/`.keystore`.
  - `ANDROID_KEYSTORE_PASSWORD` (alias: `SIGNING_STORE_PASSWORD`) — Keystore password.
  - `ANDROID_KEY_ALIAS` (alias: `SIGNING_KEY_ALIAS`) — Signing key alias.
  - `ANDROID_KEY_PASSWORD` (alias: `SIGNING_KEY_PASSWORD`) — Signing key password.
  - `UPSTREAM_SYNC_TOKEN` — PAT/token for automated upstream sync PRs/merges.
- **GitHub Actions Variables**:
  - `ANDROID_SIGNING_CERT_SHA256` — Expected release cert SHA-256 (verified fail-closed in CI and embedded as `UPDATE_SIGNER_SHA256` for the self-updater).
  - `MIN_PROVIDER_VERSION_CODE` — Monotonic versionCode floor.
  - `UPSTREAM_REPOSITORY`, `UPSTREAM_BASE_BRANCH`, `UPSTREAM_REF`, `UPSTREAM_SYNC_MODE`, `UPSTREAM_INCLUDE_PRERELEASES`, `AUTO_MERGE_UPSTREAM`, `AUTO_RELEASE_UPSTREAM` — Upstream sync workflow controls.

### iOS (`RawlineProviderEditioniOS`)
- **Xcode / Build Settings**:
  - `DEVELOPMENT_TEAM` — Apple Developer Team ID (empty in CI; unsigned build).
  - `RAWLINE_BUILD_COMMIT_HASH` — 7-char git SHA injected into `Info.plist` for User-Agent suffix.
  - `CURRENT_PROJECT_VERSION` — Build number (`CIRCLE_BUILD_NUM` in CI).
  - Entitlements / Identifiers: `app.rawline.ios`, `app.rawline.ios.tunnel`, `app.rawline.ios.widget`, App Group `group.app.rawline.ios` (dynamically discovered if re-signed).
- **GitHub Actions Secrets & Variables**:
  - `UPSTREAM_SYNC_TOKEN` — Token for `upstream-sync.yml`.
  - `IOS_MACOS_RUNNER` — Optional override for GitHub Actions macOS runner image.
  - `UPSTREAM_*`, `AUTO_MERGE_UPSTREAM` — Same upstream sync controls as Android.
  - (`RELEASE_APP_CLIENT_ID`, `RELEASE_APP_PRIVATE_KEY` exist in `ios.yml` only under upstream `ttrroyy/RawlineIOS` guard; unused in Provider Edition.)
- **External CI Service**:
  - **CircleCI (GitHub App integration)** on `RawlineProviderEdition/RawlineProviderEditioniOS` (`dev`), executor `mac-m4pro` (`m4pro.medium`, Xcode `27.1.0`). Uses `CIRCLE_REPOSITORY_URL` / `CIRCLE_SHA1` / `CIRCLE_BUILD_NUM` (note: GitHub App pipelines do **not** populate legacy `CIRCLE_PROJECT_USERNAME`/`CIRCLE_PROJECT_REPONAME`).

### External Runtime Services
- Remote INCY/Happ autorouting & provider geo endpoints (HTTPS-only, SSRF-validated).
- DoH endpoints for bootstrap resolution (default `https://dns.google/dns-query` or provider-specified).
- Connection check endpoints: `https://www.google.com/generate_204` (latency) and `https://ipwho.is/` -> `https://ipinfo.io/json` (country code).
- Bundled rule-set mirrors / `SagerNet/sing-box-dashboard` (fetched at CI build time with SHA-256 verification).

---

## 6. Ordered Next Tasks

1. **On-Device Verification of iOS `cd033ff`**:
   - Install `Rawline-unsigned.ipa` from CircleCI `build-app` artifacts and verify: (a) `olcrtc` ping works while another VPN is active, (b) "Проверить текущее подключение" shows ping + country flag/code without IP, (c) User-Agent sends `Happ/3.0/iOS RWPE-7XLESLA56TXZ44HQ92-<commit>`, (d) `strict_route` stays locked ON and clean JSON route name displays.
2. **Speed Up Android CI Caching**:
   - Either add a cached `.circleci/config.yml` to `RawlineProviderEdition` or optimize `.github/actions/android-build/action.yml` (single `./gradlew --build-cache` invocation, cache `routeprofiles` / `sing-box-dashboard` / `Rawline` checkout, avoid 10 GB cache eviction churn).
3. **Sync Android & iOS Minor Parity Items**:
   - Confirm whether Android User-Agent should be updated to match platform tag (`Happ/3.0/Android ...`) and whether Android should also lock `strict_route` / hide exit IP in connection check.
   - Update `docs/PROVIDER_EDITION.md` in iOS to reflect `strict_route` lock and `Happ/3.0/iOS` UA.
4. **Desktop Rollout (`RawlineProviderEdition` Desktop — fork of `ttrroyy/Rawline`)**:
   - **Step 4.1**: Fork `ttrroyy/Rawline` into `RawlineProviderEdition` org; add `upstream-sync.yml` and CI builds for Windows, macOS, and Linux (with caching for Go `core/`, Qt6, and native carriers).
   - **Step 4.2**: Port Provider Edition Go logic (`incy_autorouting`, `server_address_resolve` / bootstrap DoH, `serverDescription`, `ManagedRuntimePolicy` config locks) into `core/` (shared with iOS/Android patterns).
   - **Step 4.3**: Port Provider Edition UI/persistence policies into Qt6 C++ (`hide-url: 1` permanent managed ledger, URL/config/log redaction, backup isolation, read-only provider route viewer, locked `RequestIdentity` UA `Happ/3.0/<OS> RWPE-7XLESLA56TXZ44HQ92-<commit>`, locked `block_quic`/`bypass_lan`/`strict_route`).
   - **Step 4.4**: Point desktop `updater/` to the new `RawlineProviderEdition` desktop GitHub Releases repo with signed/verified release checks.

---

## 7. Additional Agent Operational Notes

- **Git Author & Branches**: Commit with the repo owner's identity (`soldout22 <362278134+soldout22@users.noreply.github.com>`). Android default branch is `stable`; iOS default branch is `dev`.
- **iOS Build-Tagged Go Files (`//go:build rlios_core`)**: `go test ./...` and `go vet ./...` on Linux/macOS do **NOT** compile `*_core.go` files tagged `rlios_core` because they import `RawlineCore/mobile` and `RawlineCore/carriers/*`. Whenever changing any shared helper signature in `go/rlios/` (e.g., `safeHTTPSClient`, `waitProbeSOCKS`, `hasActiveVPNInterface`), ALWAYS grep all `*_core.go` files to avoid breaking `gomobile bind` in CircleCI `build-core`.
- **iOS `gofmt` Strictness**: Both CircleCI `go-test` and GitHub Actions `Go tests (rlios)` fail immediately on any `gofmt -l .` diff (including `var (...)` alignment). Always run `gofmt` before pushing.
- **CircleCI Free Plan Concurrency**: Only 1 macOS VM runs at a time, so `build-core`, `build-aivpn`, and the 5 `build-rust-*` matrix jobs execute sequentially on cold cache, then restore in seconds on warm cache. Changing `go/rlios/` only invalidates `build-core` (not Rust/Aivpn caches).
- **Upstream Merge Hygiene**: Keep Provider Edition changes modular (dedicated files like `ProviderPolicy.swift`, `incy_autorouting.go`, `BootstrapDohResolver.kt`, `ManagedBackupPolicy.*`) so `upstream-sync.yml` merges from `ttrroyy/RawlineMobile` and `ttrroyy/RawlineIOS` stay low-conflict.
- **Security**: Never commit or log tokens, keystores, mobileprovisions, or live provider subscription URLs.
