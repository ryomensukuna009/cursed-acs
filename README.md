<p align="center">
  <img src="core/resources/src/main/res/drawable/logo_dual_aura.jpg" alt="CURSED ACS Logo" width="112" height="112" style="border-radius: 18px;"/>
</p>

<h1 align="center">CURSED Android Code Studio (CURSED ACS)</h1>

<p align="center">
  An on-device Android IDE with autonomous project configuration, tri-engine AI coding (<code>CURSED</code>, <code>Hermes</code>, <code>OpenCode</code>), native Gradle + Offline NDK builds, and zero-bloat on-demand toolchains.
</p>

<p align="center">
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases/tag/v5.0.0"><img src="https://img.shields.io/badge/Release-v5.0.0-7C3AED?style=flat-square" alt="Release v5.0.0"></a>
  <img src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-22C55E?style=flat-square" alt="Platform Android 8.0+">
  <img src="https://img.shields.io/badge/ABIs-arm64--v8a%20%7C%20armeabi--v7a%20%7C%20x86__64-1D6FD6?style=flat-square" alt="Supported ABIs">
  <img src="https://img.shields.io/badge/License-GPL--3.0-5B6472?style=flat-square" alt="GNU GPL v3.0">
</p>

---

## Video Walkthrough Guides (v5.0.0)

New to **CURSED ACS**? Watch the step-by-step video walkthroughs hosted on the `v5.0.0` release:

| Language | Direct Video Download | What It Covers |
| :--- | :--- | :--- |
| **English Video Guide** | [CURSED-ACS-v5.0.0-Guide-English.mp4](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/CURSED-ACS-v5.0.0-Guide-English.mp4) | Complete setup, on-demand package installation, AI agents, and building Android projects on-device. |
| **Hindi Video Guide (हिंदी गाइड)** | [CURSED-ACS-v5.0.0-Guide-Hindi.mp4](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/CURSED-ACS-v5.0.0-Guide-Hindi.mp4) | पूरी सेटअप प्रक्रिया, पैकेज इंस्टॉलेशन, AI एजेंट्स का उपयोग, और मोबाइल पर प्रोजेक्ट बिल्ड करने की गाइड। |

---

## Download `v5.0.0` APKs

