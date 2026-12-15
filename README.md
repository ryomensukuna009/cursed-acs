<div align="center">
  <img src="core/resources/src/main/res/drawable/logo_dual_aura.jpg" alt="CURSED ACS" width="96" height="96" />
  <h1>CURSED ACS</h1>
  <p>On-device Android IDE for Java, Kotlin, and native C/C++ with isolated NDK/Gradle toolchains and an integrated AI coding agent.</p>
  <p>
    <a href="https://github.com/ryomensukuna009/cursed-acs/releases/tag/v3.0.0">Releases (v3.0.0)</a> ·
    <a href="#architecture">Architecture</a> ·
    <a href="#building-from-source">Build</a> ·
    <a href="CHANGELOG.md">Changelog</a> ·
    <a href="LICENSE">GPL-3.0</a>
  </p>
</div>

---

CURSED ACS is a fork of [AndroidIDE](https://github.com/AndroidIDE-Official/AndroidIDE) built for developing and compiling Android apps and native JNI/NDK libraries directly on Android devices. It pairs a Tree-Sitter/LSP code editor and embedded Termux environment with a multi-provider AI agent that edits files, runs diagnostics, and manages builds under explicit user approval.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────┐
│                          CURSED ACS (v3.0)                          │
├─────────────────────────────┬───────────────────────────────────────┤
│ Editor & Language Layer     │ AI Agent Runtime                      │
│ • Sora Editor + Tree-Sitter │ • Multi-provider streaming + failover │
│ • JDT / Kotlin / Clangd LSP │ • Context: @file, @active, @errors,   │
│ • Safe main-thread rollback │   @logcat                             │
│                             │ • Extensibility: MCP, /skills, /rules │
│                             │ • Mandatory pre-build approval gate   │
├─────────────────────────────┴───────────────────────────────────────┤
│ Build & Toolchain Layer (Strictly Isolated)                         │
│ • Gradle + Online NDK  ──▶  $ANDROID_HOME/ndk/<ver>                 │
│ • Offline Native NDK   ──▶  $HOME/offline-ndk (zero cross-fallback) │
│ • Multi-version Gradle / OpenJDK / SDK + self-healing APT/DPKG      │
│ • Isolated process-tree cancellation (ProcessTreeKiller)            │
└─────────────────────────────────────────────────────────────────────┘
