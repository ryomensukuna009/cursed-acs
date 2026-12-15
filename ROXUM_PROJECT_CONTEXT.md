# ROXUM-ACS — Project Context & Intelligence

## 1. Project Overview

**ROXUM-ACS** (identified across the codebase and Git history as **CURSED ACS**, package `com.tom.rv2ide`) is an advanced, production-grade, on-device Android Integrated Development Environment. It is built as a modernized, enhanced fork of the open-source **AndroidIDE** project (originally created by Akash Yadav / itsaky & contributors), with substantial additions for offline native NDK compilation, LLM AI agent integration, hardened keystore credential persistence, and Material 3 ergonomic redesign.

### Key IDE Capabilities
1. **On-Device Full Build System**:
   - Compiles native Android apps on physical Android phones (API 26+ / Android 8.0 through Android 17).
   - Embedded Gradle 8.x + AGP tooling integration with AAPT2, D8/R8, and one-tap on-device APK signing.
   - Zero-internet C/C++ compilation with offline native NDK, LLVM, Clang, and CMake archives.
2. **Jujutsu Cursed AI Coding Agent**:
   - Multi-provider AI interface supporting Google Gemini, Anthropic Claude, OpenAI / ChatGPT direct OAuth (Codex wire protocol), DeepSeek-R1, and xAI Grok.
   - Autonomous multi-file diff application, compiler error diagnostics ingestion, live token budget metering, and thought-block folding.
3. **Embedded Linux Terminal**:
   - Termux-based Linux environment with pty, bash shell, package management, and terminal emulator views.
4. **Modern Code Editor**:
   - Rosemoe Sora Editor with Tree-Sitter grammars for Java, Kotlin, C/C++, JSON, XML, and log files.
   - Real-time Language Server Protocol (LSP) integrations for Eclipse JDT (Java), Kotlin Language Server, Clangd, and AAPT2 XML validation.
5. **Visual UI Designer**:
   - Interactive layout preview and XML inflation engine.

---

## 2. Codebase Structure & Module Architecture

The repository is organized into a composite multi-module Gradle project:

```text
ROXUM-ACS/
├── annotation/             # Custom annotations, processors (KSP and javac)
│   ├── annotations/
│   ├── processors/
│   └── processors-ksp/
├── composite-builds/       # Standalone build-time builds and custom plugins
│   ├── build-logic/        # Core build plugins (AndroidIDEPlugin, AndroidIDEAssetsPlugin, desugaring)
│   ├── build-deps/         # Forked build dependencies (appintro, logback-core, javac, google-java-format)
│   └── build-deps-common/  # desugaring-core
├── core/                   # Application foundation and primary APK module
│   ├── actions/            # Menu actions, shortcut triggers, command palette
│   ├── app/                # Main Android application entry point (:core:app)
│   ├── common/             # Shared data models, utilities, base classes
│   ├── indexing-api/       # Project symbol indexing API
│   ├── indexing-core/      # Symbol index engine and persistence
│   ├── lsp-api/            # LSP client contracts
│   ├── lsp-models/         # LSP data models and RPC types
│   ├── projectdata/        # Project metadata and state serialization
│   ├── projects/           # Workspace and project tree manager
│   └── resources/          # Common resources, drawables, strings, themes
├── editor/                 # Code editor subsystem
│   ├── api/                # Editor contracts and buffer abstractions
│   ├── impl/               # Sora Editor implementation, completion, folding, diagnostics
│   ├── lexers/             # Syntax lexers and tokenizer utilities
│   └── treesitter/         # Tree-Sitter grammar bindings (C/C++, Java, Kotlin, JSON, XML)
├── event/                  # Internal decoupled EventBus messaging
│   ├── eventbus/
│   ├── eventbus-android/
│   └── eventbus-events/
├── external/               # External toolchain integrations & AI Agent
│   ├── acsprovider/        # LLM AI API clients (Gemini, Claude, ChatGPT, DeepSeek, Grok)
│   ├── atc/                # Autonomous Agent coordinator, tool calling, multi-file patcher
│   └── logwire/            # Real-time build/runtime log telemetry bridge
├── fixtures/               # Test projects (e.g. OfflineNativeSample)
├── ideconfigurations/      # IDE preferences, schemas, configuration management
├── java/                   # Java on-device language tooling
│   ├── javac-services/     # On-device javac services
│   ├── lsp/                # Eclipse JDT language server integration
│   └── lsp-setup/          # JDT bootstrapping and runtime configuration
├── logging/                # Diagnostic and IDE runtime logging
│   ├── idestats/
│   ├── logger/
│   └── logsender/
├── signing/                # APK signing keystores and verification utilities
├── termux/                 # Embedded Linux terminal system
│   ├── application/        # Termux application runtime wrapper
│   ├── emulator/           # Terminal emulator core and pty native bridge (C / ndk-build)
│   ├── shared/             # Shared terminal data and native termux utilities (C / ndk-build)
│   └── view/               # Android TerminalView custom widget
├── tooling/                # On-device Gradle Tooling API integration
│   ├── api/
│   ├── builder-model-impl/
│   ├── events/
│   ├── impl/
│   ├── model/
│   ├── plugin/
│   └── plugin-config/
├── utilities/              # Auxiliary UI and runtime tools
│   ├── build-info/         # Build revision and version reporting
│   ├── flashbar/           # Toast and snackbar notifications
│   ├── preferences/        # DataStore & SharedPreferences helpers
│   ├── templates-api/      # Project creation templates API
│   ├── templates-impl/     # Android project starter templates
│   ├── treeview/           # File tree explorer widget
│   ├── uidesigner/         # Visual XML layout editor & canvas
│   └── xml-inflater/       # Layout inflater for preview
├── whatsnew/               # Release notes and changelog UI
└── xml/                    # XML language and AAPT2 resource tooling
    ├── aaptcompiler/       # Ported on-device AAPT2 compiler
    ├── dom/                # XML DOM tree representation
    ├── lsp/                # XML LSP server
    ├── resources-api/      # Resource table and proto models
    └── utils/              # XML manipulation and namespace helpers
```

