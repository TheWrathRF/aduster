package app.aduster

import androidx.compose.ui.unit.dp
import app.aduster.core.Upstreams
import app.aduster.filters.UserRules
import app.aduster.settings.Settings
import app.aduster.settings.SettingsBackup
import app.aduster.settings.ThemeMode
import app.aduster.settings.coreKey
import app.aduster.settings.sanitized
import app.aduster.settings.updateOrKeep
import app.aduster.settings.trySave
import app.aduster.ui.DayStat
import app.aduster.ui.LogItem
import app.aduster.ui.QueryAction
import app.aduster.ui.Stats
import app.aduster.ui.common.segmentShape
import app.aduster.ui.endTime
import app.aduster.ui.historySlots
import app.aduster.ui.parseDomainCheck
import app.aduster.ui.parseSiteCheck
import app.aduster.ui.settings.PackageFacts
import app.aduster.ui.settings.appRows
import app.aduster.ui.settings.shownApps
import app.aduster.ui.settings.timelineLines
import androidx.compose.ui.graphics.toArgb
import app.aduster.ui.theme.pastBar
import app.aduster.ui.theme.switchEdge
import app.aduster.vpn.Timeline
import app.aduster.vpn.realignedPauseEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** The pure logic behind the screens, no Android runtime needed. */
class UiLogicTest {
    @Test
    fun adguardFullBuildsFollowTheirLists() {
        // Each full build is on exactly when its list is, and is not a list of its own.
        val on = Settings()
        val base = app.aduster.filters.FilterCatalog.trustedCompanions.first { it.adguardTrustedOf == "adguard-cookies" }
        assertTrue(app.aduster.filters.FilterCatalog.enabledWeb(on).any { it.id == base.id })
        val off = Settings(listOverrides = mapOf("adguard-cookies" to false))
        assertFalse(app.aduster.filters.FilterCatalog.enabledWeb(off).any { it.id == base.id })
        assertFalse(app.aduster.filters.FilterCatalog.all(on).any { it.adguardTrustedOf != null })
        assertTrue(app.aduster.filters.FilterCatalog.stored(on).any { it.id == base.id })
        app.aduster.filters.FilterCatalog.trustedCompanions.forEach { assertNotNull(app.aduster.filters.FilterCatalog.byId(it.adguardTrustedOf!!)) }
    }

    /**
     * Excluded apps lists every app with a launcher entry that reaches the network, system or
     * not (the Google app, Chrome); background parts only behind the switch; an app with no
     * network of its own (Google's assistant app: the Google app makes its connections) only in search, with the
     * app to exclude instead.
     */
    @Test
    fun excludedAppsListsLaunchableAppsAndNamesTheCarrier() {
        val facts = listOf(
            PackageFacts("com.google.android.apps.bard", "Assistant", system = false, uid = 10150, internet = false, launchable = true),
            PackageFacts("com.google.android.googlequicksearchbox", "Google", system = true, uid = 10120, internet = true, launchable = true),
            PackageFacts("com.android.chrome", "Chrome", system = true, uid = 10130, internet = true, launchable = true),
            PackageFacts("com.google.android.safetycore", "Android System SafetyCore", system = true, uid = 10140, internet = true, launchable = false),
            // A launcher app whose network permission sits in another package of its shared UID.
            PackageFacts("com.example.front", "Front", system = false, uid = 10200, internet = false, launchable = true),
            PackageFacts("com.example.back", "Back service", system = false, uid = 10200, internet = true, launchable = false),
            PackageFacts("com.example.calc", "Calculator", system = false, uid = 10210, internet = false, launchable = true),
        )
        val rows = appRows(facts)
        fun pkgs(l: List<app.aduster.ui.InstalledApp>) = l.map { it.pkg }.toSet()
        val main = shownApps(rows, "", background = false, excluded = emptySet())
        assertEquals(setOf("com.google.android.googlequicksearchbox", "com.android.chrome", "com.example.front"), pkgs(main))
        val withBackground = shownApps(rows, "", background = true, excluded = emptySet())
        assertEquals(pkgs(main) + setOf("com.google.android.safetycore", "com.example.back"), pkgs(withBackground))
        val assistant = shownApps(rows, "assist", background = false, excluded = emptySet()).single()
        assertEquals("com.google.android.apps.bard", assistant.pkg)
        assertFalse(assistant.network)
        assertEquals("Uses Google's connection. Exclude Google instead.", assistant.note)
        assertEquals("No direct internet access", shownApps(rows, "calc", background = false, excluded = emptySet()).single().note)
        assertNull(main.first { it.pkg == "com.android.chrome" }.note)
        // A background part found by search; an excluded one stays listed without the switch.
        assertEquals(listOf("com.google.android.safetycore"), shownApps(rows, "safety", background = false, excluded = emptySet()).map { it.pkg })
        assertTrue("com.example.back" in pkgs(shownApps(rows, "", background = false, excluded = setOf("com.example.back"))))
        // An app switched on keeps its place in the list (the screen puts only those excluded
        // when it opened first).
        assertEquals(main.map { it.pkg }, shownApps(rows, "", background = false, excluded = setOf("com.google.android.googlequicksearchbox")).map { it.pkg })
        // Android's own apps on a core system UID (Settings runs as UID 1000, with the system
        // server): behind the switch and in search, not in the main list.
        val system = appRows(facts + PackageFacts("com.android.settings", "Settings", system = true, uid = 1000, internet = true, launchable = true))
        assertFalse("com.android.settings" in pkgs(shownApps(system, "", background = false, excluded = emptySet())))
        assertTrue("com.android.settings" in pkgs(shownApps(system, "", background = true, excluded = emptySet())))
        assertTrue("com.android.settings" in pkgs(shownApps(system, "settings", background = false, excluded = emptySet())))
        // An excluded package that no longer has a network or a launcher entry can still be
        // found and switched back.
        val gone = PackageFacts("com.example.gone", "Gone", system = false, uid = 10300, internet = false, launchable = false)
        assertTrue("com.example.gone" in pkgs(shownApps(appRows(facts + gone, keep = setOf("com.example.gone")), "", background = false, excluded = setOf("com.example.gone"))))
        // Excluding an app takes every package of its shared UID along (Android excludes by UID).
        val a = app.aduster.ui.InstalledApp("com.a", "A", false, 10_300)
        val b = app.aduster.ui.InstalledApp("com.b", "B", false, 10_300)
        val c = app.aduster.ui.InstalledApp("com.c", "C", false, 10_301)
        val shared = listOf(a, b, c)
        assertEquals(setOf("com.a", "com.b"), app.aduster.ui.settings.withSharedUid(emptySet(), a, true, shared))
        assertEquals(setOf("com.c"), app.aduster.ui.settings.withSharedUid(setOf("com.a", "com.b", "com.c"), b, false, shared))
        assertTrue(app.aduster.ui.settings.uidExcluded(b, setOf("com.a"), listOf(a, b)))
        assertFalse(app.aduster.ui.settings.uidExcluded(b, emptySet(), listOf(a, b)))
    }

    @Test
    fun typeNameForFilteredIsPage() {
        // A request blocked inside a page says so; one of a browser's connections is a connection.
        val req = LogItem(1, 0, "ads.example", 0, 10, QueryAction.FILTERED, "rule", "list", 0, page = "news.example", path = "/ad.js")
        assertEquals("Page", req.typeName)
        assertEquals("Connection", req.copy(action = QueryAction.UPSTREAM).typeName)
        assertEquals("AAAA", req.copy(qtype = 28).typeName)
    }

    @Test
    fun parseAllSkipsBadEntry() {
        // One malformed entry does not empty the batch; the max sequence still moves.
        val json = """[{"s":1,"t":5,"n":"a.example","q":1,"u":3,"a":"Upstream","us":10},{"s":2,"bad":true},
            {"s":3,"t":6,"n":"b.example","q":0,"u":3,"a":"Filtered","p":"page.example","x":"/x"},{"s":4,"t":7,"n":"c","q":1,"u":1,"a":"Brand new"}]"""
        val items = LogItem.parseAll(json)
        assertEquals(listOf(1L, 3L, 4L), items.map { it.seq })
        assertEquals("page.example", items[1].page)
        assertEquals(QueryAction.UNKNOWN, items[2].action)
        assertEquals(4L, LogItem.maxSeq(json))
        assertFalse(QueryAction.FAILED.answered)
        assertTrue(QueryAction.STALE.answered)
    }

    @Test
    fun oneEntryWithoutASequenceDoesNotZeroTheBatch() {
        // An entry with no "s" is skipped by the max, not fatal for it: the Log would otherwise
        // poll the same page again and again.
        val json = """[{"s":1,"t":5,"n":"a.example"},{"t":6,"n":"no-seq.example"},{"s":5,"t":7,"n":"b.example"}]"""
        assertEquals(5L, LogItem.maxSeq(json))
        val batch = LogItem.parseBatch(json)
        assertEquals(5L, batch.top)
        assertEquals(listOf(1L, 5L), batch.items.map { it.seq })
        assertEquals(0L, LogItem.parseBatch("not json").top)
        assertEquals(emptyList<LogItem>(), LogItem.parseBatch("[]").items)
    }

