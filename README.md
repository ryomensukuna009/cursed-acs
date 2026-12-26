<p align="center">
  <img src="core/resources/src/main/res/drawable/logo_dual_aura.jpg" alt="CURSED ACS Logo" width="112" height="112" style="border-radius: 18px;"/>
</p>

<h1 align="center">CURSED Android Code Studio (CURSED ACS)</h1>

<p align="center">
  On-device Android IDE featuring multi-engine AI coding agents, Sora Editor with prefix-first IntelliSense and personal AI code prediction, offline multi-ABI NDK/C++ compilation, and full Gradle build support.
</p>

<p align="center">
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases"><img src="https://img.shields.io/badge/Release-v4.1.0-7C3AED?style=flat-square" alt="Release v4.1.0"></a>
  <img src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-22C55E?style=flat-square" alt="Platform Android 8.0+">
  <img src="https://img.shields.io/badge/ABIs-arm64--v8a%20%7C%20armeabi--v7a%20%7C%20x86__64-1D6FD6?style=flat-square" alt="Supported ABIs">
  <img src="https://img.shields.io/badge/License-GPL--3.0-5B6472?style=flat-square" alt="GNU GPL v3.0">
</p>

---

## Overview

**CURSED Android Code Studio** (`com.tom.rv2ide`, v4.1.0 / `versionCode` `41000`) is a standalone Android development environment built for editing, compiling, debugging, and packaging Android Java/Kotlin/C++ projects directly on-device. Version `4.1.0` delivers full autonomous device & shell parity across **CURSED**, **Hermes**, and **OpenCode** alongside native app launching, tiered logcat capture, host shell execution, and 1-tap Shizuku (`rish`) setup, building on the `4.0.0` Obsidian Violet dual-theme interface, personal AI ghost-text prediction, and isolated offline NDK / Gradle pipelines.

---

## v4.1.0 — Agent Parity & Device Power

- **Shared Native Device & Host Shell Tools (`BuiltInMcpServerBridge` & `ToolOrchestrator`):**
  - `launch_android_app`: Launches installed apps via `PackageManager` (`QUERY_ALL_PACKAGES`) with `rish`, `su`, and host `am` fallbacks, returning structured JSON (`launched`, `method`, `packageName`, `component`, `error`).
  - `read_device_logcat`: 4-tier capture across Shizuku (`rish` UID 2000), Root (`su`), Loopback ADB, and Host `logcat` + automatic project/`/sdcard/Download` native log file inspection.
  - `run_host_shell`: Direct Android host shell execution (outside PRoot) preserving `cwd` safely for project paths containing spaces/brackets (e.g. `[Imgui] c++`), full `usr/bin` & `.acs/bin` `PATH`, `ANDROID_HOME`, `ANDROID_NDK_HOME`, `RISH_APPLICATION_ID`, and optional `prefer_privileged` (`rish`/`su`) wrapping.
- **Hermes Environment, Bracket Paths & Full MCP Parity:** Fixes Hermes ACP working directory resolution, `PATH`/`RISH_APPLICATION_ID` propagation, single-quoted bracket paths, and exposes every `BuiltInMcpServerBridge` tool (`launch_android_app`, `read_device_logcat`, `run_host_shell`, `ide_build_apk`, `android_host_build`, `get_ide_diagnostics`, `apk_*`, `dex_search`, `il2cpp_search`, `arm_patch_calc`, `memory_*`) across CURSED, Hermes, and OpenCode.
- **Autonomous Multi-Step Persistence:** Raises `UniversalProviderAgent`'s autonomous tool-call ceiling to `40` iterations (duplicate-loop guard triggers only after 3 consecutive identical `(toolName, arguments)` failures) with clean Stop cancellation and a shared **Android Execution & Persistence Policy** across CURSED, Hermes, OpenCode, and external API/OAuth models.
- **1-Tap Shizuku (`rish`) Bridge in Packages Configurations:** Live UID 2000 status probe, 1-tap `/sdcard/Download` scan or document picker import for `rish` + `rish_shizuku.dex`, automatic `PKG` → `com.tom.rv2ide` substitution, `chmod 755`/`400` (Android 14/15 safe), and instant `rish -c id` verification.

---

## Features in v4.0.0

