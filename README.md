<p align="center">
  <img src="core/resources/src/main/res/drawable/logo_dual_aura.jpg" alt="CURSED ACS Logo" width="120" height="120" style="border-radius: 20px;"/>
</p>

<h1 align="center">CURSED ACS</h1>

<p align="center">
  <b>Advanced On-Device Android IDE with Offline Native NDK Toolchains, Full Gradle Build System & Powerful AI Agent</b>
</p>

<p align="center">
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases"><img src="https://img.shields.io/badge/Release-v4.0.0-crimson?style=flat-square" alt="Release"></a>
  <img src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-brightgreen?style=flat-square&logo=android" alt="Platform">
  <img src="https://img.shields.io/badge/Architecture-arm64--v8a%20%7C%20armeabi--v7a-blue?style=flat-square" alt="Architecture">
  <img src="https://img.shields.io/badge/Build%20System-Gradle%208.x%20%2B%20AGP-orange?style=flat-square&logo=gradle" alt="Gradle">
  <img src="https://img.shields.io/badge/Native-Clang%20%7C%20CMake%20%7C%20NDK-red?style=flat-square" alt="Native">
  <img src="https://img.shields.io/badge/License-GNU%20GPL%20v3.0-blue.svg?style=flat-square" alt="License">
</p>

---

## 🚀 What's New in v4.0.0

### Core Build Stabilization & Toolchain Architecture (Fix 42)
- **Strict Gradle vs. Offline NDK Pipeline Isolation:** Extracted shared build infrastructure (`BuildCommonInfra.kt` — `BuildToolchainRegistry`, `BuildEnvAssembler`, `BuildProcessRunner`, `BuildLogBus`) while strictly isolating Gradle (`GradleBuildCoordinator.kt`, `ToolingServerRunner`, `GradleBuildService`) from Offline NDK (`NdkNativeBuilder`) so neither pipeline mutates or leaks environment variables (`GRADLE_HOME`, `JAVA_HOME`, `ANDROID_NDK_ROOT`, `OFFLINE_NDK_HOME`, `NDK_ROOT`).
- **End-to-End Fresh Project Build Fixes:** Fixed project templates & wrappers to target `gradle-8.13-bin.zip`, aligned NDK version resolution via `source.properties` `Pkg.Revision` (preventing `[CXX1104]` mismatches), synced active `BuildPreferences.gradleInstallationDir` when healing flattened wrapper distributions, and added automatic pre-flight healing in `GradleBuildCoordinator` for stale `jars-9` locks, 0-byte instrumented JARs, and corrupted `jars-9/<hash>/init` script caches.
- **Hardened Gradle `"Download & Use"` Lifecycle:** Enforced `Content-Length` completeness and `.sha256` checksum verification, `lib/gradle-launcher*.jar` archive validation, atomic staging-to-target installation, preserved download progress state across async disk-size refreshes, clean partial-file cancellation/recovery, and Retry flows synchronized with JDK 17 + NDK defaults.

### AI Diagnostics, Queuing & Stability
- **Diagnostics UI & `SelfDiagnosticsDoctor` Accuracy:** Fixed `Run Diagnostics (5s)` single-line alignment in AI Settings; aligned toolchain status icons strictly with active `BuildMode` (eliminating contradictory warning icons on healthy `OK` checks); enhanced `OAuth Accounts & API Key Pools` to pinpoint exact expired OAuth accounts or invalid/exhausted keys with actionable remediation hints.
- **Non-Destructive Chat Queue (`Q` / `+ Queue`) & Live `⚡ Steer`:** Standardized vertical alignment and touch targets across `btnSteerInterrupt`, `btnSteerQueue`, and `btnComposerSend`; queueing prompts appends strictly in FIFO order, empty-composer Queue clicks inspect/expand the persistent queue strip, and live `⚡ Steer` interrupts generation without overwriting or dropping queued follow-ups across **CURSED**, **Hermes**, and **OpenCode**.
- **Explicit Background Project Cloning Toggle:** Added persisted `Background Project Cloning` setting (`GeneralPreferences.backgroundProjectCloning` / `idepref_general_background_cloning`) governing foreground-only vs. background notification cloning in `MainFragment` and `MoreToolsSidebarAction`.
- **Tab-Switching NPE Guards & OOM Hardening:** Added `isAdded`/`_binding`/`viewLifecycleOwner` and adapter index guards across `EditorBottomSheet`, `BuildOutputFragment`, `AppLogFragment`, and `LogViewFragment`; enforced bounded ring buffers (`BuildOutputFragment` 4,000 lines, `AppLogFragment` 2,500 lines), `MAX_SAFE_EDITOR_CHARS` (`4,000,000`) read guards in `ContentReadWrite.kt`, and `onTrimMemory` cleanup hooks.
- **UI & Storage Footprint Optimizations:** Added top-bar **Back** navigation (`btn_back`) to **Build Variants & Flavors**; stripped `3.50 MB` (`3,670,162` bytes) of bundled `icons.zip` bloat from the APK and made **Asset Studio** & **Sub-Module Maker** cleanly opt-in via **Optional Add-ons** (keeping Debug `arm64-v8a` APK well under `200 MB`).

### Reliability, Checkpoints & Safety (Fix 41)
- **Shadow Git Checkpoints, Secret Protection & Diagnostics:** Added shadow Git checkpoints, `.acsignore` + `LocalSecretRedactor` scrubbing, CrashBuddy scrubbed crash reporting, `ImageShrinker`, `SelfDiagnosticsDoctor`, and on-demand `rg` (ripgrep) binary installation with zero APK bloat.

