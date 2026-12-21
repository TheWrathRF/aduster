package app.aduster.filters

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What a check leaves in place, what it counts as missing, and what holds a download's place. */
class ListUpkeepTest {
    /** These tests serve lists from this computer, which the app refuses as a local address. */
    /** The app's own refusal, put back after each test: a later test class must not run without it. */
    private val appRefuse = FilterUpdater.refuse

    @Before
    fun allowTheLocalServer() {
        FilterUpdater.refuse = { null }
    }

    @org.junit.After
    fun putTheRefusalBack() {
        FilterUpdater.refuse = appRefuse
    }

    private fun bundled(url: String) = FilterList("bundled-one", "Bundled", url, false, Group.ADS, true, "", bundled = true)

    /**
     * A catalog that moved a list to another address is noticed at app open for every list,
     * the ones that ship with the app included: it was downloaded from the old address once.
     */
    @Test
    fun aBundledListFromAnOldAddressIsMissing() {
        val tmp = Files.createTempDirectory("aduster-missing").toFile()
        try {
            val store = FilterStore(tmp)
            val l = bundled("https://new.example/list.txt")
            store.raw(l.id).writeText("||a.example^\n")
            val now = System.currentTimeMillis()
            val firstRun = FilterMeta(lists = mapOf(l.id to ListMeta(url = null)))
            assertFalse("the copy made at first run counts as there", FilterUpdater.due(l, firstRun, store, FilterUpdater.Check.MISSING, now))
            val sameUrl = FilterMeta(lists = mapOf(l.id to ListMeta(url = l.url, checkedAt = now)))
            assertFalse(FilterUpdater.due(l, sameUrl, store, FilterUpdater.Check.MISSING, now))
            val moved = FilterMeta(lists = mapOf(l.id to ListMeta(url = "https://old.example/list.txt", checkedAt = now)))
            assertTrue("downloaded from another address", FilterUpdater.due(l, moved, store, FilterUpdater.Check.MISSING, now))
            // Wall-clock rollback: future timestamps must be treated as due rather than waiting days.
            val sevenDaysMs = 7L * 24 * 3600 * 1000
            val futureChecked = FilterMeta(lists = mapOf(l.id to ListMeta(url = l.url, checkedAt = now + sevenDaysMs)))
            assertTrue("future checkedAt is due for stale recheck", FilterUpdater.due(l, futureChecked, store, FilterUpdater.Check.STALE, now))
            assertTrue("future fullAt requires full refresh", FilterUpdater.fullRefreshDue(now + sevenDaysMs, now))
            assertFalse("recent fullAt allows patches", FilterUpdater.fullRefreshDue(now - 3_600_000L, now))
            assertTrue("aged fullAt requires full refresh", FilterUpdater.fullRefreshDue(now - 5L * 24 * 3600 * 1000, now))
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * A list over the size limit never gets a file: it is not "missing" at every app open (up to
     * 64 MiB downloaded and thrown away each time); the hourly check still asks again.
     */
    @Test
    fun aListOverTheSizeLimitIsNotMissingAtEveryAppOpen() {
        val tmp = Files.createTempDirectory("aduster-big").toFile()
        try {
            val store = FilterStore(tmp)
            val l = FilterList("custom-00000001", "Big", "https://big.example/l.txt", false, Group.CUSTOM, true, "")
            val now = System.currentTimeMillis()
            val failed = FilterUpdater.nextMeta(ListMeta(), FilterUpdater.Fetch.Failed("list larger than 64 MiB"), null, l.url, now)
            val meta = FilterMeta(lists = mapOf(l.id to failed))
            assertFalse("not at app open", FilterUpdater.due(l, meta, store, FilterUpdater.Check.MISSING, now))
            assertTrue("the hourly check asks again", FilterUpdater.due(l, meta, store, FilterUpdater.Check.STALE, now + 3_600_000L))
            // A download that failed for the network is still missing.
            val offline = FilterMeta(lists = mapOf(l.id to FilterUpdater.nextMeta(ListMeta(), FilterUpdater.Fetch.Failed("Unable to resolve host"), null, l.url, now)))
            assertTrue(FilterUpdater.due(l, offline, store, FilterUpdater.Check.MISSING, now))
            // And a list never tried is missing.
            assertTrue(FilterUpdater.due(l, FilterMeta(), store, FilterUpdater.Check.MISSING, now))
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * A part whose name holds ".part" is a file like any other: the list names it, so it stays;
     * only the temporary files of a download (a name, ".part-" and the download's numbers) go
     * once an hour old, and a file nobody names any more goes at once.
     */
    @Test
    fun anIncludedFileWithPartInItsNameIsNotCleanedUp() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val b = "||ad.example^\n".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
            ex.close()
        }
        server.start()
        val tmp = Files.createTempDirectory("aduster-parts").toFile()
        try {
            val dir = File(tmp, "l.inc").apply { mkdirs() }
            val names = listOf("a.part.txt", "b.partial.txt")
            val raw = File(tmp, "l.txt").apply { writeText("! Title: l\n" + names.joinToString("") { "!#include $it\n" }) }
            val url = "http://127.0.0.1:${server.address.port}/l.txt"
            val first = FilterUpdater.fetchIncludes(raw, dir, url, emptyMap())
            assertEquals(names.toSet(), first.parts.keys)
            val old = System.currentTimeMillis() - 2 * 3_600_000L
            val oldTemp = File(dir, "a.part.txt.part-1-2-3").apply { writeText("half"); setLastModified(old) }
            val later = System.currentTimeMillis() + 2 * 3_600_000L
            // Written a moment before the check (the check's clock is [later]).
            val freshTemp = File(dir, "a.part.txt.part-4-5-6").apply { writeText("half"); setLastModified(later - 1_000L) }
            val unnamed = File(dir, "gone.txt").apply { writeText("x") }
            names.forEach { File(dir, it).setLastModified(old) }
            val second = FilterUpdater.fetchIncludes(raw, dir, url, first.parts, now = later)
            assertEquals(names.toSet(), second.parts.keys)
            for (n in names) assertTrue("$n kept", File(dir, n).exists())
            assertFalse("an old temporary file goes", oldTemp.exists())
            assertTrue("a young one is another download's", freshTemp.exists())
            assertFalse("a file the list no longer names goes", unnamed.exists())
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }

    /**
     * A compile waits for a running update like any other: both took only the store's lock, so a
     * compile job (asked at app open after an app update) ran in the middle of the update's
     * downloads and the update compiled again at its end.
     */
    @Test
    fun aCompileWaitsForARunningUpdate() {
        val tmp = Files.createTempDirectory("aduster-lock").toFile()
        try {
            val store = FilterStore(tmp)
            val inside = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread {
                FilterUpdater.updating.lock()
                try {
                    inside.countDown()
                    release.await(30, TimeUnit.SECONDS)
                } finally {
                    FilterUpdater.updating.unlock()
                }
            }
            holder.start()
            assertTrue(inside.await(30, TimeUnit.SECONDS))
            val entered = AtomicInteger()
            val compiler = Thread { FilterUpdater.exclusive(store) { entered.incrementAndGet() } }
            compiler.start()
            // The compile is queued behind the update's lock: it is waiting for it, and has not run.
            val give = System.nanoTime() + 20_000_000_000L
            while (!FilterUpdater.updating.hasQueuedThread(compiler) && System.nanoTime() < give) Thread.sleep(1)
            val waiting = FilterUpdater.updating.hasQueuedThread(compiler)
            release.countDown()
            assertTrue("the compile waits for the update's lock", waiting)
            compiler.join(30_000)
            holder.join(30_000)
            assertEquals(1, entered.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * `compile` and `compileWeb` themselves wait for a running update (they go through
     * [FilterUpdater.exclusive]): the work is not started, not even the settings read, until the
     * update has let go.
     */
    @Test
    fun theCompilesQueueBehindARunningUpdate() {
        val tmp = Files.createTempDirectory("aduster-compiles").toFile()
        try {
            val context = object : android.content.ContextWrapper(null) {
                override fun getFilesDir(): File = tmp
            }
            val compiles = listOf<Pair<String, (suspend () -> app.aduster.settings.Settings) -> Any?>>(
                "compile" to { read -> FilterUpdater.compile(context, read) },
                "compileWeb" to { read -> FilterUpdater.compileWeb(context, read) },
            )
            for ((name, run) in compiles) {
                val inside = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder = Thread {
                    FilterUpdater.updating.lock()
                    try {
                        inside.countDown()
                        release.await(30, TimeUnit.SECONDS)
                    } finally {
                        FilterUpdater.updating.unlock()
                    }
                }
                holder.start()
                assertTrue(inside.await(30, TimeUnit.SECONDS))
                val read = AtomicInteger()
                // Ends the work at its first step: nothing past the settings read is run.
                val compiler = Thread { runCatching { run { read.incrementAndGet(); throw IllegalStateException("stop") } } }
                compiler.start()
                val give = System.nanoTime() + 20_000_000_000L
                while (!FilterUpdater.updating.hasQueuedThread(compiler) && System.nanoTime() < give) Thread.sleep(1)
                val waiting = FilterUpdater.updating.hasQueuedThread(compiler)
                val readEarly = read.get()
                release.countDown()
                compiler.join(30_000)
                holder.join(30_000)
                assertTrue("$name waits for the update's lock", waiting)
                assertEquals("$name read the settings before the update let go", 0, readEarly)
                assertEquals("$name ran after the update", 1, read.get())
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * A list brought up to date by patches holds a download's place (the host's three, the
     * six in all) only while it waits for the network: applying a patch, its checksum and the
     * write are the phone's own work, and the places are for the server's answers.
     */
    @Test
    fun applyingPatchesHoldsNoDownloadPlace() {
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        val bodies = ConcurrentHashMap<String, String>()
        fun withSum(t: String) = t.replace("SUM", DiffUpdates.abpChecksum(t.replace("SUM", "x")))
        val v1 = withSum("[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p1-s-1799999990-60.patch\r\n! Title: T\r\n||a.example^\r\n||b.example^\r\n")
        val v2 = withSum("[Adblock Plus 2.0]\r\n! Checksum: SUM\r\n! Diff-Path: ../patches/p2-s-1800000000-60.patch\r\n! Title: T\r\n||a.example^\r\n||b.example^\r\n||c.example^\r\n")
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
        val tmp = Files.createTempDirectory("aduster-permit").toFile()
        try {
            val store = FilterStore(tmp)
            val l = FilterList("l", "L", "http://127.0.0.1:${server.address.port}/f/list.txt", true, Group.WEB, true, "")
            val now = 1_800_000_000_000L
            FilterUpdater.checkAll(store, listOf(l), FilterUpdater.Check.ALL, now)
            val prev = store.readMeta().lists["l"]!!
            hits.clear()
            val limits = FilterUpdater.Limits(total = 1, perHost = 1)
            val r = runBlocking { FilterUpdater.checkOne(store, l, prev, limits, now + 60_000) }
            assertTrue(r.fetch is FilterUpdater.Fetch.Updated)
            assertEquals(v2, File(store.raw("l").path).readText())
            val requests = hits.values.sumOf { it.get() }
            assertEquals("two patch requests, no full download", 2, requests)
            assertEquals("a place for each answer awaited, none for the work between", requests, limits.runs.get())
        } finally {
            server.stop(0)
            tmp.deleteRecursively()
        }
    }
}
