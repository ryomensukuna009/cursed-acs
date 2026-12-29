<div align="center">

<!-- If your repo has a logo image, place your <img src="..." width="110" /> right here -->

# `CURSED ACS`
**Android Code Studio · `v5.0.0`**

### Code, debug, and compile real Android & C++/NDK projects on your phone — with AI agents that actually build, read errors, and fix code until it passes.

<p>
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases/tag/v5.0.0">
    <img src="https://img.shields.io/badge/v5.0.0-OFFICIAL-7c3aed?style=flat-square" alt="v5.0.0 Official" />
  </a>
  <a href="https://github.com/ryomensukuna009/cursed-acs/releases">
    <img src="https://img.shields.io/github/downloads/ryomensukuna009/cursed-acs/total?style=flat-square&color=0ea5e9&label=Downloads" alt="Downloads" />
  </a>
  <img src="https://img.shields.io/badge/Platform-Android%2010--15-16a34a?style=flat-square" alt="Android 10-15" />
  <img src="https://img.shields.io/badge/Engines-CURSED%20%7C%20Hermes%20%7C%20OpenCode-18181b?style=flat-square" alt="Tri-Engine AI" />
  <a href="https://github.com/ryomensukuna009/cursed-acs/blob/main/LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0-d97706?style=flat-square" alt="GPL-3.0" />
  </a>
</p>

