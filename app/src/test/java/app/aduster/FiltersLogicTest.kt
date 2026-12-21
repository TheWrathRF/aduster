package app.aduster

import app.aduster.core.Upstreams
import app.aduster.filters.Device
import app.aduster.filters.FilterCatalog
import app.aduster.filters.FilterJobs
import app.aduster.filters.FilterList
import app.aduster.filters.FilterMeta
import app.aduster.filters.FilterStore
import app.aduster.filters.FilterUpdater
import app.aduster.filters.ListMeta
import app.aduster.filters.UpdatePhase
import app.aduster.settings.Settings
import app.aduster.settings.isHttpsListUrl
import app.aduster.ui.DomainCheck
import app.aduster.ui.LogItem
import app.aduster.ui.QueryAction
import app.aduster.ui.SiteCheck
import app.aduster.ui.SiteReason
import app.aduster.ui.common.failedSummary
import app.aduster.ui.common.phaseWeights
import app.aduster.ui.common.progressFraction
import app.aduster.ui.common.progressLabel
import app.aduster.ui.filters.EditorDraft
import app.aduster.ui.filters.FilterTab
import app.aduster.ui.filters.NOT_A_SITE_HINT
import app.aduster.ui.filters.RULE_SYNTAX
import app.aduster.ui.filters.SiteCheckStep
import app.aduster.ui.filters.allowSiteRule
import app.aduster.ui.filters.browserLines
import app.aduster.ui.filters.dnsVerdict
import app.aduster.ui.filters.failedListNames
import app.aduster.ui.filters.fixSiteCurrent
import app.aduster.ui.filters.fixSitePrimaryFilled
import app.aduster.ui.filters.fixSiteWhy
import app.aduster.ui.filters.gutterDigits
import app.aduster.ui.filters.lineStarts
import app.aduster.ui.filters.listMetaLine
import app.aduster.ui.filters.listUrlHint
import app.aduster.ui.filters.rulesEditorPlaceholder
import app.aduster.ui.filters.showPageRulesSummary
import app.aduster.ui.filters.siteCheckStep
import app.aduster.ui.filters.summaryLineText
import app.aduster.ui.filters.underPageHeading
import app.aduster.ui.filters.updateButtonEnabled
import app.aduster.ui.log.LogLine
import app.aduster.ui.log.offersNeverDecrypt
import app.aduster.ui.log.proxySiteOf
import app.aduster.ui.parseSiteCheck
import app.aduster.ui.settings.exclusionsSavedAfter
import app.aduster.ui.settings.exclusionsToSave
import app.aduster.ui.share.ShareAction
import app.aduster.ui.share.shareActions
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections

/** Pure logic tests for Filters header, phased update progress, Fix a site, and editors. */
class FiltersLogicTest {
    /** Tests serving local HTTP lists temporarily clear the app's local-address refusal and restore it after each test. */
    private val appRefuse = app.aduster.filters.FilterUpdater.refuse

    @org.junit.Before
    fun allowTheLocalServer() {
        app.aduster.filters.FilterUpdater.refuse = { null }
    }

    @org.junit.After
    fun putTheRefusalBack() {
        app.aduster.filters.FilterUpdater.refuse = appRefuse
    }

    private val english = Device(listOf("en"), "Google")

