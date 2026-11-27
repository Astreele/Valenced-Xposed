# Valenced Xposed

A standalone, hidden LSPosed/Xposed module that loads [Valenced](https://github.com/Valenced/valenced) into the official Discord Android app and keeps both sides on the versions the latest Valenced release expects.

Install this APK, enable it for Discord in LSPosed, and Valenced boots inside Discord. There is no launcher icon, no patched Discord APK to install by hand, and no Valenced Manager required.

> **Status:** this project packages the official Valenced Android loader (`android/` in the Valenced monorepo) and the official `valenced.bundle` from the latest Valenced release. If you prefer the official install flow, use [Valenced Manager](https://github.com/Valenced/valenced-manager).

## What it does

1. On boot, on a module update, and whenever Discord starts, the module checks the latest official Valenced release on GitHub.
2. It reads the Discord version that release pins from the release's patch manifest.
3. If the installed Discord is not that version, it downloads the matching official Discord split APKs from the same mirrors Valenced Manager uses and installs them.
4. The Valenced bundle from that release is downloaded and injected into Discord on the next start.

Injection is skipped unless **both** the bundle and the installed Discord come from the same release. This is what prevents the `TypeError: target is not an object` crash caused by running a bundle on the wrong Discord build. While the versions do not line up, the module asks the updater to fix Discord instead.

## Install

1. Download `dist/Valenced-Xposed-1.3.3.apk` (or build it yourself, below).
2. Install the APK. It has no launcher icon; it will appear in Android's app list and in LSPosed.
3. Open **LSPosed → Modules**, enable **Valenced**, and make sure its scope includes **Discord** (`com.discord`).
4. Force stop Discord and open it again.
5. Open Discord settings. Valenced's settings pages should appear.

If you already have the official `app.valenced.xposed` module installed, uninstall it first: this build uses the same package name but a different signing key.

### Requirements

- Android 7.0+ (API 24+)
- LSPosed (or another Xposed implementation with API 82+)
- Root (Magisk or KernelSU) for fully silent Discord updates. Grant root to the **Valenced** module app once; later updates need no taps.
- Without root, the updater still works but Android shows its normal installer confirmation. You must also allow **Install unknown apps** for Valenced.

### Updating Discord

The module checks for a new Valenced release at most every 12 hours, after a reboot, when the module is updated, and when Discord starts. A new release is applied in this order:

1. The new Valenced bundle is downloaded.
2. If the release targets a different Discord version, that Discord version is downloaded and installed.
3. On the next Discord start, the new bundle is injected.

You can trigger a check immediately by opening Discord. If root is unavailable, the first check opens Android's install prompt.

## Troubleshooting

Check LSPosed's logs or logcat for the `ValencedAndroid` tag:

```sh
adb logcat -s ValencedAndroid
```

Common issues:

- **Module not listed in LSPosed:** make sure the APK actually installed; some file managers refuse module APKs. Install with `adb install`.
- **Discord is unchanged:** confirm the module is enabled and scoped to `com.discord`, then force stop Discord. Also check that Discord's process is `com.discord` (not a repackaged clone).
- **`TypeError: target is not an object`:** the bundle and Discord versions do not match. This build skips injection in that case and tries to install the pinned Discord version; if you see the error, an older build or a manually installed bundle is still active.
- **Discord never updates:** grant root to the Valenced app, or allow **Install unknown apps** and tap through Android's prompt. Check that notifications are enabled for Valenced to see progress and errors.
- **Storage:** a Discord install needs roughly 500 MB of free space.

## Build

Requirements: JDK 25, Android SDK with platform 37 and build-tools 36.0.0. The Gradle wrapper downloads Gradle 9.6.1.

```sh
export JAVA_HOME=/path/to/jdk-25
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleRelease
```

The APK is written to `app/build/outputs/apk/release/app-release.apk`.

Local release builds are signed with the Android debug key so the result is immediately installable. For a real release, provide a keystore:

```sh
export KEYSTORE_FILE=/path/to/release.keystore
export KEYSTORE_PASSWORD=...
export KEY_ALIAS=...
export KEY_PASSWORD=...
./gradlew :app:assembleRelease
```

## Updating the bundled Valenced

The bundle, its manifest, and the pinned Discord target are checked in under `app/src/main/assets/`. To pull them from a Valenced release:

```sh
./scripts/fetch-bundle.sh 1.3.0
./gradlew :app:assembleRelease
```

The script also reads the release's `valenced.reseam` and writes `release-target.json`, which tells the module which Discord version that bundle belongs to. Bump `versionCode`/`versionName` in `app/build.gradle.kts` when you ship a new bundled release.

The module does not need a new APK for every Valenced release: at runtime it downloads the latest official `valenced.bundle` and `manifest.json` from GitHub and installs the Discord version that release pins. The bundled copies are the offline fallback and the version used until the first successful check.

Use a release whose native API version matches this loader (`apiVersion` in `gradle/libs.versions.toml`, currently `1.1.0`). A bundle built for a newer native API can fail to start on an older loader.

## How it works

The module is a normal Xposed module (`assets/xposed_init` → `app.valenced.xposed.Main`):

1. `Main` hooks `IXposedHookLoadPackage` for `com.discord` and runs the tweak list once in the main process.
2. `scriptLoader` hooks React Native's `JSBundleLoaderDelegate` (`loadScriptFromAssets` / `loadScriptFromFile`).
3. `valencedScriptLoader` checks `ReleaseGuard`, then injects the Hermes bytecode from the downloaded or shipped bundle before Discord's own bundle.
4. The JS bundle talks to native code through the `ValencedBridge`:
   - JS → native: `RNSVGRenderableManager.getBBox` (sync) and `FileReaderModule.readAsDataURL` (async).
   - Native → JS: `ReactInstance.callFunctionOnModule("ValencedBridge", ...)`.
5. Native tweaks provide the plugin system, plugin repositories, file-system/app methods, themes, fonts, and the recovery UI.

Discord updates run in the module app's own process, not inside Discord, through WorkManager:

- `ReleaseRepository` reads the latest release version and its pinned Discord version.
- `DiscordUpdater` downloads the official splits from `https://proxy.vd.ushie.dev` and `https://tracker.vendetta.rocks`.
- `RootInstaller` performs a silent `pm install-create` / `install-write` / `install-commit`.
- `SessionInstaller` is the PackageInstaller fallback that shows Android's confirmation dialog.

The project is split into:

- `app/` — the Xposed module: hooks, bridge, plugin system, bundled JS bytecode, updater.
- `api/` — the native plugin API (`app.valenced:api`) and bridge contract.
- `core/` — shared Kotlin Multiplatform code used by the loader and plugin API.

## Credits

- [Valenced](https://github.com/Valenced/valenced) — the client modification, Android loader, and JS bundle.
- [RevengeXposed](https://github.com/revenge-mod/revenge-xposed) and [Revenge](https://github.com/revenge-mod/revenge-bundle) — the reference Xposed loader architecture this packaging follows.

## License

GPL-3.0. See [LICENSE](LICENSE). The bundled Valenced bytecode and manifest come from the Valenced project and are distributed under the same license.