    @Test
    fun aKeptCopyOfTheSettingsIsDiscardedWithItsFile() {
        // "Undo import" lives for one app session: a copy left by an earlier process is removed,
        // and removing it when there is none is not an error.
        val dir = java.nio.file.Files.createTempDirectory("aduster-undo").toFile()
        try {
            val f = java.io.File(dir, SettingsBackup.BEFORE_IMPORT)
            f.writeText("{}")
            SettingsBackup.discardPrevious(dir)
            assertFalse(f.exists())
            SettingsBackup.discardPrevious(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * A second import that fails leaves the first one's kept copy and its undo as they were; one
     * that is applied replaces the copy; one that is applied with no copy to keep takes the
     * old copy away (it would undo the wrong import).
     */
    @Test
    fun aFailedImportLeavesTheKeptCopyOfTheLastOne() = kotlinx.coroutines.runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("aduster-undo").toFile()
        try {
            val f = java.io.File(dir, SettingsBackup.BEFORE_IMPORT)
            val first = Settings(userRules = "first")
            val second = Settings(userRules = "second")
            assertEquals(true, SettingsBackup.applyKeepingCopy(dir, first) { true })
            assertEquals(first, SettingsBackup.restore(f.readText()))
            assertNull(SettingsBackup.applyKeepingCopy(dir, second) { false })
            assertEquals("the failed import took the first one's copy", first, f.takeIf { it.exists() }?.let { SettingsBackup.restore(it.readText()) })
            assertEquals(true, SettingsBackup.applyKeepingCopy(dir, second) { true })
            assertEquals(second, SettingsBackup.restore(f.readText()))
            assertEquals(listOf(SettingsBackup.BEFORE_IMPORT), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * An imported list address may hold a space after the host (the add dialog took such an
     * address before); what names no host, or holds a space in it, is left out.
     */
    @Test
    fun importedListsKeepASpaceInThePathButNeedAHost() {
        fun list(n: Int, url: String) = app.aduster.settings.CustomList("custom-0000001$n", "L$n", url)
        val spaced = list(1, "https://lists.example/my list.txt")
        val ok = list(2, "https://lists.example:8443/b.txt")
        val lists = listOf(spaced, ok, list(3, "https://:443/c.txt"), list(4, "https://user:@:443/d.txt"), list(5, "https://lists example/e.txt"), list(6, "https://[]/f.txt"))
        val read = SettingsBackup.read(SettingsBackup.encode(Settings(customLists = lists)), Settings()) as SettingsBackup.Read.Ok
        assertEquals(listOf(spaced, ok), read.preview.settings.customLists)
    }

    @Test
    fun historySlotsKeepGaps() {
        // All slots ending at today; missing days before or in between are empty slots.
        val slots = historySlots(listOf(DayStat(95, 10, 1), DayStat(98, 20, 2)), DayStat(100, 5, 1), slots = 7)
        assertEquals(listOf(null, 95L, null, null, 98L, null, 100L), slots.map { it?.day })
        // A new install still fills all 30 slots, with today at the end.
        val fresh = historySlots(emptyList(), DayStat(100, 5, 1))
        assertEquals(30, fresh.size)
        assertTrue(fresh.take(29).all { it == null })
        assertEquals(100L, fresh.last()?.day)
        // Older data is cut at the chart's width.
        assertEquals(7, historySlots(listOf(DayStat(50, 1, 1)), DayStat(100, 5, 1), slots = 7).size)
    }

    /** Home's DNS and browser-page counts add up to today's total blocked count. */
    @Test
    fun homeNumbersAgree() {
        val s = Stats.parse("""{"running":true,"queries":1047,"blocked":895,"dns_queries":1000,"dns_blocked":180}""", running = true)
        assertEquals(715L, s.blockedInBrowsers)
        assertEquals(s.blocked, s.dnsBlocked + s.blockedInBrowsers)
    }

    /**
     * The Log as a ledger: one row per name, app and outcome for its A, AAAA and HTTPS lookups and
     * its repeats within a minute ("×N"), a browser's connection folded into the lookup or page
     * row it belongs to, a day divider wherever the day changes, newest activity first.
     */
    @Test
    fun logLedger() {
        val day = 86_400_000L
        val zone = java.util.TimeZone.getDefault()
        // Noon local time, so a few minutes either way stay on one day.
        val t0 = 1_700_000_000_000L.let { it - Math.floorMod(it + zone.getOffset(it), day) + day / 2 }
        fun e(seq: Long, at: Long, name: String, q: Int, uid: Int, a: QueryAction, page: String? = null) =
            LogItem(seq, t0 + at, name, q, uid, a, null, null, 0, page = page)
        fun show(lines: List<app.aduster.ui.log.LogLine>) = lines.map { l ->
            when (l) {
                is app.aduster.ui.log.LogLine.Day -> "day"
                is app.aduster.ui.log.LogLine.Query -> "${l.e.name} ${l.types} x${l.count}"
                is app.aduster.ui.log.LogLine.Marker -> "marker"
                else -> l.toString()
            }
        }
        val newestFirst = listOf(
            // The page's own connection, then a request in it blocked: one row, the page block.
            e(12, 40_300, "static.test", 0, 10, QueryAction.FILTERED, page = "news.test"),
            e(11, 40_000, "static.test", 0, 10, QueryAction.UPSTREAM),
            // A lookup and its connection a moment later: one row.
            e(10, 30_400, "news.test", 0, 10, QueryAction.UPSTREAM),
            e(9, 30_100, "news.test", 28, 10, QueryAction.UPSTREAM),
            e(8, 30_000, "news.test", 1, 10, QueryAction.UPSTREAM),
            // A name answered, then its connection refused: both kept, the refusal is news.
            e(7, 20_500, "half.test", 0, 10, QueryAction.BLOCKED),
            e(6, 20_000, "half.test", 1, 10, QueryAction.UPSTREAM),
            // The same blocked name three times within a minute: one row, ×3.
            e(5, 15_000, "ads.test", 1, 11, QueryAction.BLOCKED),
            e(4, 10_000, "ads.test", 28, 11, QueryAction.BLOCKED),
            e(3, 9_900, "ads.test", 1, 11, QueryAction.BLOCKED),
            e(2, 1_000, "ads.test", 1, 11, QueryAction.BLOCKED),
            e(1, 0, "ads.test", 1, 12, QueryAction.BLOCKED),
        )
        val lines = app.aduster.ui.log.ledgerOf(newestFirst)
        assertEquals(
            listOf(
                "day",
                "static.test Page, Connection x1",
                "news.test A, AAAA, Connection x1",
                "half.test Connection x1",
                "half.test A x1",
                "ads.test A, AAAA x3",
                // Another app's lookup of the same name is its own row.
                "ads.test A x1",
            ),
            show(lines),
        )
        assertEquals(lines.size, lines.map { it.key }.toSet().size)
        // Keys stay as newer entries arrive: a repeat moves its row to the top under the same key.
        val more = app.aduster.ui.log.ledgerOf(listOf(e(13, 50_000, "ads.test", 1, 11, QueryAction.BLOCKED)) + newestFirst)
        assertEquals("ads.test A, AAAA x4", show(more)[1])
        assertEquals(lines.map { it.key }.toSet(), more.map { it.key }.toSet())
        // A minute after a row's first lookup the name starts a new row; a pause marker ends every row.
        val later = app.aduster.ui.log.ledgerOf(listOf(e(21, 70_000, "x.test", 1, 10, QueryAction.UPSTREAM), e(20, 0, "x.test", 1, 10, QueryAction.UPSTREAM)))
        assertEquals(listOf("day", "x.test A x1", "x.test A x1"), show(later))
        val split = app.aduster.ui.log.ledgerOf(
            listOf(e(32, 2_000, "x.test", 1, 10, QueryAction.UPSTREAM), e(31, 1_500, "", 0, -1, QueryAction.RESUMED), e(30, 1_000, "x.test", 1, 10, QueryAction.UPSTREAM)),
        )
        assertEquals(listOf("day", "x.test A x1", "marker", "day", "x.test A x1"), show(split))
        assertEquals(split.size, split.map { it.key }.toSet().size)
        // The app's own "Protection restarted" marker (a negative number, between two core
        // lifetimes) stays between them, not under every older row.
        val restarted = app.aduster.ui.log.ledgerOf(
            listOf(e(5_000, 2_000, "new.test", 1, 10, QueryAction.UPSTREAM), e(-123_456, 1_500, "", 0, -1, QueryAction.RESTARTED), e(30, 1_000, "old.test", 1, 10, QueryAction.UPSTREAM)),
        )
        assertEquals(listOf("day", "new.test A x1", "marker", "day", "old.test A x1"), show(restarted))
        // An AAAA left out by IPv4-only answers is not hidden under its A row; a failed lookup is not an allowed one.
        assertEquals(3, app.aduster.ui.log.ledgerOf(listOf(e(8, 1_100, "x.test", 28, 10, QueryAction.NO_IPV6), e(7, 1_000, "x.test", 1, 10, QueryAction.UPSTREAM))).size)
        assertEquals(3, app.aduster.ui.log.ledgerOf(listOf(e(8, 1_100, "x.test", 28, 10, QueryAction.FAILED), e(7, 1_000, "x.test", 1, 10, QueryAction.UPSTREAM))).size)
        // Each day gets its divider.
        val days = app.aduster.ui.log.ledgerOf(listOf(e(41, 0, "a.test", 1, 10, QueryAction.UPSTREAM), e(40, -day, "b.test", 1, 10, QueryAction.UPSTREAM)))
        assertEquals(listOf("day", "a.test A x1", "day", "b.test A x1"), show(days))
        assertEquals(
            listOf("Today", "Yesterday", "27 Sep"),
            listOf(0L, 1L, 7L).map { app.aduster.ui.log.dayLabel(20_000L - it, today = 20_000L) },
        )
        // Log days are listed newest first, once each.
        assertEquals(2, app.aduster.ui.log.logDays(days).size)
    }

    @Test
    fun shouldRebuildLedgerSkipsUnmatchingTailPolls() {
        fun e(seq: Long, name: String, action: QueryAction) = LogItem(seq, seq * 1000, name, 1, 10, action, rule = "", list = "", micros = 0)
        val a = e(1, "allowed.test", QueryAction.UPSTREAM)
        val b = e(2, "ads.test", QueryAction.BLOCKED)
        val prev = listOf(b, a)
        val onlyBlocked: (LogItem) -> Boolean = { it.action.blocked }

        assertTrue(app.aduster.ui.log.shouldRebuildLedger(null, prev, false, onlyBlocked))
        assertTrue(app.aduster.ui.log.shouldRebuildLedger(prev, prev, true, onlyBlocked))
        assertFalse(app.aduster.ui.log.shouldRebuildLedger(prev, prev, false, onlyBlocked))

        val cAllowed = e(3, "ok.test", QueryAction.UPSTREAM)
        assertFalse(app.aduster.ui.log.shouldRebuildLedger(prev, listOf(cAllowed, b, a), false, onlyBlocked))

        val dBlocked = e(4, "track.test", QueryAction.BLOCKED)
        assertTrue(app.aduster.ui.log.shouldRebuildLedger(prev, listOf(dBlocked, b, a), false, onlyBlocked))

        // Ring wrap dropping an unmatched tail item skips rebuild; dropping a matched item rebuilds.
        assertFalse(app.aduster.ui.log.shouldRebuildLedger(prev, listOf(cAllowed, b), false, onlyBlocked))
        val prevTwoBlocked = listOf(dBlocked, b)
        assertTrue(app.aduster.ui.log.shouldRebuildLedger(prevTwoBlocked, listOf(cAllowed, dBlocked), false, onlyBlocked))

        // Clear or completely replaced head forces rebuild.
        assertTrue(app.aduster.ui.log.shouldRebuildLedger(prev, emptyList(), false, onlyBlocked))
        assertTrue(app.aduster.ui.log.shouldRebuildLedger(prev, listOf(cAllowed), false, onlyBlocked))

        // Snapshot publication invariant: if a suspended build of `prev` publishes after a clear or
        // matching prepend, pairing `built` with `snapEntries = prev` (never the mutated live list)
        // ensures the next effect with the newer list still sees a difference and rebuilds.
        val published = app.aduster.ui.log.LedgerCache(
            rows = app.aduster.ui.log.ledgerOf(prev.filter(onlyBlocked)),
            entries = prev,
            filterKey = listOf("", 1, false, false, null, emptyMap<Int, String>(), emptySet<Int>(), 0),
        )
        assertTrue(
            app.aduster.ui.log.shouldRebuildLedger(
                published.entries,
                emptyList(),
                published.filterKey != listOf("", 1, false, false, null, emptyMap<Int, String>(), emptySet<Int>(), 1),
                onlyBlocked,
            ),
        )
        assertTrue(
            app.aduster.ui.log.shouldRebuildLedger(
                published.entries,
                listOf(dBlocked, b, a),
                false,
                onlyBlocked,
            ),
        )
    }

    /** A Log row says what happened in a word, tones each outcome, and names the page when blocked in one. */
    @Test
    fun logRowWords() {
        fun q(a: QueryAction, qtype: Int = 1, list: String? = null, page: String? = null) =
            app.aduster.ui.log.LogLine.Query(listOf(LogItem(1, 0, "ads.test", qtype, 10, a, null, list, 0, page = page)))
        assertEquals("Blocked", app.aduster.ui.log.statusWord(q(QueryAction.BLOCKED)))
        assertEquals("Blocked", app.aduster.ui.log.statusWord(q(QueryAction.BLOCKED_CNAME)))
        assertEquals("Filtered", app.aduster.ui.log.statusWord(q(QueryAction.FILTERED, qtype = 0, page = "news.test")))
        assertEquals("IPv4 only", app.aduster.ui.log.statusWord(q(QueryAction.NO_IPV6, qtype = 28)))
        assertEquals("Failed", app.aduster.ui.log.statusWord(q(QueryAction.FAILED)))
        assertEquals("Allowed", app.aduster.ui.log.statusWord(q(QueryAction.CACHE)))
        assertEquals("Allowed", app.aduster.ui.log.statusWord(q(QueryAction.STALE)))
        assertEquals("Allowed", app.aduster.ui.log.statusWord(q(QueryAction.UPSTREAM)))
        assertEquals("Allowed", app.aduster.ui.log.rowTag(QueryAction.CACHE))
        val speechAllowed = app.aduster.ui.log.logRowSpeech(q(QueryAction.UPSTREAM), "Chrome")
        assertTrue("speaks Allowed: $speechAllowed", "Allowed" in speechAllowed && "Resolved" !in speechAllowed)
        val speechFiltered = app.aduster.ui.log.logRowSpeech(q(QueryAction.FILTERED, qtype = 0, page = "news.test"), "Chrome")
        assertTrue("speaks page block and host: $speechFiltered", "Blocked in a page" in speechFiltered && "Chrome on news.test" in speechFiltered)
        val multiBlocked = app.aduster.ui.log.LogLine.Query(List(3) { LogItem(it.toLong(), 0, "ads.test", 1, 10, QueryAction.BLOCKED, null, null, 0) })
        val speechBlocked = app.aduster.ui.log.logRowSpeech(multiBlocked, "Chrome")
        assertEquals("Blocked spoken once: $speechBlocked", 1, Regex("Blocked").findAll(speechBlocked).count())
        assertTrue("count spoken: $speechBlocked", "3 times" in speechBlocked)
        assertEquals(1f, app.aduster.ui.navLabelScale(70f, 79f), 0.001f)
        assertTrue("narrow tab shrinks", app.aduster.ui.navLabelScale(88f, 79f) < 0.91f && app.aduster.ui.navLabelScale(88f, 79f) > 0.88f)
        assertEquals(app.aduster.ui.log.Tone.BLOCKED, app.aduster.ui.log.decisionTone(QueryAction.FILTERED))
        assertEquals(app.aduster.ui.log.Tone.QUIET, app.aduster.ui.log.decisionTone(QueryAction.NO_IPV6))
        assertEquals(app.aduster.ui.log.Tone.ALLOWED, app.aduster.ui.log.decisionTone(QueryAction.UPSTREAM))
        assertEquals(app.aduster.ui.log.Tone.WARN, app.aduster.ui.log.decisionTone(QueryAction.FAILED))
        assertEquals("Domain copied", app.aduster.ui.log.COPIED)
        assertEquals("news.test", app.aduster.ui.log.logPageHost(q(QueryAction.FILTERED, qtype = 0, page = "news.test").e))
        assertEquals(null, app.aduster.ui.log.logPageHost(q(QueryAction.FILTERED, qtype = 0, page = "ads.test").e))
        assertEquals(null, app.aduster.ui.log.logPageHost(q(QueryAction.BLOCKED, list = "hagezi-pro").e))
        val s = Settings()
        assertEquals("HaGeZi Multi PRO", app.aduster.ui.log.listLabel("hagezi-pro", s))
        assertEquals("My rules", app.aduster.ui.log.listLabel("user", s))
        assertEquals("unknown-list", app.aduster.ui.log.listLabel("unknown-list", s))
    }

    /** The Log's filters combine: one of All / Blocked / Allowed, and on top of it Browsers, Pages, one app and the search. */
    @Test
    fun logFiltersCombine() {
        fun e(name: String, q: Int, uid: Int, a: QueryAction) = LogItem(1, 0, name, q, uid, a, null, null, 0)
        val browsers = setOf(20)
        val apps = mapOf(10 to "Mail", 20 to "Browser")
        fun keep(x: LogItem, kind: Int = 0, inBrowsers: Boolean = false, pages: Boolean = false, only: Int? = null, query: String = "") =
            app.aduster.ui.log.logMatches(x, kind, inBrowsers, pages, only, query, browsers) { apps[it] ?: "" }
        val dnsBlocked = e("ads.test", 1, 10, QueryAction.BLOCKED)
        val pageBlocked = e("ads.test", 0, 20, QueryAction.FILTERED)
        val connection = e("news.test", 0, 20, QueryAction.UPSTREAM)
        val browserLookup = e("news.test", 1, 20, QueryAction.UPSTREAM)
        val failed = e("down.test", 1, 10, QueryAction.FAILED)
        val marker = e("", 0, -1, QueryAction.PAUSED)
        val all = listOf(dnsBlocked, pageBlocked, connection, browserLookup, failed)
        assertTrue(all.all { keep(it) })
        assertEquals(listOf(true, true, false, false, false), all.map { keep(it, kind = 1) })
        assertEquals(listOf(false, false, true, true, false), all.map { keep(it, kind = 2) })
        // Blocked in browsers; allowed in pages (the browsers' connections).
        assertEquals(listOf(false, true, false, false, false), all.map { keep(it, kind = 1, inBrowsers = true) })
        assertEquals(listOf(false, false, true, false, false), all.map { keep(it, kind = 2, pages = true) })
        assertEquals(listOf(true, false, false, false, true), all.map { keep(it, only = 10) })
        assertTrue(keep(browserLookup, query = "brow") && keep(browserLookup, query = "NEWS ") && !keep(dnsBlocked, query = "news"))
        // Markers divide the list whatever the view, but not a search or one app's rows.
        assertTrue(keep(marker, kind = 1, inBrowsers = true))
        assertFalse(keep(marker, query = "x") || keep(marker, only = 10))
    }

    /** Diagnostics: process ends grouped by what happened, in plain words, newest group first. */
    @Test
    fun processExitsGroupedInPlainWords() {
        fun x(proc: String, t: Long, reason: String, state: String = "cached") =
            app.aduster.vpn.ProcessExits.Exit(proc, t, reason, "stop app.aduster due to installPackageLI", state, 0, 0)
        val lines = app.aduster.ui.settings.exitLines(
            listOf(x("app.aduster", 4_000, "app updated"), x("app.aduster", 3_000, "app updated"), x("app.aduster:core", 2_000, "crash", "foreground service"), x("app.aduster", 1_000, "app updated")),
        )
        assertEquals(listOf("App: updated", "Protection: crashed"), lines.map { it.first })
        assertTrue(lines[0].second, lines[0].second.startsWith("3 times, last "))
        assertEquals(listOf(false, true), lines.map { it.third })
        // The system's own text stays in the report, off the screen.
        assertTrue(lines.none { it.second.contains("installPackageLI") })
    }

    /** Allow or Block from the Log adds one line and leaves the user's blank lines and comments alone. */
    @Test
    fun addedRuleKeepsTheUsersLayout() {
        val text = "! ads\n||a.example^\n\n! mine\n||x.example^\nb.example"
        assertEquals("! ads\n||a.example^\n\n! mine\nb.example\n@@||x.example^", UserRules.withRule(text, "@@||x.example^"))
        // Added once, at the end, even when it is there already.
        assertEquals("||a.example^\n@@||x.example^", UserRules.withRule("@@||x.example^\n||a.example^\n", "@@||x.example^"))
    }

    /** The system's own lookups have one name; never "root". */
    @Test
    fun systemUidsHaveOneName() {
        assertEquals("Android system", app.aduster.ui.systemAppName(0))
        assertEquals("Android system", app.aduster.ui.systemAppName(1000))
        assertNull(app.aduster.ui.systemAppName(10_123))
    }

    /** One time format for times of day: 24-hour hours and minutes. */
    @Test
    fun oneTimeOfDayFormat() {
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            assertEquals("14:30", app.aduster.ui.hm(14 * 3_600_000L + 30 * 60_000L))
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    /** The install step names the file that was really saved ("Aduster_CA (1).crt" next to an old one). */
    @Test
    fun installStepNamesTheSavedFile() {
        assertTrue(app.aduster.ui.settings.installStep(null).contains("Aduster_CA.crt"))
        assertTrue(app.aduster.ui.settings.installStep("Aduster_CA (1).crt").contains("Aduster_CA (1).crt"))
    }

    /** The widget shows the state, and shortens its caption cleanly at narrow widths. */
    @Test
    fun widgetShowsTheState() {
        val w = app.aduster.widget.StatsWidget
        assertEquals("1,234" to "Blocked today", w.lines(running = true, paused = false, blocked = 1234))
        assertEquals("Paused" to "1,234 blocked today", w.lines(running = true, paused = true, blocked = 1234))
        assertEquals("Off" to "0 blocked today", w.lines(running = false, paused = false, blocked = 0))
        assertTrue(w.compact(130))
        assertFalse(w.compact(250))
        assertEquals("1,204" to "Today", w.lines(running = true, paused = false, blocked = 1204, compact = true))
        assertEquals("Paused" to "1,204 today", w.lines(running = true, paused = true, blocked = 1204, compact = true))
    }

    /**
     * The widget's button pauses until resumed while protected (as the tile does) and resumes
     * while paused; while off it is hidden (turning on may need Android's VPN prompt: the app
     * opens instead). The dot says the same state in colour.
     */
    @Test
    fun widgetButtonFollowsTheState() {
        val w = app.aduster.widget.StatsWidget
        assertEquals(app.aduster.widget.StatsWidget.Control.PAUSE, w.control(running = true, paused = false))
        assertEquals(app.aduster.widget.StatsWidget.Control.RESUME, w.control(running = true, paused = true))
        assertEquals(null, w.control(running = false, paused = false))
        assertEquals("Pause protection until resumed", app.aduster.widget.StatsWidget.Control.PAUSE.label)
        assertEquals("Resume protection", app.aduster.widget.StatsWidget.Control.RESUME.label)
        val p = app.aduster.ui.theme.DarkPalette
        assertEquals(p.accent, w.dot(running = true, paused = false, p))
        assertEquals(p.warn, w.dot(running = true, paused = true, p))
        assertEquals(p.muted, w.dot(running = false, paused = false, p))
    }

    /**
     * Widget redraws read `running` once and serialize state read + draw under one lock so an
     * in-flight screen-on redraw cannot overwrite a later "Off" draw.
     */
    @Test
    fun widgetRedrawReadsRunningOnceAndSerializesDraws() {
        val w = app.aduster.widget.StatsWidget
        // Reading running once avoids torn text/color when protection stops mid-update.
        var reads = 0
        var drawnRunning = false
        var drawnBig = ""
        w.renderLocked(
            readRunning = { (++reads) == 1 },
            readPausedUntil = { 0L },
            readBlocked = { 10L },
        ) { running, paused, blocked ->
            drawnRunning = running
            drawnBig = w.lines(running, paused, blocked).first
        }
        assertEquals("running must be read once", 1, reads)
        assertEquals(true, drawnRunning)
        assertEquals("10", drawnBig)

        // Ordering: thread 1 starts drawing while running == true and stalls inside draw; thread 2
        // flips running to false and redraws. Thread 2's "Off" draw must land last.
        val isRunning = java.util.concurrent.atomic.AtomicBoolean(true)
        val inDraw = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val applied = java.util.Collections.synchronizedList(mutableListOf<String>())
        val t1 = Thread {
            w.renderLocked(
                readRunning = { isRunning.get() },
                readPausedUntil = { 0L },
                readBlocked = { 10L },
            ) { running, paused, blocked ->
                inDraw.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                applied += w.lines(running, paused, blocked).first
            }
        }
        t1.start()
        assertTrue(inDraw.await(5, java.util.concurrent.TimeUnit.SECONDS))
        isRunning.set(false)
        val t2 = Thread {
            w.renderLocked(
                readRunning = { isRunning.get() },
                readPausedUntil = { 0L },
                readBlocked = { 10L },
            ) { running, paused, blocked ->
                applied += w.lines(running, paused, blocked).first
            }
        }
        t2.start()
        // Thread 2 must be stopped at the lock while thread 1 draws: a redraw that does not wait
        // for it finishes (TERMINATED) instead, and its "Off" would land first.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (t2.state != Thread.State.BLOCKED && t2.state != Thread.State.TERMINATED && System.nanoTime() < deadline) Thread.yield()
        assertEquals("the second redraw waits for the first", Thread.State.BLOCKED, t2.state)
        release.countDown()
        t1.join(5_000)
        t2.join(5_000)
        assertEquals(listOf("10", "Off"), applied)
    }

    @Test
    fun statsCarryDnsAndPageCounts() {
        val s = Stats.parse("""{"running":true,"queries":10,"blocked":6,"dns_queries":4,"dns_blocked":1,"top_blocked":[["x.com",5]],"top_blocked_page_counts":[["x.com",3]],"https_state":"ca_untrusted"}""", running = false)
        assertTrue(s.running)
        assertEquals(5L, s.blockedInBrowsers)
        assertEquals(3L, s.inPages["x.com"])
        assertEquals("ca_untrusted", s.httpsState)
    }

    @Test
    fun ruleCountCountsCosmetic() {
        // Generic cosmetic rules are rules, hosts-file comments are not.
        val text = "! comment\n# hosts comment\n##.ad\n#@#.ok\n#?#div:has(.x)\n||ads.example^\n\n"
        assertEquals(4, UserRules.ruleCount(text))
        assertTrue(UserRules.isComment("# text"))
        assertFalse(UserRules.isComment("#\$#body { overflow: auto }"))
    }

    @Test
    fun importRejectsReportJson() {
        // A saved report (or any JSON) is not settings.
        val report = """{"time_ms":1,"engine":{},"proxy":{},"timeline":[],"build":{"version":"1"}}"""
        assertNull(SettingsBackup.decode(report, Settings()))
        assertNull(SettingsBackup.decode("{}", Settings()))
        assertNull(SettingsBackup.decode("not json", Settings()))
        val mine = Settings(userRules = "||a.example^", httpsFiltering = true)
        val back = SettingsBackup.decode(SettingsBackup.encode(mine), Settings())
        assertNotNull(back)
        assertEquals(mine, back!!.settings)
        // An old bare export with something set is still accepted.
        assertNotNull(SettingsBackup.decode("""{"userRules":"||b.example^"}""", Settings()))
        // List ids that could escape the list folder are dropped.
        val evil = """{"format":"aduster-settings","version":1,"settings":{"customLists":[{"id":"../x","name":"n","url":"https://x"},{"id":"custom-0123abcd","name":"ok","url":"https://y"}]}}"""
        assertEquals(listOf("custom-0123abcd"), SettingsBackup.decode(evil, Settings())!!.settings.customLists.map { it.id })
        // A repeated id (an edited backup) keeps its first list only (the Filters
        // screen keys its rows by id).
        val twice = """{"format":"aduster-settings","version":1,"settings":{"customLists":[{"id":"custom-0123abcd","name":"a","url":"https://x"},{"id":"custom-0123abcd","name":"b","url":"https://y"}]}}"""
        assertEquals(listOf("a"), SettingsBackup.decode(twice, Settings())!!.settings.customLists.map { it.name })
    }

    /**
     * A file whose marker or version has the wrong shape is not ours (and does not crash the
     * import); a file from a newer Aduster is told apart from one that is not a settings file.
     */
    @Test
    fun importOfAWrongShapeOrNewerFile() {
        for (bad in listOf("""{"format":[]}""", """{"format":{"a":1}}""", """{"format":"aduster-settings","version":[2]}""", """{"format":7,"settings":{}}""")) {
            assertNull(bad, SettingsBackup.decode(bad, Settings()))
            assertEquals(bad, SettingsBackup.Read.NotSettings, SettingsBackup.read(bad, Settings()))
        }
        val newer = """{"format":"aduster-settings","version":2,"settings":{"userRules":"||a.example^"}}"""
        assertNull(SettingsBackup.decode(newer, Settings()))
        assertEquals(SettingsBackup.Read.Newer, SettingsBackup.read(newer, Settings()))
        val ok = SettingsBackup.read(SettingsBackup.encode(Settings(userRules = "||a.example^")), Settings())
        assertTrue(ok is SettingsBackup.Read.Ok)
    }

    /** A build without the page engine says nothing about page filtering when importing. */
    @Test
    fun importSummaryFollowsTheBuild() {
        val file = SettingsBackup.encode(Settings(httpsFiltering = true, httpsExclusions = "bank.example"))
        val public = SettingsBackup.decode(file, Settings(), pages = false)!!.summary
        assertTrue(public.toString(), public.none { it.contains("page", ignoreCase = true) || it.contains("decrypt") })
        assertTrue(SettingsBackup.decode(file, Settings(), pages = true)!!.summary.any { it.contains("Page filtering: off → on") })
    }

    /**
     * Every stored field is one the import preview names, one an import keeps, or one :core never
     * reads (and [coreKey] blanks): a field added later cannot miss the preview.
     */
    @Test
    fun everyFieldIsPreviewedKeptOrUiOnly() {
        val d = Settings.serializer().descriptor
        val names = (0 until d.elementsCount).map { d.getElementName(it) }.toSet()
        val groups = listOf(SettingsBackup.PREVIEWED_FIELDS, SettingsBackup.KEPT_FIELDS, app.aduster.settings.UI_ONLY_FIELDS)
        assertEquals(names, groups.flatten().toSet())
        assertEquals(names.size, groups.sumOf { it.size })
        val ui = Settings(
            listOverrides = mapOf("x" to false), customLists = listOf(app.aduster.settings.CustomList("custom-0123abcd", "n", "https://x")),
            deviceProfile = app.aduster.settings.DeviceProfile.FULL, autoUpdate = false, updateIntervalHours = 48, updateWifiOnly = false,
            updateWhileCharging = true, theme = ThemeMode.LIGHT,
        )
        assertEquals(Settings().coreKey(), ui.coreKey())
        // Excluded apps by name; a long list is cut.
        val apps = SettingsBackup.encode(Settings(excludedApps = setOf("p.a", "p.b", "p.c", "p.d", "p.e")))
        val line = SettingsBackup.decode(apps, Settings()) { it.removePrefix("p.").uppercase() }!!.summary.single { it.startsWith("Excluded apps") }
        assertEquals("Excluded apps: adds A, B, C and 2 more", line)
        // A change that keeps the count is named too: which apps and sites come and go.
        val now = Settings(excludedApps = setOf("p.a", "p.b", "p.c", "p.d", "p.e"), httpsExclusions = "bank.example\nshop.example")
        val swapped = SettingsBackup.encode(Settings(excludedApps = setOf("p.a", "p.b", "p.c", "p.x", "p.y"), httpsExclusions = "bank.example\nother.example"))
        val lines = SettingsBackup.decode(swapped, now) { it.removePrefix("p.").uppercase() }!!.summary
        assertTrue(lines.toString(), "Excluded apps: adds X, Y; removes D, E" in lines)
        assertTrue(lines.toString(), "Never decrypted: adds other.example; removes shop.example" in lines)
    }

    /**
     * A shared settings file that sends every lookup to its own server, turns Block DNS bypass off
     * and leaves a browser out says so before it is applied; comment lines
     * are not counted as rules.
     */
    @Test
    fun importNamesWhatProtectionChanges() {
        val file = SettingsBackup.encode(
            Settings(
                upstream = "custom", customUpstream = "https://dns.other.example/q", blockDnsBypass = false,
                excludedApps = setOf("com.android.chrome"), userRules = "# a\n||b.example^",
                listOverrides = mapOf("adguard-base" to false),
            ),
        )
        val lines = SettingsBackup.decode(file, Settings())!!.summary
        assertTrue(lines.toString(), "0 custom lists, 1 list override" in lines)
        assertTrue(lines.toString(), "DNS server: Network default → https://dns.other.example/q" in lines)
        assertTrue(lines.toString(), "Block DNS bypass: on → off" in lines)
        assertTrue(lines.toString(), "My rules: 0 → 1 (1 added, 0 removed)" in lines)
        // What does not change is not listed as a change.
        assertTrue(lines.toString(), lines.none { it.startsWith("Reply to blocked lookups") })
        // Rules replaced at the same count still report added and removed counts, including duplicates.
        fun ruleSummary(cur: String, next: String) =
            (SettingsBackup.read(SettingsBackup.encode(Settings(userRules = next)), Settings(userRules = cur)) as SettingsBackup.Read.Ok).preview.summary.first()
        assertEquals("My rules: 2 → 2 (2 added, 2 removed)", ruleSummary("||a.example^\n||b.example^", "||c.example^\n||d.example^"))
        assertEquals("My rules: 2 → 1 (0 added, 1 removed)", ruleSummary("||a.example^\n||a.example^", "||a.example^"))
        assertEquals("My rules: 2 → 2 (1 added, 1 removed)", ruleSummary("||a.example^\n||a.example^", "||a.example^\n||b.example^"))
        // Undo import checks whether settings changed after the import, ignoring runtime enabled/pause flags.
        val imported = Settings(userRules = "||a.example^", enabled = true)
        assertFalse(SettingsBackup.changedSinceImport(imported.copy(enabled = false, pausedUntil = 99), imported))
        assertTrue(SettingsBackup.changedSinceImport(imported.copy(upstream = "quad9-doh"), imported))
        assertTrue(SettingsBackup.importClearsLog(Settings(logEnabled = true), Settings(logEnabled = false)))
        assertFalse(SettingsBackup.importClearsLog(Settings(logEnabled = false), Settings(logEnabled = false)))
        // Stream reader distinguishes oversized, unreadable, non-settings, and valid streams.
        val big = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte()); return len }
        }
        assertEquals(SettingsBackup.Read.TooLarge, SettingsBackup.readStream({ big }, Settings()))
        assertEquals(SettingsBackup.Read.Unreadable, SettingsBackup.readStream({ throw java.io.IOException("gone") }, Settings()))
        assertEquals(SettingsBackup.Read.Unreadable, SettingsBackup.readStream({ null }, Settings()))
        assertEquals(SettingsBackup.Read.NotSettings, SettingsBackup.readStream({ "{\"engine\":1}".byteInputStream() }, Settings()))
        assertTrue(SettingsBackup.readStream({ file.byteInputStream() }, Settings()) is SettingsBackup.Read.Ok)
    }

    /** Counts read as words do: one rule, two rules, a thousand with its separator. */
    @Test
    fun countsAgreeWithTheirNumber() {
        assertEquals("1 rule", app.aduster.ui.counted(1, "rule"))
        assertEquals("0 rules", app.aduster.ui.counted(0, "rule"))
        assertEquals("1,234 rules", app.aduster.ui.counted(1234, "rule"))
        assertEquals("1 day", app.aduster.ui.counted(1, "day"))
        assertEquals("1 entry", app.aduster.ui.counted(1, "entry", "entries"))
        assertEquals("3 entries", app.aduster.ui.counted(3, "entry", "entries"))
    }

    /**
     * A settings write that fails (a full disk) still gives the protection process the changed
     * settings to go on with, instead of an exception that ends it.
     */
    @Test
    fun aFailedSettingsWriteKeepsTheChange() = kotlinx.coroutines.runBlocking {
        class Store(val fail: Boolean) : androidx.datastore.core.DataStore<Settings> {
            var saved = Settings()
            override val data = kotlinx.coroutines.flow.flowOf(saved)
            override suspend fun updateData(transform: suspend (t: Settings) -> Settings): Settings {
                if (fail) throw java.io.IOException("No space left on device")
                return transform(saved).also { saved = it }
            }
        }
        val now = Settings(enabled = true)
        val full = Store(fail = true)
        assertEquals(now.copy(pausedUntil = 5), full.updateOrKeep(now) { it.copy(pausedUntil = 5) })
        assertEquals(Settings(), full.saved)
        val ok = Store(fail = false)
        assertEquals(5L, ok.updateOrKeep(now) { it.copy(pausedUntil = 5) }.pausedUntil)
        assertEquals(5L, ok.saved.pausedUntil)
    }

    /** A change made in the app's screens on a full disk is reported as not saved, not thrown. */
    @Test
    fun aSettingsChangeOnAFullDiskIsNotSaved() = kotlinx.coroutines.runBlocking {
        class Store(val fail: Boolean) : androidx.datastore.core.DataStore<Settings> {
            var saved = Settings()
            override val data = kotlinx.coroutines.flow.flowOf(saved)
            override suspend fun updateData(transform: suspend (t: Settings) -> Settings): Settings {
                if (fail) throw java.io.IOException("No space left on device")
                return transform(saved).also { saved = it }
            }
        }
        val full = Store(fail = true)
        assertNull(full.trySave { it.copy(ipv4Only = true) })
        assertEquals(Settings(), full.saved)
        val ok = Store(fail = false)
        assertEquals(true, ok.trySave { it.copy(ipv4Only = true) }?.ipv4Only)
        assertEquals(true, ok.saved.ipv4Only)
    }

    /**
     * A timed pause runs on the boot clock: when the wall clock jumps forward past its end, the
     * end every screen shows moves to now plus what is left, so nothing says "Protected" while
     * filtering is still paused; a pause until Resume, or one without a boot-clock end, keeps its end.
     */
    @Test
    fun aClockJumpDuringATimedPauseKeepsItShownAsPaused() {
        val boot = 1_000_000L
        // Paused at wall 100 000 for 10 min; 4 min later the wall clock jumped forward one hour.
        val end = 100_000L + 600_000
        val deadline = boot + 600_000
        val nowWall = 100_000L + 240_000 + 3_600_000
        val nowBoot = boot + 240_000
        assertEquals(nowWall + 360_000, realignedPauseEnd(end, deadline, nowWall, nowBoot))
        assertEquals(Long.MAX_VALUE, realignedPauseEnd(Long.MAX_VALUE, 0, nowWall, nowBoot))
        assertEquals(end, realignedPauseEnd(end, 0, nowWall, nowBoot))
        assertEquals(0L, realignedPauseEnd(0, 0, nowWall, nowBoot))
    }

    /**
     * Diagnostics' "Today" counts today, as Home does: browsers from the day's stats, not the
     * page engine's count since it started; the DNS bypass count, kept since protection started,
     * is not in it.
     */
    @Test
    fun diagnosticsTodayCountsOnlyToday() {
        val stats = Stats.EMPTY.copy(running = true, blocked = 50, dnsQueries = 400, dnsBlocked = 20)
        assertEquals(listOf("DNS lookups" to 400L, "DNS lookups blocked" to 20L, "Blocked in browsers" to 30L), app.aduster.ui.settings.DiagnosticsStates.today(stats, pages = true))
        assertEquals(listOf("DNS lookups" to 400L, "DNS lookups blocked" to 20L), app.aduster.ui.settings.DiagnosticsStates.today(stats, pages = false))
    }

    /**
     * Diagnostics says "Paused" during a pause, not "Running", and why page
     * filtering is not running when it is switched on, as Home says it, not "Off".
     */
    @Test
    fun diagnosticsStatesSayWhatIsTrue() {
        val on = Stats.parse("""{"running":true,"https_state":"ca_untrusted"}""", running = true)
        val d = app.aduster.ui.settings.DiagnosticsStates
        assertEquals("Paused", d.protection(on, paused = true))
        assertEquals("Running", d.protection(on, paused = false))
        assertEquals("Stopped", d.protection(on.copy(running = false), paused = true))
        assertEquals("…", d.protection(null, paused = false))
        assertEquals("Certificate not trusted", d.pages(available = true, pagesRunning = false, httpsOn = true, stats = on))
        assertEquals("Running", d.pages(available = true, pagesRunning = true, httpsOn = true, stats = on))
        assertEquals("Off", d.pages(available = true, pagesRunning = false, httpsOn = false, stats = on))
        assertEquals("Off", d.pages(available = true, pagesRunning = false, httpsOn = true, stats = on.copy(running = false)))
        assertEquals("Not in this build", d.pages(available = false, pagesRunning = false, httpsOn = true, stats = on))
    }

    /**
     * "Delete saved reports" matches its own file names only (`_` is a LIKE wildcard), and says
     * that an earlier install's reports are out of its reach.
     */
    @Test
    fun savedReportsAreMatchedByTheirName() {
        assertEquals("Aduster\\_report\\_", app.aduster.vpn.Reports.likeLiteral("Aduster_report_"))
        assertEquals("a\\%b\\\\c", app.aduster.vpn.Reports.likeLiteral("a%b\\c"))
        assertTrue(app.aduster.vpn.Reports.deletedText(app.aduster.vpn.Reports.DeleteResult.Empty).contains("Older copies"))
        assertEquals("Deleted 1 report", app.aduster.vpn.Reports.deletedText(app.aduster.vpn.Reports.DeleteResult.Deleted(1)))
    }

    /** The IPv4-only switch reaches the DNS engine's config, and its Log rows are named. */
    @Test
    fun ipv4OnlyReachesTheEngine() {
        fun sent(s: Settings) = kotlinx.serialization.json.Json.parseToJsonElement(app.aduster.core.EngineConfig.json("stats.json", s, 0))
            .let { it as kotlinx.serialization.json.JsonObject }["ipv4_only"].toString()
        assertEquals("true", sent(Settings(ipv4Only = true)))
        assertEquals("false", sent(Settings()))
        assertEquals(QueryAction.NO_IPV6, QueryAction.of("NoIpv6"))
        assertTrue(QueryAction.NO_IPV6.answered && !QueryAction.NO_IPV6.blocked)
    }

    /**
     * A pause that ran out on the boot clock is over for the engine, also when the wall clock was
     * moved back and still says it runs: the engine sees "not paused" and refilters browsers'
     * connections opened during it.
     */
    @Test
    fun aPauseOverOnTheBootClockIsOverForTheEngine() {
        fun until(s: Settings, left: Long) = kotlinx.serialization.json.Json.parseToJsonElement(app.aduster.core.EngineConfig.json("stats.json", s, left))
            .let { it as kotlinx.serialization.json.JsonObject }["paused_until_ms"].toString()
        val later = System.currentTimeMillis() + 3_600_000
        assertEquals("0", until(Settings(pausedUntil = later), 0))
        assertEquals("$later", until(Settings(pausedUntil = later), 60_000))
        assertEquals("${Long.MAX_VALUE}", until(Settings(pausedUntil = Long.MAX_VALUE), Long.MAX_VALUE))
        assertEquals("0", until(Settings(), 0))
    }

    /**
     * An imported custom list must be one the add dialog accepts: an https address (in any case)
     * and a name; the preview says how many were left out. Lists already stored are kept as
     * they are: dropped on every read, they were deleted with their files by the next save.
     */
    @Test
    fun importedListsNeedAnHttpsAddressAndAName() {
        val good = app.aduster.settings.CustomList("custom-0000000a", "Mine", "https://lists.example/a.txt")
        val upper = app.aduster.settings.CustomList("custom-0000000e", "Upper", "HTTPS://lists.example/e.txt")
        val lists = listOf(
            good,
            app.aduster.settings.CustomList("custom-0000000b", "Plain", "http://lists.example/b.txt"),
            app.aduster.settings.CustomList("custom-0000000c", "File", "file:///sdcard/c.txt"),
            app.aduster.settings.CustomList("custom-0000000d", " ", "https://lists.example/d.txt"),
            upper,
        )
        assertEquals(lists, Settings(customLists = lists).sanitized().customLists)
        val file = SettingsBackup.encode(Settings(customLists = lists))
        val read = SettingsBackup.read(file, Settings()) as SettingsBackup.Read.Ok
        assertEquals(listOf(good, upper), read.preview.settings.customLists)
        assertTrue(read.preview.summary.toString(), read.preview.summary.any { it.startsWith("Skipped 3 custom lists") })
    }

    /**
     * "Undo import" puts back the settings as they were, lists and a DNS address an import would
     * leave out included: run through the import's checks, it dropped them.
     */
    @Test
    fun undoingAnImportRestoresTheSettingsAsTheyWere() {
        val old = app.aduster.settings.CustomList("custom-0000000b", "Plain", "http://lists.example/b.txt")
        val before = Settings(customLists = listOf(old), upstream = "custom", customUpstream = "tls://bad host.example")
        val restored = SettingsBackup.restore(SettingsBackup.encode(before))
        assertEquals(listOf(old), restored?.customLists)
        assertEquals("custom", restored?.upstream)
        assertEquals("tls://bad host.example", restored?.customUpstream)
    }

    /**
     * A save runs to its end after the scope that asked for it is gone: a screen saves what it
     * holds as it closes, and closing the app's last screen cancels the view model's scope.
     */
    @Test
    fun aSaveOutlivesTheScopeThatAskedForIt() {
        val caller = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job())
        val started = java.util.concurrent.CountDownLatch(1)
        // The save can start on another thread before `launch` hands back its result: the test
        // reads `done` only after the caller has stored it.
        val stored = java.util.concurrent.CountDownLatch(1)
        var saved = false
        lateinit var done: kotlinx.coroutines.Deferred<Boolean>
        // The save goes on only once its caller is cancelled: a fixed wait let a slow test machine
        // cancel after the save had already ended, and the test proved nothing.
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        caller.launch {
            done = app.aduster.ui.Saves.launch {
                started.countDown()
                cancelled.await()
                saved = true
                true
            }
            stored.countDown()
        }
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(stored.await(5, java.util.concurrent.TimeUnit.SECONDS))
        caller.cancel()
        assertFalse("still saving when its caller went", saved)
        cancelled.complete(Unit)
        assertTrue(kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5_000) { done.await() } })
        assertTrue(saved)
    }

