<p align="center">
  <img src="core/resources/src/main/res/drawable/logo_dual_aura.jpg" alt="CURSED ACS Logo" width="116" height="116" style="border-radius: 22px;" />
</p>

<h1 align="center">CURSED ACS</h1>

<p align="center">
  <b>Obsidian v3.0.0 — Desktop-Grade On-Device Android IDE, Multi-Version NDK/Gradle Toolchain & Autonomous AI Coding Agent</b>
</p>

<p align="center">
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases/tag/v3.0.0"><img src="https://img.shields.io/badge/Release-v3.0.0%20Obsidian-6E8BFF?style=flat-square" alt="Release v3.0.0"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026%E2%80%9336)-3FB950?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/ABI-arm64--v8a%20%7C%20armeabi--v7a%20%7C%20x86__64-1D212A?style=flat-square" alt="Supported ABIs">
  <img src="https://img.shields.io/badge/Gradle-8.x%20%2B%20AGP-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle 8.x">
  <img src="https://img.shields.io/badge/Native-Clang%20%7C%20CMake%20%7C%20NDK-D97757?style=flat-square" alt="Native NDK">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL-3.0 License"></a>
</p>

---

**CURSED ACS** is a full-featured, on-device Android IDE built for Java, Kotlin, and native C/C++ (JNI/NDK) development directly on Android devices. Powered by the **Obsidian v3.0.0** design system, it combines an isolated multi-version toolchain manager, an embedded Termux Linux environment, and a desktop-class autonomous AI coding agent with MCP, skills, rules, and strict human-in-the-loop build controls.

---

## Highlights in Obsidian v3.0.0

- **Obsidian Design System:** High-contrast dark workspace (`#0D0F12` / `#16191F`), crisp `6dp–8dp` geometry, opaque modal surfaces, and 20 untinted multi-color official brand vector logos.
- **Multi-Version Toolchain Manager:** Side-by-side installation, switching, and clean removal of Gradle distributions, OpenJDK versions, Online Gradle NDKs, Android SDK components, Git, and OpenSSH—complete with per-project version auto-matching.
- **Strict Online vs. Offline NDK Isolation:** Hard path separation between Gradle's Online NDK and standalone Offline NDK archives (`aide_ndk_arm64` / `aide_ndk_arm32`) with zero unintended cross-fallback.
- **Self-Healing APT/DPKG Engine:** Automatic recovery from interrupted package states, stale locks, orphan OpenJDK stubs, and package file-overwrite conflicts (`--force-overwrite` / `--force-confold`) with strict binary verification.
- **Antigravity-Class AI Coding Agent:** Full multi-provider orchestration with MCP (HTTP/SSE & Stdio), `/skills`, 3-layer `.acsrules` engine, `@` mention picker, live `tok/s` telemetry, mandatory pre-build confirmation, and safe per-message file revert.
- **Mobile Build Hardening:** Isolated child process-tree cancellation (`ProcessTreeKiller`) preventing app termination on build stop, plus thermal-aware parallel build throttling (`-j`).

---

## Architecture & Core Capabilities

### 1. Autonomous AI Coding Agent
- **Multi-Provider & Model Support:** Native integrations for Google Gemini, Antigravity, Anthropic Claude, OpenAI (API & OAuth), OpenRouter, DeepSeek, Qwen, xAI Grok, Meta Llama, Ollama, Mistral, Groq, Perplexity, Cohere, NVIDIA, GitHub Models, HuggingFace, Kimi, Zhipu/GLM, and MiniMax.
- **Mandatory Ask-Before-Build Gate:** Across all execution modes (`Plan`, `Approve`, and `Turbo`), the agent pauses before triggering any build and requests explicit confirmation (**Build & Fix Errors** vs. **Skip Build**). Once approved for a turn, it iteratively resolves compiler and linker errors until the build succeeds.
- **Smart Context & `@` Mentions:**
  - Floating `@` picker with live search and a **Browse All Project Files** multi-select modal.
  - Built-in context resolvers: `@active` (open editor file & cursor context), `@errors` (structured Gradle/NDK diagnostics), and `@logcat` (filtered runtime crashes & native tombstones).
  - Compact `6dp` file chips in user messages—raw file contents are injected strictly into the model payload, never cluttering chat history.
