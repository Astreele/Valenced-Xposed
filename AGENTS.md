# AGENTS.md

Guidance and technical reference for AI agents and automated tools working on the Valenced Xposed codebase.

## Project Summary

A standalone LSPosed/Xposed Android module that loads the Valenced JavaScript client modification bundle into Discord (`com.discord`) and keeps the installed Discord build aligned with the version targeted by Valenced releases.

## Repository Architecture

The project is structured into three Gradle modules:

- **`:app`** (`app/`):
  - Primary Android application that implements `IXposedHookLoadPackage` and `IXposedHookZygoteInit`.
  - Injects the Valenced JavaScript bundle (`assets/valenced.bundle`) into Discord's Hermes runtime.
  - Intercepts Discord OTA updater hooks to prevent conflicts.
  - Manages background version checking and split APK downloads via WorkManager (`DiscordUpdater`).
  - Implements silent root installation (`RootInstaller`) with standard `PackageInstaller` fallback (`SessionInstaller`).

- **`:api`** (`api/`):
  - Contract interfaces and plugin bridge definitions (`app.valenced.xposed.api`).
  - Native HostScope and DexFinder abstraction.

- **`:core`** (`core/`):
  - Shared Kotlin Multiplatform logic for version comparison, JSON utilities, and file system primitives.

## Environment & Build System

- **Toolchain:** JDK 21+ (`JAVA_HOME`) and Android SDK (`ANDROID_HOME`).
- **Compilation target:** `compileSdk = 35`, `minSdk = 24`, `targetSdk = 35`.
- **Primary build commands:**
  - `./gradlew test` — executes unit tests (including `ReleaseParsingTest`).
  - `./gradlew assembleRelease` — generates the production APK at `app/build/outputs/apk/release/app-release.apk`.

## Key Invariants

1. **Launcher Visibility:** The module must remain headless with no launcher activity or user-facing icon. It is configured and managed entirely via the LSPosed manager interface.
2. **Safe Injection Guard:** Bundles must never be injected into incompatible Discord versions. `ReleaseGuard` validates version alignment before attaching hooks to prevent runtime TypeError faults.
3. **Download Safety:** Split APK size validations must account for resource splits (`config.en`, etc.) which can be as small as 40 KB.
4. **User Data Preservation:** On downgrades, root operations use `pm uninstall -k` when needed to retain `/data/data/com.discord` user tokens and cache.