    /**
     * A custom DNS address the app cannot use falls back to the network's DNS: the DNS server's
     * row says so instead of showing the address as if it were in use, and an import keeps the
     * current DNS server instead of taking it.
     */
    @Test
    fun anUnusableCustomDnsAddressIsShownAndNotImported() {
        val bad = "tls://bad host.example"
        assertEquals(Upstreams.SYSTEM.json, Upstreams.json("custom", bad))
        assertEquals("Network default (custom address not valid)", Upstreams.label("custom", bad))
        assertEquals("Network default (custom address not valid)", Upstreams.label("custom", ""))
        assertEquals("tls://dns.example", Upstreams.label("custom", "tls://dns.example"))
        // A DoH address the engine cannot parse falls back too, and says so.
        for (doh in listOf("https://bad host.example/dns-query", "https://", "https://dns.example/dns-query#frag", "https://dns.example:99999/dns-query", "https://dñs.example/dns-query")) {
            assertEquals(doh, Upstreams.SYSTEM.json, Upstreams.json("custom", doh))
            assertEquals(doh, "Network default (custom address not valid)", Upstreams.label("custom", doh))
        }
        assertEquals("https://dns.example/q", Upstreams.label("custom", "https://dns.example/q"))
        val current = Settings(upstream = "quad9-doh")
        val file = SettingsBackup.encode(Settings(upstream = "custom", customUpstream = bad))
        val read = SettingsBackup.read(file, current) as SettingsBackup.Read.Ok
        assertEquals("quad9-doh", read.preview.settings.upstream)
        assertTrue(read.preview.summary.toString(), read.preview.summary.any { it == "Kept your DNS server (backup address is invalid)" })
    }

