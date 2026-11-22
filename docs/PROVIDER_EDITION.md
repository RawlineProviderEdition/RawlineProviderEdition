# Rawline Provider Edition

Rawline Provider Edition is a provider-controlled Android VPN client built on the official `stable` branch of `ttrroyy/RawlineMobile`. It enforces strict managed-subscription protections whenever a provider subscription activates managed mode while preserving normal upstream behavior for ordinary user-managed subscriptions and manual profiles.

## Managed Subscription Activation & Durable Persistence

- **Activation signal**: Receiving HTTP response header `hide-url: 1` (case-insensitive) latches a subscription into **provider-managed mode**.
- **Durable database authority**: Managed state is stored in a dedicated SQLite/Room column `groups.provider_managed INTEGER NOT NULL DEFAULT 0` (Room schema v19, `MIGRATION_18_19`), independent of `sub_options_json`.
  - Migration `18 -> 19` adds `groups.provider_managed`, atomically backfills `1` for legacy `managed_by_provider: true` groups, and conservatively classifies corrupted non-empty legacy `sub_options_json` as `1`.
  - Existing `provider_managed = 1` rows are never overwritten with `0`.
  - `hide-url: 0`, missing headers, failed refreshes, UI edits, backup restores, or process restarts can never downgrade a managed subscription.
  - If durable latch persistence fails inside the database transaction during import, the import aborts rather than falling back to unmanaged mode.
  - Corrupted `sub_options_json` on a subscription group fails closed (`parseCorrupted = true`) and is treated as managed for export/backup protection.

## Configuration Confidentiality

For managed subscriptions and their member profiles:
- Subscription URLs, tokens, credentials, and provider metadata are never displayed, copied, shared, QR-encoded, or exported.
- Raw profile configs, outbound JSON, share links, QR codes, multi-select link copy, diagnostics dumps, and logcat exports redact or exclude managed subscription details.
- Users may still switch between nodes, run latency/ping checks, view traffic/expiry status, trigger refreshes, and delete the managed subscription group (which atomically deletes owned resources and removes managed state).

## Backup & Restore Protection

- **Backup export**: Automatically excludes managed groups, their member profiles, their tab/order metadata, and managed routing/app policies using `groups.provider_managed` as primary authority (failing closed on corrupt JSON). Normal user groups and profiles export normally.
- **Backup restore**: Preserves existing live managed groups and their member profiles verbatim, strips any managed groups crafted into incoming backup archives, remaps colliding group/profile IDs and selection keys (`current_group`, `remember_id`), and drops incoming groups whose URL duplicates a live managed subscription.

## INCY Autorouting & Provider App Policies

- **INCY remote autorouting**:
  - Parses `autorouting` HTTP response headers (case-insensitive) and inline `incy://autorouting/(add|onadd|off)/...` links without mis-splitting nested HTTPS URLs (raw or percent-encoded).
  - Fetches remote JSON strictly over HTTPS with manual redirect handling (no HTTP downgrades), public-IP/SSRF validation on every hop (blocking loopback, RFC1918, link-local, CGNAT, IPv6 ULA, multicast, IPv4-mapped private, and `localhost`), connect/read/call timeouts, HTTP 2xx enforcement, a 2 MiB streaming cap, full JSON & routing profile validation before persistence, and redacted log URLs (`https://host/[redacted]`).
  - Preserves exact INCY fields and DNS semantics (`RemoteDNSType: "DoU"` keeps plain UDP `RemoteDNSIP`, `DoH` uses `DNSDomain`, `DoT` uses `tls://`, plus `FakeDNS`, `GlobalProxy`, `UseChunkFiles`, `RouteOrder`, `DomainStrategy`, `Geositeurl`, `Geoipurl`, `id`, `isDefault`, and empty `LastUpdated: ""`).
  - Deduplicates provider-owned profiles by INCY `id` + source + subscription ownership so refreshes update cleanly without duplicates.
  - Downloads GeoSite/GeoIP files safely (HTTPS-only, validated redirects, size limits, validation before atomic rename, retaining last-known-good on failure).
  - In managed mode: provider routing overrides group and global routes unconditionally, ignores `off` commands, retains last-known-good on failed refreshes, and fails closed if required initial routing is missing or invalid.
- **Per-app proxy policies**:
  - Supports `per-app-proxy-enable`, `per-app-proxy-mode` (`proxy`/`on`, `bypass`, `off`), `per-app-proxy-list-set`, `per-app-proxy-list`, and `per-app-proxy-list-invert`.
  - Accepts CSV/newline lists, `base64:<encoded>`, and bare Base64 package lists (preserving both installed and not-yet-installed package names).
  - Managed subscriptions enforce provider per-app policy unconditionally, retain last-known-good on invalid/absent updates, and fail closed if required initial policy is invalid.

## Mandatory Managed VPN Security Enforcement

When connecting to a profile in a managed subscription:
- **TUN mode** (`vpnMode = true`, `enableTunRouting = true`) and **extended TUN0 protection** (`blockUnownedTun` on Android 10+, `blockUnownedTunStrict = true`) are locked ON.
- **Random local loopback ports** are allocated dynamically with zero fallback to fixed ports (failing closed if allocation fails).
- **Local inbound exposure is disabled**: loopback-only (`127.0.0.1`), `lanSharingEnabled = false`, `mixedAuth = true`, `httpProxyEnabled = false`, empty `customInboundJson`, and Clash/Core API ports disabled.
- All security-critical settings are enforced both in the UI (read-only/locked) and at runtime inside `ManagedRuntimePolicy`.
