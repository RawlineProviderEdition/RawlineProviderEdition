# Persistent APK Signing & Release Pipeline

Android verifies package upgrades using the APK signing certificate. Changing signing keys breaks in-place upgrades for all existing users. Rawline Provider Edition therefore **never** generates ephemeral signing keys in CI and **never** publishes unsigned APKs as production releases.

## One-Time Keystore Generation (Offline, Local Machine)

Generate a permanent PKCS#12 release keystore once on a secure workstation and back it up in your secret manager / password vault:

```bash
keytool -genkeypair \
  -v \
  -storetype PKCS12 \
  -keystore rawline-provider-release.p12 \
  -alias rawline-provider \
  -keyalg RSA \
  -keysize 4096 \
  -validity 10000
```

Encode the keystore to Base64 (single line, no line wraps) and record its SHA-256 certificate fingerprint:

```bash
base64 -w 0 rawline-provider-release.p12 > rawline-provider-release.p12.b64

keytool -exportcert -keystore rawline-provider-release.p12 -alias rawline-provider \
  | sha256sum | awk '{print $1}'
```

> **Never commit** `.p12`, `.jks`, `.keystore`, `.b64`, or signing passwords to Git.

## Required GitHub Actions Secrets & Variables

Configure the following in **Settings → Secrets and variables → Actions**:

### Required Secrets (choose either naming convention; `ANDROID_*` takes precedence)

| Preferred Secret Name | Upstream-Compatible Alias | Value |
|---|---|---|
| `ANDROID_KEYSTORE_BASE64` | `SIGNING_KEYSTORE_B64` | Base64-encoded PKCS#12 keystore |
| `ANDROID_KEYSTORE_PASSWORD` | `SIGNING_STORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | `SIGNING_KEY_ALIAS` | Key alias inside keystore |
| `ANDROID_KEY_PASSWORD` | `SIGNING_KEY_PASSWORD` | Key password (defaults to keystore password if omitted) |

### Optional Recommended Variable (Certificate Pin Guard)

| Repository Variable | Purpose |
|---|---|
| `ANDROID_SIGNING_CERT_SHA256` | Expected lowercase 64-hex SHA-256 certificate fingerprint. If set, both the Gradle build step and `release_assets.py` abort immediately if the signing certificate does not match. |

## What the Release Pipeline Verifies & Publishes

Triggered automatically after `RawlineMobile CI` passes on `stable`, or manually via `workflow_dispatch` (`publish: true` or `false`):

1. **Fail-closed signing check**: If signing secrets are absent, the release workflow fails cleanly without creating a GitHub Release or distributing unsigned APKs.
2. **Distinct tags & monotonic `versionCode`**:
   - Tags use the Provider Edition namespace `provider-v<VERSION_NAME>-<shortsha>` so they never collide with upstream `rawline-*` tags.
   - `versionCode` is computed monotonically across repeated Provider Edition releases on the same upstream `VERSION_NAME` (`VERSION_CODE * 1000 + buildNumber`, incrementing safely while rejecting duplicates for the same commit SHA).
3. **Per-ABI signed APKs**:
   - `RawlineProvider-<version>-arm64-v8a.apk`
   - `RawlineProvider-<version>-armeabi-v7a.apk`
   - `RawlineProvider-<version>-x86_64.apk`
   - `RawlineProvider-<version>-universal.apk`
4. **Cryptographic & metadata verification (`buildScript/release_assets.py`)**:
   - Runs `apksigner verify --verbose --print-certs` on every APK.
   - Verifies every APK is signed by the exact same single certificate (and matches `ANDROID_SIGNING_CERT_SHA256` if configured).
   - Verifies `aapt2 dump badging` package name, `versionCode`, `versionName`, `minSdk`, and native ABI list (`arm64-v8a`, `armeabi-v7a`, `x86_64`, and all three in `universal`).
   - Generates `SHA256SUMS` and `rawline-update.json` (with source commit SHA, upstream stable commit SHA, ABI manifest, and signer fingerprint — zero private URLs or secrets).
5. **Artifact-only mode (`publish: false`)**: Still builds, signs, and cryptographically verifies all four APKs and uploads them as workflow artifacts without publishing a GitHub Release.
