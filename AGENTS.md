# AGENTS.md — Rawline Provider Edition (Android repo)

Code wins over `HANDOFF.md`. Keep changes small, modular, and merge-friendly with upstream.

## Stack & platforms
- **Android (this repo, branch `stable`):** Kotlin/Java, AndroidX/Material/Room (KSP), OkHttp/Coroutines; package `app.rawline.mobile`; Kotlin 2.0.21, AGP 8.8.1, Gradle 8.10.2, compile/targetSdk 35, minSdk 24, buildTools 35.0.1, JDK 17, NDK 28.2.13676358, gomobile v0.1.13; flavors `oss`/`fdroid`; ABIs `arm64-v8a`/`armeabi-v7a`/`x86_64`; version/pins in `nb4a.properties`.
- **iOS (sibling `../RawlineProviderEditioniOS`, branch `dev`):** Swift 5/SwiftUI iOS 16+, NetworkExtension (`PacketTunnelProvider`), WidgetKit, XcodeGen, Xcode 27.1.0 (CircleCI `m4pro.medium`); Go 1.27.2 `go/rlios`, gomobile v0.1.13 `RawlineCore.xcframework`, Rust transport XCFrameworks; pins in `core.properties`.
- **Desktop (planned fork of `ttrroyy/Rawline`; not provisioned here):** C++20 + Qt6 (`Widgets`, `Network`, `LinguistTools`, Linux `DBus`), CMake >=3.20, Go `core/` daemon/RPC, `updater/` for Windows/macOS/Linux. No Desktop tree exists yet.
- **Shared core:** Go 1.27.2 Rawline `core/` embedding sing-box 1.15.0-beta.5 + Xray 26.12.22 + native carriers; Android uses `app/libs/RawlineCore.aar` built by CI; native Android carriers run as isolated helper binaries (`CarrierProcess`), while iOS links carriers in-process (no subprocesses).

## Commands
- **Pure checks (run in Linux Codespace after edits; Go 1.27.3 works here):**
  ```bash
  python3 buildScript/test_release_tag.py && python3 buildScript/test_release_metadata.py && python3 scripts/test_csqtt_compat_archive.py && python3 scripts/test_log_redactor_icu.py && python3 scripts/check_settings_keys.py
  cd carriers/sstp && go test -race -count=1 ./... && go vet ./...
  ```
  `carriers/sstp` is the only standalone Go module here; root `go test ./...` is invalid.
- **Android Gradle (Linux/macOS CI with JDK17 + SDK35/buildTools 35.0.1 + NDK 28.2.13676358 + Go 1.27.4 native carriers + prebuilt AAR/carriers; cannot run in this Codespace as provisioned):**
  ```bash
  python3 scripts/stage_native_transports.py   # plus .github/actions/android-build prerequisites: RawlineCore.aar, qWDTT/FreeTurn/olcRTC, routeprofiles, dashboard
  ./gradlew app:testOssDebugUnitTest
  ./gradlew app:assembleOssDebug
  ./gradlew app:assembleOssDebugAndroidTest
  ./gradlew app:lintOssDebug
  ```
  Run Gradle tasks one at a time (Room/KSP variants cannot run together). CI is `.github/workflows/ci.yml` via `.github/actions/android-build`; lint is warnings-as-errors. Go pins: 1.27.2 for core/SSTP, 1.27.4 for native carriers.
