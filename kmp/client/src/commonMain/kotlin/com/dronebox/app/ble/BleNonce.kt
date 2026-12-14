package com.dronebox.app.ble

/**
 * Picking nonces the dock will accept, without being able to ask it.
 *
 * The dock accepts a nonce n only if `mark < n <= mark + WINDOW`
 * (auth_nonce_acceptable(), AUTH_NONCE_MAX_SKIP), then sets `mark = n`. The
 * mark is shared with HTTP and persisted only every 256 nonces, so after a
 * reboot it comes back as `persisted + 256`. Over Wi-Fi the client asks
 * /api/nonce. BLE has no such characteristic, so this cursor works it out
 * from what the dock accepts and refuses:
 *
 * - **Accepted n:** mark = n, so n + 1 is next.
 * - **Refused n:** n <= mark (every guess stays below mark + WINDOW, see
 *   below), so the next guess goes further up, by a gap that grows 256, 1 K,
 *   4 K, ... up to STEP. A small drift (another client sent a few commands)
 *   is found in a few writes and moves the mark only a little. A large one
 *   (a fresh install, a dock that has run for weeks) is still found, because
 *   STEP < WINDOW: no guess can jump past the window.
 * - **No answer** (cancelled, disconnected): see [uncertain]. In step, the write may have landed, so
 *   treat it as accepted. If it did not land, n + 1 is still valid, because
 *   gaps are allowed.
 *
 * Only an accepted write acts, so the real command can be the probe. A
 * refused Extend does nothing, and the accepted one runs once.
 *
 * The cursor outlives each call. A probe cut short by the session's tick
 * timeout resumes where it stopped instead of starting over.
 */
class NonceCursor(stored: Long?) {
    /** Highest nonce known to be at or below the dock's mark. */
    private var floor: Long = stored?.coerceAtLeast(0) ?: 0

    /** How far above [floor] to guess; 1 when in step with the dock. */
    private var gap: Long = if (stored != null && stored >= 0) REBOOT_MARGIN else 1

    private var refusals = 0

    /** Set after [MAX_REFUSALS] refusals in a row: the key is wrong. */
    val gaveUp: Boolean get() = refusals >= MAX_REFUSALS

    fun next(): Long = floor + gap

    fun accepted(n: Long) {
        floor = n
        gap = 1
        refusals = 0
    }

    fun refused(n: Long) {
        floor = maxOf(floor, n)
        gap = if (gap < FIRST_GAP) FIRST_GAP else minOf(gap * GROWTH, STEP)
        refusals++
    }

    /**
     * The write's outcome is unknown (cancelled, or the link dropped).
     *
     * In step with the dock, assume it landed and move on to n + 1, which is
     * valid either way. While probing, retry the same n instead. Moving the
     * floor to n with a large gap could jump past the window if n never
     * arrived, and resetting the gap would throw the probe's progress away.
     * Retrying costs at most one refusal.
     */
    fun uncertain(n: Long) {
        if (gap == 1L && n == next()) accepted(n)
    }

    companion object {
        /** AUTH_NONCE_MAX_SKIP in the firmware's auth.h. */
        const val WINDOW = 1_000_000L

        /** The largest gap: below the window, so consecutive guesses can never skip over it. */
        const val STEP = WINDOW - 1

        /** SECRETS_NONCE_STRIDE + 1: clears the jump a reboot adds to the mark. */
        const val REBOOT_MARGIN = 257L

        const val FIRST_GAP = 256L
        const val GROWTH = 4L

        /**
         * About 8 growing gaps to reach STEP, then ~56 more of a million each.
         * That covers a mark ~56 million ahead of what this phone knew, or about
         * eight months of non-stop heartbeats. Each refusal is one write of
         * ~50 ms, spread over as many ticks as it takes.
         */
        const val MAX_REFUSALS = 64
    }
}
