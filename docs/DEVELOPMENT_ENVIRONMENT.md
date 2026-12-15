# ROXUM-ACS — Development Environment Specification

## 1. Host Computer Specifications

| Parameter | Specification | Status |
| :--- | :--- | :--- |
| **Model** | HP Laptop 15-dy2xxx | VERIFIED |
| **Computer Name** | `DESKTOP-HS9QD5E` | VERIFIED |
| **Processor** | Intel Core i3-1125G4 (4 Cores / 8 Threads, up to 3.7 GHz) | VERIFIED |
| **Physical Memory** | 8.00 GB DDR4-3200 (1x 8GB SK Hynix module) | VERIFIED |
| **Storage** | 256GB SK Hynix SSD (~170 GB Free on C:) | VERIFIED |
| **Operating System** | Windows 11 Enterprise (Modified Windows X-Lite Optimum 11 26H1, OS Build 28000.1, x64) | VERIFIED (Custom lite build: Windows Update set to Manual) |
| **Antivirus / Firewall** | Microsoft Defender Antivirus (`WinDefend`), Windows Firewall (`mpssvc`) | ACTIVE (Real-time protection enabled, all profiles active) |
| **Connected Test Device** | Xiaomi Redmi Note 7 (`lavender`, lineage_lavender, Serial: `8096debc`) | DETECTED & AUTHORIZED (Runtime testing: NOT VERIFIED) |

---

## 2. Centralized `C:\Dev` Directory Layout & Storage Allocation

- **`C:\Dev\Android\Sdk`**: ~2.75 GB (2,749 MB)
  - Android NDK (`ndk/27.1.12297006`): 2,252 MB
  - Platforms (`platforms/android-34`): 196 MB
  - Build Tools (`build-tools/35.0.0`): 138 MB
  - Platform Tools: 17 MB
  - Command-line Tools: ~146 MB
- **`C:\Dev\Tools\Java\jdk-17`**: ~320 MB
- **`C:\Dev\Tools\Git`**: ~310 MB
- **`C:\Dev\BuildOutputs\debug`**: ~445 MB (Safe backup of built APKs)
- **Gradle Dependency Cache (`%USERPROFILE%\.gradle`)**: ~2.95 GB (2,948 MB)
  - `GRADLE_USER_HOME` defaults to `%USERPROFILE%\.gradle` cleanly.
  - Flutter / Dart Pub Cache: **NOT NEEDED** and excluded (0% Flutter code).

```text
C:\Dev\
├── Android\
│   └── Sdk\
│       ├── build-tools\35.0.0\
│       ├── cmdline-tools\latest\bin\
│       ├── ndk\27.1.12297006\
│       ├── platform-tools\
│       └── platforms\android-34\
├── Cache\
│   └── Gradle\
├── Installers\
│   ├── Android\
│   ├── Git\
│   └── Java\
├── Tools\
│   ├── Git\
│   └── Java\
│       └── jdk-17\
└── Documentation\
```

---

## 3. Toolchain Inventory & Verification Table

| Tool | Version | Installation Location | Verification Command | Result |
| :--- | :--- | :--- | :--- | :--- |
| **Java JDK** | OpenJDK 17.0.21+9 | `C:\Dev\Tools\Java\jdk-17` | `java -version`, `javac -version` | VERIFIED (Temurin 17.0.21 LTS) |
| **Git** | 2.56.0.windows.4 | `C:\Dev\Tools\Git\cmd` | `git --version` | VERIFIED |
| **Android SDK Platform** | API 34 | `C:\Dev\Android\Sdk\platforms\android-34` | `sdkmanager --list_installed` | VERIFIED |
| **Android Build Tools** | 35.0.0 | `C:\Dev\Android\Sdk\build-tools\35.0.0` | `aapt2.exe version` | VERIFIED (v2.19-11948202) |
| **Android NDK** | 27.1.12297006 | `C:\Dev\Android\Sdk\ndk\27.1.12297006` | Built native `termux:emulator` | VERIFIED |
| **Android Platform Tools**| 37.0.1 | `C:\Dev\Android\Sdk\platform-tools` | `adb version` | VERIFIED (ADB 1.0.41) |
| **Gradle** | 8.13 | Project wrapper | `.\gradlew.bat --version` | VERIFIED |
| **Flutter / Dart** | N/A | Excluded | Codebase inspection | VERIFIED NOT REQUIRED |
| **CMake (Host)** | N/A | Excluded | Gradle build inspection | VERIFIED NOT REQUIRED |

---

## 4. Environment Variables Configuration

The following User-level environment variables are configured:

- `JAVA_HOME` = `C:\Dev\Tools\Java\jdk-17`
- `ANDROID_HOME` = `C:\Dev\Android\Sdk`
- User `PATH`:
  1. `C:\Dev\Tools\Java\jdk-17\bin`
  2. `C:\Dev\Tools\Git\cmd`
  3. `C:\Dev\Android\Sdk\platform-tools`
  4. `C:\Dev\Android\Sdk\cmdline-tools\latest\bin`
  5. *(Preserved system and user paths)*

---

## 5. Local Project Configuration Files

1. **`local.properties`**:
   ```properties
   sdk.dir=C:/Dev/Android/Sdk
   ```
   *(Original backed up at `local.properties.original_bak`)*

2. **`gradle.properties`**:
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
   *(Original backed up at `gradle.properties.original_bak`)*