    @Test
    fun progressCountsOnlyVisibleListsFromDefaultCatalog() {
        val s = Settings(httpsFiltering = true)
        val dns = FilterCatalog.enabledDns(s, english)
        val web = FilterCatalog.enabledWeb(s, english) + FilterCatalog.exclusionLists
        val all = dns + web
        assertEquals("default catalog set has 25 downloaded lists (17 visible + 5 companions + 3 never-decrypt)", 25, all.size)
        assertEquals(17, all.count(FilterUpdater::isVisible))
        assertEquals(17, FilterUpdater.downloaded(s, web = true, device = english).size)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        server.executor = pool
        server.createContext("/") { ex ->
            val b = "||ads.example^\n".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-vis-progress").toFile()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val localDns = dns.map { it.copy(url = "$base/${it.id}.txt") }
            val localWeb = web.map { it.copy(url = "$base/${it.id}.txt") }
            val seen = Collections.synchronizedList(mutableListOf<FilterJobs.Progress>())
            FilterUpdater.updateStore(
                store = FilterStore(tmp),
                readSettings = { s },
                check = FilterUpdater.Check.ALL,
                webWanted = { true },
                compileDns = { true },
                compileWeb = { true },
                dnsListsOf = { localDns },
                webListsOf = { localWeb },
                progress = { seen += it },
            )
            val checking = seen.filter { it.phase == UpdatePhase.CHECKING }
            assertEquals("initial 0 of 17 plus 17 completions", 18, checking.size)
            assertTrue("every checking update reports visible total 17", checking.all { it.total == 17 })
            assertEquals((0..17).toList(), checking.map { it.done })
            assertEquals("Checking lists: 6 of 17", progressLabel(UpdatePhase.CHECKING, 6, 17))
            val listNames = all.map { it.name }
            for (p in seen) {
                val label = progressLabel(p.phase, p.done, p.total)
                assertTrue("label must never name a list: $label", listNames.none { label.contains(it) })
            }
        } finally {
            server.stop(0)
            pool.shutdownNow()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun phasesOrderAndWeightsAdaptWithPageFilteringOnAndOff() {
        val s = Settings(httpsFiltering = true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val b = "||ads.example^\n".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-phases").toFile()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val d = FilterCatalog.byId("adguard-dns")!!.copy(url = "$base/dns.txt")
            val w = FilterCatalog.byId("adguard-base")!!.copy(url = "$base/web.txt")

            fun run(withPages: Boolean): List<FilterJobs.Progress> {
                val events = Collections.synchronizedList(mutableListOf<FilterJobs.Progress>())
                FilterUpdater.updateStore(
                    store = FilterStore(Files.createTempDirectory(tmp.toPath(), "run").toFile()),
                    readSettings = { s.copy(httpsFiltering = withPages) },
                    check = FilterUpdater.Check.ALL,
                    webWanted = { withPages },
                    compileDns = { true },
                    compileWeb = { true },
                    dnsListsOf = { listOf(d) },
                    webListsOf = { listOf(w) },
                    progress = { events += it },
                )
                return events
            }

            fun distinctOrder(events: List<FilterJobs.Progress>): List<UpdatePhase> =
                events.map { it.phase }.fold(mutableListOf()) { acc, phase ->
                    if (acc.lastOrNull() != phase) acc += phase
                    acc
                }

            val withPages = run(withPages = true)
            // The DNS rules are applied while page lists may still download; "Applying DNS rules"
            // shows only when nothing is left to check, so it may be skipped here.
            val order = distinctOrder(withPages)
            assertTrue(
                "$order",
                order == listOf(UpdatePhase.CHECKING, UpdatePhase.APPLYING_DNS, UpdatePhase.BUILDING_PAGES) ||
                    order == listOf(UpdatePhase.CHECKING, UpdatePhase.BUILDING_PAGES),
            )
            assertTrue(withPages.all { it.withPages })

            val withoutPages = run(withPages = false)
            assertEquals(listOf(UpdatePhase.CHECKING, UpdatePhase.APPLYING_DNS), distinctOrder(withoutPages))
            assertTrue(withoutPages.none { it.phase == UpdatePhase.BUILDING_PAGES })
            assertTrue(withoutPages.none { it.withPages })
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }

        // Phase weights and fractions adapt when page filtering is off.
        val wOn = phaseWeights(withPages = true)
        val wOff = phaseWeights(withPages = false)
        assertEquals(1f, wOn.values.sum(), 1e-5f)
        assertEquals(1f, wOff.values.sum(), 1e-5f)
        assertTrue(UpdatePhase.BUILDING_PAGES in wOn)
        assertFalse(UpdatePhase.BUILDING_PAGES in wOff)

        val checkOn = progressFraction(UpdatePhase.CHECKING, 6, 17, withPages = true)!!
        val checkOff = progressFraction(UpdatePhase.CHECKING, 6, 17, withPages = false)!!
        assertTrue("checking takes a larger share when page phase is absent", checkOff > checkOn)

        val dnsOn = progressFraction(UpdatePhase.APPLYING_DNS, 17, 17, withPages = true)!!
        val dnsOff = progressFraction(UpdatePhase.APPLYING_DNS, 17, 17, withPages = false)!!
        assertTrue(dnsOn > progressFraction(UpdatePhase.CHECKING, 17, 17, withPages = true)!!)
        assertTrue(dnsOff > progressFraction(UpdatePhase.CHECKING, 17, 17, withPages = false)!!)
        assertTrue(dnsOff > dnsOn)

        // Page compile and waiting for network have no inner progress (indeterminate).
        assertNull(progressFraction(UpdatePhase.BUILDING_PAGES, 17, 17, withPages = true))
        assertNull(progressFraction(UpdatePhase.WAITING_NETWORK, 0, 0, withPages = true))
        assertNull(progressFraction(UpdatePhase.CHECKING, 0, 0, withPages = true))

        assertEquals("Applying DNS rules", progressLabel(UpdatePhase.APPLYING_DNS, 17, 17))
        assertEquals("Building page rules", progressLabel(UpdatePhase.BUILDING_PAGES, 17, 17))
        assertEquals("Waiting for network", progressLabel(UpdatePhase.WAITING_NETWORK, 0, 0))
    }

    @Test
    fun updateButtonIsDisabledWhileRunning() {
        assertTrue(updateButtonEnabled(null))
        for (phase in UpdatePhase.entries) {
            assertFalse(phase.name, updateButtonEnabled(FilterJobs.Progress(phase)))
        }
    }

    @Test
    fun failedVisibleListsAreNamedAndHiddenListsExcluded() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (path.contains("ok")) {
                val b = "||ads.example^\n".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            } else {
                ex.sendResponseHeaders(500, -1)
            }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-failed").toFile()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val okDns = FilterCatalog.byId("adguard-dns")!!.copy(url = "$base/ok-dns.txt")
            val badVisible = FilterCatalog.byId("adguard-base")!!.copy(url = "$base/fail-base.txt")
            val badCompanion = FilterCatalog.trustedCompanions.first { it.id == "adguard-base-trusted" }.copy(url = "$base/fail-comp.txt")
            val badExclusion = FilterCatalog.exclusionLists.first().copy(url = "$base/fail-excl.txt")
            val store = FilterStore(tmp)
            val s = Settings(httpsFiltering = true)
            val seen = Collections.synchronizedList(mutableListOf<FilterJobs.Progress>())

            FilterUpdater.updateStore(
                store = store,
                readSettings = { s },
                check = FilterUpdater.Check.ALL,
                webWanted = { true },
                compileDns = { false },
                compileWeb = { false },
                dnsListsOf = { listOf(okDns) },
                webListsOf = { listOf(badVisible, badCompanion, badExclusion) },
                progress = { seen += it },
            )

            assertEquals(listOf("AdGuard Base"), seen.last().failed)
            assertEquals(listOf("AdGuard Base"), failedListNames(store.readMeta(), s, web = true, device = english))
            assertEquals("Failed: AdGuard Base", failedSummary(listOf("AdGuard Base")))
            assertEquals("Failed: A, B", failedSummary(listOf("A", "B")))
            assertEquals("Failed (5): A, B, C and 2 more", failedSummary(listOf("A", "B", "C", "D", "E")))
            assertNull(failedSummary(emptyList()))
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    @Test
    fun fixASiteNamesTheBlockingListAsTheAppDoes() {
        val s = Settings()
        assertEquals("||ads.example^ from My rules", fixSiteWhy("||ads.example^", "user", s))
        assertEquals("||bank.example^ from AdGuard HTTPS exclusions (banks)", fixSiteWhy("||bank.example^", "adguard-https-banks", s))
        assertEquals("", fixSiteWhy(null, null, s))
        assertTrue(fixSiteCurrent("first.example", "first.example"))
        assertTrue(fixSiteCurrent(" https://First.example/path ", "first.example"))
        assertFalse(fixSiteCurrent("second.example", "first.example"))
        assertFalse(fixSiteCurrent("first.example", null))
        assertFalse(fixSiteCurrent("not a site", "first.example"))
    }

    @Test
    fun pausedOrStoppedFixSiteNeverClaimsToFilter() {
        val now = 1_800_000_000_000L
        val s = Settings(httpsFiltering = true)
        val paused = SiteCheck(decrypted = true, filteringActive = false, reasons = emptyList())
        val lines = browserLines(paused, s, pagesAvailable = true, userExcluded = false, now = now).map { it.first }
        assertTrue(lines.toString(), "Page filtering paused" in lines)
        assertTrue(lines.toString(), lines.none { "Filtered" in it || "filtered" in it.removePrefix("Page filtering") })
        val on = browserLines(SiteCheck(true, true, emptyList()), s, true, false, now).map { it.first }
        assertEquals(listOf("Page filtering active"), on)
        assertEquals("Page filtering off", browserLines(null, Settings(), true, false).single().first)
        assertEquals("Page filtering unavailable", browserLines(null, s, false, false).single().first)
        assertEquals("Off", underPageHeading("Page filtering off"))
        assertEquals("Active", underPageHeading("Page filtering active"))
        assertEquals("Paused until 14:05", underPageHeading("Page filtering paused until 14:05"))
        assertEquals("Not filtered", underPageHeading("Not filtered"))
        val byYou = SiteCheck(false, true, listOf(SiteReason("paused_by_you", 600, null)))
        assertTrue(browserLines(byYou, s, true, false, now).single().first.startsWith("Page filtering paused until "))
        val passed = SiteCheck(false, true, listOf(SiteReason("passed_through", null, null)))
        assertEquals("Passed through without filtering", browserLines(passed, s, true, false, now).single().first)
        assertEquals("Not filtered", browserLines(SiteCheck(false, true, emptyList()), s, true, false, now).single().first)

        val block = DomainCheck(blocked = true, rule = "||ads.example^", list = "user")
        val allow = DomainCheck(blocked = false, rule = null, list = null)
        assertEquals("DNS" to "Blocked", dnsVerdict(block, paused = false))
        assertEquals("DNS rule" to "Block", dnsVerdict(block, paused = true))
        assertEquals("DNS rule" to "Allow", dnsVerdict(allow, paused = true))
        assertEquals("DNS rule" to "Block", dnsVerdict(block.copy(running = false), paused = false))
        // Primary filled CTA only when fixing an active block, active page filter, or bypass.
        assertTrue(fixSitePrimaryFilled(ShareAction.ALLOW, block))
        assertFalse(fixSitePrimaryFilled(ShareAction.ALLOW, allow))
        assertTrue(fixSitePrimaryFilled(ShareAction.PAUSE, allow))
        assertTrue(fixSitePrimaryFilled(ShareAction.FILTER_AGAIN, allow))
        assertFalse(fixSitePrimaryFilled(ShareAction.NEVER_DECRYPT, allow))
    }

    @Test
    fun filtersHeaderSummaryReflectsStateAndFailures() {
        assertTrue(showPageRulesSummary(available = true, httpsFiltering = true, caTrusted = true))
        assertFalse(showPageRulesSummary(available = true, httpsFiltering = true, caTrusted = false))
        assertFalse(showPageRulesSummary(available = true, httpsFiltering = false, caTrusted = true))
        assertFalse(showPageRulesSummary(available = false, httpsFiltering = true, caTrusted = true))

        val now = 10_000_000L
        val ok = ListMeta(rules = 1200, updatedAt = now - 40_000)
        val old = ListMeta(rules = 1200, updatedAt = now - 30 * 3_600_000L)
        val bad = ListMeta(error = "HTTP 500")
        assertEquals("Updating lists…", summaryLineText(FilterMeta(), listOf("a"), updating = true, now = now))
        assertEquals("Not updated yet", summaryLineText(FilterMeta(), listOf("a"), now = now))
        assertEquals("Last updated just now", summaryLineText(FilterMeta(lists = mapOf("a" to ok), lastRun = now - 30_000), listOf("a"), now = now))
        assertEquals("Last checked just now", summaryLineText(FilterMeta(lists = mapOf("a" to old), lastRun = now - 30_000), listOf("a"), now = now))
        assertEquals("Last updated just now, 1 list failed", summaryLineText(FilterMeta(lists = mapOf("a" to ok, "b" to bad), lastRun = now - 30_000), listOf("a", "b"), now = now))
        assertEquals("Checked just now, 2 lists failed", summaryLineText(FilterMeta(lists = mapOf("a" to bad, "b" to bad), lastRun = now - 30_000), listOf("a", "b"), now = now))
        // Disabled lists with stale errors do not affect the header count.
        assertEquals("Last updated just now", summaryLineText(FilterMeta(lists = mapOf("a" to ok, "gone" to bad), lastRun = now - 30_000), listOf("a"), now = now))
    }

    @Test
    fun fixSiteActionsAndLogPassedThrough() {
        val sOn = Settings(httpsFiltering = true)
        val sOff = Settings(httpsFiltering = false)

        assertEquals("@@||shop.example^", allowSiteRule("shop.example"))

        val normal = SiteCheck(decrypted = true, filteringActive = true, reasons = emptyList())
        val botBypassed = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("bot_check", 300, null)))
        val passedThrough = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("passed_through", null, "tls error")))
        val alreadyAllowed = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("user_allowed", null, null)))
        val sensitive = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("never_decrypt", null, null)))

        assertFalse(normal.bypassed)
        assertTrue(botBypassed.bypassed)
        assertTrue(passedThrough.bypassed)
        assertFalse(sensitive.bypassed)

        assertEquals(listOf(ShareAction.PAUSE, ShareAction.ALLOW, ShareAction.NEVER_DECRYPT), shareActions("shop.example", sOn, normal, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.FILTER_AGAIN, ShareAction.ALLOW, ShareAction.NEVER_DECRYPT), shareActions("shop.example", sOn, botBypassed, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.FILTER_AGAIN, ShareAction.ALLOW, ShareAction.NEVER_DECRYPT), shareActions("shop.example", sOn, passedThrough, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.NEVER_DECRYPT), shareActions("shop.example", sOn, alreadyAllowed, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.PAUSE, ShareAction.NEVER_DECRYPT), shareActions("shop.example", sOn.copy(userRules = "@@||shop.example^"), normal, pagesAvailable = true, userExcluded = false))
        // A name under an allowed site is allowed already (the rule covers it), also without page filtering.
        assertEquals(emptyList<ShareAction>(), shareActions("www.shop.example", sOff.copy(userRules = "@@||shop.example^"), null, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.ALLOW), shareActions("shop.example", sOn, sensitive, pagesAvailable = true, userExcluded = false))
        assertEquals(listOf(ShareAction.PAUSE, ShareAction.ALLOW), shareActions("shop.example", sOn, normal, pagesAvailable = true, userExcluded = true))
        assertEquals(listOf(ShareAction.ALLOW), shareActions("shop.example", sOff, null, pagesAvailable = true, userExcluded = false))

        // Log details: proxy site is present for connection rows, page-filtered rows, and folded lookup+connection rows, not plain DNS rows.
        val dnsOnly = LogLine.Query(listOf(LogItem(1, 0, "news.test", 1, 10, QueryAction.UPSTREAM, null, null, 0)))
        val connOnly = LogLine.Query(listOf(LogItem(2, 0, "news.test", 0, 10, QueryAction.UPSTREAM, null, null, 0)))
        val folded = LogLine.Query(
            listOf(
                LogItem(4, 100, "news.test", 0, 10, QueryAction.UPSTREAM, null, null, 0),
                LogItem(3, 0, "news.test", 1, 10, QueryAction.UPSTREAM, null, null, 0),
            ),
        )
        val pageBlock = LogLine.Query(listOf(LogItem(5, 0, "ads.test", 0, 10, QueryAction.FILTERED, null, null, 0, page = "news.test")))
        assertNull(proxySiteOf(dnsOnly, setOf(10)))
        assertEquals("news.test", proxySiteOf(connOnly, setOf(10)))
        assertEquals("news.test", proxySiteOf(folded, setOf(10)))
        assertEquals("news.test", proxySiteOf(pageBlock, setOf(10)))
    }

    @Test
    fun otherAppsProxiedConnectionsStayOutOfBrowsersAndPages() {
        val browsers = setOf(10)
        val mail = LogItem(6, 0, "api.mail.test", 0, 77, QueryAction.UPSTREAM, null, null, 0)
        val chrome = LogItem(7, 0, "news.test", 0, 10, QueryAction.UPSTREAM, null, null, 0)
        val pageBlock = LogItem(8, 0, "ads.test", 0, 10, QueryAction.FILTERED, null, null, 0, page = "news.test")
        val mailLookup = LogItem(9, 0, "api.mail.test", 1, 77, QueryAction.UPSTREAM, null, null, 0)
        assertFalse("Browsers chip", app.aduster.ui.log.logMatches(mail, 0, true, false, null, "", browsers) { "" })
        assertFalse("Pages chip", app.aduster.ui.log.logMatches(mail, 0, false, true, null, "", browsers) { "" })
        assertFalse("Browsers chip, lookup", app.aduster.ui.log.logMatches(mailLookup, 0, true, false, null, "", browsers) { "" })
        for (e in listOf(chrome, pageBlock)) {
            assertTrue(app.aduster.ui.log.logMatches(e, 0, true, false, null, "", browsers) { "" })
            assertTrue(app.aduster.ui.log.logMatches(e, 0, false, true, null, "", browsers) { "" })
        }
        assertTrue("all rows", app.aduster.ui.log.logMatches(mail, 0, false, false, null, "", browsers) { "" })
        // "Never decrypt" is offered for browsers' connections only.
        assertNull(proxySiteOf(LogLine.Query(listOf(mail)), browsers))
        assertEquals("news.test", proxySiteOf(LogLine.Query(listOf(chrome)), browsers))
    }

    @Test
    fun dnsSheetTitlesAreDistinctAndLabelDoesNotRepeatProtocol() {
        val titles = Upstreams.presets.map { Upstreams.sheetTitle(it) }
        assertEquals("every DNS picker row must have a distinct name", titles.size, titles.toSet().size)
        assertEquals("Cloudflare", Upstreams.sheetTitle(Upstreams.byId("cloudflare-doh")))
        assertEquals("Cloudflare (DoT)", Upstreams.sheetTitle(Upstreams.byId("cloudflare-dot")))
        assertEquals("Quad9", Upstreams.sheetTitle(Upstreams.byId("quad9-doh")))
        assertEquals("Quad9 (DoT)", Upstreams.sheetTitle(Upstreams.byId("quad9-dot")))
        assertEquals("AdGuard DNS", Upstreams.sheetTitle(Upstreams.byId("adguard-doh")))
        assertEquals("Network default", Upstreams.sheetTitle(Upstreams.byId("system")))
        assertEquals("Custom", Upstreams.sheetTitle(Upstreams.byId("custom")))

        assertEquals("DNS over HTTPS", Upstreams.sheetDetail(Upstreams.byId("cloudflare-doh")))
        assertEquals("DNS over TLS", Upstreams.sheetDetail(Upstreams.byId("quad9-dot")))
        assertEquals("DNS over HTTPS, unfiltered", Upstreams.sheetDetail(Upstreams.byId("adguard-doh")))

        // Upstreams.label prints the protocol once (not twice).
        assertEquals("Cloudflare, DNS over HTTPS", Upstreams.label("cloudflare-doh", ""))
        assertEquals("Cloudflare, DNS over TLS", Upstreams.label("cloudflare-dot", ""))
        assertEquals("Quad9, DNS over HTTPS", Upstreams.label("quad9-doh", ""))
        assertEquals("Network default", Upstreams.label("system", ""))
        assertEquals("https://dns.example/q", Upstreams.label("custom", "https://dns.example/q"))
        assertEquals("Network default (custom address not valid)", Upstreams.label("custom", ""))
    }

    @Test
    fun myRulesEmptyHelpIsShownOnce() {
        val placeholder = rulesEditorPlaceholder("")
        assertNotNull(placeholder)
        assertTrue(RULE_SYNTAX.none { (rule, _) -> rule == placeholder })
        assertFalse("empty editor placeholder must not repeat the syntax help", placeholder!!.contains("||ads.example.com^"))
        assertNull(rulesEditorPlaceholder("||ads.example^"))
    }

    @Test
    fun noMiddleDotInOwnedCopy() {
        val dot = '\u00B7'
        val allLists: List<FilterList> = FilterCatalog.lists + FilterCatalog.trustedCompanions + FilterCatalog.exclusionLists
        for (l in allLists) {
            assertFalse("list name has middle dot: ${l.name}", l.name.contains(dot))
            assertFalse("list summary has middle dot: ${l.summary}", l.summary.contains(dot))
        }
        for (p in Upstreams.presets) {
            assertFalse(p.label.contains(dot))
            assertFalse(p.detail.contains(dot))
            assertFalse(Upstreams.sheetTitle(p).contains(dot))
            assertFalse(Upstreams.sheetDetail(p).contains(dot))
            assertFalse(Upstreams.label(p.id, "").contains(dot))
        }
        val now = 10_000_000L
        val badMeta = FilterMeta(lists = mapOf("a" to ListMeta(rules = 10, error = "HTTP 500")), compiledRules = 10, lastRun = now - 5_000)
        assertFalse(summaryLineText(badMeta, listOf("a"), now = now).contains(dot))
        val okRow = listMetaLine(ListMeta(rules = 10, updatedAt = now - 5_000), enabled = true, now = now)
        assertFalse((okRow.rules.orEmpty() + okRow.updated.orEmpty()).contains(dot))
        val badRow = listMetaLine(ListMeta(rules = 10, error = "HTTP 500"), enabled = true, now = now)
        assertFalse((badRow.rules.orEmpty() + badRow.updated.orEmpty()).contains(dot))

        val parsed = parseSiteCheck("""{"proxy":true,"decrypted":false,"filtering_active":true,"reasons":[{"kind":"passed_through","reason":"tls_error","detail":"handshake"}]}""")!!
        assertEquals("tls error, handshake", parsed.reasons.single().detail)
        assertFalse(parsed.reasons.single().detail!!.contains(dot))

        val reasons = listOf("never_decrypt", "user_allowed", "bot_check", "media", "opened_anyway", "network_block", "passed_through", "other")
            .map { SiteReason(it, 120, "detail") }
        val lines = browserLines(SiteCheck(decrypted = true, filteringActive = false, reasons = reasons), Settings(httpsFiltering = true), pagesAvailable = true, userExcluded = true, now = now)
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.none { it.first.contains(dot) })
        assertTrue(browserLines(null, Settings(httpsFiltering = false), pagesAvailable = true, userExcluded = false).none { it.first.contains(dot) })
        assertTrue(browserLines(null, Settings(httpsFiltering = true), pagesAvailable = false, userExcluded = false).none { it.first.contains(dot) })
    }

    /** A bypass that ends on another day (a media host's 6 h past midnight) names the day, as Diagnostics does. */
    @Test
    fun aSiteBypassEndingTomorrowNamesTheDay() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDate.of(2026, 11, 27).atTime(23, 0).atZone(zone).toInstant().toEpochMilli()
        val media = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("media", 6 * 3600L, null)))
        val lines = browserLines(media, Settings(httpsFiltering = true), pagesAvailable = true, userExcluded = false, now = now)
        assertTrue(lines.toString(), lines.any { "28 Nov 05:00" in it.first })
    }

    /**
     * My rules' gutter: each line's number at the offset its line starts (a long rule may wrap),
     * and as wide as the last number (a fixed width cut "10" at 200 % font).
     */
    @Test
    fun ruleLineNumbersFollowTheText() {
        assertArrayEquals(intArrayOf(0), lineStarts(""))
        assertArrayEquals(intArrayOf(0, 4, 5), lineStarts("abc\n\nde"))
        assertArrayEquals(intArrayOf(0, 2), lineStarts("a\n"))
        assertEquals(2, gutterDigits(1))
        assertEquals(2, gutterDigits(99))
        assertEquals(3, gutterDigits(100))
        assertEquals(4, gutterDigits(1234))
    }

    /** The Syntax card's rows: each a rule and a few words, no padding spaces to line them up. */
    @Test
    fun syntaxHelpIsRulesBesideWords() {
        assertEquals(7, RULE_SYNTAX.size)
        for ((rule, what) in RULE_SYNTAX) {
            assertEquals(rule, rule.trim())
            assertFalse(rule, rule.contains("  "))
            assertTrue(rule, what.isNotBlank())
        }
        assertTrue(RULE_SYNTAX.any { it.first == "/^ad[0-9]+\\./" })
    }

    /**
     * Fix a site: a name that is no site gets the hint; with the protection process not bound
     * the card for the same name stays (going to the background), a new name waits, and a bind
     * asks again (bound late, the card used to stay empty).
     */
    @Test
    fun fixASiteSaysWhenTheNameIsNoSiteAndAsksAgainOnceBound() {
        assertEquals(SiteCheckStep.CLEAR, siteCheckStep("  ", bound = true, checked = null))
        assertEquals(SiteCheckStep.NOT_A_SITE, siteCheckStep("youtube", bound = true, checked = null))
        assertEquals(SiteCheckStep.NOT_A_SITE, siteCheckStep("not a site", bound = false, checked = null))
        assertEquals(SiteCheckStep.CHECK, siteCheckStep("https://www.example.com/a", bound = true, checked = null))
        assertEquals(SiteCheckStep.CHECK, siteCheckStep("example.com", bound = true, checked = "example.com"))
        assertEquals(SiteCheckStep.KEEP, siteCheckStep("example.com", bound = false, checked = "example.com"))
        assertEquals(SiteCheckStep.WAIT, siteCheckStep("example.com", bound = false, checked = null))
        assertEquals(SiteCheckStep.WAIT, siteCheckStep("other.example", bound = false, checked = "example.com"))
        // A name in its own script is a site (asked in its ASCII form), not "no site".
        assertEquals(SiteCheckStep.CHECK, siteCheckStep("münchen.de", bound = true, checked = null))
        assertEquals(SiteCheckStep.KEEP, siteCheckStep("bücher.example", bound = false, checked = "xn--bcher-kva.example"))
        assertTrue(NOT_A_SITE_HINT.contains("example.com"))
    }

    /**
     * Excluded apps saves only a change: leaving it untouched wrote the settings (and its jobs)
     * again; before the stored set is read nothing is saved over it.
     */
    @Test
    fun excludedAppsSavesOnlyAChange() {
        assertNull(exclusionsToSave(null, null))
        assertNull(exclusionsToSave(setOf("a"), null))
        assertNull(exclusionsToSave(setOf("a"), setOf("a")))
        assertEquals(setOf("a", "b"), exclusionsToSave(setOf("a", "b"), setOf("a")))
        assertEquals(emptySet<String>(), exclusionsToSave(emptySet(), setOf("a")))
    }

    /** A failed write leaves the set marked as not saved, so the next leave of the screen tries again. */
    @Test
    fun excludedAppsStaysUnsavedWhenTheWriteFails() {
        assertEquals(setOf("a", "b"), exclusionsSavedAfter(now = setOf("a", "b"), want = setOf("a", "b"), before = setOf("a"), written = true))
        assertEquals(setOf("a"), exclusionsSavedAfter(now = setOf("a", "b"), want = setOf("a", "b"), before = setOf("a"), written = false))
        // So the same edit is still a change to save.
        assertEquals(setOf("a", "b"), exclusionsToSave(setOf("a", "b"), exclusionsSavedAfter(setOf("a", "b"), setOf("a", "b"), setOf("a"), written = false)))
    }

    /**
     * Two writes in flight end in either order: the one that ends last does not set the saved set
     * back to its own when a newer write has taken over (it would write the same set again, and
     * rebuild the VPN for every app).
     */
    @Test
    fun anOlderWritesLateResultDoesNotSetTheSavedSetBack() {
        val first = setOf("x")
        val second = setOf("x", "y")
        // The second write was marked saved when it started; the first ends after it.
        assertEquals(second, exclusionsSavedAfter(now = second, want = first, before = emptySet(), written = true))
        // A failed older write does not take the newer one's mark either.
        assertEquals(second, exclusionsSavedAfter(now = second, want = first, before = emptySet(), written = false))
    }

    @Test
    fun aListAddressNeedsHttpsAndAHost() {
        assertTrue(isHttpsListUrl("https://list.example/hosts.txt"))
        assertTrue(isHttpsListUrl("  HTTPS://List.Example/hosts.txt "))
        assertFalse(isHttpsListUrl("https://"))
        assertFalse(isHttpsListUrl("https:///hosts.txt"))
        assertFalse(isHttpsListUrl("https://?x=1"))
        // A port or user info is not a host.
        assertFalse(isHttpsListUrl("https://:443/hosts.txt"))
        assertFalse(isHttpsListUrl("https://user:@:443/hosts.txt"))
        assertFalse(isHttpsListUrl("https://user:@/hosts.txt"))
        assertFalse(isHttpsListUrl("https://[]:443/hosts.txt"))
        assertTrue(isHttpsListUrl("https://list.example:8443/hosts.txt"))
        assertTrue(isHttpsListUrl("https://user:@list.example/hosts.txt"))
        assertTrue(isHttpsListUrl("https://[2001:db8::1]:8443/hosts.txt"))
        assertFalse(isHttpsListUrl("http://list.example/hosts.txt"))
        assertFalse(isHttpsListUrl("https://list example/hosts.txt"))
        assertFalse(isHttpsListUrl(""))
        // The hint waits while the typing can still become an address, and shows once it cannot.
        for (partial in listOf("", "h", "HTT", "https:/", "https://")) assertFalse(partial, listUrlHint(partial))
        for (bad in listOf("http://lists.example/a.txt", "ftp", "https:// lists.example")) assertTrue(bad, listUrlHint(bad))
        assertFalse(listUrlHint("https://lists.example/a.txt"))
    }

    @Test
    fun listMetaLineShowsDnsCoveredCountsAndFailures() {
        val now = 1_000_000L
        // Every hostname rule is enforced by the DNS layer: rules is 0, the list still has rules.
        val covered = ListMeta(rules = 0, dnsCovered = 12, updatedAt = now - 5_000)
        val on = listMetaLine(covered, enabled = true, now = now)
        assertEquals("12 rules", on.rules)
        assertEquals("Updated just now", on.updated)
        assertFalse(on.failed)
        val off = listMetaLine(covered, enabled = false, now = now)
        assertEquals("12 rules", off.rules)
        assertNull(off.updated)
        val empty = listMetaLine(ListMeta(), enabled = true, now = now)
        assertNull(empty.rules)
        assertNull(empty.updated)
        val failed = listMetaLine(ListMeta(error = "HTTP 500"), enabled = true, now = now)
        assertEquals("Update failed", failed.updated)
        assertTrue(failed.failed)
    }

    @Test
    fun neverDecryptIsOfferedOnlyForASiteThatIsDecrypted() {
        val on = Settings(httpsFiltering = true)
        val decrypted = SiteCheck(decrypted = true, filteringActive = true, reasons = emptyList())
        assertTrue(offersNeverDecrypt("site.example", on, decrypted, userExcluded = false))
        // Already skipped as a sensitive site: the entry would change nothing.
        val sensitive = SiteCheck(decrypted = false, filteringActive = true, reasons = listOf(SiteReason("never_decrypt", null, null)))
        assertFalse(offersNeverDecrypt("site.example", on, sensitive, userExcluded = false))
        // In the user's own list already, or page filtering off or not running.
        assertFalse(offersNeverDecrypt("site.example", on, decrypted, userExcluded = true))
        assertFalse(offersNeverDecrypt("site.example", Settings(httpsFiltering = false), decrypted, userExcluded = false))
        assertFalse(offersNeverDecrypt("site.example", on, null, userExcluded = false))
        // Page filtering paused: the proxy runs but decrypts nothing, so there is nothing to leave out.
        val paused = SiteCheck(decrypted = false, filteringActive = false, reasons = emptyList())
        assertFalse(offersNeverDecrypt("site.example", on, paused, userExcluded = false))
        assertFalse(offersNeverDecrypt(null, on, decrypted, userExcluded = false))
    }

    /**
     * A rule added elsewhere while My rules is open (Share to Aduster, a Log row's Allow) is
     * taken into the editor while the user has typed nothing, and leaving the screen saves
     * nothing over it: the stale editor text was saved over the shared rule on Back.
     */
    @Test
    fun anEditorTakesInAStoredChangeWhileTheUserHasNotTyped() {
        val shared = "||a.example^\n@@||shared.example^"
        val d = EditorDraft.loaded("||a.example^").stored(shared)
        assertFalse("nothing of the user's to save", d.changed)
        assertEquals(shared, d.text)
        // The same for the never-decrypt list, compared trimmed at both ends.
        val n = EditorDraft.loaded("bank.example", trimStart = true).stored("bank.example\nshop.example")
        assertFalse(n.changed)
        assertEquals("bank.example\nshop.example", n.text)
        assertFalse("spaces alone are no change", EditorDraft.loaded("bank.example", trimStart = true).typed("  bank.example\n").changed)
    }

    /**
     * What the user typed is kept over a change stored elsewhere and saved once: the app's stop
     * saves it, and the screen's end right after finds nothing left to save.
     */
    @Test
    fun anEditorSavesTheUsersTextOnce() {
        var d = EditorDraft.loaded("||a.example^").typed("||a.example^\n||b.example^\n")
        assertTrue(d.changed)
        assertEquals("||a.example^\n||b.example^", d.toSave)
        d = d.stored("||a.example^\n@@||shared.example^")
        assertEquals("the user's text stays", "||a.example^\n||b.example^\n", d.text)
        assertTrue(d.changed)
        d = d.saving()
        assertFalse("saved at the app's stop: the screen's end saves nothing again", d.changed)
        d = d.stored("||a.example^\n||b.example^")
        assertFalse("the stored text caught up", d.changed)
        assertEquals("||a.example^\n||b.example^\n", d.text)
        // A save that failed (a full disk) leaves the text changed: it is neither replaced nor lost.
        val failed = EditorDraft.loaded("x").typed("x\ny").saving().afterSave("x\ny", written = false)
        assertTrue(failed.changed)
        assertEquals("x\ny", failed.stored("x").text)
        // A later save is not undone by an older one ending.
        val newer = EditorDraft.loaded("x").typed("x\ny").saving().typed("x\ny\nz").saving()
        assertFalse(newer.afterSave("x\ny", written = false).changed)
        // Kept across a recreation.
        assertEquals(d, EditorDraft.restored(d.saveable()))
    }

    /**
     * A save on its way is not yet the stored text: the old stored text read meanwhile (a
     * recreation, or a change stored elsewhere) does not replace what the user typed, and a
     * save that then fails leaves it to be saved.
     */
    @Test
    fun aSaveOnItsWayKeepsTheUsersText() {
        val saving = EditorDraft.loaded("A").typed("A\nB").saving()
        assertEquals("A\nB", saving.stored("A").text)
        assertFalse("not saved twice", saving.changed)
        // Recreated while the save is on its way: the old stored text read first.
        val again = EditorDraft.restored(saving.saveable())!!.stored("A")
        assertEquals("A\nB", again.text)
        // Another change stored meanwhile, then the user's save fails: still the user's text, to save.
        val other = saving.stored("A\nS").afterSave("A\nB", written = false)
        assertEquals("A\nB", other.text)
        assertTrue(other.changed)
        // The save lands: in step.
        assertFalse(saving.stored("A\nB").changed)
    }

    /**
     * A large draft keeps the user's text across a recreation up to 100,000 characters: what it
     * was compared with is then read from the settings again (both together halved the limit).
     */
    @Test
    fun aLargeDraftKeepsItsTextAcrossARecreation() {
        val big = "r".repeat(60_000)
        val d = EditorDraft.loaded(big).typed(big + "\nnew")
        val back = EditorDraft.restored(d.saveable())!!
        assertEquals(big + "\nnew", back.text)
        assertTrue("compared with nothing yet: the user's text counts as changed", back.changed)
        val read = back.based(big)
        assertTrue(read.changed)
        assertNull("untouched: read from the settings again", EditorDraft.loaded(big).typed(big).saveable())
        assertNull("over 100,000 untouched: read from the settings again", EditorDraft.loaded("r".repeat(100_001)).saveable())
        val hugeDirty = EditorDraft.loaded("r".repeat(100_000)).typed("r".repeat(100_001))
        assertTrue(hugeDirty.changed)
        assertNull("over 100,000 dirty: too large for saved state bundle", hugeDirty.saveable())
    }

    /**
     * An untouched large draft is read again after a recreation, not kept without its base:
     * kept, it counted as changed and leaving saved it over a rule shared meanwhile.
     */
    @Test
    fun anUntouchedLargeDraftTakesInAChangeAfterARecreation() {
        val big = "r".repeat(60_000)
        val shared = "$big\n@@||allowed.example^"
        val back = EditorDraft.restored(EditorDraft.loaded(big).saveable())?.based(shared)?.stored(shared) ?: EditorDraft.loaded(shared)
        assertEquals(shared, back.text)
        assertFalse(back.changed)
    }

    /**
     * Two saves on their way, the first written and the second failed: the editor knows the
     * first is the stored text (it kept the one before both, and taking the text back to it
     * read as saved while the first stayed stored).
     */
    @Test
    fun aFailedSecondSaveKnowsTheFirstIsStored() {
        val d = EditorDraft.loaded("A")
            .typed("A\nB").saving()
            .typed("A\nB\nC").saving()
            .stored("A\nB")
            .afterSave("A\nB", written = true)
            .afterSave("A\nB\nC", written = false)
        assertTrue(d.changed)
        assertTrue("stored A\nB, not A", d.typed("A").changed)
        assertFalse(d.typed("A\nB").changed)
    }

    @Test
    fun filterTabLabels() {
        assertEquals(
            listOf("All apps", "Browsers", "Custom"),
            FilterTab.entries.map { it.label },
        )
    }
}
