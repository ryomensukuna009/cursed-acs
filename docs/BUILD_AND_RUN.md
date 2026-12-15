# ROXUM-ACS — Build & Run Guide

## 1. Preparing the Session Environment

In your active PowerShell terminal, ensure the verified toolchain variables are present:

```powershell
$env:JAVA_HOME = "C:\Dev\Tools\Java\jdk-17"
$env:ANDROID_HOME = "C:\Dev\Android\Sdk"
$env:Path = "C:\Dev\Tools\Java\jdk-17\bin;C:\Dev\Tools\Git\cmd;C:\Dev\Android\Sdk\platform-tools;C:\Dev\Android\Sdk\cmdline-tools\latest\bin;$env:Path"
```

---

## 2. Assembling Android Application Packages (APKs)

### A. Full Debug APK Build
Compiles all submodules, builds native NDK bridges, desugars bytecode, and packages multi-architecture debug APKs:

```powershell
cd "<project_root>"
.\gradlew.bat :core:app:assembleDebug
```

Generated outputs in `core/app/build/outputs/apk/debug/`:
- `android-code-studio-arm64-v8a-debug-2.0.0+gh.r04.apk`
- `android-code-studio-armeabi-v7a-debug-2.0.0+gh.r04.apk`
- `android-code-studio-x86_64-debug-2.0.0+gh.r04.apk`

### B. Production Release APK Build (Obfuscated & Optimized)
Runs full R8 bytecode shrinking and resource optimization:

```powershell
.\gradlew.bat :core:app:assembleRelease
```

Generated outputs in `core/app/build/outputs/apk/release/`:
- `android-code-studio-arm64-v8a-2.0.0+gh.r04.apk`
- `android-code-studio-armeabi-v7a-2.0.0+gh.r04.apk`
- `android-code-studio-x86_64-2.0.0+gh.r04.apk`

### C. Building Individual Modules
When modifying specific components, build only the affected module to save time and memory:

```powershell
# Build terminal emulator NDK native library
.\gradlew.bat :termux:emulator:assembleDebug

# Build Sora editor implementation
.\gradlew.bat :editor:impl:assembleDebug

# Build AI agent coordinator
.\gradlew.bat :external:atc:assembleDebug
```

---

## 3. Deploying and Debugging on Physical Devices (ADB)

Because this laptop has 8GB RAM, do not run heavy Android virtual device emulators. A physical Android device connected via USB or wireless ADB is the recommended workflow.

1. **Verify device connection**:
   ```powershell
   adb devices -l
   ```
2. **Install the debug APK** (select architecture according to device, typically `arm64-v8a`):
   ```powershell
   adb install -r -d "core/app/build/outputs/apk/debug/android-code-studio-arm64-v8a-debug-2.0.0+gh.r04.apk"
   ```
3. **Launch the Application**:
   ```powershell
   adb shell am start -n "com.tom.rv2ide/.activities.SplashActivity"
   ```
4. **Monitor IDE Runtime Logs**:
   ```powershell
   adb logcat -s "AndroidIDE" "CURSED_ACS" "ATC" "AIProvider"
   ```

---

## 4. Memory & Resource Guidelines (8GB Workstation)

1. **Avoid Parallel Builds**: Never execute two `./gradlew` commands simultaneously.
2. **Stop Daemons When Idle**: If the computer feels sluggish, reclaim JVM memory by stopping background Gradle daemons:
   ```powershell
   .\gradlew.bat --stop
   ```
3. **Do Not Inflate Worker Counts**: Keep `org.gradle.workers.max=3` in `gradle.properties`.
4. **Cleaning Build Outputs**:
   ```powershell
   .\gradlew.bat clean
   ```