- **iOS (sibling repo; Go checks work on Linux, Swift/Xcode builds require macOS/CircleCI):**
  ```bash
  cd ../RawlineProviderEditioniOS/go/rlios && test -z "$(gofmt -l .)" && go vet ./... && GOOS=darwin GOARCH=arm64 go vet ./... && go test -count=1 ./...
  # macOS: Swift policy tests
  swiftc Shared/MaxRenewal.swift tests/max-renewal/main.swift -o /tmp/max-renewal && /tmp/max-renewal
  swiftc Shared/AppGroup.swift Shared/Models.swift Shared/ProviderPolicy.swift App/ManagedBackupPolicy.swift tests/provider-policy/main.swift -o /tmp/provider-policy && /tmp/provider-policy
  ```
  Full unsigned IPA (macOS/CircleCI only, `.circleci/config.yml`); fetch Rawline at `RAWLINE_CORE_REF` and run from the iOS repo root:
  ```bash
  bash scripts/build_core_ios.sh <Rawline-checkout> "$PWD/Frameworks"
  bash scripts/build_aivpn_ios.sh "$PWD/Frameworks"
  for lib in csqtt csqtt-compat csqttr csqtt26 slipstream; do bash scripts/build_rust_ios.sh "$lib" "$PWD/Frameworks"; done
  bash scripts/fetch_rulesets.sh && xcodegen generate
  xcodebuild -project Rawline.xcodeproj -scheme Rawline -configuration Release -sdk iphoneos -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO RAWLINE_BUILD_COMMIT_HASH="$(git rev-parse --short=7 HEAD)" build
  ```
- **Desktop (planned):** no repo/build yet; once provisioned use CMake/Qt6 build and Go `core/` tests/vet.

## Repository map
- **Cross-platform business/policy (put new rules here; port/shared Go for Desktop):** `app/src/main/java/.../policy/` (`ManagedSubscriptionPolicy`, `ManagedRuntimePolicy`, `SubscriptionAccessPolicy`), `group/` (`RequestIdentity`, `SubscriptionFetch`/`Client`/`Refresh`/`Reconcile`, `SubscriptionMetadata`, `ProviderRouteStore`, `ServerAddressResolve`), `route/` (`IncyAutoroutingFetcher`, `ProviderRouting`, `ProviderRouteProfiles`, `ProviderGeoAssets`, `RouteProfile`, `RuleSets`), `outbound/config/` (`ChainBuilder`, `ConfigGenerator`, `XrayExplicitRouting`, `ProfileProvider`), `bg/proto/` (`BootstrapDohResolver`, `ServerAddressPatcher`), `database/backup/` (`ManagedBackupPolicy`, `DesktopSchema`).
- **Android platform/UI:** `app/src/main/java/.../ui/` (`MobileHomeFragment`, `MobileGlass`, `MobileOrbArtwork`, `SubscriptionInfoCard`, `ProviderRoutingActivity`, `ManagedSettingsUi`, `RouteQuickSwitch`), `bg/` (services, `CarrierProcess`), `database/` (Room entities/DAOs/`DataStore`), `widget/` (`StatsBar`/`ExitIp`), `update/` (V2-verified self-updater); `app/src/main/AndroidManifest.xml`, `res/`, `aidl/`, `assets/`.
- **Build/integration:** `nb4a.properties`, `buildSrc/`, `app/build.gradle.kts`, `gradle/`, `scripts/` (core patching + carrier build/stage + pure tests), `core-patches/`, `carriers/` (SSTP Go module), `.github/actions/`, `.github/workflows/`, `docs/`, `HANDOFF.md`; generated/ignored: `app/libs/`, `app/src/main/assets/{routeprofiles,schema,sb-dashboard}/`, `deployment/` (NDK carriers), `build/`.
- **iOS sibling layout:** `Shared/` (`ProviderPolicy.swift` is core policy), `go/rlios/` (Go facade/config/routing/subscriptions; `*_core.go` uses `//go:build rlios_core` and binds RawlineCore, skipped by plain Go checks—grep callers after signature changes), `App/` (SwiftUI, `App/Mobile/`), `Tunnel/PacketTunnelProvider.swift`, `Widget/`, `tests/provider-policy/main.swift`, `scripts/`, `.circleci/config.yml`.
- **Desktop planned layout:** future `core/` Go daemon/RPC (target for shared business rules), Qt6 C++ UI, `updater/`. Keep `database/backup/DesktopSchema.kt` in sync with Desktop SQLite schema.

