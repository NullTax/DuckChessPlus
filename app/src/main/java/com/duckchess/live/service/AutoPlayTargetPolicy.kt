package com.duckchess.live.service

/**
 * Fail-closed foreground target policy for opt-in Auto Play.
 * Package and opponent label must come from the same active accessibility window.
 */
internal object AutoPlayTargetPolicy {
    enum class BlockReason {
        NO_ACTIVE_WINDOW,
        UNSUPPORTED_APP,
        BOT_NOT_DETECTED
    }

    data class Decision(
        val allowed: Boolean,
        val reason: BlockReason? = null,
        val packageName: String = ""
    )

    private val supportedPackages = setOf("com.duckchess.plus", "com.duckchess.plus.debug", "com.chess", "org.lichess.mobileapp")
    private val ratedComputerLabel = Regex("""\bcomputer\s*\(\s*\d{3,4}\s*\)(?=\W|$)""")
    private val explicitBotContext = Regex(
        """\bplaying\s+(?:against|vs\.?|versus)\s+(?:a\s+)?(?:computer|bot)\b"""
    )
    private val opponentContext = Regex(
        """\bopponent.{0,32}(?:computer|bot)\b|\b(?:computer|bot).{0,32}opponent\b"""
    )

    fun evaluate(packageName: String?, visibleText: String): Decision {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isBlank()) return Decision(false, BlockReason.NO_ACTIVE_WINDOW)
        if (pkg !in supportedPackages) return Decision(false, BlockReason.UNSUPPORTED_APP, pkg)

        val text = visibleText.lowercase()
        val botDetected = text.contains("computer opponent") ||
            text.contains("bot opponent") ||
            ratedComputerLabel.containsMatchIn(text) ||
            explicitBotContext.containsMatchIn(text) ||
            opponentContext.containsMatchIn(text)
        return if (botDetected) Decision(true, packageName = pkg)
        else Decision(false, BlockReason.BOT_NOT_DETECTED, pkg)
    }

    fun describeBlocked(decision: Decision): String = when (decision.reason) {
        BlockReason.NO_ACTIVE_WINDOW -> "No active foreground window"
        BlockReason.UNSUPPORTED_APP -> "Unsupported foreground app: ${decision.packageName}"
        BlockReason.BOT_NOT_DETECTED -> "Bot opponent not detected in ${decision.packageName}"
        null -> "Auto Play allowed"
    }
}
