package inc.`fun`.joyride.skydive

/**
 * Voice-only safety check for irreversible UI actions (payments, deletions, account removal,
 * final order/message submissions). Requires Gemini to confirm aloud with the user and retry
 * with `user_confirmed = true`.
 */
internal object VoiceRiskGuard {
    private val HIGH_RISK_PATTERN = Regex(
        """\b(pay\s*now|purchase|buy\s*now|place\s*order|checkout|send\s*money|transfer|""" +
            """delete\s*(account|all|permanently)|erase|factory\s*reset|uninstall|remove\s*account|""" +
            """confirm\s*(payment|order|transfer))\b""",
        RegexOption.IGNORE_CASE,
    )

    fun requiresVoiceConfirmation(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        return HIGH_RISK_PATTERN.containsMatchIn(label)
    }
}