Grab the APK matching your device architecture from the [**v5.0.0 GitHub Release**](https://github.com/ryomensukuna009/cursed-acs/releases/tag/v5.0.0):

| ABI / Variant | Recommended For | Download | Size |
| :--- | :--- | :--- | :--- |
| **`arm64-v8a` (Recommended)** | Most modern Android phones (Android 10–15) | [android-code-studio-arm64-v8a-5.0.0.apk](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-arm64-v8a-5.0.0.apk) | 102.16 MB |
| **`armeabi-v7a`** | Older 32-bit ARM Android devices | [android-code-studio-armeabi-v7a-5.0.0.apk](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-armeabi-v7a-5.0.0.apk) | 99.07 MB |
| **`x86_64`** | Android emulators and x86_64 tablets/Chromebooks | [android-code-studio-x86_64-5.0.0.apk](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-x86_64-5.0.0.apk) | 100.94 MB |

---

## Quick-Start Guide

1. **Install the APK:** Download `android-code-studio-arm64-v8a-5.0.0.apk` (or the variant for your device), install it, and grant storage permission when prompted.
2. **Install Toolchains on Demand:** Open **Packages Configurations** to install only what you need — OpenJDK 17, Gradle, Offline NDK, and AI Agent Engines (`OpenCode` / `Hermes`).
3. **Open & Auto-Configure a Project:** Open any Android Gradle or Native NDK project and let **Auto-Configure** detect and configure the toolchain automatically (or tap the **5th sidebar button** anytime to run/undo Auto-Configure).
4. **Connect AI Accounts:** Open **Settings → Accounts** to sign in with OAuth (`ChatGPT/OpenAI`, `Google Antigravity`, `OpenCode / Zen`) or add an API key, then start coding with `CURSED`, `Hermes`, or `OpenCode`.

---

## What's New in v5.0.0

**CURSED Android Code Studio** (`com.tom.rv2ide`, `v5.0.0` / `versionCode` `50000`) delivers autonomous project configuration, tri-engine AI parity, 2D-scroll IntelliSense, and R8 release hardening:

### Autonomous Project Auto-Configure & Self-Healing Init Engine
- Analyzes **Gradle**, **Hybrid**, and **Offline NDK** projects automatically on open (lifecycle-safe dialog) or on demand via the 5th sidebar action.
- Auto-downloads missing **JDK / Gradle / NDK / SDK / AAPT2** packages and repairs common misconfigurations (invalid `res/` filenames, `logger-runtime` D8 crashes, foreign IDE paths, and spaces/symbols/emojis in project names).
- Creates 1-tap `.acs/autoconfig_backup/` undo snapshots before applying changes and exposes full toolchain diagnostics and control to all 3 AI agents.

### Tri-Engine AI Coding Workspace (`CURSED`, `Hermes`, `OpenCode`)
- **OpenCode `v2.6.6` Bun Direct Routing:** Routes native OpenCode models directly through Bun with automatic `cursed-proxy` fallback, strict OpenCode engine lock for OpenCode/Zen models, live usage stats (eliminating stale cooldown lockouts), large-session compaction, and multi-account OAuth support (`ChatGPT/OpenAI`, `Google Antigravity`, `OpenCode/Zen`).
- **Shared Build & Init Logs:** Persists `.acs/logs/last_build_output.txt` and `.acs/logs/last_init_output.txt` for all agents, enforces honest build-failure reporting, restricts `/<skill>` invocation to explicit user commands, displays readable tool step labels, and auto-collapses timeline steps to show only the final reply cleanly.
- **Rich Composer & Smooth Lifecycle:** Supports multi-image attachments in chat, per-extension file chip colors, async diff cards, and zero-freeze background app-switch protection.

### Upgraded Editor & 2D-Scroll IntelliSense
- **2D-Scroll Completion Window:** Smooth angle-locked vertical scrolling + horizontal panning for long IntelliSense and AI suggestions, with IME-responsive popup expansion when the soft keyboard closes.
- **Clean Inline AI Completion:** Configurable `1–50` **Max AI Suggestions**, removed redundant bottom floating Accept card, and one-tap refresh + inline ghost-text previews.
- **Big-File & Save Reliability:** Reliable regex/syntax highlighting even on files with long base64 lines, a virtualized large-file viewer (zero ANRs), and manual-first file saving with no unintended background builds on save.

### R8 Release Optimization & Stability
- Fixed `ServiceLoader` SPI R8 packaging (`arm64-v8a` ~102.16 MB), LSP main-looper and `EditorCompletionWindow` crashes, and project deletion hangs, alongside updated official release branding.

---

## Core Capabilities

### 1. Multi-Engine AI Coding Agent
- **Unified Workspace:** Switch between **CURSED**, **Hermes (ACP)**, and **OpenCode / Zen** engines in one chat interface with FIFO prompt queueing (`+ Queue`), live `Steer` interruption, and **Keep Screen On** during active runs.
- **Full On-Device Tooling (`BuiltInMcpServerBridge` & `ToolOrchestrator`):** Includes `ide_build_apk`, `android_host_build`, `get_ide_diagnostics`, `launch_android_app`, `read_device_logcat` (Shizuku `rish` / `su` / ADB / Host), `run_host_shell`, plus binary/RE inspection tools (`apk_*`, `dex_search`, `il2cpp_search`, `arm_patch_calc`, `memory_*`).
- **Safety & Checkpoints:** Shadow Git checkpoints before AI file edits, binary-filtered Review/Revert diff dialogs, `.acsrules` / workspace rules, Action Policy gates, and multi-account OAuth failover.
- **Personal AI Code Prediction:** Supports OpenAI-Compatible, OpenRouter, Groq, DeepSeek (FIM), Ollama, and Google Gemini API presets with Android Keystore encryption (`SecureKeyStore`) and IPv4-first DNS resolution.

### 2. Code Editor, IntelliSense & File Manager
- **Sora Editor & Typography:** Multiple curated dual-mode themes (Obsidian Violet, Blue Wave, Greenish, Roxum, Sunny Glow, VS Code) paired with `JetBrains Mono`.
- **Prefix-First IntelliSense:** Unified completion ranking across Kotlin, Java, C/C++, XML, Gradle/Groovy, JSON, and JS/TS.
- **Two-Tier Large File Handling:** Fast Mode for medium-large files (`>= 400 KB` or `>= 8,000` lines) and virtualized disk-backed paging for huge files (`> 2 MB`).
- **Smart File Tree:** Indent guides, Git status badges, recursive search, swipe gestures, multi-select, persistent folder expansion state, and built-in **Git Clone**.

### 3. Isolated Gradle & Offline NDK Pipelines
- **Zero-Bloat Modular Toolchains:** Keep the base APK lightweight and install OpenJDK 17, Gradle, Offline NDK, Shizuku (`rish`) bridge, Hermes, OpenCode, or ripgrep only when needed.
- **Offline `ndk-build` JNI Compilation:** On-device C/C++ shared library compilation with thermal-aware `-j` throttling, per-ABI ELF header verification, D8/R8 dexing, and `apksig` APK signing.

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
- `core/app/build/outputs/apk/release/android-code-studio-arm64-v8a-5.0.0.apk`
- `core/app/build/outputs/apk/release/android-code-studio-armeabi-v7a-5.0.0.apk`
- `core/app/build/outputs/apk/release/android-code-studio-x86_64-5.0.0.apk`

For custom release signing, configure `signing/signing-key.jks` along with `SIGNING_STORE_PASSWORD` and `SIGNING_KEY_PASSWORD` environment variables (never commit keystores or credentials). When unset, `:core:app:assembleRelease` falls back to the local debug signing configuration.

---

## Attribution & License

CURSED Android Code Studio builds upon [AndroidIDE](https://github.com/AndroidIDE-Official/AndroidIDE), [Sora Editor](https://github.com/Rosemoe/sora-editor), [Termux](https://github.com/termux), [Tree-Sitter](https://github.com/tree-sitter/tree-sitter), and [Eclipse JDT](https://github.com/eclipse-jdt/eclipse.jdt.core).

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for the full license text.
