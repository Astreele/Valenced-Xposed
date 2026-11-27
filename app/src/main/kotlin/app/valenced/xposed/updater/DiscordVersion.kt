package app.valenced.xposed.updater

/**
 * A Discord Android version, such as `352.6 - Alpha`.
 *
 * Discord encodes the release channel in the version code: `<major><channel><minor>`, where
 * channel is stable = 0, beta = 1, alpha = 2 and minor is zero-padded to two digits.
 */
data class DiscordVersion(
    val major: Int,
    val minor: Int,
    val type: Type,
) {
    enum class Type(val label: String) {
        STABLE("Stable"),
        BETA("Beta"),
        ALPHA("Alpha"),
    }

    fun toVersionCode(): Int =
        "$major${type.ordinal}${if (minor < 10) "0" else ""}$minor".toInt()

    override fun toString(): String = "$major.$minor - ${type.label}"

    companion object {
        private val NAME = Regex("""^(\d+)\.(\d+) - (Stable|Beta|Alpha)$""")

        fun fromVersionName(name: String): DiscordVersion? {
            val match = NAME.matchEntire(name.trim()) ?: return null
            val (major, minor, label) = match.destructured
            val type = Type.entries.firstOrNull { it.label == label } ?: return null
            return DiscordVersion(major.toIntOrNull() ?: return null, minor.toIntOrNull() ?: return null, type)
        }
    }
}