### 1. Multi-Engine AI Coding Agent
- **Supported Agent Engines:** Built-in **CURSED**, **Hermes (ACP)**, and **OpenCode / Zen** engines accessible from a unified chat workspace and engine/model switcher.
- **Direct APK Build Bridge (`ide_build_apk`):** Agents can trigger project builds directly against the active IDE build pipeline (`Offline NDK` or `Gradle`) and inspect compiler diagnostics.
- **Turbo Background Execution & Queueing:** Background execution support with non-destructive FIFO prompt queueing (`Q` / `+ Queue`), live `Steer` interruption, and **Keep Screen On** toggle during active agent runs.
- **Multi-Account OAuth Failover & Live Quota:** Account registry supporting multiple OAuth and API key pools per provider with automatic failover on auth/quota errors, live quota rings, and `tok/s` streaming throughput telemetry.
- **Vision Bridge Master Toggle:** Configurable Vision Bridge fallback for text-only models; when OFF, vision-capable models receive native image attachments directly.
- **Shadow Git Checkpoints & Review/Revert:** Automatic shadow Git checkpoints before AI file edits with binary-filtered Review/Revert diff dialogs and external-edit conflict protection.
- **Long-Chat Performance:** Tail-windowed conversation paging (`20`-message chunks), `DiffUtil` item/payload updates, and off-main-thread Markdown parsing backed by `LruCache`.
- **Extensibility & Diagnostics:** Built-in MCP server bridge, Skills, Rules (`.acsrules` / workspace rules), Action Policy gate, `SelfDiagnosticsDoctor`, and Developer Options.

### 2. Code Editor & IntelliSense
- **Sora Editor & Typography:** Powered by Sora Editor with **Obsidian Dark** and **Obsidian Light** syntax schemes rendered in `JetBrains Mono`.
- **Manual-Only Save by Default:** Safe default manual-save workflow to prevent unintended builds or file churn while editing, alongside configurable editor behavior.
- **Navigation & Editing Tools:** Integrated Find & Replace bar, customizable symbol accessory bar, and a `⋮` overflow sheet for editor commands, formatting, and quick actions.
- **Strict Prefix-First Local & LSP IntelliSense:** Unified completion ranking across Kotlin, Java, C/C++, XML, Gradle/Groovy, JSON, and JS/TS (`JsTsLanguage`, `LanguageIntelliSenseBooster`, `LocalSignatureFallback`), prioritizing strict prefix matches alongside LSP results.
- **Two-Tier Large File Handling:**
  - **Tier 1 — Fast Mode (`>= 400 KB` or `>= 8,000` lines):** Automatically disables heavy analyzer/bracket/word-wrap overhead to keep scrolling responsive.
  - **Tier 2 — Disk-Backed Paging (`> 2 MB`):** Streams fixed `256 KB` chunks aligned to valid UTF-8 character boundaries and nearest newlines, plus streaming Find in File without loading the full file into heap.

### 3. Personal AI Code Prediction
- **Provider Presets:** Dedicated configuration presets for **Custom OpenAI-Compatible**, **OpenRouter**, **Groq**, **DeepSeek (FIM)**, **Ollama / Self-Hosted**, and **Google Gemini API**, with encrypted key storage via Android Keystore (`SecureKeyStore`).
- **Inline Ghost-Text & Ranked Suggestions:** Up to **10** ranked `✦ AI` completion candidates merged alongside local/LSP IntelliSense, plus visible inline ghost-text and a multi-line (3-line) preview card in the editor.
- **In-Editor Controls & Networking:** One-tap `↻` refresh button in the editor, live remote model fetcher, daily/session token usage and quota status checks, and IPv4-first DNS resolution (`ipv4FirstDns`) to avoid IPv6 stalls on mobile networks.
- **Simplified Presets & Advanced Tuning:** One-tap **Speed**, **Length**, and **Count** (`3` / `5` / `10`) presets with collapsible **Advanced Tuning** for request mode (`Auto / Chat-FIM` vs `Native FIM`), debounce delay, max tokens, and prefix/suffix context line windows.

