package app.aduster.filters

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** What a list may pull in, and where a list may be downloaded from. */
class ListDownloadLimitsTest {
    private val asked = ConcurrentLinkedQueue<String>()
    private lateinit var server: HttpServer
    private lateinit var tmp: File
    private val base get() = "http://127.0.0.1:${server.address.port}"

    /** Paths and their bodies; a body starting with "->" redirects there. */
    private val pages = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The app's own guards, put back after each test (a later test class must not run without them). */
    private val appRefuse = FilterUpdater.refuse
    private val appOwnNetworks = FilterUpdater.ownNetworks

    @Before
    fun up() {
        // The local test server is a local address: every test here sets what it refuses itself.
        FilterUpdater.refuse = { null }
        FilterUpdater.ownNetworks = { emptyList() }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path
                asked += path
                val page = pages[path]
                when {
                    page == null -> ex.sendResponseHeaders(404, -1)
                    page.startsWith("->") -> {
                        ex.responseHeaders.add("Location", page.removePrefix("->"))
                        ex.sendResponseHeaders(302, -1)
                    }
                    else -> {
                        val b = page.toByteArray()
                        ex.sendResponseHeaders(200, b.size.toLong())
                        ex.responseBody.use { it.write(b) }
                    }
                }
            } finally {
                ex.close()
            }
        }
        server.start()
        tmp = Files.createTempDirectory("aduster-limits").toFile()
    }

    @After
    fun down() {
        server.stop(0)
        tmp.deleteRecursively()
        FilterUpdater.refuse = appRefuse
        FilterUpdater.ownNetworks = appOwnNetworks
    }

    /**
     * A list that names thousands of parts (a broken or hostile list) pulls in 64 at most, across
     * every level, and says the rest were left out: each part was a download, a file and a
     * meta.json entry, and an update could run for hours.
     */
    @Test
    fun aListPullsInAtMost64Parts() {
        val names = (0 until 100).map { "p$it.txt" }
        names.forEach { pages["/$it"] = "!#include q$it.txt\n||${it.removeSuffix(".txt")}.test^\n" }
        (0 until 100).forEach { pages["/q$it.txt"] = "||q$it.test^\n" }
        val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n" + names.joinToString("") { "!#include $it\n" }) }
        val dir = File(tmp, "l.inc")
        val inc = FilterUpdater.fetchIncludes(raw, dir, "$base/l.txt", emptyMap())
        assertEquals(64, inc.parts.size)
        assertEquals(64, asked.size)
        assertEquals(64, dir.listFiles()!!.size)
        assertNotNull(inc.error)
        assertTrue(inc.error!!, inc.error!!.contains("64"))
        // What the list's scan keeps of its names stays small too.
        val scan = FilterUpdater.scanFile(raw)
        assertTrue(scan.includes.size <= 65)
    }

    /** The parts of one list stop at a total size: the rest fail with a reason instead of filling the disk. */
    @Test
    fun aListsPartsStopAtATotalSize() {
        val body = (1..200).joinToString("\n") { "||ad$it.example^" } + "\n"
        (0 until 6).forEach { pages["/p$it.txt"] = body }
        val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n" + (0 until 6).joinToString("") { "!#include p$it.txt\n" }) }
        val dir = File(tmp, "l.inc")
        val inc = runBlocking {
            FilterUpdater.fetchParts(FilterUpdater.scanFile(raw).includes, dir, "$base/l.txt", emptyMap(), FilterUpdater.Limits(total = 1, perHost = 1), System.currentTimeMillis(), includeBytes = body.length * 3L + 10)
        }
        assertNotNull(inc.error)
        val stored = dir.listFiles()!!.filter { !it.name.contains(".part") }.sumOf { it.length() }
        assertTrue("stored $stored", stored <= body.length * 3L + 10)
    }

    /** Lists come only over https from public addresses: never from this phone, its network or a private range. */
    @Test
    fun localAndPrivateTargetsAreRefused() {
        val none: (String) -> List<InetAddress> = { throw UnknownHostException(it) }
        for (u in listOf(
            "https://127.0.0.1/l.txt", "https://10.1.2.3/l.txt", "https://172.16.0.9/l.txt", "https://192.168.1.2/l.txt",
            "https://169.254.1.1/l.txt", "https://100.64.0.1/l.txt", "https://0.0.0.0/l.txt", "https://[::1]/l.txt",
            "https://[fd00::1]/l.txt", "https://[fe80::1]/l.txt", "https://[::ffff:192.168.0.1]/l.txt", "https://[64:ff9b::c0a8:1]/l.txt",
            "https://[64:ff9b:1::1]/l.txt", "https://240.0.0.1/l.txt", "https://224.0.0.1/l.txt",
        )) {
            assertNotNull(u, FilterUpdater.refusedTarget(URL(u), none))
        }
        assertNotNull("not https", FilterUpdater.refusedTarget(URL("http://lists.example/l.txt"), none))
        assertNotNull("a name for a private address", FilterUpdater.refusedTarget(URL("https://router.example/l.txt")) { listOf(InetAddress.getByName("192.168.1.5")) })
        assertNotNull("any private address among them", FilterUpdater.refusedTarget(URL("https://mixed.example/l.txt")) { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")) })
        assertNull(FilterUpdater.refusedTarget(URL("https://lists.example/l.txt")) { listOf(InetAddress.getByName("93.184.216.34")) })
        assertNull(FilterUpdater.refusedTarget(URL("https://[2606:4700::1111]/l.txt"), none))
        // A name that does not resolve is not refused here: the download fails on its own.
        assertNull(FilterUpdater.refusedTarget(URL("https://nowhere.example/l.txt"), none))
        // NAT64 by a network's own prefix (64:ff9b:1::/48) reaches public IPv4 hosts: allowed.
        assertNull(FilterUpdater.refusedTarget(URL("https://lists.example/l.txt")) { listOf(InetAddress.getByName("64:ff9b:1:abcd::5db8:d822")) })
        // Routers whose proxy answers every name from 198.18.0.0/15 ("fake IP") still download lists.
        assertNull(FilterUpdater.refusedTarget(URL("https://lists.example/l.txt")) { listOf(InetAddress.getByName("198.18.0.7")) })
    }

    /**
     * Only the links a LAN can be on (Wi-Fi, Ethernet) name this phone's own network: a mobile
     * link whose modem reports a public address with a short or classful prefix would otherwise
     * refuse every list host in that range, for good.
     */
    @Test
    fun onlyAWifiOrEthernetLinkNamesThisPhonesOwnNetwork() {
        val none: (String) -> List<InetAddress> = { throw UnknownHostException(it) }
        val before = FilterUpdater.networkLinks
        try {
            FilterUpdater.ownNetworks = FilterUpdater.ownLanNetworks
            FilterUpdater.networkLinks = {
                listOf(
                    FilterUpdater.OwnLink(lan = false, addresses = listOf(InetAddress.getByName("93.184.0.7") to 16)),
                    FilterUpdater.OwnLink(lan = true, addresses = listOf(InetAddress.getByName("203.0.113.5") to 24)),
                )
            }
            assertNull("a host in the mobile link's range", FilterUpdater.refusedTarget(URL("https://93.184.216.99/l.txt"), none))
            assertNotNull("a host on the Wi-Fi network", FilterUpdater.refusedTarget(URL("https://203.0.113.99/l.txt"), none))
        } finally {
            FilterUpdater.networkLinks = before
        }
    }

    /**
     * A device on this phone's own network is refused by its address even when that address is
     * a global one (a router that hands out its provider's IPv6 prefix, or a public IPv4 range
     * on the LAN): the phone's own interfaces say which network that is.
     */
    @Test
    fun anAddressOnThisPhonesOwnNetworkIsRefused() {
        val none: (String) -> List<InetAddress> = { throw UnknownHostException(it) }
        FilterUpdater.ownNetworks = { listOf(InetAddress.getByName("2001:db8:1:2::5") to 64, InetAddress.getByName("93.184.216.5") to 24, InetAddress.getByName("fe80::1") to 64) }
        assertNotNull("a device in the same /64", FilterUpdater.refusedTarget(URL("https://[2001:db8:1:2::abcd]/l.txt"), none))
        assertNotNull("a name that resolves into it", FilterUpdater.refusedTarget(URL("https://nas.example/l.txt")) { listOf(InetAddress.getByName("2001:db8:1:2:aaaa:bbbb:cccc:dddd")) })
        assertNotNull("a public IPv4 range on the LAN", FilterUpdater.refusedTarget(URL("https://93.184.216.99/l.txt"), none))
        assertNull("another /64", FilterUpdater.refusedTarget(URL("https://[2001:db8:1:3::1]/l.txt"), none))
        assertNull("another IPv4 range", FilterUpdater.refusedTarget(URL("https://93.184.217.1/l.txt"), none))
        // An interface address with a short prefix (a default-route style /0, a /16 of IPv6) names no LAN.
        FilterUpdater.ownNetworks = { listOf(InetAddress.getByName("2001:db8::5") to 16, InetAddress.getByName("93.184.216.5") to 0) }
        assertNull(FilterUpdater.refusedTarget(URL("https://[2606:4700::1111]/l.txt"), none))
        assertNull(FilterUpdater.refusedTarget(URL("https://203.0.113.9/l.txt"), none))
    }

    /**
     * A host the connection reads differently from this check is refused: Android's HTTP stack
     * decodes a percent-encoded host (`%31%32%37.0.0.1` is 127.0.0.1) and ends the host at a
     * backslash (`127.0.0.1\@lists.example` goes to 127.0.0.1), where `java.net.URL` saw a name
     * that does not resolve, or a public one.
     */
    @Test
    fun aHostWrittenToHideALocalAddressIsRefused() {
        val none: (String) -> List<InetAddress> = { throw UnknownHostException(it) }
        val public: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("93.184.216.34")) }
        assertNotNull(FilterUpdater.refusedTarget(URL("https://%31%32%37.0.0.1/l.txt"), none))
        assertNotNull(FilterUpdater.refusedTarget(URL("https://192.168.1.%31:8080/l.txt"), none))
        assertNotNull(FilterUpdater.refusedTarget(URL("https://127.0.0.1\\@lists.example/l.txt"), public))
        assertNotNull(FilterUpdater.refusedTarget(URL("https://l\u00efsts.example/l.txt"), public))
        assertNull(FilterUpdater.refusedTarget(URL("https://user:@lists.example/l.txt"), public))
        assertNull(FilterUpdater.refusedTarget(URL("https://lists-2.example./l.txt"), public))
    }

    /**
     * A list whose parts outgrew their room is not "missing": it was downloaded at every app
     * open, up to 128 MiB each time and then thrown away. Nor is it unreachable ("Update now"
     * retried it for 30 minutes), and neither is a list refused for its address.
     */
    @Test
    fun aListOverItsRoomIsNeitherMissingNorRetried() {
        val body = (1..200).joinToString("\n") { "||ad$it.example^" } + "\n"
        (0 until 6).forEach { pages["/p$it.txt"] = body }
        val store = FilterStore(tmp)
        val l = FilterList("custom-00000001", "Big parts", "$base/l.txt", false, Group.CUSTOM, true, "")
        val raw = store.raw(l.id).apply { parentFile!!.mkdirs(); writeText("! Title: l\n" + (0 until 6).joinToString("") { "!#include p$it.txt\n" }) }
        val now = System.currentTimeMillis()
        val inc = runBlocking {
            FilterUpdater.fetchParts(FilterUpdater.scanFile(raw).includes, store.includes(l.id), l.url, emptyMap(), FilterUpdater.Limits(total = 1, perHost = 1), now, includeBytes = body.length * 3L + 10)
        }
        assertFalse("too large is not unreachable", inc.unreachable)
        val m = FilterUpdater.nextMeta(ListMeta(url = l.url, scan = FilterUpdater.scanFile(raw)), FilterUpdater.Fetch.NotModified(), inc, l.url, now)
        val meta = FilterMeta(lists = mapOf(l.id to m))
        assertFalse("not missing", FilterUpdater.due(l, meta, store, FilterUpdater.Check.MISSING, now))

        FilterUpdater.refuse = { "refused: a local or private address" }
        val refused = FilterList("custom-00000002", "Refused", "$base/r.txt", false, Group.CUSTOM, true, "")
        val r = FilterUpdater.updateStore(
            store = FilterStore(File(tmp, "other")),
            readSettings = { app.aduster.settings.Settings(userRules = "") },
            check = FilterUpdater.Check.ALL,
            webWanted = { false },
            compileDns = { true },
            compileWeb = { false },
            dnsListsOf = { listOf(refused) },
            webListsOf = { emptyList() },
        )
        assertEquals(listOf("Refused"), r.failed)
        assertEquals(0, r.unreachable)
        assertFalse(FilterJobs.retryAfter(r))
    }

    /**
     * Only a refusal Aduster itself made is permanent: a connection error's text may say
     * "refused" too, and that one is worth trying again.
     */
    @Test
    fun onlyAdustersOwnRefusalIsAPermanentFailure() {
        assertTrue(FilterUpdater.permanentFailure("refused: a local or private address"))
        assertTrue(FilterUpdater.permanentFailure("refused: not a plain host name"))
        assertTrue(FilterUpdater.permanentFailure("part.txt: refused: a local or private address"))
        assertFalse(FilterUpdater.permanentFailure("Connection refused: connect"))
        assertFalse(FilterUpdater.permanentFailure("part.txt: Connection refused: connect"))
        assertFalse(FilterUpdater.permanentFailure("Failed to connect to lists.example/93.184.216.34:443 (Connection refused)"))
        assertFalse(FilterUpdater.permanentFailure("HTTP 503"))
        assertFalse(FilterUpdater.permanentFailure(null))
    }

    /** A redirect is followed only to a target that would be accepted on its own: the refused one is never asked. */
    @Test
    fun aRedirectToARefusedTargetIsNotFollowed() {
        FilterUpdater.refuse = { u -> if (u.path.startsWith("/private")) "a local address" else null }
        pages["/l.txt"] = "->/private/l.txt"
        pages["/private/l.txt"] = "! Title: l\n||ads.test^\n"
        pages["/ok.txt"] = "->/fine.txt"
        pages["/fine.txt"] = "! Title: fine\n||ads.test^\n"
        val store = FilterStore(tmp)
        val bad = FilterList("custom-00000001", "Bad", "$base/l.txt", false, Group.CUSTOM, true, "")
        val good = FilterList("custom-00000002", "Good", "$base/ok.txt", false, Group.CUSTOM, true, "")
        val checked = FilterUpdater.checkAll(store, listOf(bad, good), FilterUpdater.Check.ALL)
        val r = checked.first { it.list.id == bad.id }.fetch
        assertTrue("$r", r is FilterUpdater.Fetch.Failed && r.reason.contains("local"))
        assertTrue("/private/l.txt" !in asked)
        assertTrue(checked.first { it.list.id == good.id }.fetch is FilterUpdater.Fetch.Updated)
        // Refused at the start too, before any request.
        FilterUpdater.refuse = { u -> if (u.path == "/direct.txt") "a local address" else null }
        val direct = FilterList("custom-00000003", "Direct", "$base/direct.txt", false, Group.CUSTOM, true, "")
        asked.clear()
        assertTrue(FilterUpdater.checkAll(store, listOf(direct), FilterUpdater.Check.ALL).single().fetch is FilterUpdater.Fetch.Failed)
        assertTrue(asked.isEmpty())
    }

    /**
     * Parts kept from an earlier download (a check that failed or held a part back keeps its
     * stored copy) count toward the parts' total, which then holds on disk: two kept parts and a
     * new one stayed at 1.5 times the limit. The working kept copies stay; the new part goes.
     */
    @Test
    fun keptPartsCountTowardTheTotal() {
        val body = (1..200).joinToString("\n") { "||ad$it.example^" } + "\n"
        val dir = File(tmp, "l.inc").apply { mkdirs() }
        File(dir, "p0.txt").writeText(body)
        File(dir, "p1.txt").writeText(body)
        // p0 and p1 cannot be fetched now (not served); p2 is new.
        pages["/p2.txt"] = body
        val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n" + (0 until 3).joinToString("") { "!#include p$it.txt\n" }) }
        val cap = body.length * 2L + 10
        val prev = mapOf("p0.txt" to PartMeta(), "p1.txt" to PartMeta())
        val inc = runBlocking {
            FilterUpdater.fetchParts(FilterUpdater.scanFile(raw).includes, dir, "$base/l.txt", prev, FilterUpdater.Limits(total = 1, perHost = 1), System.currentTimeMillis(), includeBytes = cap)
        }
        assertNotNull(inc.error)
        val stored = dir.listFiles()!!.filter { !it.name.contains(".part") }.sumOf { it.length() }
        assertTrue("stored $stored, limit $cap", stored <= cap)
        assertTrue("the kept copies stay: ${inc.parts.keys}", "p0.txt" in inc.parts && "p1.txt" in inc.parts)
        assertFalse("p2.txt" in inc.parts)
        assertFalse("nothing on disk changed", inc.changed)
    }

    /**
     * A download held back (or refused) gives back the room it took while it streamed: counted
     * once more beside the kept copy, it ended the parts early, skipped the next level and read
     * as "larger than 128 MiB" instead of the hold-back.
     */
    @Test
    fun aHeldBackPartGivesBackItsRoom() {
        val full = "!#include sub.txt\n" + (1..2_000).joinToString("\n") { "||ad$it.example^" } + "\n"
        val dir = File(tmp, "l.inc").apply { mkdirs() }
        File(dir, "p0.txt").writeText(full)
        pages["/p0.txt"] = "!#include sub.txt\n" + (1..800).joinToString("\n") { "||ad$it.example^" } + "\n"
        pages["/sub.txt"] = "||sub.example^\n"
        val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n!#include p0.txt\n") }
        val inc = runBlocking {
            FilterUpdater.fetchParts(FilterUpdater.scanFile(raw).includes, dir, "$base/l.txt", mapOf("p0.txt" to PartMeta()), FilterUpdater.Limits(), System.currentTimeMillis(), includeBytes = full.length + 6_000L)
        }
        assertTrue("${inc.error}", inc.error?.contains("shrank") == true)
        assertTrue("the next level is read: ${inc.parts.keys}", "sub.txt" in inc.parts)
        assertEquals(full, File(dir, "p0.txt").readText())
    }

    /** Up to 5 redirects are followed; a sixth fails the list for good, without asking the sixth target. */
    @Test
    fun aListFollowsAtMostFiveRedirects() {
        (0 until 6).forEach { pages["/r$it.txt"] = "->/r${it + 1}.txt" }
        pages["/r6.txt"] = "! Title: r\n||ads.test^\n"
        val store = FilterStore(tmp)
        val five = FilterList("custom-00000011", "Five", "$base/r1.txt", false, Group.CUSTOM, true, "")
        assertTrue(FilterUpdater.checkAll(store, listOf(five), FilterUpdater.Check.ALL).single().fetch is FilterUpdater.Fetch.Updated)
        asked.clear()
        val six = FilterList("custom-00000012", "Six", "$base/r0.txt", false, Group.CUSTOM, true, "")
        val r = FilterUpdater.checkAll(store, listOf(six), FilterUpdater.Check.ALL).single().fetch
        assertTrue("$r", r is FilterUpdater.Fetch.Failed && FilterUpdater.permanentFailure(r.reason))
        assertFalse("/r6.txt" in asked)
    }

    /** Parts are pulled in three levels deep at most, and a part that includes an earlier one is not asked again. */
    @Test
    fun partsNestThreeLevelsAtMost() {
        pages["/a1.txt"] = "!#include a2.txt\n||a1.test^\n"
        pages["/a2.txt"] = "!#include a3.txt\n||a2.test^\n"
        pages["/a3.txt"] = "!#include a4.txt\n!#include a1.txt\n||a3.test^\n"
        pages["/a4.txt"] = "||a4.test^\n"
        val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n!#include a1.txt\n") }
        val inc = runBlocking {
            FilterUpdater.fetchParts(FilterUpdater.scanFile(raw).includes, File(tmp, "l.inc"), "$base/l.txt", emptyMap(), FilterUpdater.Limits(), System.currentTimeMillis())
        }
        assertEquals(setOf("a1.txt", "a2.txt", "a3.txt"), inc.parts.keys)
        assertFalse("/a4.txt" in asked)
        assertEquals("each part once", 1, asked.count { it == "/a1.txt" })
    }

    /**
     * When a kept part pushes the remaining budget below zero after a new sibling downloaded, the
     * walk still visits deeper already-stored parts so the final trim drops the new part and keeps
     * the stored deeper ones that fit within the budget.
     */
    @Test
    fun keptPartsOverBudgetStillVisitStoredDeeperParts() {
        val dir = File(tmp, "deep.inc").apply { mkdirs() }
        val p0 = "!#include deep.txt\n" + "||p0.example^\n".repeat(400)
        val deep = "||deep.example^\n".repeat(50)
        val p1 = "||p1.example^\n".repeat(200)
        File(dir, "p0.txt").writeText(p0)
        File(dir, "deep.txt").writeText(deep)
        // p0 fails (not served), p1 is new and served, deep is already stored.
        pages["/p1.txt"] = p1
        val cap = p0.length + deep.length + 100L
        assertTrue("p0 + p1 must exceed cap", p0.length + p1.length > cap)
        val raw = File(tmp, "deep.txt").apply { writeText("! Title: d\n!#include p0.txt\n!#include p1.txt\n") }
        val inc = runBlocking {
            FilterUpdater.fetchParts(
                FilterUpdater.scanFile(raw).includes,
                dir,
                "$base/deep.txt",
                mapOf("p0.txt" to PartMeta(), "deep.txt" to PartMeta()),
                FilterUpdater.Limits(),
                System.currentTimeMillis(),
                includeBytes = cap,
            )
        }
        assertTrue("p0 and deep stay: ${inc.parts.keys}", "p0.txt" in inc.parts && "deep.txt" in inc.parts)
        assertFalse("new p1 goes: ${inc.parts.keys}", "p1.txt" in inc.parts)
        assertTrue("deep.txt stays on disk", File(dir, "deep.txt").exists())
        val stored = dir.listFiles()!!.filter { !it.name.contains(".part") }.sumOf { it.length() }
        assertTrue("stored $stored <= cap $cap", stored <= cap)
    }
}
