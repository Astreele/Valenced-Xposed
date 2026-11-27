package app.valenced.xposed.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReleaseParsingTest {
    @Test
    fun parsesDiscordVersionNames() {
        assertEquals(
            DiscordVersion(352, 6, DiscordVersion.Type.ALPHA),
            DiscordVersion.fromVersionName("352.6 - Alpha"),
        )
        assertEquals(352206, DiscordVersion.fromVersionName("352.6 - Alpha")!!.toVersionCode())
        assertEquals(352006, DiscordVersion.fromVersionName("352.6 - Stable")!!.toVersionCode())
        assertEquals(352106, DiscordVersion.fromVersionName("352.6 - Beta")!!.toVersionCode())
        assertEquals(352010, DiscordVersion.fromVersionName("352.10 - Stable")!!.toVersionCode())
        assertNull(DiscordVersion.fromVersionName("352.6"))
        assertNull(DiscordVersion.fromVersionName("Discord 352.6 - Alpha"))
    }

    @Test
    fun readsTheTargetFromThePatchSource() {
        val source = """
            val DISCORD: CompatiblePackage = "com.discord"("352.6 - Alpha")
        """.trimIndent()

        assertEquals("352.6 - Alpha", ReleaseRepository.parseTargetFromSource(source))
    }

    @Test
    fun readsTheTargetFromAReseamManifest() {
        val toml = """
            [bundle]
            version = "1.3.0"

            [[patches]]
            id = "app.valenced.patches.discord.valenced"

            [patches.compatibility]
            kind = "packages"

            [[patches.compatibility.packages]]
            package = "com.discord"
            versions = ["352.6 - Alpha"]
        """.trimIndent()

        assertEquals("352.6 - Alpha", ReleaseRepository.parseTargetFromReseam(toml))
    }

    @Test
    fun ignoresOtherPackagesInAReseamManifest() {
        val toml = """
            [[patches.compatibility.packages]]
            package = "com.example.other"
            versions = ["1.0.0 - Stable"]

            [[patches.compatibility.packages]]
            package = "com.discord"
            versions = ["352.6 - Alpha"]
        """.trimIndent()

        assertEquals("352.6 - Alpha", ReleaseRepository.parseTargetFromReseam(toml))
    }

    @Test
    fun parsesTheShippedTargetAsset() {
        val json =
            """{"version":"1.3.0","targetName":"352.6 - Alpha","targetCode":352206,"fetchedAt":0}"""

        val target = ReleaseRepository.parseTarget(json)!!
        assertEquals("1.3.0", target.version)
        assertEquals("352.6 - Alpha", target.targetName)
        assertEquals(352206, target.targetCode)
    }
}