### 4. Offline NDK & Toolchain Pipeline
- **Isolated Build Architecture:** Strict separation between the **Gradle** build coordinator and the **Offline NDK** pipeline (`BuildCommonInfra.kt`), preventing environment variable cross-contamination.
- **Offline `ndk-build` JNI Compilation:** On-device C/C++ shared library compilation using an imported offline NDK (`ndk-build`, Clang, `ld.lld`), thermal-aware `-j` throttling, D8/R8 dexing, and `apksig` APK signing.
- **Per-ABI ELF Verification & Multi-ABI Packaging:** Validates compiled `.so` ELF headers against their target ABI before packaging into `arm64-v8a`, `armeabi-v7a`, and `x86_64` APK `lib/<abi>/` layouts.
- **Diagnostics & Packages Configurations:** Automated 10-point toolchain Diagnostics panel (`ToolchainDoctor`, `NdkSmokeTester`) and dual-themed **Packages Configurations** dashboard for managing Gradle, OpenJDK 17, Offline NDK, Hermes, OpenCode, ripgrep, and optional add-ons.

### 5. File Manager & Dual-Theme UI
- **Hierarchical File Tree:** Indent guides, Antigravity-style language/file icons, and live Git status badges (`M`, `A`, `?`, etc.).
- **Search, Gestures & Multi-Select:** Toggleable recursive file search, swipe right to Rename / swipe left to Delete with Undo snackbar, recursive parent-to-child folder multi-selection, context bottom sheet, and **Git Clone** FAB.
- **Persistent Sidebar State:** Preserves expanded directory state across app minimize/resume lifecycle events.
- **Obsidian Violet Design System:** Dual Light (`#F7F8FA` surface, `#7C3AED` accent) and Dark (`#0E1013` surface, `#8B5CF6` accent) palettes paired with `Sora`, `Figtree`, and `JetBrains Mono` typography and Lucide vector iconography.

---

## System Requirements

| Requirement | Specification |
| :--- | :--- |
| **Android OS** | Android 8.0 (API 26) or higher (`compileSdk 34`, `targetSdk 28`) |
| **Supported ABIs** | `arm64-v8a`, `armeabi-v7a`, `x86_64` |
| **Memory** | 2 GB RAM minimum (4 GB+ recommended for Gradle builds) |
| **Free Storage** | ~3 GB recommended when installing Gradle, OpenJDK 17, SDKs, and Offline NDK |

---

## Building from Source

### Prerequisites
- JDK 17 (e.g., Eclipse Temurin 17)
- Android SDK configured in `local.properties` (`sdk.dir=...`)
- On Windows, map the repository root to a short virtual drive letter (`W:`) via `subst` to avoid Windows `MAX_PATH` (`260`-character) limits in Gradle/AGP intermediate paths.

### Windows (PowerShell)

```powershell
# Map repository root to W: to avoid MAX_PATH issues
subst W: .
Set-Location W:\

# Build Debug APKs
.\gradlew.bat :core:app:assembleDebug --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx2560m -XX:MaxMetaspaceSize=512m" "-Pkotlin.daemon.jvmargs=-Xmx2048m"

# Build R8-minified Release APKs (arm64-v8a, armeabi-v7a, x86_64)
.\gradlew.bat :core:app:assembleRelease --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx2560m -XX:MaxMetaspaceSize=512m" "-Pkotlin.daemon.jvmargs=-Xmx2048m"

# Remove virtual drive mapping when finished
Set-Location C:\
subst W: /d
```

### Linux / macOS

```bash
./gradlew :core:app:assembleDebug
./gradlew :core:app:assembleRelease
```

### Release Output Artifacts
- `core/app/build/outputs/apk/release/android-code-studio-arm64-v8a-4.1.0.apk`
- `core/app/build/outputs/apk/release/android-code-studio-armeabi-v7a-4.1.0.apk`
- `core/app/build/outputs/apk/release/android-code-studio-x86_64-4.1.0.apk`

For custom release signing, configure `signing/signing-key.jks` along with `SIGNING_STORE_PASSWORD` and `SIGNING_KEY_PASSWORD` environment variables (never commit keystores or credentials). When unset, `:core:app:assembleRelease` falls back to the local debug signing configuration.

---

## Attribution & License

CURSED Android Code Studio builds upon [AndroidIDE](https://github.com/AndroidIDE-Official/AndroidIDE), [Sora Editor](https://github.com/Rosemoe/sora-editor), [Termux](https://github.com/termux), [Tree-Sitter](https://github.com/tree-sitter/tree-sitter), and [Eclipse JDT](https://github.com/eclipse-jdt/eclipse.jdt.core).

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for the full license text.
