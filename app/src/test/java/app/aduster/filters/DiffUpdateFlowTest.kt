package app.aduster.filters

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A list that names a patch (`! Diff-Path:`) is updated by its small patches instead of a full
 * download; any patch that does not apply cleanly, or whose result fails the list's own
 * checksum, falls back to the full download, and a full download still comes every few days.
 */
class DiffUpdateFlowTest {
    /** These tests serve lists from this computer, which the app refuses as a local address. */
    /** The app's own refusal, put back after each test: a later test class must not run without it. */
    private val appRefuse = FilterUpdater.refuse

    @org.junit.Before
    fun allowTheLocalServer() {
        FilterUpdater.refuse = { null }
    }

    @org.junit.After
    fun putTheRefusalBack() {
        FilterUpdater.refuse = appRefuse
    }

    private fun withSum(t: String) = t.replace("SUM", DiffUpdates.abpChecksum(t.replace("SUM", "x")))

    // Patches valid for a minute: p1 is due 50 s after the test's first check, p2 60 s after it.
    private val v1 = withSum("[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p1-s-1799999990-60.patch\r\n! Title: T\r\n||a.example^\r\n||b.example^\r\n")
    private val v2 = withSum("[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p2-s-1800000000-60.patch\r\n! Title: T\r\n||a.example^\r\n||b.example^\r\n||c.example^\r\n")
    private val v3 = withSum("[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p9-s-99999999999-1.patch\r\n! Title: T\r\n||a.example^\r\n||d.example^\r\n")