**[Download v5.0.0 APK](#downloads)** &nbsp;·&nbsp; **[English & Hindi Guides](#walkthrough-guides)** &nbsp;·&nbsp; **[AI Engines](#three-ai-engines-one-workspace)** &nbsp;·&nbsp; **[Quick Start](#get-started-in-2-minutes)** &nbsp;·&nbsp; **[Build from Source](#build-from-source)**

</div>

---

## Not Another "Copy-Paste Chat" Mobile Editor

Most mobile IDEs break the moment you import a messy GitHub repo, open a large C++ file, or hit a Gradle/NDK mismatch. **CURSED ACS** is built to handle real projects end-to-end on Android:

```text
  [1] Open ANY project  ──▶  Android Gradle app, Hybrid app, or Native C++ / ImGui (NDK)
  [2] Auto-Configure    ──▶  Detects AGP / Gradle / JDK / NDK / SDK, installs missing packages,
                             cleans foreign IDE paths & broken res/, backs up originals first
  [3] Pick an AI Engine ──▶  CURSED · Hermes · OpenCode (Free built-in, OAuth, or API Key)
  [4] Autonomous Loop   ──▶  Agent edits code ──▶ runs real build ──▶ reads .acs/logs/ errors
                             ──▶ fixes root cause ──▶ verifies BUILD SUCCESSFUL
  [5] Full Control      ──▶  Review exact +xxx / -yyy diffs or 1-tap Revert any turn
```

---

## Downloads

> [!TIP]
> **95% of modern phones (Android 10–15) use `arm64-v8a`.** Toolchains (JDK, Gradle, NDK, SDK, OpenCode, Hermes) download on demand inside **Packages Configurations**, keeping the base APK around **102 MB**.

| Architecture | Target Devices | Size | Link |
| :--- | :--- | :---: | :---: |
| **`arm64-v8a`** | **Recommended** — Modern 64-bit Android phones | `102.16 MB` | [**Download v5.0.0**](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-arm64-v8a-5.0.0.apk) |
| **`armeabi-v7a`** | Older 32-bit ARM devices | `99.07 MB` | [**Download v5.0.0**](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-armeabi-v7a-5.0.0.apk) |
| **`x86_64`** | Emulators, x86_64 tablets & Chromebooks | `100.94 MB` | [**Download v5.0.0**](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/android-code-studio-x86_64-5.0.0.apk) |

### Walkthrough Guides

| Guide | Size | Direct Link |
| :--- | :---: | :--- |
| **English Video Walkthrough** | `257.25 MB` | [**`CURSED-ACS-v5.0.0-Guide-English.mp4`**](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/CURSED-ACS-v5.0.0-Guide-English.mp4) |
| **Hindi Video Walkthrough (हिंदी गाइड)** | `134.57 MB` | [**`CURSED-ACS-v5.0.0-Guide-Hindi.mp4`**](https://github.com/ryomensukuna009/cursed-acs/releases/download/v5.0.0/CURSED-ACS-v5.0.0-Guide-Hindi.mp4) |

---

## What Makes CURSED ACS Different

### Three AI Engines, One Workspace

| Engine | How It Runs | Best Used For |
| :--- | :--- | :--- |
| **`CURSED`** | Built-in native IDE agent | Fast edits, reading `.acs/logs/`, managing IDE toolchains & honest build-fix loops |
| **`Hermes`** | Autonomous multi-step runtime | Deep multi-file refactors, clean tool execution, explicit `/<skill>` runs |
| **`OpenCode`** | Native `v2.6.6` Bun engine | Free built-in coding models, Direct Bun routing + automatic `cursed-proxy` fallback |

* **Bring Your Own Login or Start Free:** Multi-account OAuth for **ChatGPT / OpenAI**, **Google Antigravity**, and **OpenCode / Zen** (plus built-in free models, live daily usage stats, no stale 5-hour cooldown lockouts, and custom API keys with live **Fetch Models**).
* **Agents Actually See Build Errors:** Every Gradle, NDK, and Init run writes full raw output to `.acs/logs/last_build_output.txt` and `.acs/logs/last_init_output.txt` — readable by all three engines while `.acsignore` keeps `.env`, keystores, and secrets locked down.
* **Built-In Vision Bridge, MCP & Skills:** Attach multiple screenshots/UI references even on text-only models, connect MCP tools, and trigger `/skills` only when you explicitly call them.
* **Survives App Switching:** Switch to Telegram, Chrome, or File Manager mid-generation without freezing the agent; when a turn finishes, intermediate steps auto-collapse leaving only the final reply and an async `Review / Revert` diff card.

---

### Real On-Device Compiler (Gradle + Offline NDK)

* **Dual Build Modes:** Compile full Android APKs with **Gradle + ARM64 AAPT2**, or build native C/C++ (`.so`, ImGui, `Android.mk` / CMake) projects completely offline with **Offline NDK**.
* **Self-Healing Project Auto-Configure:**
  * Analyzes `build.gradle(.kts)`, `settings.gradle(.kts)`, `gradle-wrapper.properties`, `local.properties`, and `Android.mk`.
  * Auto-installs missing **JDK (11/17/21)**, **Gradle (7.x–9.x)**, **NDK**, **SDK**, and **AAPT2** packages.
  * Automatically cleans foreign IDE paths, patches phone-safe JVM heap settings, fixes invalid `res/` filenames, resolves `logger-runtime` D8 crashes on older AGP versions, and handles spaces, brackets, symbols, and emojis in project paths (like `[Imgui] c++`) via clean internal symlinks.
  * Saves a 1-tap restore snapshot to `.acs/autoconfig_backup/` before touching any config file.
* **Zero Unwanted Builds:** Saving a file never triggers surprise background builds, and cancelling a build cleanly unlocks the Gradle tooling server.

---

### Mobile-First Code Editor

* **2D-Scroll AI IntelliSense:** Pan long code completions smoothly left-to-right without fighting vertical list scrolling; popup auto-expands when the keyboard closes and lets you configure **Max AI Suggestions (`1` to `50`)**.
* **No Big-File Freezes:** Large `.txt`, `.log`, `.json`, `.cs`, `.smali`, and dump files open instantly in **Virtualized Large File View** with zero UI-thread I/O or ANRs.
* **Unbreakable Syntax Highlighting:** Fast per-line-capped highlighter keeps code colored cleanly even on files containing huge single-line base64 blobs.
* **CrashBuddy Scrubbed Reports:** Automatically strips emails, tokens, and secrets before generating copyable crash logs.

---

## Get Started in 2 Minutes

1. Install **`android-code-studio-arm64-v8a-5.0.0.apk`** and grant storage permission.
2. Open **Packages Configurations** and install only the toolchains/engines you actually want (**JDK**, **Gradle**, **Offline NDK**, **OpenCode**, or **Hermes**).
3. Open any Android or C++ project and tap **Auto-Configure** (bottom sidebar) if anything needs setup.
4. Sign in under **Settings → Accounts** (or paste a custom API key), choose **`CURSED`**, **`Hermes`**, or **`OpenCode`**, and start building.

---

<details>
<summary><strong>v5.0.0 Technical Changelog</strong></summary>

* **OpenCode & Multi-Agent:** Direct Native Bun (`opencode/<model>`) primary routing with automatic `cursed-proxy/<model>` fallback, strict OpenCode engine lock for OpenCode/Zen models, removal of stale free-tier cooldown lockouts, live usage stats, large-session compaction, explicit-only `/<skill>` gating, readable code-mode tool labels, and final-reply-only timeline auto-collapse.
* **Auto-Configure & Build Engine:** Lifecycle-safe Auto-Configure prompt, inspect-only sidebar button, automatic recovery from stuck Gradle Tooling locks and `PROJECT_NOT_INITIALIZED`, deterministic AGP/Gradle auto-fix for `logger-runtime` D8 failures, honest `BUILD_FAILED` tool reporting, and unified Build/Cancel toolbar sync.
* **Editor & Stability:** Angle-locked 2D-scroll IntelliSense, `1–50` Max AI Suggestions, removed redundant bottom floating Accept card, zero auto-build on save, fixed LSP main-looper and `EditorCompletionWindow` constructor crashes, fixed project deletion hangs, and resolved R8 `ServiceLoader` SPI `.bc` packaging for clean `arm64-v8a` / `x86_64` verification.

</details>

<details>
<summary><strong>v5.0.0 Asset SHA-256 Checksums</strong></summary>

| File | Size | SHA-256 |
| :--- | :---: | :--- |
| `android-code-studio-arm64-v8a-5.0.0.apk` | `102.16 MB` | `3962a9890fbc279cccc4defeaa0a4ec3635e5138928fd40354259caba58527b1` |
| `android-code-studio-armeabi-v7a-5.0.0.apk` | `99.07 MB` | `869c154a983a6c03ac5c854c9dba4ce86c8676fd186f5f8da860fe604bce5ac1` |
| `android-code-studio-x86_64-5.0.0.apk` | `100.94 MB` | `72b4324a390cb85b6564a491cc646aa2d434e1d80066847f21aa38f700272d86` |
| `CURSED-ACS-v5.0.0-Guide-English.mp4` | `257.25 MB` | `4e5f44f6de8e3fb335167bc7de64a86ddd0b10f2fe09cb3d6e6cb010ebfa967d` |
| `CURSED-ACS-v5.0.0-Guide-Hindi.mp4` | `134.57 MB` | `0dcbedbfbc90c0d54fcf0ed535ba7a1519ac07012b6af58540a09b34d2522626` |

</details>

<details>
<summary><strong>Build from Source</strong></summary>

> [!NOTE]
> On Windows, map the repository to a short drive (`subst W: .`) before building to avoid path-length failures, then unmount (`subst W: /d`) afterward.

```bash
./gradlew :core:app:assembleRelease --no-daemon --max-workers=1 \
  "-Dorg.gradle.jvmargs=-Xmx3584m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC" \
  "-Pkotlin.daemon.jvmargs=-Xmx2560m -XX:+UseG1GC"
```

Release APKs are generated at:
`core/app/build/outputs/apk/release/android-code-studio-<abi>-5.0.0.apk`

</details>

---

## License

Released under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE).
