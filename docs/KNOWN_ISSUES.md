# ROXUM-ACS — Known Issues & Technical Debt

## 1. Hardware & Memory Constraints (8GB RAM Host)

- **Issue**: JVM Native Malloc Out-of-Memory Failure during Parallel Builds.
- **Root Cause**: Default `gradle.properties` allocated `-Xmx4096M` for Gradle and `-Xmx4096M` for the Kotlin Daemon (8GB total heap), exceeding physical RAM and causing native C2 compiler malloc failures (`hs_err_pid8352.log`).
- **Resolution**:
  - Tuned Gradle Daemon heap to `-Xmx1536m -XX:MaxMetaspaceSize=512m`.
  - Tuned Kotlin Daemon heap to `-Xmx2560m` (`kotlin.daemon.jvmargs=-Xmx2560m`).
  - Capped maximum Gradle workers to `3` (`org.gradle.workers.max=3`).
  - Total JVM heap is constrained to ~4.0 GB, guaranteeing build stability on 8GB machines.

---

## 2. Compiler & Gradle Warnings (Non-Blocking)

1. **Unsupported Kotlin Plugin Version Warning**:
   - `The embedded-kotlin and kotlin-dsl plugins rely on features of Kotlin 2.0.21 that might work differently than in the requested version 2.1.0.`
   - Impact: Informational warning emitted by `build-logic`. Does not prevent successful compilation.
2. **KAPT Language Version Fallback**:
   - `Support for language version 2.0+ in kapt is in Alpha and must be enabled explicitly. Falling back to 1.9.`
   - Impact: Affects `:xml:utils:kaptGenerateStubsDebugKotlin` and `:core:app:kaptDebugKotlin`. Automatically falls back to 1.9 and compiles cleanly.
3. **`xml-apis` POM Relocation Warning**:
   - `POM relocation to an other version number is not fully supported in Gradle: xml-apis:xml-apis:2.0.2 relocated to xml-apis:xml-apis:1.0.b2.`
   - Impact: Gradle resolves the relocated artifact and proceeds.
4. **Target SDK Level**:
   - Currently configured with `targetSdk = 28` (Android 9.0) in `BuildConfig.kt`. Modern Google Play Store distribution requires API 34+.
   - Reason: Preserves legacy file storage permissions and hidden API access on modern Android versions without breaking on-device build tools.

---

## 3. Environment & Configuration Workarounds

1. **`local.properties` Stale Path**:
   - Previously pointed to a stale absolute path from an upstream machine.
   - Updated to `C:/Dev/Android/Sdk` and verified with all SDK tools.
2. **Stale `.cxx` NDK Caches in Downloaded Source**:
   - The downloaded project contained pre-existing `.cxx` cache folders (`termux/emulator/build/.cxx` and `termux/shared/build/.cxx`) referencing an upstream NDK build tool path.
   - This caused Gradle `clean` (`externalNativeBuildCleanDev`) to fail when attempting to execute the non-existent path.
   - Resolved by deleting the stale `build` folders, allowing AGP to re-generate `.cxx` configurations using the verified local NDK path.
3. **Windows X-Lite Optimum 11 26H1 Considerations**:
   - Windows Update service (`wuauserv`) is stopped with StartType set to Manual.
   - Microsoft Defender Antivirus (`WinDefend`) and Windows Firewall (`mpssvc`) are running with real-time protection enabled. However, custom modified Windows builds inherently carry risks of omitted OS security patches and altered system policies compared to stock Enterprise installations.
