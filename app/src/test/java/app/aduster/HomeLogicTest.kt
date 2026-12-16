package app.aduster

import app.aduster.filters.FilterMeta
import app.aduster.filters.ListMeta
import app.aduster.https.Browser
import app.aduster.ui.DayStat
import app.aduster.ui.LogFilterRequest
import app.aduster.ui.LogItem
import app.aduster.ui.QueryAction
import app.aduster.ui.Stats
import app.aduster.ui.common.Protection
import app.aduster.ui.historySlots
import app.aduster.ui.home.FIRST_RUN_TITLE
import app.aduster.ui.home.FIRST_RUN_VPN_NOTE
import app.aduster.ui.home.PAUSE_CHOICES
import app.aduster.ui.home.barFraction
import app.aduster.ui.home.dayDescription
import app.aduster.ui.home.homeListsDetail
import app.aduster.ui.home.isFirstRun
import app.aduster.ui.home.pauseSheetNote
import app.aduster.ui.home.rulesDetail
import app.aduster.ui.home.stateTitle
import app.aduster.ui.home.statusDetail
import app.aduster.ui.home.weekTrend
import app.aduster.ui.log.logMatches
import app.aduster.ui.pageFilteringStatus
import app.aduster.ui.parseSiteCheck
import app.aduster.ui.settings.CertStep
import app.aduster.ui.settings.RETREATS_HEADING
import app.aduster.ui.settings.browserFilterRows
import app.aduster.ui.settings.certStep
import app.aduster.ui.settings.diagnosticsBannerDetail
import app.aduster.ui.settings.exitLines
import app.aduster.ui.settings.formatFingerprint
import app.aduster.ui.settings.installStep
import app.aduster.ui.settings.invalidLinesNote
import app.aduster.ui.settings.isChromiumBrowser
import app.aduster.ui.settings.licenceTitle
import app.aduster.ui.settings.pageStatusFine
import app.aduster.ui.settings.retreatName
import app.aduster.ui.settings.timelineLines
import app.aduster.ui.settings.upstreamLabel
import app.aduster.vpn.ProcessExits
import app.aduster.vpn.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.TimeZone

/** Pure logic tests for Home, Page filtering setup, Diagnostics copy and separator cleanup. */
class HomeLogicTest {
    private val midDot = '\u00B7'

    @Test
    fun historySlotsAlwaysFillThirtySlotsForZeroOneAndFortyDays() {
        // 0 days recorded (fresh install before stats exist): 30 empty tracks.
        val zero = historySlots(emptyList(), DayStat(0, 0, 0), slots = 30)
        assertEquals(30, zero.size)
        assertTrue(zero.all { it == null })

        // 1 day recorded (today only): 29 empty tracks before today's bar at the right edge.
        val one = historySlots(emptyList(), DayStat(100, 12, 4), slots = 30)
        assertEquals(30, one.size)
        assertTrue(one.take(29).all { it == null })
        assertEquals(DayStat(100, 12, 4), one.last())

        // 40 days recorded: trimmed to the newest 30 days ending at today.
        val fortyHistory = (61L..99L).map { DayStat(it, it * 10, it) }
        val forty = historySlots(fortyHistory, DayStat(100, 1000, 100), slots = 30)
        assertEquals(30, forty.size)
        assertEquals((71L..100L).toList(), forty.map { it?.day })
    }