---

## 3. Application Lifecycle & Startup Sequence

1. **Launch Phase**:
   - `SplashActivity` (aliased via `SplashActivityDualAura`, `SplashActivityCyberCompass`, `SplashActivityCrimsonDomain`, or `SplashActivitySukunaKing` in `AndroidManifest.xml`) starts first.
   - Initialized by `IDEApplication` (`core:app`).
   - Checks storage permissions, initializes EventBus, verifies local toolchain directories, and determines onboarding state.
2. **Project Selection / Workspace Initialization**:
   - Launches `MainActivity` if no project is active, presenting recent projects and templates.
   - When a project is opened, `EditorActivityKt` is launched.
3. **Editor & Tooling Bootstrapping**:
   - `EditorActivityKt` initializes the file browser, Sora Editor view, LSP clients (Java JDT, Kotlin, XML), terminal drawer (`TerminalActivity`), and the Jujutsu AI Agent panel.
   - Gradle Tooling connects to the open project and indexes dependencies and source directories.

---

## 4. Workstation Build Environment (Verified)

- **Host OS**: Windows 11 Enterprise (Modified Windows X-Lite Optimum 11 26H1, OS Build 28000.1, x64)
- **CPU**: Intel Core i3-1125G4 (4C / 8T)
- **RAM**: 8.00 GB DDR4
- **JDK**: Eclipse Adoptium OpenJDK 17.0.21 LTS (`C:\Dev\Tools\Java\jdk-17`)
- **Android SDK**: `C:\Dev\Android\Sdk` (`ANDROID_HOME`)
- **Compile SDK / Platform**: API 34 (`android-34`)
- **Build Tools**: `35.0.0`
- **Android NDK**: `27.1.12297006` (r27b)
- **Git**: PortableGit 2.56.0.4 (`C:\Dev\Tools\Git\cmd`)
- **Gradle Wrapper**: Gradle 8.13 (`.\gradlew.bat`)
- **Android Gradle Plugin (AGP)**: 8.13.0
- **Kotlin Plugin**: 2.1.0 (with KSP 2.1.0-1.0.28)
- **Desugaring**: `com.android.tools:desugar_jdk_libs:2.0.4`

---

## 5. Critical Memory Settings for 8GB RAM

Because this computer has 8GB of RAM, default Gradle settings allocating 4GB to Gradle and 4GB to Kotlin daemon lead to JVM native memory allocation failure.
`gradle.properties` is configured as:

```properties
org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m \
  -Dkotlin.daemon.jvm.options\="-Xmx2560m" \
  -XX:+HeapDumpOnOutOfMemoryError \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.util=ALL-UNNAMED \
  --add-opens java.base/java.io=ALL-UNNAMED
org.gradle.workers.max=3
kotlin.daemon.jvmargs=-Xmx2560m
```

This guarantees that total JVM heap allocations remain within ~4.0 GB, leaving the remaining ~4.0 GB physical memory for Windows, antivirus, terminal, and IDE background processes.

---

## 6. How to Build the Project

Ensure the environment variables are active in your PowerShell terminal:

```powershell
$env:JAVA_HOME = "C:\Dev\Tools\Java\jdk-17"
$env:ANDROID_HOME = "C:\Dev\Android\Sdk"
$env:Path = "C:\Dev\Tools\Java\jdk-17\bin;C:\Dev\Tools\Git\cmd;C:\Dev\Android\Sdk\platform-tools;C:\Dev\Android\Sdk\cmdline-tools\latest\bin;$env:Path"
```

1. **Build Full Debug APKs**:
   ```powershell
   .\gradlew.bat :core:app:assembleDebug
   ```
2. **Build Release APKs**:
   ```powershell
   .\gradlew.bat :core:app:assembleRelease
   ```
3. **Build Native Module Only**:
   ```powershell
   .\gradlew.bat :termux:emulator:assembleDebug
   ```

Output APKs:
- `core/app/build/outputs/apk/debug/android-code-studio-arm64-v8a-debug-2.0.0+gh.r04.apk`
- `core/app/build/outputs/apk/debug/android-code-studio-armeabi-v7a-debug-2.0.0+gh.r04.apk`
- `core/app/build/outputs/apk/debug/android-code-studio-x86_64-debug-2.0.0+gh.r04.apk`