---

## ⚡ Previous Highlights (V2.0)

- **🚀 Direct OAuth & Account Integration:** Full ChatGPT subscriber account login via direct Codex wire protocol (`backend-api/codex/responses`) and xAI Grok login with seamless session persistence via hardware Keystore.
- **🎨 Unified Theming & Ergonomics:** Seamless layout parity across **Violet**, **Cyan**, and **Crimson** themes with standardized button positioning and clean prompt composer cards.
- **📊 Model Telemetry & Capability Badges:** Real-time usage budget tracking with sleek progress indicators and live capability chips (Tool Calling, Vision, Streaming, Reasoning, Auto-Patch, Web Grounding).
- **🌐 Dynamic Glowing Web Grounding:** Theme-aware glowing indicator for active web search grounding.
- **🩺 Package Configuration Dashboard:** Live emerald status indicators (`● Installed & Ready`) for Gradle, OpenJDK 17, Git, and OpenSSH runtimes.
- **🛡️ Hardened Autonomous Coordinator:** Strict regex boundaries preventing unintended build triggers from casual conversational prompts.

---

## ⚡ Core Capabilities

- **🛠️ Standalone Offline Native NDK & CMake:** Zero-internet C/C++ compilation via embedded Clang, LLVM, and CMake. Direct `.zip` / `.tar.gz` NDK archive import with zip-slip protection.
- **📦 Full Gradle Build System & OpenJDK 17:** Compiles production Java & Kotlin Android apps with official AGP 7.2–8.x, AAPT2, D8/R8, and one-tap on-device APK signing.
- **🧠 Jujutsu Cursed AI Coding Agent:**
  - Multiple API Support: Google Gemini, Anthropic Claude, OpenAI / ChatGPT OAuth, DeepSeek-R1, xAI Grok, and Custom Providers.
  - Advance errors detection: Advance Error Detection system and fix them with AI in one click.
  - Collapsible `<thought>` Block: Clean separation between reasoning CoT and response text.
  - Autonomous Multi-File Editing: Context-aware codebase indexing and atomic code diff application.
  - One-Tap Compiler Diagnostics: Ingests Gradle/NDK build failures and auto-generates contextual fixes.
  - Token Telemetry: Live context usage metering, budget remaining progress bar, and auto-compaction.
- **💻 Embedded Linux Terminal & Git:** Full Termux bash environment with package manager (`clang`, `make`, `git`, `openssh`). Built-in Git client for branches, diffs, commits, and remotes.
- **🩺 Build Toolchain Doctor:** 10-point automated IDE diagnostic auditing SDK, Java runtime, Gradle, NDK versions, CMake, storage, and permissions.
- **🎨 Modern Editor & Material 3 UI:** Sora Editor with Tree-Sitter highlighting, Eclipse JDT (Java) / Kotlin / Clangd LSP, visual XML layout designer, dynamic Day/Night theming, and edge-to-edge support.
- **🔒 Hardened Security & R8 Optimization:** Hardware-backed Keystore AES-256-GCM encryption for credentials, unexported sensitive services, and full R8 bytecode shrinkage.

**BEST FOR MODDERS, CHEAT MAKERS**

**for NDK BUILD - aide_ndk_arm64.tar.gz or aide_ndk_arm32.tar.gz**

---

## 📱 System Requirements

| Parameter | Specification |
| :--- | :--- |
| **Android Version** | Android 8.0 (API 26) through Android 17 (tested on Android 10 to Android 17) |
| **Supported ABIs** | `arm64-v8a` (Primary), `armeabi-v7a` (32-bit legacy), `x86_64` (Emulators, WSA & PC) |
| **RAM** | 2 GB minimum (4 GB+ recommended for large Gradle/NDK builds) |
| **Storage** | 3 GB free storage for SDK, compilers, and dependencies [Gradle (~1.5 GB) & NDK (~1.5 GB)] |

---

## 🛠️ Building from Source

```bash
# Clone repository
git clone https://github.com/ryomensukuna009/cursed-acs.git
cd cursed-acs

# Build Debug APKs
./gradlew :core:app:assembleDebug

# Build Hardened & Obfuscated Release APKs (Triple ABI: arm64-v8a, armeabi-v7a, x86_64)
./gradlew :core:app:assembleRelease
```

Generated APKs:
- `core/app/build/outputs/apk/debug/android-code-studio-arm64-v8a-debug-*.apk`
- `core/app/build/outputs/apk/debug/android-code-studio-armeabi-v7a-debug-*.apk`
- `core/app/build/outputs/apk/debug/android-code-studio-x86_64-debug-*.apk`
- `core/app/build/outputs/apk/release/android-code-studio-arm64-v8a-*.apk`
- `core/app/build/outputs/apk/release/android-code-studio-armeabi-v7a-*.apk`
- `core/app/build/outputs/apk/release/android-code-studio-x86_64-*.apk`

---

## 📜 Upstream Attribution & License

CURSED ACS is derived from and builds upon the open-source **[AndroidIDE](https://github.com/AndroidIDE-Official/AndroidIDE)** project by itsaky & contributors, utilizing [Sora Editor](https://github.com/Rosemoe/sora-editor), [Termux](https://github.com/termux), [Tree-Sitter](https://github.com/tree-sitter/tree-sitter), and [Eclipse JDT](https://github.com/eclipse-jdt/eclipse.jdt.core).

Licensed under **GNU General Public License v3.0 (GPL-3.0)**.
See [LICENSE](LICENSE) for full details. Detailed version history is available in [CHANGELOG.md](CHANGELOG.md).