    @Test
    fun weekChartBarsDescriptionsAndTrend() {
        assertEquals(0f, barFraction(0, 50))
        assertEquals(0.5f, barFraction(25, 50))
        val monday = LocalDate.of(2026, 12, 14).toEpochDay()
        assertEquals("Monday, 12 blocked, selected", dayDescription(monday, isToday = false, DayStat(monday, 40, 12), selected = true))
        assertEquals("Today, 0 blocked", dayDescription(monday, isToday = true, DayStat(monday, 4, 0), selected = false))
        assertEquals("Monday, no data", dayDescription(monday, isToday = false, null, selected = false))

        // Day one and the first week: no earlier week, no trend.
        assertNull(weekTrend(historySlots(emptyList(), DayStat(100, 10, 5), slots = 14)))
        assertNull(weekTrend(historySlots(listOf(DayStat(95, 10, 10)), DayStat(100, 10, 5), slots = 14)))
        // 100 the week before, 118 this week.
        val before = (87L..93L).map { DayStat(it, 50, if (it == 87L) 100 else 0) }
        val week = (94L..99L).map { DayStat(it, 50, if (it == 94L) 100 else 0) }
        assertEquals("+18% vs last week", weekTrend(historySlots(before + week, DayStat(100, 50, 18), slots = 14)))
        assertEquals("−50% vs last week", weekTrend(historySlots(before, DayStat(100, 50, 50), slots = 14)))
        assertEquals("Same as last week", weekTrend(historySlots(before, DayStat(100, 50, 100), slots = 14)))
        // Installed late on the last day of the earlier week: partial week is not compared.
        val evening = listOf(DayStat(93, 10, 5)) + (94L..99L).map { DayStat(it, 900, 500) }
        assertNull(weekTrend(historySlots(evening, DayStat(100, 900, 500), slots = 14)))
    }

