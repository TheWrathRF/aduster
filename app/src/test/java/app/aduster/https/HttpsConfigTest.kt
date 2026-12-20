package app.aduster.https

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The browser list: kept until an app is installed, removed or changed. */
class HttpsConfigTest {
    @After
    fun forget() = HttpsConfig.forgetBrowsers()

    /**
     * A package query that was already running when an app was installed or removed read the
     * list from before it: that list must not be kept over the event (the browsers would be
     * missing the new app until the next package event).
     */
    @Test
    fun aListReadAcrossAPackageEventIsNotKept() {
        HttpsConfig.forgetBrowsers()
        val before = listOf(Browser("old.browser", 1, "Old"))
        val after = listOf(Browser("old.browser", 1, "Old"), Browser("new.browser", 2, "New"))
        // The event lands while the query runs.
        val first = HttpsConfig.browsers {
            HttpsConfig.forgetBrowsers()
            before
        }
        assertEquals("the caller gets what it read", before, first)
        assertEquals("the next call reads again", after, HttpsConfig.browsers { after })
        // A list read with no event meanwhile is kept.
        assertEquals(after, HttpsConfig.browsers { error("read again") })
    }

    @Test
    fun ipv6ExclusionsCanonicalizeConsistently() {
        assertEquals("2001:db8::1", HttpsConfig.exclusionHost("2001:0db8:0000:0000::1"))
        assertEquals("2001:db8::1", HttpsConfig.exclusionHost("[2001:0DB8::0001]:8443"))
        assertEquals("2001:0db8::1", HttpsConfig.withNeverDecrypt("2001:0db8::1", "2001:db8::1"))
        assertEquals("", HttpsConfig.withoutNeverDecrypt("2001:0db8::1", "2001:db8::1"))
        assertEquals("! 2001:db8::1", HttpsConfig.withoutNeverDecrypt("! 2001:db8::1\n2001:0db8::1", "2001:db8::1"))
    }
}
