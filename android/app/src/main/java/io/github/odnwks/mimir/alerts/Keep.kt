package io.github.odnwks.mimir.alerts

/**
 * When the link-keeping service runs (N4b): while any task works or waits for the person, and
 * for [GRACE_MS] after that; and for [AFTER_LEAVING_MS] after the app leaves the screen. Pure rules, so
 * they are tested without a phone.
 */
class Keep(private val now: () -> Long = System::currentTimeMillis) {
    private val startedAt = now()
    private var busyAt = startedAt

    /**
     * Called every few seconds while the service runs: true = keep going, false = stop now.
     * While the PC is not connected the last counts are stale, so they count as nothing (the
     * grace runs and the 5-minute check takes over); one run never passes [MAX_RUN_MS].
     */
    fun tick(connected: Boolean, working: Int, waiting: Int, leftAt: Long = 0, showWorking: Boolean = true): Boolean {
        val t = now()
        if (t - startedAt >= MAX_RUN_MS) return false
        if (connected && (working > 0 || waiting > 0)) busyAt = t
        // [leftAt]: when the app last left the screen (0: it is on screen). For [AFTER_LEAVING_MS] after that
        // the link is held with nothing working too, so a look at another app doesn't end it (S1), whatever
        // "Show Working" says (S9). Outside that time the switch decides.
        return (leftAt > 0 && t - leftAt < AFTER_LEAVING_MS) || (showWorking && t - busyAt < GRACE_MS)
    }

    companion object {
        const val GRACE_MS = 2 * 60_000L
        const val CHECK_MS = 10_000L
        /** A backstop: no run lasts longer than this. */
        const val MAX_RUN_MS = 6 * 60 * 60_000L
        /** How long the link is held after the app leaves the screen with nothing working (Android cuts it about 20 s after, otherwise). */
        const val AFTER_LEAVING_MS = 10 * 60_000L

        /**
         * Whether to start the service: paired, the PC sends finished events (an older PC keeps
         * today's way: the 5-minute check only), the person kept "Show Working while a task runs" on (Android
         * needs the ongoing note for an instant link), and something of theirs works or waits. [leaving]: the app
         * is leaving the screen right now, which starts it for any paired PC, whatever works (S1) and whatever
         * the switch says (S9).
         */
        fun shouldStart(paired: Boolean, pcFinishedEvents: Boolean, working: Int, waiting: Int, showWorking: Boolean = true, leaving: Boolean = false): Boolean =
            paired && (leaving || (showWorking && pcFinishedEvents && (working > 0 || waiting > 0)))
    }
}
