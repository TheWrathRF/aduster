package app.aduster.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class LifecycleNoticesTest {
    /**
     * A network monitor that was stopped tells the engine nothing more: a loss posted to the main
     * thread before its stop ran after the next monitor had pushed the new network, and the
     * engine stayed offline until the next network change (the new monitor does not repeat what
     * it already sent).
     */
    @Test
    fun aStoppedMonitorTellsTheEngineNothing() {
        val sent = mutableListOf<String>()
        val feed = NetworkFeed { dns, _, _, handle, _, _ -> sent += "$dns@$handle" }
        feed.push("1.1.1.1", true, true, 7, "", "Wi-Fi")
        feed.push("1.1.1.1", true, true, 7, "", "Wi-Fi")
        assertEquals(listOf("1.1.1.1@7"), sent)
        feed.stop()
        feed.push("", true, true, 0, "", "")
        assertEquals(listOf("1.1.1.1@7"), sent)
    }

    /** Protection that starts again takes both "stopped" notices away, the revoked one too. */
    @Test
    fun aStartClearsTheRevokedNoticeToo() {
        assertEquals(setOf(Notifications.ID_STOPPED, Notifications.ID_REVOKED), Notifications.CLEARED_AT_START.toSet())
    }

    /**
     * After a reboot or an update, protection that was on but lost its VPN consent asks for it
     * again with the revoked notice (it used to stay off without a word); off, it stays quiet.
     */
    @Test
    fun aBootWithoutConsentAsksForItAgain() {
        assertEquals(BootAction.START, bootAction(enabled = true, consented = true))
        assertEquals(BootAction.ASK_CONSENT, bootAction(enabled = true, consented = false))
        assertEquals(BootAction.NONE, bootAction(enabled = false, consented = false))
        assertEquals(BootAction.NONE, bootAction(enabled = false, consented = true))
    }

    /**
     * A boot that cannot start protection (Android refuses a foreground start from the
     * background, the settings cannot be read) is reported and ends the broadcast: nothing
     * escapes from the coroutine, which would end the process. Only a refused start is a stop the
     * user is told about: with unreadable settings it is not known that protection was on.
     */
    @Test
    fun aBootThatCannotStartReportsAndFinishes() {
        for (broken in listOf("start", "settings")) {
            val events = mutableListOf<String>()
            kotlinx.coroutines.runBlocking {
                restoreAfterBoot(
                    enabled = { if (broken == "settings") throw java.io.IOException("unreadable") else true },
                    consented = { true },
                    start = { throw SecurityException("not allowed") },
                    askConsent = { events += "consent" },
                    failed = { e, refused -> events += "failed ${e.javaClass.simpleName}${if (refused) " refused" else ""}" },
                    finish = { events += "finish" },
                    record = { refused -> events += "timeline ${if (refused) "refused" else "no consent"}" },
                )
            }
            val expected = if (broken == "start") listOf("failed SecurityException refused", "timeline refused", "finish") else listOf("failed IOException", "finish")
            assertEquals(broken, expected, events)
        }
        // Nothing to restore: nothing started, one finish.
        val quiet = mutableListOf<String>()
        kotlinx.coroutines.runBlocking {
            restoreAfterBoot({ false }, { true }, { quiet += "start" }, { quiet += "consent" }, { _, _ -> quiet += "failed" }, { quiet += "finish" }, { quiet += "timeline" })
        }
        assertEquals(listOf("finish"), quiet)
        // No consent: asked for, and the timeline says why protection stayed off.
        val asked = mutableListOf<String>()
        kotlinx.coroutines.runBlocking {
            restoreAfterBoot({ true }, { false }, { asked += "start" }, { asked += "consent" }, { _, _ -> asked += "failed" }, { asked += "finish" }) { refused ->
                asked += "timeline ${if (refused) "refused" else "no consent"}"
            }
        }
        assertEquals(listOf("consent", "timeline no consent", "finish"), asked)
    }

    /**
     * Strict Private DNS is reported while protection is off too (no monitor then): it sends
     * queries around the tunnel on its own, and Diagnostics showed "Off" with it on.
     */
    @Test
    fun strictPrivateDnsIsReportedWhileProtectionIsOff() {
        assertEquals("monitor says on", true, privateDnsStrictOf(true) { false })
        assertEquals("monitor says off", false, privateDnsStrictOf(false) { true })
        assertEquals("no monitor: the system's answer", true, privateDnsStrictOf(null) { true })
        assertEquals(false, privateDnsStrictOf(null) { false })
    }

    /**
     * Offline, a running monitor follows no network: Diagnostics and reports read the system's
     * setting then, not the last network's (or the "off" of a monitor that started offline).
     */
    @Test
    fun strictPrivateDnsIsReadFromTheSystemWhileOffline() {
        assertEquals(true, privateDnsStrictOf(monitoredStrict(hasNetwork = false, linkStrict = false)) { true })
        assertEquals(false, privateDnsStrictOf(monitoredStrict(hasNetwork = false, linkStrict = true)) { false })
        assertEquals(true, privateDnsStrictOf(monitoredStrict(hasNetwork = true, linkStrict = true)) { false })
    }

    /** Repeated boots without VPN consent do not duplicate the same failure stop in the timeline. */
    @Test
    fun bootStopDoesNotDuplicateSameFailure() {
        assertEquals(true, shouldRecordBootStop(null))
        assertEquals(true, shouldRecordBootStop(Timeline.Entry(1L, Timeline.STARTED, "at boot", "")))
        assertEquals(true, shouldRecordBootStop(Timeline.Entry(1L, Timeline.STOPPED, "turned off", "user")))
        assertEquals(false, shouldRecordBootStop(Timeline.Entry(1L, Timeline.STOPPED, "the VPN permission is missing", "failure")))
    }
}
