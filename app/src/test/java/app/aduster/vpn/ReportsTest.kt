package app.aduster.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Saved reports name visited hosts: only the newest stay in Downloads. */
class ReportsTest {
    @Test
    fun onlyTheNewestReportsAreKept() {
        val names = (1..12).map { "Aduster_report_202611%02d-120000.json".format(it) }
        assertEquals(names.take(2), Reports.beyondNewest(names.shuffled(java.util.Random(1)), keep = 10).sorted())
        assertEquals(emptyList<String>(), Reports.beyondNewest(names.take(10)))
        // A copy the system renamed counts as a report; anything else in Downloads is never touched.
        val other = listOf("Aduster_report_20261101-120000 (1).json", "aduster-settings.json", "Aduster_report_notes.txt")
        assertEquals(listOf("Aduster_report_20261101-120000 (1).json"), Reports.beyondNewest(other + names.drop(2), keep = 10))
        // After the clock went back, the report just saved has the oldest name: it stays, the oldest other goes.
        val early = "Aduster_report_20261001-120000.json"
        assertEquals(listOf(names[2]), Reports.beyondNewest(names.drop(2) + early, keep = 10, justSaved = early))
    }

    /** Share report sends the file just saved: by its name, or the system's renamed copy of it. */
    @Test
    fun theReportJustSavedIsTheOneShared() {
        val saved = "Aduster_report_20261125-101500.json"
        val older = "Aduster_report_20261125-090000.json" to 7L
        assertEquals(12L, Reports.savedId(mapOf(older, saved to 12L), saved))
        // A second report in the same second: the system names it "… (1).json"; the newest copy wins.
        val copies = mapOf(saved to 12L, "Aduster_report_20261125-101500 (1).json" to 13L, older)
        assertEquals(13L, Reports.savedId(copies, saved))
        // Never another report, never a file that is not a report.
        assertEquals(null, Reports.savedId(mapOf(older, "Aduster_report_20261125-101500.txt" to 20L), saved))
    }

    /**
     * The report just saved stays when older ones are deleted, also when the system gave it
     * another name (" (1)") because a report of the same second was there: it was looked for
     * under the name asked for, and with a clock set back it was the one deleted.
     */
    @Test
    fun theReportJustSavedStaysUnderTheNameItGot() {
        val found = (1..10).associate { "Aduster_report_202612${10 + it}-120000.json" to it.toLong() } +
            ("Aduster_report_20261201-090000 (1).json" to 99L) + ("Aduster_report_20261201-090000.json" to 98L)
        val gone = Reports.prunable(found, savedId = 99L)
        assertFalse("Aduster_report_20261201-090000 (1).json" in gone)
        assertEquals(listOf("Aduster_report_20261211-120000.json", "Aduster_report_20261201-090000.json"), gone)
    }

    /** The APK's SHA-256 is worked out once per installed file, not on every export (about 18 MB each time). */
    @Test
    fun theApkIsHashedOncePerInstall() {
        val hash = Reports.ApkHash()
        var runs = 0
        val compute = { runs++; "ab12" }
        assertEquals("ab12", hash.of("/data/app/base.apk", 1_000, 18_000_000, compute))
        assertEquals("ab12", hash.of("/data/app/base.apk", 1_000, 18_000_000, compute))
        assertEquals(1, runs)
        hash.of("/data/app/base.apk", 2_000, 18_100_000, compute)
        assertEquals("an update", 2, runs)
        // A hash that could not be read is tried again next time.
        val failing = Reports.ApkHash()
        var tries = 0
        failing.of("/x.apk", 1, 1) { tries++; "" }
        failing.of("/x.apk", 1, 1) { tries++; "" }
        assertEquals(2, tries)
    }

    /** Failed report deletion is reported as a failure, never as "no reports". */
    @Test
    fun failedReportDeletionIsReported() {
        assertEquals(Reports.DeleteResult.Deleted(3), Reports.deleteResultOf { 3 })
        assertEquals(Reports.DeleteResult.Empty, Reports.deleteResultOf { 0 })
        assertEquals(Reports.DeleteResult.Failed, Reports.deleteResultOf { throw SecurityException("no") })
        assertEquals(Reports.DeleteResult.Failed, Reports.deleteResultOf { -1 })
        assertEquals(Reports.DeleteResult.Failed, Reports.deleteResultOf(delete = { 0 }, remaining = { 2 }))
        assertEquals(Reports.DeleteResult.Empty, Reports.deleteResultOf(delete = { 0 }, remaining = { 0 }))
        assertEquals("Could not delete reports. Check Downloads.", Reports.deletedText(Reports.DeleteResult.Failed))
        assertEquals("Deleted 1 report", Reports.deletedText(Reports.DeleteResult.Deleted(1)))
        assertEquals("No reports from this install. Older copies may remain in Downloads.", Reports.deletedText(Reports.DeleteResult.Empty))
    }
}
