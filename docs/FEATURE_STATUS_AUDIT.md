# ROXUM-ACS — Feature Status Audit

This document tracks the verification status of core IDE features discovered across the codebase.

## Status Classifications:
- **VERIFIED**: Confirmed operational through concrete automated tests or live runtime verification.
- **IMPLEMENTED (UNVERIFIED)**: Code is fully implemented in the source tree and compiles cleanly, but requires runtime verification on a physical Android device.
- **PARTIALLY IMPLEMENTED**: Code exists with partial functionality or incomplete integration points.
- **BROKEN**: Confirmed failing or crashing during build or runtime.
- **NOT IMPLEMENTED**: Referenced in design, documentation, or roadmap but no source code exists.
- **UNKNOWN**: Status requires clarification from the project owner.

---

## Feature Inventory

| # | Feature / Capability | Location | Implementation Status | Notes |
| :--- | :--- | :--- | :--- | :--- |
| 1 | **Direct ChatGPT OAuth / Codex Protocol** | `external:acsprovider` | IMPLEMENTED (UNVERIFIED) | Wire protocol (`backend-api/codex/responses`) and Keystore persistence implemented. |
| 2 | **xAI Grok & DeepSeek-R1 API** | `external:acsprovider` | IMPLEMENTED (UNVERIFIED) | Streaming reasoning with collapsible `<thought>` block isolation implemented. |
| 3 | **Google Gemini & Anthropic Claude APIs** | `external:acsprovider` | IMPLEMENTED (UNVERIFIED) | Multi-provider API clients implemented. |
| 4 | **Autonomous Multi-File Diff Applier** | `external:atc` | IMPLEMENTED (UNVERIFIED) | Regex boundaries and atomic patch engine implemented. |
| 5 | **Compiler Error Auto-Fix Diagnostics** | `external:atc`, `external:logwire` | IMPLEMENTED (UNVERIFIED) | Error ingestion and one-tap fix generator implemented. |
| 6 | **Offline Native NDK & CMake Compilation** | `termux:emulator`, `core:app` | IMPLEMENTED (UNVERIFIED) | On-device Clang/NDK tarball extraction & build workflow implemented. |
| 7 | **On-Device Gradle Build & APK Signing** | `tooling:*`, `signing` | IMPLEMENTED (UNVERIFIED) | AGP tooling bridge, AAPT2 port, and hardware Keystore signing implemented. |
| 8 | **Sora Editor with Tree-Sitter Grammars** | `editor:*` | IMPLEMENTED (UNVERIFIED) | C/C++, Java, Kotlin, JSON, XML grammars with custom comment styling implemented. |
| 9 | **Breadcrumbs & Package Collapsing** | `core:app` | IMPLEMENTED (UNVERIFIED) | Hierarchical breadcrumbs and package collapsing implemented (commit `52c9523`). |
| 10 | **Embedded Termux Linux Terminal** | `termux:*` | IMPLEMENTED (UNVERIFIED) | Native pty bridges compiled and bundled. |
| 11 | **Visual XML Layout Designer** | `utilities:uidesigner` | IMPLEMENTED (UNVERIFIED) | Visual canvas and layout inflater implemented. |
| 12 | **Eclipse JDT Java LSP** | `java:lsp*` | IMPLEMENTED (UNVERIFIED) | Embedded JDT language server integration implemented. |

---

## Project Owner Feature Clarifications Log

*(Will be populated with answers from single-question owner inquiries)*
