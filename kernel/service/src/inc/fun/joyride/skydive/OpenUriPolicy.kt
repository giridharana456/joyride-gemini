package inc.`fun`.joyride.skydive

/**
 * Policy for `open_uri`: blocks Joyride's own package/content providers so an untrusted
 * screen or prompt cannot launch internal non-exported screens or grant URI permissions.
 */
internal object OpenUriPolicy {
    const val FLAG_NEW_TASK = 0x10000000
    const val FLAG_CLEAR_TASK = 0x00008000

    fun refusal(uri: String, ownPackage: String): String? {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return "empty URI"
        val lower = trimmed.lowercase()
        val pkg = ownPackage.lowercase()
        if ("content://$pkg" in lower) return "this app's own files cannot be opened"
        if (!lower.startsWith("intent:")) return null
        val extras = lower.substringAfter("#intent;", "").split(';')
        for (part in extras) {
            val target = when {
                part.startsWith("component=") -> part.removePrefix("component=").substringBefore('/')
                part.startsWith("package=") -> part.removePrefix("package=")
                else -> continue
            }
            if (target == pkg) return "this app's own screens cannot be opened"
        }
        return null
    }

    fun launchFlags(action: String?): Int =
        if (action?.startsWith("android.settings.") == true) FLAG_NEW_TASK or FLAG_CLEAR_TASK else FLAG_NEW_TASK
}