    /** An import file is read up to 2 MiB; a larger one is not a settings file and is not read whole into memory. */
    @Test
    fun aHugeImportFileIsNotRead() {
        assertEquals("{}", SettingsBackup.readCapped(java.io.ByteArrayInputStream("{}".toByteArray())))
        val max = SettingsBackup.MAX_IMPORT_BYTES
        assertEquals(max, SettingsBackup.readCapped(java.io.ByteArrayInputStream(ByteArray(max) { 'a'.code.toByte() }))?.length)
        var read = 0L
        val endless = object : java.io.InputStream() {
            override fun read(): Int = 'a'.code.also { read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte()); read += len; return len }
        }
        assertNull(SettingsBackup.readCapped(endless))
        assertTrue("read $read bytes", read <= max + 65_536)
    }

    /** A settings file that cannot be read is kept once per content, not once per start. */
    @Test
    fun aCorruptSettingsFileIsKeptOnce() {
        val dir = java.nio.file.Files.createTempDirectory("corrupt-test").toFile()
        try {
            repeat(3) { app.aduster.settings.keepCorruptCopy(dir, "{\"logSize\": oops}") }
            assertEquals(1, dir.list()!!.size)
            app.aduster.settings.keepCorruptCopy(dir, "{\"theme\": 7}")
            assertEquals(2, dir.list()!!.size)
            assertTrue(dir.list()!!.all { it.startsWith("settings.corrupt-") && it.endsWith(".json") })
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A filter job the scheduler refuses is tried as an ordinary job; refused both ways, the shown progress goes. */
    @Test
    fun aRefusedFilterJobIsSaid() {
        val ok = android.app.job.JobScheduler.RESULT_SUCCESS
        val no = android.app.job.JobScheduler.RESULT_FAILURE
        var plainAsked = false
        assertTrue(app.aduster.filters.FilterJobs.scheduled({ ok }, { plainAsked = true; no }))
        assertFalse(plainAsked)
        assertTrue(app.aduster.filters.FilterJobs.scheduled({ no }, { ok }))
        assertFalse(app.aduster.filters.FilterJobs.scheduled({ no }, { no }))
    }

    @Test
    fun importedNumbersStayInTheirRange() {
        // The engine refuses a negative count (unsigned fields), which would stop protection
        // from starting; a huge log size would grow the log without bound.
        val bad = """{"format":"aduster-settings","version":1,"settings":{"blockedTtl":-1,"logSize":-5,"updateIntervalHours":0}}"""
        val s = SettingsBackup.decode(bad, Settings())!!.settings
        assertEquals(0, s.blockedTtl)
        assertEquals(500, s.logSize)
        assertEquals(6, s.updateIntervalHours)
        val huge = SettingsBackup.decode("""{"format":"aduster-settings","version":1,"settings":{"logSize":2000000000,"blockedTtl":999999999}}""", Settings())!!.settings
        assertEquals(10_000, huge.logSize)
        assertEquals(86_400, huge.blockedTtl)
        // Values the app offers are kept as they are.
        assertEquals(Settings(), Settings().sanitized())
    }

    @Test
    fun coreKeyIgnoresUiOnlyFields() {
        // The theme does not reach :core; the log size does.
        val s = Settings()
        assertEquals(s.coreKey(), s.copy(theme = ThemeMode.LIGHT, updateIntervalHours = 48).coreKey())
        assertFalse(s.coreKey() == s.copy(logSize = 5000).coreKey())
        assertFalse(s.coreKey() == s.copy(httpsExclusions = "bank.example").coreKey())
    }

    @Test
    fun timelinePauseThenStop() {
        // A pause ended by turning off is not an open pause; stops decided by code.
        val lines = timelineLines(
            listOf(
                Timeline.Entry(1_000, Timeline.PAUSED, "until you resume"),
                Timeline.Entry(2_000, Timeline.STOPPED, "turned off in the app", "user_off"),
                Timeline.Entry(3_000, Timeline.STOPPED, "the filtering process ended (app updated)", "app_updated"),
                Timeline.Entry(4_000, Timeline.STOPPED, "the DNS engine kept stopping", "failure"),
            ),
        )
        // Newest first.
        assertEquals(listOf(true, false, false, false), lines.map { it.third })
        assertTrue(lines.last().first.startsWith("Paused") && !lines.last().first.contains("since"))
        // Resumes render cleanly for both legacy text and coded entries; a lone turned-off resume is titled "Turned off".
        fun resumeDetail(vararg es: Timeline.Entry) = timelineLines(es.toList()).first().second
        assertTrue(resumeDetail(Timeline.Entry(1, Timeline.PAUSED, "for 5 min"), Timeline.Entry(2, Timeline.RESUMED, "turned off", "off")).endsWith("for 5 min, turned off"))
        assertTrue(resumeDetail(Timeline.Entry(1, Timeline.PAUSED, "for 5 min"), Timeline.Entry(2, Timeline.RESUMED, "the pause ran out")).endsWith("resumed automatically"))
        assertTrue(resumeDetail(Timeline.Entry(1, Timeline.PAUSED, "for 5 min"), Timeline.Entry(2, Timeline.RESUMED, "by you", "user")).endsWith("resumed manually"))
        val lone = timelineLines(listOf(Timeline.Entry(2, Timeline.RESUMED, "turned off", "off"))).single()
        assertEquals("Turned off", lone.first)
        assertFalse(lone.second, "resumed" in lone.second)
    }

    @Test
    fun timelinePauseOutlivesAnUpdate() {
        // An app update during a pause does not end it: no "turned off", and the
        // pause opens again after the start, so the later Resume closes it.
        val lines = timelineLines(
            listOf(
                Timeline.Entry(1_000, Timeline.PAUSED, "until you resume"),
                Timeline.Entry(2_000, Timeline.STOPPED, "the filtering process ended (app updated)", "app_updated"),
                Timeline.Entry(3_000, Timeline.STARTED, "after an app update"),
                Timeline.Entry(3_000, Timeline.PAUSED, "still paused"),
                Timeline.Entry(4_000, Timeline.RESUMED, "by you"),
            ),
        )
        // Newest first: the pause and its resume, Started, Stopped, the pause before the stop.
        assertEquals(listOf("Paused", "Started", "Stopped", "Paused"), lines.map { it.first.substringBefore(' ') })
        assertTrue(lines[0].second.contains("still paused") && lines[0].second.contains("resumed manually"))
        assertFalse(lines[3].second, lines[3].second.contains("turned off"))
    }

    @Test
    fun anEndedTimedPauseIsNotStillPausedAtStart() {
        // A start after a timed pause ran out must not write "still paused" (an amber open pause
        // in Diagnostics); only an open-ended or running pause is still paused.
        val now = 1_000_000L
        assertEquals(app.aduster.vpn.PauseAtStart.NONE, app.aduster.vpn.pauseAtStart(0L, over = true))
        assertEquals(app.aduster.vpn.PauseAtStart.ENDED, app.aduster.vpn.pauseAtStart(now - 60_000, over = true))
        assertEquals(app.aduster.vpn.PauseAtStart.STILL_PAUSED, app.aduster.vpn.pauseAtStart(now + 60_000, over = false))
        assertEquals(app.aduster.vpn.PauseAtStart.STILL_PAUSED, app.aduster.vpn.pauseAtStart(Long.MAX_VALUE, over = true))
    }

    @Test
    fun checksParse() {
        assertEquals(false, parseDomainCheck("""{"blocked":false,"rule":null,"list":null,"running":false}""")!!.running)
        val c = parseSiteCheck("""{"proxy":true,"host":"x","decrypted":false,"filtering_active":true,"reasons":[{"kind":"bot_check","remaining_s":300}]}""")!!
        assertFalse(c.decrypted)
        assertEquals(300L, c.reasons.single().remainingS)
        assertNull(parseSiteCheck("""{"proxy":false}"""))
    }

    /** The core names the browsers whose pages are filtered and those that refuse the certificate. */
    @Test
    fun browsersByName() {
        val s = Stats.parse(
            """{"https_active":true,"https_filtered_uids":[10200,10100],"https_untrusted_uids":[10300,10999],""" +
                """"https_browsers":{"10100":"Edge","10200":"Chrome","10300":"Some Browser","10400":"Firefox"}}""",
            running = true,
        )
        assertEquals(listOf("Chrome", "Edge"), s.filteredBrowsers)
        assertEquals(listOf("Some Browser"), s.untrustedBrowsers)
        assertTrue(Stats.parse("""{"https_active":true}""", running = true).filteredBrowsers.isEmpty())
    }

    /**
     * A build without the page engine (the public source) reports page filtering as not part of
     * the build, never as a failed start; the other reasons keep their order.
     */
    @Test
    fun pageFilteringStateWithoutTheEngine() {
        val blocker = app.aduster.https.HttpsConfig::blocker
        assertEquals("off", blocker(false, false, true, true, true))
        assertEquals("unavailable", blocker(false, true, true, true, true))
        assertEquals("unavailable", blocker(false, true, false, false, false))
        assertEquals("no_browser", blocker(true, true, false, false, false))
        assertEquals("ca_missing", blocker(true, true, true, false, false))
        assertEquals("ca_untrusted", blocker(true, true, true, true, false))
        assertNull(blocker(true, true, true, true, true))
        assertEquals("Not in this build", app.aduster.ui.home.httpsProblem("unavailable"))
        assertEquals("Certificate not installed", app.aduster.ui.home.httpsProblem("ca_missing"))
    }

    /** WCAG AA for body text: every text colour of both themes on every surface text sits on. */
    @Test
    fun textContrastAtLeast4point5() {
        for (p in listOf(app.aduster.ui.theme.DarkPalette, app.aduster.ui.theme.LightPalette)) {
            val theme = if (p.dark) "dark" else "light"
            val inks = listOf("text" to p.text, "text2" to p.text2, "muted" to p.muted, "warn" to p.warn, "accent" to p.accent, "blocked" to p.blocked)
            val surfaces = listOf("bg" to p.bg, "surface" to p.surface, "surfaceHigh" to p.surfaceHigh, "tone" to p.tone)
            for ((name, ink) in inks) {
                for ((under, bg) in surfaces) {
                    val ratio = contrast(ink, bg)
                    assertTrue("$theme $name on $under: ${"%.2f".format(ratio)}", ratio >= 4.5)
                }
            }
            // Filled buttons: accent, warn, destructive coral (blocked), and inverted text/bg (Resume).
            for ((name, fill) in listOf("accent" to p.accent, "warn" to p.warn, "blocked" to p.blocked)) {
                val ratio = contrast(p.onAccent, fill)
                assertTrue("$theme onAccent on $name: ${"%.2f".format(ratio)}", ratio >= 4.5)
            }
            val resumeRatio = contrast(p.bg, p.text)
            assertTrue("$theme bg on text (Resume): ${"%.2f".format(resumeRatio)}", resumeRatio >= 4.5)
            // Material's parts take the palette, not the wallpaper; its dialogs sit on the card colour.
            val scheme = app.aduster.ui.theme.colorScheme(p)
            assertEquals(p.accent, scheme.primary)
            assertEquals(p.surface, scheme.surfaceContainerHigh)
        }
        assertEquals("Google Sans Code, OFL", app.aduster.ui.settings.licenceTitle("GoogleSansCode-OFL.txt"))
        // Licence ids hold dashes and versions; a component with spaces keeps its own casing.
        assertEquals("Rust libraries, Apache-2.0", app.aduster.ui.settings.licenceTitle("Rust libraries-Apache-2.0.txt"))
        assertEquals("uBlock Origin scriptlets, GPL-3.0", app.aduster.ui.settings.licenceTitle("uBlock Origin scriptlets-GPL-3.0.txt"))
        assertEquals("Rust libraries, BSD-3-Clause", app.aduster.ui.settings.licenceTitle("Rust libraries-BSD-3-Clause.txt"))
        // An acronym inside a name stays whole.
        assertEquals("ABCLib, MIT", app.aduster.ui.settings.licenceTitle("ABCLib-MIT.txt"))
    }

    /**
     * Home's status card lists only what needs fixing, each with where it is fixed. Off, paused, page filtering turned off and a build without
     * the page engine are no problems (the card's state says the first two).
     */
    @Test
    fun homeWarningRows() {
        fun rows(json: String, running: Boolean = true, httpsOn: Boolean = true) =
            app.aduster.ui.home.homeWarnings(Stats.parse(json, running), httpsOn).map { it.text to it.fix.name }
        assertEquals(emptyList<Pair<String, String>>(), rows("""{"https_active":true}"""))
        assertEquals(listOf("Certificate not trusted" to "HTTPS"), rows("""{"https_state":"ca_untrusted"}"""))
        assertEquals(listOf("Page filtering failed" to "DIAGNOSTICS"), rows("""{"https_state":"start_failed"}"""))
        assertEquals(emptyList<Pair<String, String>>(), rows("""{"https_state":"unavailable"}"""))
        assertEquals(emptyList<Pair<String, String>>(), rows("""{"https_state":"ca_missing"}""", httpsOn = false))
        // Stopped: page filtering is not expected to run, so its state is no problem.
        assertEquals(emptyList<Pair<String, String>>(), rows("""{"running":false,"https_state":"ca_missing"}""", running = false))
        assertEquals(
            listOf("Some Browser: certificate not trusted" to "HTTPS"),
            rows("""{"https_active":true,"https_untrusted_uids":[10300],"https_browsers":{"10300":"Some Browser"}}"""),
        )
        assertEquals(
            listOf("Strict Private DNS bypasses filtering" to "PRIVATE_DNS", "Block connections without VPN is on" to "VPN_SETTINGS"),
            rows("""{"running":false,"private_dns_strict":true,"lockdown":true}""", running = false),
        )
        // Strict Private DNS detected from system settings surfaces even while protection is off.
        assertEquals(
            listOf("Strict Private DNS bypasses filtering" to "PRIVATE_DNS"),
            app.aduster.ui.home.homeWarnings(Stats.EMPTY, httpsOn = false, privateDnsStrict = true).map { it.text to it.fix.name },
        )
        // A modified copy that refuses to start says so on Home, with where the real one is,
        // not only in a notification that offered a retry.
        assertEquals(listOf("This copy was modified: install the official release" to "RELEASE"), rows("""{"running":false,"intact":false}""", running = false))
    }

    /**
     * Each Filters chip shows its own lists: every catalog list sits under exactly one chip (the
     * Device list only for the phone's own maker), custom lists of both kinds under "Custom", and a
     * build without the page engine shows no page lists.
     */
    @Test
    fun filterChipLists() {
        val catalog = app.aduster.filters.FilterCatalog
        val s = Settings(customLists = listOf(app.aduster.settings.CustomList("custom-0123abcd", "Mine", "https://x", web = true), app.aduster.settings.CustomList("custom-4567abcd", "Dns", "https://y", web = false)))
        val all = catalog.all(s)
        val device = catalog.XIAOMI_LIST
        fun ids(tab: app.aduster.ui.filters.FilterTab, pages: Boolean = true) =
            app.aduster.ui.filters.tabGroups(tab, all, device, pages).flatMap { (_, lists) -> lists.map { it.id } }
        val dns = ids(app.aduster.ui.filters.FilterTab.DNS)
        val pages = ids(app.aduster.ui.filters.FilterTab.PAGES)
        val yours = ids(app.aduster.ui.filters.FilterTab.YOURS)
        assertTrue(dns.contains(device) && all.none { it.group == app.aduster.filters.Group.DEVICE && it.id != device && it.id in dns })
        assertTrue(all.filter { it.web && it.group != app.aduster.filters.Group.CUSTOM }.all { it.id in pages })
        assertEquals(listOf("custom-0123abcd", "custom-4567abcd"), yours)
        val shown = dns + pages + yours
        assertEquals(shown.size, shown.toSet().size)
        assertTrue(all.filter { it.group != app.aduster.filters.Group.DEVICE }.all { it.id in shown })
        assertTrue(ids(app.aduster.ui.filters.FilterTab.PAGES, pages = false).isEmpty())
        assertEquals(dns, ids(app.aduster.ui.filters.FilterTab.DNS, pages = false))
        // Without a maker list, no Device group at all.
        assertTrue(app.aduster.ui.filters.tabGroups(app.aduster.ui.filters.FilterTab.DNS, all, null, true).none { it.first == app.aduster.filters.Group.DEVICE })
    }

    /** A group is one inset card: 16 dp corners outside, square where two rows meet; a single row is round all over. */
    @Test
    fun groupSegmentCorners() {
        fun shape(top: Int, bottom: Int) = androidx.compose.foundation.shape.RoundedCornerShape(top.dp, top.dp, bottom.dp, bottom.dp)
        assertEquals(shape(16, 16), segmentShape(0, 1))
        assertEquals(shape(16, 0), segmentShape(0, 3))
        assertEquals(shape(0, 0), segmentShape(1, 3))
        assertEquals(shape(0, 16), segmentShape(2, 3))
    }

    /**
     * WCAG's 3:1 for non-text graphics and control edges: past bars in Home's week chart,
     * today's bar, unchecked switch edges, and outlined control borders.
     */
    @Test
    fun graphicsContrastAtLeast3() {
        for (p in listOf(app.aduster.ui.theme.DarkPalette, app.aduster.ui.theme.LightPalette)) {
            val theme = if (p.dark) "dark" else "light"
            val checks = listOf(
                "past bar on the page" to contrast(p.pastBar(), p.bg),
                "past bar on the card" to contrast(p.pastBar(), p.surface),
                "past bar on the header" to contrast(p.pastBar(), p.tone),
                "today's bar on the page" to contrast(p.accent, p.bg),
                "today's bar on the card" to contrast(p.accent, p.surface),
                "switch edge on a row" to contrast(p.switchEdge, p.surface),
                "switch edge on the page" to contrast(p.switchEdge, p.bg),
            ) + listOf("bg" to p.bg, "surface" to p.surface, "tone" to p.tone, "surfaceHigh" to p.surfaceHigh).map { (under, bg) ->
                "control edge on $under" to contrast(p.edge, bg)
            }
            for ((what, ratio) in checks) assertTrue("$theme $what: ${"%.2f".format(ratio)}", ratio >= 3.0)
        }
        // The light theme's off switch: its white thumb is set apart from the light track by its edge.
        val edge = contrast(app.aduster.ui.common.OffThumbEdgeLight, app.aduster.ui.common.OffTrackLight)
        assertTrue("light off-switch thumb edge on its track: ${"%.2f".format(edge)}", edge >= 3.0)
    }

    /** Graphite & Signal Teal palette tokens and backward-compatible Dark theme serialization. */
    @Test
    fun paletteIsGraphiteAndSignalTeal() {
        fun hex(c: androidx.compose.ui.graphics.Color) = "%06X".format(c.toArgb() and 0xFFFFFF)
        val d = app.aduster.ui.theme.DarkPalette
        assertEquals(
            listOf("0E0F13", "171920", "13151B", "22252E", "F1F2F5", "9CA1AE", "828998", "5ED4C7", "0B1918", "EB7B6E", "FFB547"),
            listOf(d.bg, d.surface, d.tone, d.line, d.text, d.text2, d.muted, d.accent, d.onAccent, d.blocked, d.warn).map(::hex),
        )
        val l = app.aduster.ui.theme.LightPalette
        assertEquals(
            listOf("F4F5F7", "FFFFFF", "EAEDF2", "E4E6EC", "14161B", "525866", "5E6575", "0F766E", "FFFFFF", "BF3D2F", "9A5900"),
            listOf(l.bg, l.surface, l.tone, l.line, l.text, l.text2, l.muted, l.accent, l.onAccent, l.blocked, l.warn).map(::hex),
        )
        // Stored name stays "black" so existing installs keep Dark.
        assertEquals("Dark", app.aduster.settings.ThemeMode.DARK.label)
        assertEquals(
            app.aduster.settings.ThemeMode.DARK,
            kotlinx.serialization.json.Json.decodeFromString(app.aduster.settings.ThemeMode.serializer(), "\"black\""),
        )
    }

    /** Home says why protection is off when the user did not turn it off. */
    @Test
    fun homeSaysWhyProtectionStopped() {
        val now = 100_000_000L
        fun e(t: Long, ev: String, r: String? = null, c: String? = null) = Timeline.Entry(t, ev, r, c)
        fun note(vararg es: Timeline.Entry) = app.aduster.ui.home.stopNote(es.toList(), now)
        assertNull(note())
        assertEquals(
            "Stopped 2 h ago: turned off in system settings, or another VPN took over",
            note(e(1, Timeline.STARTED), e(now - 2 * 3_600_000, Timeline.STOPPED, "turned off in system settings, or another VPN took over", "revoked")),
        )
        assertEquals("Stopped just now: the DNS engine kept stopping", note(e(now - 1000, Timeline.STOPPED, "the DNS engine kept stopping", "failure")))
        assertEquals("Stopped 5 min ago: the filtering process ended (crash)", note(e(now - 300_000, Timeline.STOPPED, "the filtering process ended (crash)", "failure")))
        // Turned off by the user (also an entry from before codes existed), or started again: nothing to explain.
        assertNull(note(e(1, Timeline.STARTED), e(2, Timeline.STOPPED, "turned off in the app", "user_off")))
        assertNull(note(e(2, Timeline.RESUMED, "turned off", "off"), e(3, Timeline.STOPPED, "turned off in the app", "user_off")))
        assertNull(note(e(2, Timeline.STOPPED, "turned off in the app")))
        assertNull(note(e(2, Timeline.STOPPED, "the tunnel could not be set up", "failure"), e(3, Timeline.STARTED)))
    }

    /** The never-decrypt list takes hosts however they were pasted; what is no host is left out. */
    @Test
    fun exclusionHostsFromPastedLines() {
        val h = app.aduster.https.HttpsConfig::exclusionHost
        assertEquals("bank.example", h("https://Bank.example/login?x=1"))
        assertEquals("bank.example", h("*.bank.example"))
        assertNull(h("not a host"))
        assertNull(h(""))
        assertEquals("2001:db8::1", h("https://[2001:DB8::1]/admin"))
        assertEquals("2001:db8::1", h("2001:db8::1"))
        assertEquals("::ffff:192.0.2.1", h("::ffff:192.0.2.1"))
        assertNull("two colons are no IPv6 address", h("bad host::1"))
        assertNull(h("1::2::3"))
        assertNull(h("::ffff:999.0.2.1"))
        assertNull("an IPv4 part only at the end", h("1.2.3.4::"))
        assertNull(h("fe80:1.2.3.4::"))
        assertEquals("64:ff9b::c000:201", h("64:ff9b::192.0.2.1"))
        assertEquals("2001:db8::1", h("2001:0db8:0000:0000::1"))
        assertEquals("2001:db8::1", h("https://[2001:0DB8:0:0:0:0:0:1]/"))
        assertEquals("2001:db8:0:1::1", h("2001:db8:0:1:0:0:0:1"))
        assertEquals("2001:db8::1:0:0:1", h("2001:db8:0:0:1:0:0:1"))
        assertEquals("2001:db8:0:1:1:1:1:1", h("2001:db8:0:1:1:1:1:1"))
        assertEquals("::ffff:192.0.2.1", h("::ffff:c000:0201"))
        assertEquals("::1", h("0:0:0:0:0:0:0:1"))
        assertEquals("::", h("0:0:0:0:0:0:0:0"))
        assertNull("leading zero in IPv4 octet", h("::ffff:01.02.03.04"))
        // A backslash ends the address's host part, as in the browser: the site is the one before it.
        assertEquals("good.example", h("https://good.example\\:@other.example/"))
    }

    /**
     * The user's own never-decrypt lines: a pasted URL keeps its host whatever its query holds
     * (`$` is not an AdGuard modifier there), and a commented-out line excludes nothing, so the
     * app never shows as excluded a site the proxy decrypts.
     */
    @Test
    fun userNeverDecryptLines() {
        val text = "https://pay.example/?amt=\$50\n! https://bank.example\n# old.example\nbad host::1\nshop.example"
        assertEquals(listOf("pay.example", "shop.example"), app.aduster.https.HttpsConfig.userHosts(text))
        assertEquals(listOf(4), app.aduster.https.HttpsConfig.invalidExclusionLines(text))
    }

    /** A settings file with one bad field keeps every other field; text that is no JSON object gives nothing. */
    @Test
    fun settingsSalvageKeepsGoodFields() {
        val s = app.aduster.settings.salvageSettings("""{"userRules":"||a.example^","logSize":"many","blockDnsBypass":false}""")
        assertEquals("||a.example^", s?.userRules)
        assertEquals(false, s?.blockDnsBypass)
        assertEquals(Settings().logSize, s?.logSize)
        assertNull(app.aduster.settings.salvageSettings("[1,2]"))
        assertNull(app.aduster.settings.salvageSettings("not json"))
    }

    private fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
        fun lum(c: androidx.compose.ui.graphics.Color): Double {
            fun ch(v: Float) = if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
            return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
        }
        val (hi, lo) = listOf(lum(a), lum(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun anEndOnAnotherDayNamesTheDay() {
        val zone = java.time.ZoneId.of("UTC")
        val now = java.time.ZonedDateTime.of(2026, 11, 27, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("14:32", endTime(now + (4 * 3600 + 32 * 60) * 1000L, now, zone))
        // A 7-day retreat read "until 10:00", as if it ended today.
        assertEquals("4 Dec 10:00", endTime(now + 7 * 86_400_000L, now, zone))
        assertEquals("28 Nov 00:30", endTime(now + (14 * 3600 + 30 * 60) * 1000L, now, zone))
    }

    /**
     * A shared settings file names the lists it would subscribe to, with their hosts, before it
     * is applied (only a count was shown).
     */
    @Test
    fun importNamesTheCustomListsItAddsAndRemoves() {
        val old = app.aduster.settings.CustomList("custom-0000000a", "Old", "https://old.example/a.txt")
        val kept = app.aduster.settings.CustomList("custom-0000000b", "Kept", "https://kept.example/b.txt")
        val added = app.aduster.settings.CustomList("custom-0000000c", "Shared", "https://Lists.Other.example/c.txt")
        val now = Settings(customLists = listOf(old, kept))
        val file = SettingsBackup.encode(Settings(customLists = listOf(kept, added)))
        val lines = SettingsBackup.decode(file, now)!!.summary
        assertTrue(lines.toString(), "Custom lists: adds Shared (lists.other.example); removes Old (old.example)" in lines)
        // A name from the file cannot push the host out of sight: one line, at most 40 characters.
        val odd = app.aduster.settings.CustomList("custom-0000000d", "Totally\n\n\nnormal " + "x".repeat(80), "https://odd.example/d.txt")
        val oddLine = SettingsBackup.decode(SettingsBackup.encode(Settings(customLists = listOf(odd))), Settings())!!.summary.single { it.startsWith("Custom lists:") }
        assertFalse(oddLine, oddLine.contains('\n'))
        assertTrue(oddLine, oddLine.endsWith("… (odd.example)"))
        assertTrue(oddLine, oddLine.length < 80)
        // No change, no line.
        val same = SettingsBackup.decode(SettingsBackup.encode(now), now)!!.summary
        assertTrue(same.toString(), same.none { it.startsWith("Custom lists:") })
    }
}
