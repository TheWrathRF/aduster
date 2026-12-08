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
}
