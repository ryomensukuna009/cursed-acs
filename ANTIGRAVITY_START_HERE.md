# Antigravity Agent Start Here — ROXUM-ACS

Welcome, Antigravity AI Agent. Before performing any work in this repository, you must carefully read and follow this guide.

---

## 🛑 MANDATORY RULES FOR ALL FUTURE SESSIONS

1. **DO NOT RE-RUN TOOLCHAIN SETUP**:
   The development environment on this workstation is already fully installed, configured, and verified.
   - **OpenJDK 17 LTS**: `C:\Dev\Tools\Java\jdk-17` (`JAVA_HOME`)
   - **Android SDK**: `C:\Dev\Android\Sdk` (`ANDROID_HOME`)
   - **SDK Platform**: API 34 (`platforms;android-34`)
   - **Build Tools**: `35.0.0` (`build-tools;35.0.0`)
   - **Android NDK**: `27.1.12297006` (`ndk;27.1.12297006`)
   - **Platform Tools**: `C:\Dev\Android\Sdk\platform-tools` (`adb`, `fastboot`)
   - **Git for Windows**: `C:\Dev\Tools\Git\cmd`
   - **Gradle**: Project wrapper `.\gradlew.bat` (Gradle 8.13)
   - Do NOT attempt to download or reinstall these tools.

2. **CRITICAL HARDWARE CONSTRAINT — 8GB RAM**:
   This laptop has **8.00 GB physical RAM** (Intel Core i3-1125G4).
   - Never run multiple Gradle builds simultaneously.
   - `gradle.properties` is tuned to:
     - `org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m`
     - `kotlin.daemon.jvmargs=-Xmx2560m`
     - `org.gradle.workers.max=3`
   - Exceeding these limits will cause native memory allocation failure (`OutOfMemoryError: malloc failed`) and crash the build.
   - Do NOT run heavy emulator software. Test on the physical Android device via ADB.

3. **ROXUM-ACS IS A NATIVE ANDROID IDE (NO FLUTTER)**:
   - ROXUM-ACS is an advanced, on-device Android IDE (package `com.tom.rv2ide`, internally known as CURSED ACS), derived from AndroidIDE.
   - It is written in **Kotlin & Java**, using **Termux C binaries (NDK)**, **Sora Editor**, **Eclipse JDT**, and **Tree-Sitter**.
   - It has **0 Flutter / Dart code**. Never install Flutter or search for `pubspec.yaml`.

4. **VERIFICATION BEFORE CLAIMING SUCCESS**:
   - Never report a feature or build as completed unless the actual command exited with code 0.
   - Always record exact exit codes and output logs.

---

## 🧭 DOCUMENTATION MAP

Read these files in order before proposing code changes:

1. [ROXUM_PROJECT_CONTEXT.md](./ROXUM_PROJECT_CONTEXT.md) — Master project context, codebase structure, AI agent coordinator, and module responsibilities.
2. [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md) — Deep architectural analysis of all 20+ modules and application lifecycle.
3. [docs/DEVELOPMENT_ENVIRONMENT.md](./docs/DEVELOPMENT_ENVIRONMENT.md) — Exact toolchain versions, paths, environment variables, and verification records.
4. [docs/BUILD_AND_RUN.md](./docs/BUILD_AND_RUN.md) — Verified commands for assembling APKs, testing individual modules, and deploying to physical devices.
5. [docs/DEPENDENCIES_AND_VERSIONS.md](./docs/DEPENDENCIES_AND_VERSIONS.md) — Dependency catalog, version rationale, and compatibility matrix.
6. [docs/KNOWN_ISSUES.md](./docs/KNOWN_ISSUES.md) — Recorded technical debt, memory considerations, and known compiler warnings.

---

## ⚡ QUICK START COMMANDS

Always ensure the environment variables are active in your PowerShell session:

```powershell
$env:JAVA_HOME = "C:\Dev\Tools\Java\jdk-17"
$env:ANDROID_HOME = "C:\Dev\Android\Sdk"
$env:Path = "C:\Dev\Tools\Java\jdk-17\bin;C:\Dev\Tools\Git\cmd;C:\Dev\Android\Sdk\platform-tools;C:\Dev\Android\Sdk\cmdline-tools\latest\bin;$env:Path"
```

To build debug APKs:
```powershell
.\gradlew.bat :core:app:assembleDebug
```

Outputs will be generated in:
`core/app/build/outputs/apk/debug/`
- `android-code-studio-arm64-v8a-debug-2.0.0+gh.r04.apk`
- `android-code-studio-armeabi-v7a-debug-2.0.0+gh.r04.apk`
- `android-code-studio-x86_64-debug-2.0.0+gh.r04.apk`
