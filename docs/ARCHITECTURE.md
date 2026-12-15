# ROXUM-ACS — System Architecture

## 1. Architectural Philosophy

ROXUM-ACS is designed as a standalone, self-sufficient Android development environment running directly on an Android device. To achieve this, it embeds compilers, language servers, terminal emulators, layout inflaters, and build engines that normally run on full desktop workstations.

```mermaid
flowchart TD
    UI["Presentation Layer<br/>(EditorActivityKt, MainActivity, Sora Editor, Views)"]
    AI["AI Agent Subsystem<br/>(acsprovider, atc, logwire)"]
    LSP["Language & Indexing Subsystem<br/>(Eclipse JDT, Kotlin LS, Clangd, XML LSP)"]
    BUILD["Build & Compilation Subsystem<br/>(Gradle Tooling API, AAPT2, D8/R8, Desugaring)"]
    TERMUX["Native Terminal Subsystem<br/>(Termux Emulator, Pty Bridge, NDK Clang)"]
    STORAGE["Keystore & Security<br/>(AES-256 Hardware Keystore, Encrypted Preferences)"]

    UI --> AI
    UI --> LSP
    UI --> BUILD
    UI --> TERMUX
    AI --> STORAGE
    BUILD --> STORAGE
```

---

## 2. Subsystem Deep Dive

### A. Core Application & UI (`:core:app`, `:core:resources`, `:core:actions`)
- **`IDEApplication`**: Central application lifecycle manager. Initializes EventBus, crashes handling (`CrashHandlerActivity`), and logging channels.
- **`EditorActivityKt`**: Master workspace activity containing:
  - Collapsible file explorer drawer.
  - Multi-tab Rosemoe Sora Editor (`CodeEditorView.kt`).
  - Terminal view bottom sheet.
  - Jujutsu AI chat assistant composer card.
  - Diagnostics error panel with one-tap AI error fixes.
- **Theming**: Violet, Cyan, and Crimson themes with full Material 3 dynamic coloring and edge-to-edge support.

### B. AI Agent Architecture (`:external:acsprovider`, `:external:atc`, `:external:logwire`)
- **`acsprovider`**: Multi-provider client abstraction:
  - **OpenAI / ChatGPT**: Supports direct Codex wire protocol (`backend-api/codex/responses`) for subscriber accounts.
  - **Google Gemini**: Native Gemini API integration.
  - **Anthropic Claude**: Claude 3.5 Sonnet / Haiku client.
  - **DeepSeek & xAI Grok**: Streaming reasoning model support with collapsible `<thought>` block isolation.
- **`atc` (Autonomous Coordinator)**:
  - Multi-file atomic patch applier.
  - Token telemetry and budget tracking.
  - Regex-hardened tool-calling boundaries to prevent conversational prompt leaks.
- **`logwire`**: Real-time event streaming bridge connecting Gradle and NDK compiler stderr/stdout directly into the AI diagnostic context.

### C. Language Tooling & LSP (`:core:lsp-*`, `:java:lsp*`, `:xml:lsp`, `:editor:treesitter`)
- **Java LSP**: Integrates Eclipse JDT Language Server running in on-device runtime to provide code completion, symbol navigation, diagnostics, and refactoring.
- **Kotlin Language Server**: Embedded Kotlin compiler embeddable for semantic analysis.
- **Tree-Sitter Syntax Engine**:
  - Native JNI bindings (`androidide-ts`) for high-performance AST parsing.
  - Grammars for Java, Kotlin, C/C++, JSON, XML, and log formatting.
  - Custom italicized comment formatting and theme-based span caching.
- **XML & AAPT2 LSP**: Live XML autocomplete, manifest permission hints, and resource id resolution.

### D. Embedded Linux Environment (`:termux:*`)
- **`termux:emulator`**: High-performance pty terminal emulator core with JNI bridges (`src/main/jni/Android.mk`) compiled via NDK r27b for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
- **`termux:view`**: Custom Android View rendering VT100/Xterm terminal character grids with gesture and hardware keyboard handling.
- **`termux:shared`**: Termux settings, crash handling, and shell script automation utilities.

### E. On-Device Build System (`:tooling:*`, `:xml:aaptcompiler`)
- **Gradle Tooling Integration**: Custom Gradle Tooling API bridge (`tom-gradle-tooling-api`) executing builds on-device.
- **AAPT2 Port**: On-device native port of Android Asset Packaging Tool 2 compiling resources without desktop Android SDK requirements.
- **APK Signing**: Internal signing engine (`:signing`) generating custom and debug keystores directly on the device.

---

## 3. Security & Data Protection
- **Hardware-Backed Keystore**: All AI provider API keys, OAuth tokens, and session cookies are encrypted with AES-256-GCM using keys stored in the Android hardware Keystore.
- **Unexported Components**: Sensitive background services and internal providers are declared with `android:exported="false"` to prevent unauthorized intent access.
- **Zip-Slip Protection**: Tar and zip extraction routines in the NDK and SDK package managers strictly validate destination canonical paths.
