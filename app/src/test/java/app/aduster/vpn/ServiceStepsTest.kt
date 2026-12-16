package app.aduster.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ServiceStepsTest {
    /** Only a shortage that ends in killed processes drops the page engine's caches. */
    @Test
    fun onlyASevereShortageDropsThePageEnginesCaches() {
        assertFalse(trimIsSevere(5)) // RUNNING_MODERATE
        assertFalse(trimIsSevere(10)) // RUNNING_LOW
        assertTrue(trimIsSevere(15)) // RUNNING_CRITICAL
        assertFalse(trimIsSevere(20)) // UI_HIDDEN
        assertTrue(trimIsSevere(40)) // BACKGROUND
        assertTrue(trimIsSevere(60)) // MODERATE
        assertTrue(trimIsSevere(80)) // COMPLETE
    }

    /**
     * A settings change whose new tunnel cannot be made stops protection: the old tunnel still
     * names the proxy that was just stopped or restarted, so every page would fail under
     * "Protected". An unchanged tunnel stays; a new one replaces it.
     */
    @Test
    fun aTunnelThatCannotBeRebuiltStopsProtection() {
        assertEquals(TunnelStep.STOP, planTunnel("new", { "old" }) { null }.first)
        assertEquals(TunnelStep.KEEP, planTunnel("same", { "same" }) { error("built an unchanged tunnel") }.first)
    }

    /**
     * Building the tunnel records it as running (`buildTun` sets the signature): a new tunnel is
     * still put to use, not taken for the unchanged one (the engine stayed on the old
     * descriptor and the new one leaked).
     */
    @Test
    fun aRebuiltTunnelReplacesTheOldOne() {
        var running: String? = "old"
        val (step, tun) = planTunnel("new", { running }) { running = "new"; "tun" }
        assertEquals(TunnelStep.REPLACE, step)
        assertEquals("tun", tun)
    }

    /** Only the engine's own "ok" counts as a loaded DNS table; an error or a broken answer asks for a rebuild. */
    @Test
    fun aDnsTableLoadIsReadFromItsAnswer() {
        assertTrue(dnsTableLoaded("""{"ok":true,"list_rules":12,"user_rules":0,"skipped":0}"""))
        assertFalse(dnsTableLoaded("""{"ok":false,"error":"unsupported version"}"""))
        assertFalse(dnsTableLoaded("""{"ok":false,"error":"panic"}"""))
        assertFalse(dnsTableLoaded("not json"))
        assertFalse(dnsTableLoaded("{}"))
    }

    /** A command that ends with protection off takes the card away, unless a start queued behind it needs it. */
    @Test
    fun aStopEndsTheCardUnlessAStartWaits() {
        assertTrue(serviceEnds(running = false, startsQueued = 0))
        assertFalse(serviceEnds(running = false, startsQueued = 1))
        assertFalse(serviceEnds(running = true, startsQueued = 0))
    }

    /**
     * A start that fails is still counted among the queued starts while it stops: only other
     * starts keep the card and the service (its own count kept the card up under a stopped
     * protection when a re-post came in meanwhile).
     */
    @Test
    fun aFailedStartEndsTheServiceUnlessAnotherStartWaits() {
        val alone = AtomicInteger(1)
        assertTrue(endsAfterStop(running = false, startsQueued = alone, ownStart = AtomicBoolean(true)))
        assertEquals(0, alone.get())
        val another = AtomicInteger(2)
        assertFalse(endsAfterStop(running = false, startsQueued = another, ownStart = AtomicBoolean(true)))
        assertEquals(1, another.get())
    }

    /**
     * Any stop in a start's own turn gives the start's place back, not only the stops the start
     * names as its own: a start that found protection running rebuilt the tunnel, the rebuild
     * failed and stopped protection, and the card and the sticky service stayed up over a
     * stopped protection (the start's place still counted as a start on its way).
     */
    @Test
    fun aFailedRebuildInsideAStartEndsTheService() {
        val queued = AtomicInteger(1)
        val own = AtomicBoolean(true)
        assertTrue(endsAfterStop(running = false, startsQueued = queued, ownStart = own))
        // Given back once: the start's own end does not count it again.
        assertFalse(own.get())
        assertEquals(0, queued.get())
        // No start holds the turn (a stop command, a revoke): nothing to give back.
        val none = AtomicInteger(0)
        assertTrue(endsAfterStop(running = false, startsQueued = none, ownStart = null))
        assertEquals(0, none.get())
    }

    /**
     * The screen-on certificate check runs after the tasks queued before it: protection turned
     * off meanwhile, it must not rebuild anything (a rebuild made a tunnel and a DNS engine
     * under a protection shown as off), and neither when page filtering is off.
     */
    @Test
    fun aQueuedCertificateCheckActsOnlyOnRunningPageFiltering() {
        assertFalse(caRecheckChanges(running = false, httpsFiltering = true, trustedNow = true, trustedBefore = false))
        assertFalse(caRecheckChanges(running = false, httpsFiltering = true, trustedNow = false, trustedBefore = null))
        assertFalse(caRecheckChanges(running = true, httpsFiltering = false, trustedNow = true, trustedBefore = false))
        assertTrue(caRecheckChanges(running = true, httpsFiltering = true, trustedNow = true, trustedBefore = false))
        assertTrue(caRecheckChanges(running = true, httpsFiltering = true, trustedNow = false, trustedBefore = null))
        assertFalse(caRecheckChanges(running = true, httpsFiltering = true, trustedNow = true, trustedBefore = true))
    }

    /**
     * A resume while protection is off (the end-of-pause alarm after the filtering process
     * ended during a pause) writes nothing to the timeline: a "resumed" entry after the stop hid
     * Home's note on why protection stopped.
     */
    @Test
    fun aResumeWhileOffIsNotInTheTimeline() {
        assertFalse(resumeIsLogged(running = false, pausedUntil = 123L))
        assertFalse(resumeIsLogged(running = false, pausedUntil = Long.MAX_VALUE))
        assertTrue(resumeIsLogged(running = true, pausedUntil = 123L))
        assertFalse(resumeIsLogged(running = true, pausedUntil = 0L))
    }

    /**
     * A command that comes while a start is queued keeps the service sticky (answered from the
     * running state alone, it left a protection that was starting unrestartable), and one while
     * protection runs too.
     */
    @Test
    fun commandsDuringAStartKeepTheServiceSticky() {
        assertTrue(staysSticky(running = false, startsQueued = 1))
        assertTrue(staysSticky(running = true, startsQueued = 0))
        assertFalse(staysSticky(running = false, startsQueued = 0))
    }

    /**
     * A timed pause read back after a restart of the process is anchored to the boot clock at
     * once, as the engine anchors what is left: a wall clock moved afterwards changes neither its
     * end nor when it is over (unanchored, the app ended it early or showed it an hour late).
     */
    @Test
    fun aRestoredPauseIsAnchoredToTheBootClock() {
        val (wall, boot) = 100_000_000L to 5_000_000L
        val end = wall + 14 * 60_000
        val deadline = pauseDeadline(end, wall, boot)
        assertEquals(boot + 14 * 60_000, deadline)
        // A minute later the wall clock was set back an hour, or forward an hour.
        assertEquals(wall + 60_000 - 3_600_000 + 13 * 60_000, realignedPauseEnd(end, deadline, wall + 60_000 - 3_600_000, boot + 60_000))
        assertEquals(wall + 60_000 + 3_600_000 + 13 * 60_000, realignedPauseEnd(end, deadline, wall + 60_000 + 3_600_000, boot + 60_000))
        assertEquals(0L, pauseDeadline(0, wall, boot))
        assertEquals(0L, pauseDeadline(Long.MAX_VALUE, wall, boot))
        assertEquals(boot, pauseDeadline(wall - 1, wall, boot))
    }

    /**
     * With one reading of the clocks, a pause not over always has an end to show: two readings at
     * a start let a pause that ran out between them stay "still paused" with no end, no alarm and
     * no refiltering.
     */
    @Test
    fun aPauseNotOverAtOneReadingHasAnEndToShow() {
        val (wall, boot) = 100_000_000L to 5_000_000L
        for (left in listOf(-1L, 0L, 1L, 60_000L)) {
            val end = wall + left
            val deadline = boot + left
            val over = pauseOverAt(end, deadline, wall, boot)
            assertEquals("left $left", left <= 0, over)
            assertTrue("left $left", over || realignedPauseEnd(end, deadline, wall, boot) > 0)
        }
    }

    /**
     * A timed pause over on the boot clock shows no end: "now" as its end read as still paused
     * by a second, later look at a wall clock set back meanwhile.
     */
    @Test
    fun aPauseOverOnTheBootClockShowsNoEnd() {
        assertEquals(0L, realignedPauseEnd(pausedUntil = 9_000, deadlineBoot = 1_000, nowWall = 5_000, nowBoot = 1_000))
        assertEquals(0L, realignedPauseEnd(pausedUntil = 9_000, deadlineBoot = 1_000, nowWall = 5_000, nowBoot = 2_000))
    }

    /**
     * A rule the app saved while this process wrote the settings itself (a pause, a start) is
     * loaded: that write hands back the new rule, and the reload after it compared the settings
     * with themselves and loaded nothing until the next start.
     */
    @Test
    fun aRuleSavedDuringAPauseIsLoaded() {
        assertTrue("the engine has the old rules", userRulesToLoad(initialized = true, loaded = "||a.example^", now = "||a.example^\n||b.example^"))
        assertFalse(userRulesToLoad(initialized = true, loaded = "||a.example^\n||b.example^", now = "||a.example^\n||b.example^"))
        assertFalse("loaded with the tables", userRulesToLoad(initialized = false, loaded = null, now = "||a.example^"))
        assertTrue("never loaded", userRulesToLoad(initialized = true, loaded = null, now = ""))
    }

    /**
     * An exit of a run that was already replaced does not rebuild the tunnel under the new run;
     * the exit of the run being started does, also when it comes before the native start returns
     * (counted after it, that exit read the old run and the tunnel stayed up with no DNS engine).
     */
    @Test
    fun anExitOfAReplacedRunIsNotActedOn() {
        val runs = EngineRuns()
        assertTrue(runs.start { true })
        val first = runs.now() // run 1 exits; its rebuild waits behind a reconfigure
        assertTrue(runs.start { true }) // that reconfigure started run 2
        assertFalse(runs.isCurrent(first))
        assertTrue(runs.isCurrent(runs.now()))
        // Run 3 exits on its own thread before the native start has returned.
        var exited = -1L
        assertTrue(runs.start { exited = runs.now(); true })
        assertTrue("the new run's own exit is acted on", runs.isCurrent(exited))
        // A start that failed: an exit read before it is no longer current either.
        val before = runs.now()
        assertFalse(runs.start { false })
        assertFalse(runs.isCurrent(before))
    }

    /** A site check without the page filter answers without the filter tables. */
    @Test
    fun aHostCheckWithoutThePageFilterLoadsNoTables() {
        assertFalse(hostCheckNeedsTables(0))
        assertTrue(hostCheckNeedsTables(8443))
    }

    /**
     * A card post Android refuses (a foreground start while the VPN is being revoked) keeps the
     * card's id and age: the id flipped first, and the next look found no card under it.
     */
    @Test
    fun aRefusedCardPostChangesNothing() {
        val card = CardState(1, 2)
        val shown = mutableListOf<Pair<Int, Boolean>>()
        val cancelled = mutableListOf<Int>()
        card.post(shown = false, now = 100, foreground = true, renewAfter = 1_000, show = { id, fg -> shown += id to fg }, cancel = { cancelled += it })
        assertEquals(listOf(1 to true), shown)
        assertEquals(100L, card.bornAt)
        // Young and shown: updated in place.
        card.post(shown = true, now = 200, foreground = false, renewAfter = 1_000, show = { id, fg -> shown += id to fg }, cancel = { cancelled += it })
        assertEquals(1 to false, shown.last())
        // Old: a new card under the other id, refused.
        val refused = runCatching {
            card.post(shown = true, now = 5_000, foreground = false, renewAfter = 1_000, show = { _, _ -> throw SecurityException("not allowed") }, cancel = { cancelled += it })
        }
        assertTrue(refused.isFailure)
        assertEquals("id kept", 1, card.id)
        assertEquals("age kept", 100L, card.bornAt)
        assertEquals(emptyList<Int>(), cancelled)
        // The next post renews it.
        card.post(shown = true, now = 5_001, foreground = false, renewAfter = 1_000, show = { id, fg -> shown += id to fg }, cancel = { cancelled += it })
        assertEquals(2 to true, shown.last())
        assertEquals(listOf(1), cancelled)
        assertEquals(5_001L, card.bornAt)
    }
}