    @Test
    fun statusActiveLineCoversEveryProtectionState() {
        assertEquals("Protected", stateTitle(Protection.ON))
        assertEquals("Paused", stateTitle(Protection.PAUSED))
        assertEquals("Off", stateTitle(Protection.OFF))

        assertNull(statusDetail(Protection.ON, pausedUntil = 0))
        assertNull(statusDetail(Protection.OFF, pausedUntil = 0))
        assertEquals("Until you resume", statusDetail(Protection.PAUSED, pausedUntil = Long.MAX_VALUE))
        assertEquals("IPv4-only answers stay on", pauseSheetNote(ipv4Only = true))
        assertNull(pauseSheetNote(ipv4Only = false))

        val zone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val at1430 = 14 * 3_600_000L + 30 * 60_000L
            assertEquals("Resumes at 14:30", statusDetail(Protection.PAUSED, pausedUntil = at1430))
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun pauseChoicesAndDurations() {
        assertEquals(
            listOf("5 min" to 5, "15 min" to 15, "1 hour" to 60, "Until you resume" to 0),
            PAUSE_CHOICES.map { it.label to it.minutes },
        )
    }

    @Test
    fun firstRunNoteShowsOnlyBeforeProtectionHasEverRun() {
        assertTrue(isFirstRun(running = false, stats = Stats.EMPTY, timeline = emptyList()))
        assertFalse(isFirstRun(running = true, stats = Stats.EMPTY.copy(running = true), timeline = emptyList()))
        assertFalse(isFirstRun(running = false, stats = Stats.EMPTY, timeline = listOf(Timeline.Entry(1_000L, Timeline.STARTED, "from the app"))))
        // A fresh install already carries today's date; only counted lookups mean it has run.
        assertTrue(isFirstRun(running = false, stats = Stats.EMPTY.copy(day = 20_000L), timeline = emptyList()))
        assertFalse(isFirstRun(running = false, stats = Stats.EMPTY.copy(day = 20_000L, queries = 3L), timeline = emptyList()))
        assertFalse(
            isFirstRun(
                running = false,
                stats = Stats.EMPTY.copy(day = 20_000L, history = listOf(DayStat(19_999L, 40L, 2L))),
                timeline = emptyList(),
            ),
        )
        assertEquals("Filtering stays on this phone", FIRST_RUN_TITLE)
        assertTrue(FIRST_RUN_VPN_NOTE.contains("local VPN"))
        assertFalse(FIRST_RUN_VPN_NOTE.contains(midDot))
    }

    @Test
    fun homeListsDetailReflectsUpdatesAndFailures() {
        val now = 1_800_000_000_000L
        val h = 3_600_000L
        val ok = ListMeta(rules = 10, updatedAt = now - h)
        val failed = ListMeta(rules = 10, updatedAt = now - 9 * h, error = "HTTP 500")
        fun line(vararg lists: Pair<String, ListMeta>) =
            homeListsDetail(FilterMeta(lists = mapOf(*lists), lastRun = now - h), lists.map { it.first }, now)
        assertEquals("Update failed", line("a" to failed, "b" to failed))
        assertEquals("Updated 1 h ago", line("a" to ok, "b" to failed))
        assertEquals("Checked 1 h ago", line("a" to ok.copy(updatedAt = now - 30 * h)))
        assertEquals("Not updated yet", homeListsDetail(FilterMeta(), emptyList(), now))
    }

    @Test
    fun logFilterRequestTargetsDomainOrApp() {
        val domainReq = LogFilterRequest(query = "ads.example")
        val appReq = LogFilterRequest(appUid = 10123)
        val matchingDomain = LogItem(1, 0, "ads.example", 1, 10100, QueryAction.BLOCKED, null, null, 0)
        val matchingApp = LogItem(2, 0, "other.example", 1, 10123, QueryAction.BLOCKED, null, null, 0)
        val apps = mapOf(10100 to "Example app", 10123 to "Second app")

        assertTrue(logMatches(matchingDomain, 0, false, false, domainReq.appUid, domainReq.query, emptySet()) { apps[it].orEmpty() })
        assertFalse(logMatches(matchingApp, 0, false, false, domainReq.appUid, domainReq.query, emptySet()) { apps[it].orEmpty() })
        assertTrue(logMatches(matchingApp, 0, false, false, appReq.appUid, appReq.query, emptySet()) { apps[it].orEmpty() })
        assertFalse(logMatches(matchingDomain, 0, false, false, appReq.appUid, appReq.query, emptySet()) { apps[it].orEmpty() })

        // Searching a page host finds third-party requests blocked on that page.
        val pageTracker = LogItem(3, 0, "ads.cdn.example", 0, 10100, QueryAction.FILTERED, null, null, 0, page = "news.example")
        assertTrue(logMatches(pageTracker, 0, false, false, null, "news.example", setOf(10100)) { apps[it].orEmpty() })
        assertTrue(logMatches(pageTracker, 0, false, false, null, "NEWS", setOf(10100)) { apps[it].orEmpty() })
    }

    @Test
    fun pageFilteringCertificateSetupAndLiveStatus() {
        assertEquals(CertStep.CHECKING, certStep(installed = null, needsNew = false, savedAs = null))
        assertEquals(CertStep.CHECKING, certStep(installed = true, needsNew = null, savedAs = null))
        assertEquals(CertStep.SAVE, certStep(installed = false, needsNew = false, savedAs = null))
        assertEquals(CertStep.INSTALL, certStep(installed = false, needsNew = false, savedAs = "Aduster_CA.crt"))
        assertEquals(CertStep.READY, certStep(installed = true, needsNew = false, savedAs = "Aduster_CA.crt"))
        assertEquals(CertStep.REPLACE, certStep(installed = true, needsNew = true, savedAs = null))

        assertTrue(installStep(null).contains("Aduster_CA.crt"))
        assertTrue(installStep("").contains("Aduster_CA.crt"))
        assertEquals(
            "Search Android Settings for \"CA certificate\", tap Install anyway, and select Aduster_CA (1).crt in Downloads.",
            installStep("Aduster_CA (1).crt"),
        )
        assertEquals("Invalid entry on line 2", invalidLinesNote(listOf(2)))
        assertEquals("Invalid entries on lines 2, 5", invalidLinesNote(listOf(2, 5)))
        val fp = (0 until 32).joinToString(":") { "%02X".format(it) }
        val lines = formatFingerprint(fp).lines()
        assertEquals(4, lines.size)
        assertTrue(lines.all { !it.startsWith(":") && !it.endsWith(":") && it.split(':').size == 8 })
        assertEquals("AA:BB:CC", formatFingerprint("AA:BB:CC"))

        val running = Stats.EMPTY.copy(running = true, httpsActive = true, httpsState = "on")
        assertEquals("Unavailable", pageFilteringStatus(available = false, httpsOn = true, caInstalled = true, stats = running, paused = false))
        assertEquals("Off", pageFilteringStatus(true, httpsOn = false, caInstalled = true, stats = running, paused = false))
        assertEquals("Certificate required", pageFilteringStatus(true, true, caInstalled = false, stats = running, paused = false))
        assertEquals("Certificate required", pageFilteringStatus(true, true, true, running.copy(httpsActive = false, httpsState = "ca_untrusted"), false))
        assertEquals("Unavailable", pageFilteringStatus(true, true, true, running.copy(httpsActive = false, httpsState = "start_failed"), false))
        assertEquals("No browser", pageFilteringStatus(true, true, true, running.copy(httpsActive = false, httpsState = "no_browser"), false))
        assertEquals("Paused", pageFilteringStatus(true, true, true, running, paused = true))
        assertEquals("On", pageFilteringStatus(true, true, true, running, false))
        assertEquals("On", pageFilteringStatus(true, true, true, Stats.EMPTY, false))
        // Broken page filtering surfaces even while paused.
        val broken = Stats.EMPTY.copy(running = true, httpsActive = false, httpsState = "ca_key_unreadable")
        assertEquals("Certificate required", pageFilteringStatus(true, true, true, broken, paused = true))
        assertEquals("Unavailable", pageFilteringStatus(true, true, true, broken.copy(httpsState = "start_failed"), paused = true))
        assertTrue(pageStatusFine("Unavailable", available = false))
        assertFalse(pageStatusFine("Unavailable", available = true))
    }

    @Test
    fun browserClassificationMarksChromiumAsFilteredAndFirefoxAsDnsOnly() {
        assertTrue(isChromiumBrowser("com.android.chrome"))
        assertTrue(isChromiumBrowser("com.chrome.beta"))
        assertTrue(isChromiumBrowser("com.brave.browser"))
        assertTrue(isChromiumBrowser("com.microsoft.emmx"))
        assertTrue(isChromiumBrowser("com.sec.android.app.sbrowser"))
        assertTrue(isChromiumBrowser("com.vivaldi.browser"))
        assertTrue(isChromiumBrowser("org.cromite.cromite"))
        assertTrue(isChromiumBrowser("app.vanadium.browser"))

        assertFalse(isChromiumBrowser("org.mozilla.firefox"))
        assertFalse(isChromiumBrowser("org.mozilla.fenix"))
        assertFalse(isChromiumBrowser("org.mozilla.focus"))
        assertFalse(isChromiumBrowser("org.torproject.torbrowser"))
        assertFalse(isChromiumBrowser("com.example.browser"))

        val installed = listOf(
            Browser("com.android.chrome", 10100, "Chrome"),
            Browser("org.mozilla.firefox", 10200, "Firefox"),
            Browser("com.brave.browser", 10300, "Brave"),
            Browser("com.example.browser", 10400, "Example browser"),
        )
        val rows = browserFilterRows(
            browsers = installed,
            filteredBrowsers = listOf("Example browser"),
            untrustedBrowsers = listOf("Brave"),
        )
        assertEquals(
            listOf(
                "Chrome" to "Page filtering",
                "Firefox" to "DNS only",
                "Brave" to "DNS only",
                "Example browser" to "Page filtering",
            ),
            rows.map { it.browser.name to it.status },
        )
        assertEquals(listOf(true, false, false, true), rows.map { it.pageFiltered })
        // Page filtering off (or no certificate yet): nothing is filtered in pages right now, and a
        // Chromium browser still says it is supported; an excluded browser gets neither.
        val off = browserFilterRows(installed, pagesOn = false, excludedApps = setOf("org.mozilla.firefox"))
        assertEquals(listOf("Supported", "Excluded", "Supported", "DNS only"), off.map { it.status })
        assertEquals(listOf(false, false, false, false), off.map { it.pageFiltered })
        val idle = browserFilterRows(installed.take(2), pagesOn = true, active = false)
        assertEquals(listOf("Supported", "DNS only"), idle.map { it.status })
        assertFalse(idle.first().pageFiltered)
        val excluded = browserFilterRows(installed, excludedApps = setOf("com.android.chrome"))
        assertEquals("Chrome" to "Excluded", excluded.first().let { it.browser.name to it.status })
        assertFalse(excluded.first().pageFiltered)
    }

    @Test
    fun diagnosticsUpstreamLabelReplacesRawSystem() {
        assertEquals("Network default", upstreamLabel("system"))
        assertEquals("Network default", upstreamLabel(null))
        assertEquals("Network default", upstreamLabel(""))
        assertEquals("DoH, cloudflare-dns.com", upstreamLabel("doh cloudflare-dns.com"))
        assertEquals("DoT, one.one.one.one", upstreamLabel("dot one.one.one.one"))
        assertEquals("custom", upstreamLabel("custom"))
    }

    @Test
    fun formattedStringsHaveNoMiddleDotSeparator() {
        val now = 10_000_000L
        val rulesText = rulesDetail(now - 120_000L, now)
        assertEquals("Updated 2 min ago", rulesText)
        assertEquals("Not updated yet", rulesDetail(0, now))

        val timeline = timelineLines(
            listOf(
                Timeline.Entry(1_000, Timeline.STARTED, "from the app"),
                Timeline.Entry(2_000, Timeline.PAUSED, "for 5 min"),
                Timeline.Entry(3_000, Timeline.RESUMED, "by you"),
                Timeline.Entry(4_000, Timeline.STOPPED, "turned off in the app", "user_off"),
            ),
        )
        val exits = exitLines(
            listOf(
                ProcessExits.Exit("app.aduster", 2_000, "app updated", "update", "cached", 0, 0),
                ProcessExits.Exit("app.aduster:core", 1_000, "crash", "crash", "foreground service", 0, 0),
            ),
        )
        assertEquals(listOf("App: updated", "Protection: crashed"), exits.map { it.first })

        val site = parseSiteCheck(
            """{"proxy":true,"decrypted":false,"filtering_active":true,"reasons":[{"kind":"passed_through","reason":"tls_error","detail":"handshake"}]}""",
        )!!
        assertEquals("tls error, handshake", site.reasons.single().detail)

        val licence = licenceTitle("GoogleSansCode-OFL.txt")
        assertEquals("Google Sans Code, OFL", licence)

        val texts = buildList {
            add(rulesText)
            add(licence)
            add(site.reasons.single().detail!!)
            add(installStep("Aduster_CA (1).crt"))
            add(upstreamLabel("system"))
            add(upstreamLabel("doh dns.example"))
            addAll(PAUSE_CHOICES.map { it.label })
            addAll(timeline.flatMap { listOf(it.first, it.second) })
            addAll(exits.flatMap { listOf(it.first, it.second) })
            add(dayDescription(20_803L, isToday = true, DayStat(20_803L, 10, 5), selected = false))
            add(FIRST_RUN_TITLE)
            add(statusDetail(Protection.PAUSED, Long.MAX_VALUE)!!)
        }
        assertTrue(texts.none { midDot in it })
    }

    /** Past weekdays stay English to match "Today" even on a non-English phone locale. */
    @Test
    fun weekChartLabelsStayEnglishAcrossLocales() {
        val prev = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            // 2026-12-16 is a Wednesday (epoch day 20803).
            val wed = java.time.LocalDate.of(2026, 12, 16).toEpochDay()
            assertEquals("Today", app.aduster.ui.home.weekDayLabel(wed, isToday = true, narrow = false))
            assertEquals("Tue", app.aduster.ui.home.weekDayLabel(wed - 1, isToday = false, narrow = false))
            assertEquals("Mon", app.aduster.ui.home.weekDayLabel(wed - 2, isToday = false, narrow = false))
            assertEquals("T", app.aduster.ui.home.weekDayLabel(wed - 1, isToday = false, narrow = true))
            assertEquals("Requests blocked today", app.aduster.ui.home.blockedDayCaption(6, 6, wed))
            assertEquals("Requests blocked on Tuesday", app.aduster.ui.home.blockedDayCaption(5, 6, wed))
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }

    /** Clearing the Log while scrolled down re-pins at top with seq 0 so new entries never show a stale "N new" bar. */
    @Test
    fun clearingLogWhileScrolledDownResetsPinAndSeenSeq() {
        val scrolled = app.aduster.ui.log.LogScrollPin(pinnedTop = false, seenSeq = 5000L)
        // Before the first read completes, empty entries do not disturb restored scroll state.
        assertEquals(scrolled, app.aduster.ui.log.logPinAfterUpdate(scrolled, entriesEmpty = true, logRead = false, topSeq = 0L))
        // Once read, an empty log (cleared) resets pin to top and seenSeq to 0.
        val cleared = app.aduster.ui.log.logPinAfterUpdate(scrolled, entriesEmpty = true, logRead = true, topSeq = 0L)
        assertEquals(app.aduster.ui.log.LogScrollPin(pinnedTop = true, seenSeq = 0L), cleared)
        // New entries after clear advance seenSeq while pinnedTop stays true.
        val afterNew = app.aduster.ui.log.logPinAfterUpdate(cleared, entriesEmpty = false, logRead = true, topSeq = 5003L)
        assertEquals(app.aduster.ui.log.LogScrollPin(pinnedTop = true, seenSeq = 5003L), afterNew)
        // A rewound log clamps seenSeq downward.
        val rewound = app.aduster.ui.log.logPinAfterUpdate(scrolled, entriesEmpty = false, logRead = true, topSeq = 100L)
        assertEquals(app.aduster.ui.log.LogScrollPin(pinnedTop = false, seenSeq = 100L), rewound)

        // A leading restart marker (negative sequence) must not reset topSeqOf below real query entries.
        val withRestart = listOf(
            app.aduster.ui.log.LogLine.Marker(LogItem(-999L, 2_000L, "", 0, -1, QueryAction.RESTARTED, null, null, 0)),
            app.aduster.ui.log.LogLine.Day(20_000L, "d20000"),
            app.aduster.ui.log.LogLine.Query(listOf(LogItem(42L, 1_000L, "a.example", 1, 10, QueryAction.UPSTREAM, null, null, 0))),
        )
        assertEquals(42L, app.aduster.ui.log.topSeqOf(withRestart))
    }

    /** Short DNS labels disclose invalid custom fallbacks and keep AdGuard's unfiltered qualifier. */
    @Test
    fun shortDnsLabelsDiscloseFallbackAndUnfilteredQualifier() {
        assertEquals("Network default", app.aduster.core.Upstreams.shortLabel("custom", "bad host"))
        assertTrue(app.aduster.core.Upstreams.customInvalid("custom", "bad host"))
        assertEquals("https://dns.example/q", app.aduster.core.Upstreams.shortLabel("custom", "https://dns.example/q"))
        assertEquals("Quad9", app.aduster.core.Upstreams.shortLabel("quad9-doh", ""))
        assertEquals("AdGuard DNS", app.aduster.core.Upstreams.shortLabel("adguard-doh", ""))
        assertTrue(app.aduster.core.Upstreams.sheetDetail(app.aduster.core.Upstreams.byId("adguard-doh")).contains("unfiltered"))
    }

    /** Diagnostics shows placeholders before the first poll, a dash when stopped, and readable retreat names. */
    @Test
    fun diagnosticsPlaceholdersAndBannerDetails() {
        val ds = app.aduster.ui.settings.DiagnosticsStates
        assertEquals("…", ds.uptimeText(loaded = false, running = false, seconds = 0))
        assertEquals("–", ds.uptimeText(loaded = true, running = false, seconds = 0))
        assertEquals("5 min", ds.uptimeText(loaded = true, running = true, seconds = 300))
        assertEquals("…", ds.countText(loaded = false, value = 0))
        assertEquals("1,200", ds.countText(loaded = true, value = 1200))
        assertEquals("6 min on Wi-Fi", diagnosticsBannerDetail(true, "6 min", "Wi-Fi"))
        assertEquals("Wi-Fi", diagnosticsBannerDetail(false, "–", "Wi-Fi"))
        assertEquals("Temporarily disabled filters", RETREATS_HEADING)
        assertEquals("Element hiding", retreatName("inline"))
    }
}
