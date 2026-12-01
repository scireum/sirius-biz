/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.isenguard

import sirius.kernel.Sirius
import java.time.Duration

/**
 * Lets tests of rate limits run within a single rate limiting window.
 *
 * [Isenguard] counts calls in fixed windows which are aligned to the wall clock. A test which registers several
 * calls and expects the limit to be exceeded fails if a window ends while it runs, as counting starts over in the
 * next window.
 *
 * Note that this only ensures that enough time is left in the window. Calls registered earlier within the same
 * window still count, e.g. when a test is re-run locally within the same interval.
 */
object RateLimitWindows {

    /**
     * Contains the time a test may take to register its calls without leaving the current window.
     */
    private val MINIMAL_REMAINING_TIME = Duration.ofSeconds(10)

    /**
     * Waits until the current window of the given realm has at least [MINIMAL_REMAINING_TIME] left.
     *
     * If the current window ends sooner, this blocks until the next one has started.
     *
     * @param realm the realm whose interval is configured in `isenguard.limit.<realm>.interval`
     */
    fun ensureTimeLeftInWindow(realm: String) {
        // Mirrors Isenguard, which truncates the configured interval to whole seconds.
        val intervalMillis = Sirius.getSettings().getMilliseconds("isenguard.limit.$realm.interval") / 1000 * 1000
        check(intervalMillis > MINIMAL_REMAINING_TIME.toMillis()) {
            "Realm '$realm' needs an interval of more than $MINIMAL_REMAINING_TIME, but has ${intervalMillis}ms."
        }

        val window = System.currentTimeMillis() / intervalMillis
        val remainingMillis = (window + 1) * intervalMillis - System.currentTimeMillis()
        if (remainingMillis >= MINIMAL_REMAINING_TIME.toMillis()) {
            return
        }

        Thread.sleep(remainingMillis.coerceAtLeast(0))
        // Thread.sleep measures monotonic time, whereas Isenguard uses the wall clock which may lag behind slightly.
        while (System.currentTimeMillis() / intervalMillis == window) {
            Thread.sleep(1)
        }
    }
}
