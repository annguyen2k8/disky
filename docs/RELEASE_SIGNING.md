# Disky — Release Signing & Distribution Workflow

This document defines the release APK signing configuration, local/CI credential provisioning, and cryptographic verification workflow for `de.felixnuesse.disky` (`app/build.gradle.kts`).

---

## 1. Root Cause of Prior Unsigned Release Builds

Prior to this configuration, `app/build.gradle.kts` (`buildTypes.release`) defined no `signingConfig`, causing `./gradlew assembleRelease` to emit an unsigned `disky-release-v2.2.0.apk` (`apksigner verify` failed with `ERROR: Missing META-INF/MANIFEST.MF`). Unsigned APKs are rejected by Android `PackageManager` (`INSTALL_PARSE_FAILED_NO_CERTIFICATES`).

---

## 2. Signing Configuration Design (`app/build.gradle.kts`)

The release signing configuration enforces the following invariants:
- **Zero Hard-Coded Credentials or Keystores:** No keystores, passwords, or key aliases are stored in the repository. `.gitignore` explicitly excludes `*.keystore`, `*.jks`, `*.p12`, `*.pfx`, `signing.properties`, and `keystore.properties`.
- **No Debug Fallback:** `buildTypes.release` never falls back to `signingConfigs.debug`.
- **External Properties or Environment Variables:** Supports all four required credentials via Gradle properties (`-P` or user `~/.gradle/gradle.properties`) or environment variables:
  1. `DISKY_RELEASE_STORE_FILE` (path to `.p12`/`.jks`/`.keystore`; relative paths resolve from repository root)
  2. `DISKY_RELEASE_STORE_PASSWORD`
  3. `DISKY_RELEASE_KEY_ALIAS`
  4. `DISKY_RELEASE_KEY_PASSWORD`
- **Strict Failure Semantics:**
  - Partial configuration (1–3 keys provided) fails immediately during Gradle configuration with `Incomplete release signing configuration` listing only the missing key names (never credential values).
  - Missing `DISKY_RELEASE_STORE_FILE` target path fails immediately.
  - Invoking `assembleRelease`, `bundleRelease`, `packageRelease`, `packageReleaseUniversalApk`, or `signReleaseBundle` without credentials fails via `gradle.taskGraph.whenReady` unless `-PallowUnsignedRelease=true` (or `DISKY_ALLOW_UNSIGNED_RELEASE=true`) is explicitly passed.
- **Preserved Development & F-Droid Workflows:** `assembleDebug`, `testDebugUnitTest`, `lint`, and `lintDebug` succeed without release credentials; unsigned F-Droid / local builds remain supported via `-PallowUnsignedRelease=true`.

---

## 3. Generating a Production Release Keystore

No production release keystore exists in this repository or environment. Generate and store the production keystore **outside** the repository (for example in an encrypted vault or `~/.android/keystores/`):

```bash
mkdir -p ~/.android/keystores
chmod 700 ~/.android/keystores

keytool -genkeypair -v \
  -keystore ~/.android/keystores/disky-release.p12 \
  -storetype PKCS12 \
  -keyalg RSA \
  -keysize 4096 \
  -validity 10000 \
  -alias disky_release
```

Record the SHA-256 certificate fingerprint from `keytool -list -v` and back up the keystore and passwords securely offline. **Loss of the release keystore prevents publishing updates to existing installs with the same `applicationId`.**

---

## 4. Building & Signing a Release APK

### Option A: Environment Variables (Recommended for CI/CD Secrets)
```bash
export DISKY_RELEASE_STORE_FILE="/secure/path/disky-release.p12"
export DISKY_RELEASE_STORE_PASSWORD="<store-password>"
export DISKY_RELEASE_KEY_ALIAS="disky_release"
export DISKY_RELEASE_KEY_PASSWORD="<key-password>"

./gradlew assembleRelease
```

### Option B: External Gradle Properties (`~/.gradle/gradle.properties` or CLI)
```bash
./gradlew assembleRelease \
  -PDISKY_RELEASE_STORE_FILE="/secure/path/disky-release.p12" \
  -PDISKY_RELEASE_STORE_PASSWORD="<store-password>" \
  -PDISKY_RELEASE_KEY_ALIAS="disky_release" \
  -PDISKY_RELEASE_KEY_PASSWORD="<key-password>"
```

### Option C: Explicit Unsigned Build (F-Droid / Local Packaging Verification)
```bash
./gradlew assembleRelease -PallowUnsignedRelease=true
```

---

## 5. Cryptographic Verification Checklist

Always verify the signed APK before distribution or installation:

```bash
# 1. Verify APK signature schemes and certificate fingerprint
java -jar "$ANDROID_HOME/build-tools/35.0.0/lib/apksigner.jar" verify --verbose --print-certs \
  app/build/outputs/apk/release/disky-release-v2.2.0.apk

# 2. Verify package identity, version, and permissions
aapt2 dump badging app/build/outputs/apk/release/disky-release-v2.2.0.apk
aapt2 dump permissions app/build/outputs/apk/release/disky-release-v2.2.0.apk

# 3. Record release APK SHA-256 checksum
sha256sum app/build/outputs/apk/release/disky-release-v2.2.0.apk
```

---

## 6. Automated Release Artifact Verification Script

Use `scripts/verify-release-apk.sh` to enforce reproducible artifact checks (`sha256sum`, `aapt2 dump badging`, `aapt2 dump permissions`, DEX class presence, rejection of debug APKs, and `apksigner verify --verbose --print-certs`):

```bash
# Verify a signed release APK (fails if unsigned or debug-named)
bash scripts/verify-release-apk.sh app/build/outputs/apk/release/disky-release-v2.2.0.apk

# Verify an explicit unsigned local/F-Droid APK build
bash scripts/verify-release-apk.sh --allow-unsigned app/build/outputs/apk/release/disky-release-v2.2.0.apk
```

---

## 7. Backup, Recovery & Key Rotation Policy

- **Offline Encrypted Backup:** Store at least two encrypted backups of `disky-release.p12` (e.g., hardware-encrypted USB / password manager vault) in physically separate locations.
- **Credential Separation:** Never store the keystore file and its passwords (`DISKY_RELEASE_STORE_PASSWORD`, `DISKY_RELEASE_KEY_PASSWORD`) in the same repository, build log, or plaintext configuration file. In CI/CD, inject them strictly as masked secret variables.
- **Certificate Fingerprint Verification:** Record the production certificate's SHA-256 fingerprint immediately upon generation:
  ```bash
  keytool -list -v -keystore /secure/path/disky-release.p12 -alias disky_release | grep -E "SHA256:|Owner:|Valid"
  ```
  Verify that `apksigner verify --print-certs` output on every release candidate matches that recorded SHA-256 digest before distribution.
- **Compromise or Rotation (`APK Signature Scheme v3`):** `app/build.gradle.kts` enables v1, v2, and v3 signing. If key rotation becomes necessary on Android 9+ (`minSdk = 30`), generate a signing certificate lineage with `apksigner rotate` using the original signing key before retiring the old key; without the original key or lineage, existing users cannot perform an in-place upgrade.