- **Extensibility Engines:**
  - **MCP (Model Context Protocol):** Supports both remote HTTP/SSE and local Termux Stdio MCP servers.
  - **3-Layer Rules Engine (`/rules`):** Combines Global Rules (`~/.acs/global_rules.md`), Project Core Rules (`.acsrules` / `AGENT.md`), and glob-scoped rules (`.acs/rules/*.md`) with built-in starter templates.
  - **Reusable Skills (`/skills`):** Slash-command workflows triggered directly from the composer.
- **Editor & Diagnostics Integration:** 1-tap **Ask AI**, **Explain**, and **Fix with AI** actions directly from code selections, open file tabs, and Problems/Diagnostics rows, plus JNI linker missing-source and ABI mismatch hints.
- **Telemetry, Resilience & Rollback:**
  - Throttled live & final **`tok/s`**, **TTFT**, and token usage metrics with 80% context auto-compaction.
  - Optional **Backup Model Failover** banner on HTTP `429`, quota exhaustion, or provider outages.
  - **Edit & Re-run** and **Per-Message File Revert** with safe main-thread Sora Editor / Tree-Sitter synchronization.
  - **Redacted Debug Bundle Export** with automatic regex scrubbing of API keys, OAuth tokens, and authorization headers.

### 2. Multi-Version Toolchain Manager & Strict Path Isolation

| Component | Install Location | Scope & Behavior |
| :--- | :--- | :--- |
| **Gradle Distributions** | `$HOME/.androidide/gradle/<ver>` | Side-by-side versions + wrapper cache scan; per-project auto-match via `gradle-wrapper.properties` |
| **OpenJDK** | `$PREFIX/lib/jvm/<ver>` | Symlink-deduplicated discovery, clean `dpkg` uninstall, self-healing APT install & `java -version` verification |
| **Online Gradle NDK** | `$ANDROID_HOME/ndk/<ver>` | Strictly for **Gradle** builds (`ndkVersion` auto-matched); never falls back to Offline NDK |
| **Offline Native NDK** | `$HOME/offline-ndk` | Strictly for **Offline NDK** builds (`aide_ndk_arm64` / `aide_ndk_arm32`); never falls back to Online NDK |
| **Android SDK & CMake** | `$ANDROID_HOME/{platforms,build-tools,cmake}` | Multi-version management via Packages Configurations |
| **CLI Utilities** | `$PREFIX/bin` | Managed Git & OpenSSH install, reinstall, and clean uninstall |

### 3. Editor, Terminal & Security
- **Code Editor:** Sora Editor with Tree-Sitter syntax highlighting, Java (Eclipse JDT) / Kotlin / Clangd LSP support, and visual XML layout inspection.
- **Embedded Linux Environment:** Full Termux shell with APT package management, built-in **Toolchain Doctor**, and 1-tap **Repair Package Database (APT/DPKG)**.
- **Security:** Hardware-backed Android Keystore AES-256-GCM encryption for stored credentials, zero hardcoded OAuth secrets in source, and full R8 bytecode optimization for release builds.

---

## Offline NDK Setup

For standalone zero-internet C/C++ (`ndk-build` / Clang) compilation:
1. Open **Packages Configurations → Offline NDK**.
2. Import a compatible offline NDK archive (`aide_ndk_arm64.tar.gz` for 64-bit devices or `aide_ndk_arm32.tar.gz` for 32-bit devices).
3. CURSED ACS validates the archive with zip-slip protection and activates it strictly inside `$HOME/offline-ndk`.

---

## System Requirements

| Requirement | Specification |
| :--- | :--- |
| **Android Version** | Android 8.0 (API 26) – Android 17 (tested across Android 10–17) |
| **Architectures** | `arm64-v8a` (recommended), `armeabi-v7a`, `x86_64` |
| **Memory (RAM)** | 2 GB minimum (4 GB+ recommended for large Gradle/NDK projects) |
| **Storage** | 3 GB+ free space for SDK, OpenJDK, Gradle, and NDK toolchains |

---

## Building from Source

### Prerequisites
- JDK 17
- Android SDK configured via `ANDROID_HOME` or `local.properties`
- Optional OAuth credentials (if using Antigravity OAuth locally) in your gitignored `local.properties`:
  ```properties
  antigravity.clientId=YOUR_CLIENT_ID
  antigravity.clientSecret=YOUR_CLIENT_SECRET
  antigravity.altClientId=YOUR_ALT_CLIENT_ID
  antigravity.altClientSecret=YOUR_ALT_CLIENT_SECRET
