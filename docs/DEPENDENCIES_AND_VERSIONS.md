# ROXUM-ACS — Dependencies & Toolchain Compatibility

## 1. Core Toolchain Matrix

| Component | Verified Version | Distribution / Source | Rationale |
| :--- | :--- | :--- | :--- |
| **Java Development Kit** | OpenJDK 17.0.21 LTS | Eclipse Adoptium Temurin | AGP 8.13.0 and Gradle 8.13 require JDK 17+. Also matches project documentation. |
| **Gradle** | 8.13 | Project Wrapper (`gradlew.bat`) | Standard project wrapper defined in `gradle-wrapper.properties`. |
| **Android Gradle Plugin** | 8.13.0 | Google Maven | Declared in `gradle/libs.versions.toml`. |
| **Kotlin Plugin** | 2.1.0 | JetBrains | Declared in `gradle/libs.versions.toml`. |
| **KSP** | 2.1.0-1.0.28 | Google / JetBrains | Annotation processor compatible with Kotlin 2.1.0. |
| **Compile SDK** | 34 (Android 14) | Google Android SDK | Defined in `composite-builds/build-logic/common/src/main/java/.../BuildConfig.kt`. |
| **Build Tools** | 35.0.0 | Google Android SDK | Defined in `BuildConfig.kt` (`buildToolsVersion = "35.0.0"`). |
| **Target SDK** | 28 (Android 9.0) | Android API Level | Defined in `BuildConfig.kt` (`targetSdk = 28`). |
| **Min SDK** | 26 (Android 8.0) | Android API Level | Defined in `BuildConfig.kt` (`minSdk = 26`). |
| **Android NDK** | 27.1.12297006 (r27b) | Google Android SDK | Required by `termux:emulator` and `termux:shared` (`Android.mk`). |
| **Java Bytecode Target** | Java 11 (`VERSION_11`) | Desugared via `desugar_jdk_libs:2.0.4` | Enables modern Java APIs on Android 8.0+ devices. |

---

## 2. Verified Non-Requirements (Excluded)

- **Flutter & Dart**:
  - The repository contains **0 Dart files** and **no `pubspec.yaml`**.
  - ROXUM-ACS is an Android native Java/Kotlin project.
  - Flutter SDK is confirmed **NOT REQUIRED**.
- **Host CMake**:
  - Host native compilation uses `ndk-build` via Android NDK's built-in toolchain.
  - Standalone CMake on Windows is confirmed **NOT REQUIRED** for building ROXUM-ACS itself.

---

## 3. Important Version Catalog Entries (`libs.versions.toml`)

- **Editor**: Sora Editor `0.23.7` (`io.github.rosemoe:editor`)
- **Tree-Sitter**: `1.0.1` (`io.github.mohammed-baqer-null:android-tree-sitter`)
- **Glide**: `5.0.4`
- **OkHttp**: `4.12.0`
- **Retrofit**: `3.0.0`
- **Logback**: `1.5.3` (with `logback-android` submodule)
- **Gson**: `2.10.1` / `2.11.0`
- **Desugaring**: `com.android.tools:desugar_jdk_libs:2.0.4`
- **LSP4J**: `0.24.0` (`org.eclipse.lsp4j`)
- **Material Design**: `com.google.android.material:material:1.13.0`
- **AndroidX Navigation**: `2.7.7`
- **AndroidX Core**: `1.13.1`
- **AndroidX Security Crypto**: `1.1.0-alpha06`