    @Test
    fun aListIsUpdatedByItsPatches() {
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        val bodies = ConcurrentHashMap<String, String>()
        bodies["/f/list.txt"] = v1
        val sum2 = v2.lines()[1].removePrefix("! Checksum: ").trim()
        bodies["/patches/p1-s-1799999990-60.patch"] = "d2 2\na3 2\n! Checksum: $sum2\r\n! Diff-Path: ../patches/p2-s-1800000000-60.patch\r\na6 1\n||c.example^\r\n"
        bodies["/patches/p2-s-1800000000-60.patch"] = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits.getOrPut(ex.requestURI.path) { AtomicInteger() }.incrementAndGet()
            val b = bodies[ex.requestURI.path]?.toByteArray()
            if (b == null) ex.sendResponseHeaders(404, -1) else {
                ex.sendResponseHeaders(200, if (b.isEmpty()) -1 else b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-diff").toFile()
        fun hit(p: String) = hits[p]?.get() ?: 0
        try {
            val store = FilterStore(tmp)
            val l = FilterList("l", "L", "http://127.0.0.1:${server.address.port}/f/list.txt", true, Group.WEB, true, "")
            val raw = File(store.raw("l").path)
            val now = 1_800_000_000_000L
            // The first copy is a full download.
            assertEquals(true, FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now).single().fetch is FilterUpdater.Fetch.Updated)
            assertEquals(v1, raw.readText())
            // Then its patch: the list itself is not downloaded again; the next patch, not out yet, is asked once.
            val second = FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 60_000).single()
            assertEquals(true, second.fetch is FilterUpdater.Fetch.Updated)
            assertEquals(v2, raw.readText())
            assertEquals(1, hit("/f/list.txt"))
            assertEquals(1, hit("/patches/p1-s-1799999990-60.patch"))
            assertEquals(1, hit("/patches/p2-s-1800000000-60.patch"))
            assertEquals(3, store.readMeta().lists["l"]?.scan?.lines)
            // Nothing new: nothing changes, and still no full download.
            assertEquals(true, FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 120_000).single().fetch is FilterUpdater.Fetch.NotModified)
            assertEquals(1, hit("/f/list.txt"))
            // A patch whose result fails the list's checksum: the full list instead.
            bodies["/patches/p2-s-1800000000-60.patch"] = "a7 1\n||e.example^\r\n"
            bodies["/f/list.txt"] = v3
            assertEquals(true, FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 180_000).single().fetch is FilterUpdater.Fetch.Updated)
            assertEquals(v3, raw.readText())
            assertEquals(2, hit("/f/list.txt"))
            // Its next patch is not due: no request at all.
            val before = hits.values.sumOf { it.get() }
            assertEquals(true, FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 240_000).single().fetch is FilterUpdater.Fetch.NotModified)
            assertEquals(before, hits.values.sumOf { it.get() })
            // Days after the last full download, the list is downloaded in full again (a broken chain heals).
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 5L * 86_400_000)
            assertEquals(3, hit("/f/list.txt"))
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    /** The list as stored after the second check, the requests that check made, and the newest version. */
    private data class Chain(val text: String, val patchHits: Int, val listHits: Int, val latest: String)

    /**
     * A list first downloaded in full, then checked once more [hours] later (hourly patches),
     * when [behind] versions are out (each patch turns version k into k + 1; a version a quiet
     * list did not publish answers empty); [breakLast]: the last patch's result fails the list's
     * own checksum.
     */
    private fun chain(behind: Int, breakLast: Boolean = false, hours: Int = behind): Chain {
        val now = 1_800_000_000_000L
        val start = now / 1000 - hours * 3600L - 30
        fun version(k: Int) = withSum(
            "[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p$k-s-${start + k * 3600L}-3600.patch\r\n! Title: T\r\n" +
                (0 until k).joinToString("") { "||r$it.example^\r\n" },
        )
        val bodies = ConcurrentHashMap<String, String>()
        val patchHits = AtomicInteger()
        val listHits = AtomicInteger()
        bodies["/f/list.txt"] = version(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            (if (ex.requestURI.path.startsWith("/patches/")) patchHits else listHits).incrementAndGet()
            val b = bodies[ex.requestURI.path]?.toByteArray()
            if (b == null) ex.sendResponseHeaders(404, -1) else {
                ex.sendResponseHeaders(200, if (b.isEmpty()) -1 else b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-diff").toFile()
        try {
            val store = FilterStore(tmp)
            val l = FilterList("l", "L", "http://127.0.0.1:${server.address.port}/f/list.txt", true, Group.WEB, true, "")
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now)
            for (k in 0 until behind) {
                val next = version(k + 1).lines()
                val sum = if (breakLast && k == behind - 1) "! Checksum: wrong" else next[1]
                bodies["/patches/p$k-s-${start + k * 3600L}-3600.patch"] = "d2 2\na3 2\n$sum\r\n${next[2]}\r\na${4 + k} 1\n||r$k.example^\r\n"
            }
            bodies["/patches/p$behind-s-${start + behind * 3600L}-3600.patch"] = ""
            bodies["/f/list.txt"] = version(behind)
            patchHits.set(0)
            listHits.set(0)
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 60_000)
            return Chain(File(store.raw("l").path).readText(), patchHits.get(), listHits.get(), version(behind))
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    /** A few versions behind: their patches, one request each, and no full download. */
    @Test
    fun aListAFewVersionsBehindTakesItsPatches() {
        val c = chain(behind = 3)
        assertEquals(c.latest, c.text)
        assertEquals(3, c.patchHits)
        assertEquals(0, c.listHits)
    }

    /** A chain whose result fails the list's own checksum: the full list instead. */
    @Test
    fun aChainWhoseResultFailsItsChecksumTakesTheFullList() {
        val c = chain(behind = 3, breakLast = true)
        assertEquals(c.latest, c.text)
        assertEquals(1, c.listHits)
    }

    /**
     * More patches out than one check applies (hourly patches, a daily check, or the first check
     * after an app update): after the first patch says the list changed, the full list at once,
     * without asking for the patches it would throw away, and the list fully up to date, not left
     * a few patches behind for good.
     */
    @Test
    fun aListFarBehindIsDownloadedInFull() {
        val c = chain(behind = 12)
        assertEquals(c.latest, c.text)
        assertEquals(1, c.patchHits)
        assertEquals(1, c.listHits)
    }

    /** Up to 8 patches out: all applied, no full download. One more: the full list at once. */
    @Test
    fun eightPatchesApplyAndNineTakeTheFullList() {
        val eight = chain(behind = 8)
        assertEquals(eight.latest, eight.text)
        assertEquals(8, eight.patchHits)
        assertEquals(0, eight.listHits)
        val nine = chain(behind = 9)
        assertEquals(nine.latest, nine.text)
        assertEquals(1, nine.patchHits)
        assertEquals(1, nine.listHits)
    }

    /** What the second check did: the list as stored, and how often the list and the patch were asked for. */
    private data class OnePatch(val text: String, val listHits: Int, val patchHits: Int)

    private val due = "../patches/p1-s-${1_800_000_000L - 30}-60.patch"
    private val notDue = "../patches/p2-s-99999999999-1.patch"

    /** A list's text: its header (a checksum when [sum]) naming [diffPath], then [rules]. */
    private fun listText(diffPath: String, rules: List<String>, sum: Boolean = true): String {
        val head = "[Adblock Plus 2.0]\r\n" + (if (sum) "! Checksum: SUM\r\n" else "") + "! Diff-Path: $diffPath\r\n! Title: T\r\n"
        val t = head + rules.joinToString("") { "$it\r\n" }
        return if (sum) withSum(t) else t
    }

    /**
     * [first] downloaded in full, then checked again once its patch is due, when the server
     * answers the patch with [patchCode] and [patch], and the list itself with [full].
     */
    private fun onePatch(first: String, patch: ByteArray, full: String, patchCode: Int = 200): OnePatch {
        val bodies = ConcurrentHashMap<String, ByteArray>()
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        bodies["/f/list.txt"] = first.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            val b = bodies[path]
            val code = if (path.startsWith("/patches/")) patchCode else 200
            if (b == null) ex.sendResponseHeaders(404, -1) else if (code != 200) ex.sendResponseHeaders(code, -1) else {
                ex.sendResponseHeaders(200, if (b.isEmpty()) -1 else b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-diff").toFile()
        try {
            val store = FilterStore(tmp)
            val l = FilterList("l", "L", "http://127.0.0.1:${server.address.port}/f/list.txt", true, Group.WEB, true, "")
            val now = 1_800_000_000_000L
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now)
            assertEquals(first, File(store.raw("l").path).readText())
            bodies["/patches/p1-s-${1_800_000_000L - 30}-60.patch"] = patch
            bodies["/f/list.txt"] = full.toByteArray()
            hits.clear()
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now + 60_000)
            fun hit(p: String) = hits[p]?.get() ?: 0
            return OnePatch(File(store.raw("l").path).readText(), hit("/f/list.txt"), hit("/patches/p1-s-${1_800_000_000L - 30}-60.patch"))
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    /** `diff` header with the SHA-1 of [result], then [rcs]. */
    private fun checked(result: String, rcs: String) = "diff name:l checksum:${DiffUpdates.sha1(result.toByteArray())} lines:9\n$rcs".toByteArray()

    /**
     * A checked patch (its own SHA-1 in a `diff` header) applies when its result has that SHA-1,
     * even for a list without a checksum of its own; with any other SHA-1 the full list instead.
     */
    @Test
    fun aCheckedPatchAppliesOnlyWithItsOwnSha1() {
        val v1 = listText(due, listOf("||a.example^", "||b.example^"), sum = false)
        val v2 = listText(notDue, listOf("||a.example^", "||c.example^"), sum = false)
        // Lines: 1 header, 2 Diff-Path, 3 title, 4-5 rules.
        val rcs = "d2 1\na2 1\n! Diff-Path: $notDue\r\nd5 1\na5 1\n||c.example^\r\n"
        val full = listText(notDue, listOf("||full.example^"), sum = false)
        val good = onePatch(v1, checked(v2, rcs), full)
        assertEquals(v2, good.text)
        assertEquals(0, good.listHits)
        assertEquals(1, good.patchHits)
        val bad = onePatch(v1, checked("something else", rcs), full)
        assertEquals(full, bad.text)
        assertEquals(1, bad.listHits)
    }

    /** A patch not out yet (404, 204) keeps the copy without a download; a server error takes the full list. */
    @Test
    fun aMissingPatchKeepsTheCopyAndAServerErrorTakesTheFullList() {
        val v1 = listText(due, listOf("||a.example^"))
        val full = listText(notDue, listOf("||full.example^"))
        for (code in listOf(404, 204)) {
            val r = onePatch(v1, "unused".toByteArray(), full, patchCode = code)
            assertEquals("HTTP $code", v1, r.text)
            assertEquals("HTTP $code", 0, r.listHits)
            assertEquals("HTTP $code", 1, r.patchHits)
        }
        val r = onePatch(v1, "unused".toByteArray(), full, patchCode = 500)
        assertEquals(full, r.text)
        assertEquals(1, r.listHits)
    }

    /** A patch over 4 MiB is not a patch: the full list instead. */
    @Test
    fun anOversizedPatchTakesTheFullList() {
        val v1 = listText(due, listOf("||a.example^"), sum = false)
        val full = listText(notDue, listOf("||full.example^"), sum = false)
        // A valid patch that adds [n] comment lines of 104 bytes after the rule (line 4).
        fun padded(n: Int): Pair<String, ByteArray> {
            val pad = (0 until n).map { "! " + "x".repeat(100) }
            val result = listText(notDue, listOf("||a.example^") + pad, sum = false)
            val rcs = "d2 1\na2 1\n! Diff-Path: $notDue\r\na4 $n\n" + pad.joinToString("") { "$it\r\n" }
            return result to checked(result, rcs)
        }
        val (under, underPatch) = padded(30_000)
        assertTrue("under 4 MiB", underPatch.size < 4 * 1024 * 1024)
        assertEquals("a valid patch under the cap applies", under, onePatch(v1, underPatch, full).text)
        val (_, overPatch) = padded(41_000)
        assertTrue("over 4 MiB", overPatch.size > 4 * 1024 * 1024)
        val r = onePatch(v1, overPatch, full)
        assertEquals(full, r.text)
        assertEquals(1, r.listHits)
    }

    /**
     * A patch whose result halves a list of more than 1,000 rules, or is not a filter list at
     * all (a web page), is not stored: the full list instead. A small cut applies.
     */
    @Test
    fun aPatchThatEmptiesTheListOrIsAPageTakesTheFullList() {
        val rules = (0 until 1200).map { "||r$it.example^" }
        val v1 = listText(due, rules, sum = false)
        // As large as the list: the full download's own shrink guard would keep the copy otherwise.
        val full = listText(notDue, (0 until 1200).map { "||f$it.example^" }, sum = false)
        // Header lines 1-3 (no checksum line), rules from line 4.
        val head = "d2 1\na2 1\n! Diff-Path: $notDue\r\n"
        val cut100 = listText(notDue, rules.drop(100), sum = false)
        val small = onePatch(v1, checked(cut100, head + "d4 100\n"), full)
        assertEquals(cut100, small.text)
        assertEquals(0, small.listHits)
        val cut700 = listText(notDue, rules.drop(700), sum = false)
        val shrunk = onePatch(v1, checked(cut700, head + "d4 700\n"), full)
        assertEquals(full, shrunk.text)
        assertEquals(1, shrunk.listHits)
        val page = "<!doctype html>\r\n"
        val small1 = listText(due, listOf("||a.example^"), sum = false)
        val html = onePatch(small1, checked(page, "a0 1\n$page" + "d1 4\n"), full)
        assertEquals(full, html.text)
        assertEquals(1, html.listHits)
    }

    /** A quiet list checked a day later: its first patch says nothing new, and nothing is downloaded. */
    @Test
    fun aQuietListADayLaterIsNotDownloaded() {
        val c = chain(behind = 0, hours = 24)
        assertEquals(c.latest, c.text)
        assertEquals(1, c.patchHits)
        assertEquals(0, c.listHits)
    }
}
