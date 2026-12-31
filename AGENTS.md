# PocketKit Agent Guardrails

Read [POCKETKIT_UPDATE_ARCHIVE.md](POCKETKIT_UPDATE_ARCHIVE.md) before making non-trivial edits. This file summarizes the hard constraints for automated coding agents (including Stitch Loop).

## Repository & Branch Policy

- **Active default branch**: `master`. Always branch from and target PRs to `master`. **Never** target or push to the historical `main` branch.
- **Pull requests only**: Never auto-merge or push directly to `master`. Every change must pass `.github/workflows/ci.yml`.
- **PR titles & labels**: Prefix new user-facing features with `feat:` (or add the `feature` label) so `release.yml` ships immediately after auto-merge; routine fixes and refactors batch automatically into weekly/5-PR releases.
- **High-risk paths**: PRs touching `.github/`, `AGENTS.md`, `POCKETKIT_UPDATE_ARCHIVE.md`, Gradle build files/wrapper, `AndroidManifest.xml`, `app/libs/`, or `tools/fetch-libbox.py` are automatically flagged `needs-human` and held for review.
- **Never commit**: `app/libs/libbox-1.14.3.aar`, `dist/*.apk`, `*.keystore`, `*.jks`, `.scratch/`, `local.properties`, subscription URLs, credentials, or private tokens.

## Architecture & Hard Prohibitions

- **Tech stack**: Pure **Java 17** Android Views (`compileSdk 36`, `minSdk 26`, `targetSdk 36`, AGP `8.13.0`, Gradle `8.14.3`). **Do not introduce Kotlin or Jetpack Compose.**
- **Hard prohibitions**:
  1. **Never add a standalone `bcprov` JAR**: `pdfbox-android` already brings `org.bouncycastle:bcprov-jdk15to18` transitively; adding `bcprov-jdk18on` breaks `checkDebugDuplicateClasses`.
  2. **Never replace OkHttp with `HttpURLConnection` for WebDAV**: Android's `HttpURLConnection` rejects `PROPFIND`/`MKCOL`/`MOVE`.
  3. **Preserve the pure-Java boundary in `proxy/`**: `ProxyConfig`, `ProxyRules`, `SrsRuleSet`, `ProxyProfileManager`, and `ProxyRulesStore` must not import Android UI classes or `io.nekohasekai.libbox.*`.
  4. **Explicit `android:exported`**: Every Android component with an `<intent-filter>` must explicitly declare `android:exported` (`targetSdk 36`).
- **Sync requirements**:
  - Adding/removing/renaming tools must stay in sync with `app/src/main/assets/selected-tools.json`.
  - Updating bundled `.srs` rule sets must stay in sync with `app/src/main/assets/rules/manifest.json` and `additional-notices.txt`.
  - Any dependency release asset (e.g. `deps-libbox-1.14.3`) must be marked `--prerelease --latest=false` so in-app `RepositoryUpdater` (`/releases/latest`) is never disrupted.

## Cloud / Local Build & Verification

- **Mandatory NDK prerequisite**: Local and cloud builds require Android NDK `28.0.13004108` (`sdkmanager "ndk;28.0.13004108"` or Android SDK Manager) so Gradle can compile the `:uvc-native` subproject (`libUVCCamera.so`, `libuvc.so`, `libusb100.so`, `libjpeg-turbo1500.so`) with 16 KiB ELF `PT_LOAD` alignment.

```bash
# 0. Ensure Android SDK 36, build-tools 36.0.0, and NDK 28.0.13004108 are installed
"${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager" "platforms;android-36" "build-tools;36.0.0" "ndk;28.0.13004108"

# 1. Fetch prebuilt libbox-1.14.3.aar (uses existing local file if present)
python3 tools/fetch-libbox.py

# 2. Build debug APK and run JUnit 4 unit tests
mkdir -p .scratch
./gradlew --console=plain :app:resolveToolDependencies :app:assembleDebug :app:testDebugUnitTest

# 3. Run portable host self-tests (deterministic offline suites; pass --live-network or RUN_LIVE_NETWORK=1 to device-selftest for live HTTP checks)
python3 tools/startup-selftest/run.py
python3 tools/startup-selftest/insets_order.py
python3 tools/release-verify-selftest.py
python3 tools/release-coverage-selftest.py
python3 tools/verify-proxy-apk-selftest.py
python3 tools/browser-selftest/run.py
node tools/browser-selftest/privacy.test.cjs
bash tools/adskip-selftest/run.sh
bash tools/audit-fixes-selftest/run.sh
bash tools/automation-selftest/run.sh
bash tools/automation-vision-selftest/run.sh
bash tools/device-selftest/run.sh
bash tools/device-selftest/lexicon-test.sh
bash tools/manager-permission-selftest/run.sh
bash tools/overlay-selftest/run.sh
bash tools/selftest/run.sh
bash tools/stamp-selftest/run.sh
bash tools/voice-selftest/run.sh
bash tools/proxy-selftest/run.sh
bash tools/proxy-bypass-selftest/run.sh

# 4. Run APK release gates
python3 tools/release-coverage.py \
  --classes app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes \
  --catalog app/src/main/assets/selected-tools.json \
  --out .scratch/ci-coverage.json
python3 tools/verify-proxy-apk.py --require-uvc app/build/outputs/apk/debug/app-debug.apk
python3 tools/verify-manager-release.py \
  --apk app/build/outputs/apk/debug/app-debug.apk \
  --manifest app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml \
  --root .
```
