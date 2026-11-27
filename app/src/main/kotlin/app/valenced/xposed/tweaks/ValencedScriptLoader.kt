package app.valenced.xposed.tweaks

import app.valenced.xposed.ValencedConstants
import app.valenced.xposed.tweak
import app.valenced.xposed.tweaks.base.InjectorScope
import app.valenced.xposed.tweaks.base.currentAppContext
import app.valenced.xposed.tweaks.base.registerScriptInjector
import app.valenced.xposed.updater.ReleaseGuard
import app.valenced.xposed.updater.UpdateTrigger

/**
 * Loads the Valenced bundle shipped in this module's APK. Depends on [app.valenced.xposed.tweaks.base.scriptLoader].
 *
 * Release builds can load a downloaded bundle from [BundleUpdater] instead of the shipped one.
 */
val valencedScriptLoader by tweak {
    registerScriptInjector { scope: InjectorScope ->
        runValencedScripts(scope)
    }
}

private fun runValencedScripts(scope: InjectorScope) {
    val log = scope.tweakLog

    if (!ReleaseGuard.shouldInject(BundleUpdater.injectionVersion())) {
        val target = ReleaseGuard.latestTarget()
        log.w(
            "Discord is not the build targeted by Valenced ${target?.version}; " +
                "skipping injection and requesting a Discord update",
        )
        UpdateTrigger.request(currentAppContext())
        return
    }

    log.i("Running Valenced scripts...")

    try {
        val downloadedBundle = BundleUpdater.awaitBundle()

        for (f in BundleUpdater.preloads()) {
            log.d("Running preload: ${f.absolutePath}")
            scope.runFile(f.absolutePath)
        }

        if (downloadedBundle != null) {
            log.i("Loading downloaded bundle: ${downloadedBundle.absolutePath}")
            scope.runFile(downloadedBundle.absolutePath)
        } else {
            scope.runAsset(ValencedConstants.BUNDLE_ASSET)
        }
    } catch (e: Throwable) {
        log.e("Unable to run Valenced scripts", e)
    }
}
