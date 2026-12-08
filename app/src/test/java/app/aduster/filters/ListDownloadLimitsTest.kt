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

    @Before
    fun up() {
        // The local test server is a local address: every test here sets what it refuses itself.
        FilterUpdater.refuse = { null }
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
        FilterUpdater.refuse = { null }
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
}