## Non-negotiable Provider Edition rules
- **Managed subscriptions (`hide-url: 1`):** strict `"1"` only (Android reads HTTP header; iOS also accepts leading `#hide-url: 1` / `//hide-url: 1` body comment). Once latched, never downgrades; durable ledger/column fails closed when corrupt. Managed URLs, hosts, configs, tokens and credentials never appear in UI, logs, diagnostics, QR/copy/share, or backups; names and log errors redact URLs/hosts. Backups exclude managed data; restore preserves live managed groups verbatim and drops incoming managed/conflicting groups.
- **Provider routing:** managed subs require valid INCY remote autorouting or Happ inline routing; fail closed before tunnel start when missing/invalid, retain last-known-good on refresh failure, ignore/disable group/global/user routes and provider `off` commands; provider per-app policy overrides user settings. Show read-only viewer (`ProviderRoutingActivity` details / iOS `ProviderRouteDetailView`); `RouteQuickSwitch` must not edit/disable managed routing. Display route name from JSON `name`/`Name` (fallback provider), never provider app name; iOS `providerRouteDisplayName` is unprefixed (Android card label keeps localized prefix).
- **Runtime/request identity locks:** always ON: `block_quic`, `bypass_lan`, `strict_route`, `subscription_hwid`, HTTP proxy auth, strict TLS (`allowInsecureRequests=false`), HWID headers, default uTLS/no system-CA for Xray. Managed adds TUN + extended TUN0 guard, loopback-only random ports, `lan_share=false`, `dashboard=false`, `stats=false`, API/Clash disabled, no custom inbounds. WARP landing proxy allowed. UA base `RWPE-7XLESLA56TXZ44HQ92` + 7-char commit: Android `Happ/3.0 RWPE-7XLESLA56TXZ44HQ92-<commit>` (no `/Android` currently); iOS `Happ/3.0/iOS RWPE-7XLESLA56TXZ44HQ92-<commit>`. Lock UA/HWID/TLS toggles.
- **XHTTP/core routing:** XHTTP and REALITY VLESS run on Xray (not sing-box); sing-box↔Xray transitions use authenticated loopback SOCKS bridges with random ports. Preserve XHTTP host/path/mode/headers/extra/xmux and `downloadSettings` on import; apply `dialerProxy`, interface binding and system-CA policy to both upload and download legs. Full provider Xray configs keep provider routing/balancers/blocks while explicit proxy traffic cannot fall through provider `freedom` rules (`XrayExplicitRouting`; iOS `groups.go`). Pre-tunnel bootstrap DoH must patch server hostnames incl. XHTTP download leg, preserve SNI/Host, and keep HTTPS/SSRF/redirect/size guards.
- **UI/UX:** dark glassmorphic RawlineMobile look (glass/orb, Geologica, flag badges). Server rows show sanitized `serverDescription` under name instead of protocol subtitle. Connection check shows latency + country flag/name/code only, never exit IP (Android `StatsBar`/`ExitIp`; iOS `currentExit`). iOS `HomeDiagnostics` sits directly under connect controls above server list.
- **Cross-platform:** new business logic must stay platform-agnostic (policy layers or shared Go/core logic) and be enforced at runtime, not just UI, so Desktop can adopt it. Keep Provider Edition files modular to reduce upstream-sync conflicts; preserve gomobile/AAR and Linux Go test compatibility.

## Guardrails
- Never commit signing keys/keystores, `.env*`, provisioning profiles/certificates, tokens, live provider subscription URLs, or build artifacts (APKs/AABs/AARs, `build/`, `deployment/`, generated assets); secrets live only in CI env. Permanent release signing is required; never generate ephemeral release keys.
- Always run available checks/tests after edits (pure Python + SSTP Go here; full Android Gradle/lint/unit tests in CI; iOS Go + Swift policy tests + CircleCI build on macOS/CI). Do not claim unavailable builds ran.
- Preserve existing tracked files and unrelated user changes; commit with repo owner identity (`soldout22 <362278134+soldout22@users.noreply.github.com>`) on Android `stable` / iOS `dev`.
