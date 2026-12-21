package app.aduster.filters

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.aduster.core.NativeCore
import app.aduster.settings.Settings
import app.aduster.settings.DeviceProfile
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Phases of a filter update or compile, in order. [BUILDING_PAGES] is omitted when page filtering cannot run. */
enum class UpdatePhase {
    WAITING_NETWORK,
    CHECKING,
    APPLYING_DNS,
    BUILDING_PAGES,
}

/** Downloads lists (conditional GET) and compiles the DNS table. Blocking; call off the main thread. */
object FilterUpdater {
    private const val MAX_BYTES = 64L * 1024 * 1024
    private const val RECHECK_MS = 60 * 60 * 1000L
    /** uBO lists pull in sibling files; nesting is limited the same way uBO limits it. */
    private const val MAX_INCLUDE_DEPTH = 3
    /**
     * Files one list pulls in at most, over every level (uBO's own lists use about 10): a list
     * naming thousands meant thousands of downloads, files and meta.json entries.
     */
    internal const val MAX_INCLUDES = 64
    /** What one list's parts may hold together on disk. */
    private const val MAX_INCLUDE_BYTES = 2 * MAX_BYTES
    private const val MAX_REDIRECTS = 5

    /**
     * Why a list may not be downloaded from [url] (null: it may). Checked for every address a
     * download goes to, each redirect's too. Tests serving lists from this computer replace it.
     */
    @Volatile
    internal var refuse: (URL) -> String? = { refusedTarget(it) }

    /**
     * Lists come over https from public addresses only: an added list's address, or a redirect,
     * must not reach this phone, its network or a private range (a router's or a printer's page).
     * A name is resolved and refused if any of its addresses is local, or is on a network this
     * phone is on (see [onThisPhonesNetwork]); one that does not resolve
     * is left to fail as a download. (The download resolves the name again: a name whose
     * answer changes in between is not caught here.)
     */
    internal fun refusedTarget(url: URL, lookup: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() }): String? {
        if (!url.protocol.equals("https", ignoreCase = true)) return "refused: not an https address"
        // Only hosts every reader takes the same way: Android's HTTP stack decodes a
        // percent-encoded host (`%31%32%37.0.0.1` is 127.0.0.1) and ends it at a backslash
        // (`127.0.0.1\@lists.example`), where `java.net.URL` sees another host.
        val authority = url.authority.orEmpty()
        if (authority.any { it == '\\' || it == '%' || it.code !in 0x21..0x7E }) return REFUSED_HOST
        val bracketed = url.host.startsWith("[")
        val host = url.host.removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return "refused: no host"
        if (!bracketed && !PLAIN_HOST.matches(host)) return REFUSED_HOST
        // Literals are read as they are, never looked up.
        val addrs = if (host.contains(':') || IPV4_LITERAL.matches(host)) {
            listOf(runCatching { java.net.InetAddress.getByName(host) }.getOrNull() ?: return "refused: not an address")
        } else {
            try {
                lookup(host)
            } catch (_: Exception) {
                return null
            }
        }
        return if (addrs.any(::isLocalAddress) || addrs.any(::onThisPhonesNetwork)) "refused: a local or private address" else null
    }

    /**
     * Whether [a] is on a network one of this phone's interfaces is on: a device of the home
     * network that has a global address (an IPv6 prefix from the provider, a public IPv4 range).
     * Prefixes shorter than a LAN's (IPv4 /8, IPv6 /32) name no network of devices.
     */
    private fun onThisPhonesNetwork(a: java.net.InetAddress): Boolean = ownNetworks().any { (own, prefix) ->
        val x = a.address
        val y = own.address
        x.size == y.size && prefix >= (if (x.size == 4) 8 else 32) && prefix <= x.size * 8 && sharesPrefix(x, y, prefix)
    }

    private fun sharesPrefix(x: ByteArray, y: ByteArray, bits: Int): Boolean {
        val whole = bits / 8
        for (i in 0 until whole) if (x[i] != y[i]) return false
        val rest = bits % 8
        if (rest == 0) return true
        val mask = (0xFF shl (8 - rest)) and 0xFF
        return (x[whole].toInt() and mask) == (y[whole].toInt() and mask)
    }

    /** One of this phone's network links: whether it is a LAN-type link, and its addresses with their prefix lengths. */
    internal class OwnLink(val lan: Boolean, val addresses: List<Pair<java.net.InetAddress, Int>>)

    /**
     * The networks to refuse as this phone's own: the addresses of its Wi-Fi and Ethernet links.
     * A mobile link is left out: no LAN is on it, and a modem that reports a public address with a
     * short or classful prefix would make every list host in that range refused for good.
     */
    internal fun lanAddresses(links: List<OwnLink>): List<Pair<java.net.InetAddress, Int>> = links.filter { it.lan }.flatMap { it.addresses }

    /** The context of the update that runs (for the connectivity service); null before the first. */
    @Volatile
    private var appContext: Context? = null

    /**
     * This phone's links, each marked as Wi-Fi or Ethernet or not (tests replace it). The VPN's own
     * link is no LAN link (its address is local anyway). Nothing is known without a context or when
     * the system will not say: then no network is named, as when the interfaces cannot be listed.
     */
    @Volatile
    internal var networkLinks: () -> List<OwnLink> = {
        val cm = appContext?.getSystemService(ConnectivityManager::class.java)
        runCatching {
            @Suppress("DEPRECATION")
            cm?.allNetworks.orEmpty().mapNotNull { n ->
                val caps = cm?.getNetworkCapabilities(n) ?: return@mapNotNull null
                val lan = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                OwnLink(lan, cm.getLinkProperties(n)?.linkAddresses.orEmpty().map { it.address to it.prefixLength })
            }
        }.getOrDefault(emptyList())
    }

    internal val ownLanNetworks: () -> List<Pair<java.net.InetAddress, Int>> = { lanAddresses(networkLinks()) }

    /** The networks this phone is on, with their prefix lengths (tests replace it). */
    @Volatile
    internal var ownNetworks: () -> List<Pair<java.net.InetAddress, Int>> = ownLanNetworks

    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val PLAIN_HOST = Regex("""^[A-Za-z0-9.-]+$""")
    private const val REFUSED_HOST = "refused: not a plain host name"

    /**
     * Failures the same download cannot get past by trying again soon: a refused address, a
     * list or its parts too large, a redirect loop. They are not "unreachable" ("Update now"
     * retried them for 30 minutes), and parts left out for them are not "missing" (downloaded
     * again at every app open); the hourly check still tries them. [reason] may name a part
     * first ("part.txt: ...").
     */
    internal fun permanentFailure(reason: String?): Boolean =
        reason != null && (ownRefusal(reason) || reason.endsWith(PARTS_TOO_LARGE) || reason.endsWith(LIST_TOO_LARGE) || reason.endsWith(TOO_MANY_REDIRECTS))

    /**
     * Aduster's own refusal ([refusedTarget]): its text begins with [REFUSED_PREFIX], after the
     * part's name when a part failed. A connection error that says "refused" somewhere is not it.
     */
    private fun ownRefusal(reason: String): Boolean = reason.startsWith(REFUSED_PREFIX) || reason.substringAfter(": ", "").startsWith(REFUSED_PREFIX)

    private const val REFUSED_PREFIX = "refused: "
    private const val LIST_TOO_LARGE = "list larger than 64 MiB"
    private const val TOO_MANY_REDIRECTS = "too many redirects"

    /**
     * This device, its network, private, shared and reserved ranges. Not 198.18.0.0/15: some
     * routers' proxies answer every name from it ("fake IP") and pass the connection on.
     */
    internal fun isLocalAddress(a: java.net.InetAddress): Boolean {
        val b = a.address
        fun local4(o: ByteArray, at: Int): Boolean {
            val x = o[at].toInt() and 0xFF
            val y = o[at + 1].toInt() and 0xFF
            return x == 0 || x == 10 || x == 127 || x >= 224 ||
                (x == 169 && y == 254) || (x == 172 && y in 16..31) || (x == 192 && y == 168) ||
                (x == 100 && y in 64..127) || (x == 192 && y == 0 && (o[at + 2].toInt() and 0xFF) == 0)
        }
        if (b.size == 4) return local4(b, 0)
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
        fun word(i: Int) = ((b[2 * i].toInt() and 0xFF) shl 8) or (b[2 * i + 1].toInt() and 0xFF)
        if (word(0) and 0xFE00 == 0xFC00) return true
        // IPv4 inside IPv6: mapped (::ffff:a.b.c.d), compatible (::a.b.c.d), NAT64's well-known
        // prefix (64:ff9b::/96) and a network's own NAT64 prefix in 64:ff9b:1::/48 (its /96 form):
        // judged by the IPv4 address they carry.
        if ((0 until 5).all { word(it) == 0 } && (word(5) == 0xFFFF || word(5) == 0)) return local4(b, 12)
        if (word(0) == 0x64 && word(1) == 0xFF9B) return (word(2) == 1 || (2 until 6).all { word(it) == 0 }) && local4(b, 12)
        return false
    }

    /**
     * Opens [url], following up to [MAX_REDIRECTS] redirects by hand: each address is checked by
     * [refuse] before it is asked ([setup] prepares every request alike). The answer's code is
     * read; a refused address throws.
     */
    private fun connect(url: String, setup: (HttpURLConnection) -> Unit): HttpURLConnection {
        var target = URL(url)
        repeat(MAX_REDIRECTS + 1) {
            refuse(target)?.let { throw IOException(it) }
            val conn = target.openConnection() as HttpURLConnection
            val next = try {
                conn.instanceFollowRedirects = false
                setup(conn)
                val code = conn.responseCode
                val to = if (code in REDIRECTS) conn.getHeaderField("Location") else null
                to?.let { URL(target, it) } ?: return conn
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
            conn.disconnect()
            target = next
        }
        throw IOException(TOO_MANY_REDIRECTS)
    }

    private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    /**
     * Bumped whenever the native page-filter compiler changes what it produces, so an app
     * update rebuilds the engine even when no list changed.
     */
    private const val WEB_FORMAT = 15
    /**
     * The DNS table's format (the matcher's `TABLE_VERSION`): stored with the table's signature,
     * so an app update that changes it rebuilds the table instead of loading one it cannot read.
     */
    private const val DNS_FORMAT = 1

    /**
     * [dnsCompiled]/[webCompiled]: which engines were rebuilt (and need reloading). [checked]:
     * the lists this update downloaded or asked about; [unchanged] also counts those it left.
     * [failed] names the lists that failed or were held back (they shrank); [unreachable] counts
     * those that failed.
     */
    data class Result(
        val downloaded: Int,
        val unchanged: Int,
        val failed: List<String>,
        val dnsCompiled: Boolean,
        val webCompiled: Boolean,
        val checked: Int = 0,
        val unreachable: Int = 0,
    ) {
        val compiled get() = dnsCompiled || webCompiled
    }

    /** [allow]: every rule of the list allows instead of blocks (Xiaomi profile Off). */
    private data class Source(val name: String, val file: File, val allow: Boolean = false)

    internal sealed interface Fetch {
        /** [patched]: brought up to date by the list's patches, not downloaded in full. */
        data class Updated(val etag: String?, val lastModified: String?, val bytes: Long, val scan: FileScan, val patched: Boolean = false) : Fetch
        /**
         * [scan]: the stored file read once, when its facts were not known yet (an older
         * meta.json). [patched]: the list's next patch is not out yet (the list was not asked).
         */
        data class NotModified(val scan: FileScan? = null, val patched: Boolean = false) : Fetch
        /** Downloaded in full, but identical to the stored copy (kept as it is). */
        data class Same(val etag: String?, val lastModified: String?, val scan: FileScan) : Fetch
        data class Failed(val reason: String) : Fetch
        /** Downloaded, but with under half the rules of the stored copy: held back once. */
        data class Shrunk(val reason: String, val held: Held) : Fetch
    }

    /** How much an update checks: lists not on disk yet, those not checked for an hour, or all. */
    enum class Check { MISSING, STALE, ALL }

    /**
     * At most 6 downloads at once and 3 per host (uBO's filters and its 10 parts come from one
     * host, as do the 13 AdGuard lists): 25 conditional checks take ~1 s this way instead of ~6 s
     * one at a time (measured from a PC, 2026-11-21).
     */
    internal class Limits(total: Int = 6, private val perHost: Int = 3) {
        private val all = Semaphore(total)
        private val hosts = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()

        /** How many times a permit was taken (tests count what holds one). */
        val runs = java.util.concurrent.atomic.AtomicInteger()

        suspend fun <T> run(url: String, block: () -> T): T {
            val host = runCatching { URL(url).host }.getOrDefault("")
            runs.incrementAndGet()
            return hosts.computeIfAbsent(host) { Semaphore(perHost) }.withPermit { all.withPermit { block() } }
        }
    }

    /** One list's check: what its download gave and its parts. */
    internal data class Checked(val list: FilterList, val fetch: Fetch, val inc: Includes?)

    /** A shrunk download held back: its size, its rule count and when the first was held. */
    internal data class Held(val bytes: Long = 0, val rules: Int = 0, val since: Long = 0)

    /** How long shrunk downloads are held back at most: a list really cut stays cut. */
    private const val HOLD_MAX_MS = 7 * 24 * 3600 * 1000L

    internal data class Includes(val parts: Map<String, PartMeta>, val changed: Boolean, val error: String?, val unreachable: Boolean = false)

    /**
     * First run: installs the bundled snapshot and compiles, so filtering works offline right
     * away. Called by :core at every protection start: when everything is in place it takes no
     * lock at all, and otherwise waits at most 2 s for it (null = the lock stayed busy; the
     * caller starts with what is on disk and asks for a compile job).
     */
    fun ensureInstalled(context: Context, settings: Settings): Boolean? {
        val store = FilterStore(context)
        val bundled = FilterCatalog.enabledDns(settings).filter { it.bundled }
        if (store.dnsTable.exists() && bundled.all { store.raw(it.id).exists() }) return false
        return store.tryLocked(2_000) {
            var copied = false
            for (l in bundled) {
                val f = store.raw(l.id)
                if (!f.exists()) {
                    copied = copyAsset(context, "filters/${l.id}.txt", f) || copied
                }
            }
            if (copied || !store.dnsTable.exists()) compileLocked(context, store, settings, force = true) else false
        }
    }

    /**
     * True if an enabled list has never been downloaded, or was downloaded from a URL the catalog
     * no longer uses (right after an app update changed the catalog).
     */
    fun missingLists(context: Context, settings: Settings): Boolean {
        val store = FilterStore(context)
        val meta = store.readMeta()
        val lists = FilterCatalog.enabledDns(settings) + if (webWanted(context, settings)) FilterCatalog.enabledWeb(settings) + FilterCatalog.exclusionLists else emptyList()
        return lists.any { isMissing(it, meta, store) }
    }

    /**
     * Not on disk (unless its last download failed in a way trying again soon cannot change, see
     * [permanentFailure]: a list over the size limit would be downloaded at every app open),
     * downloaded from a URL the catalog no longer uses, or without a part it pulls in with
     * `!#include` (its first download failed: the list is not whole). Aduster's own lists come
     * with the app (copied out when the page engine is compiled); a bundled list's first-run copy
     * (no URL in meta.json) counts as there.
     */
    private fun isMissing(l: FilterList, meta: FilterMeta, store: FilterStore): Boolean {
        if (l.asset != null) return false
        val m = meta.lists[l.id]
        val absent = !store.raw(l.id).exists() && !permanentFailure(m?.error)
        return absent || (m?.url.let { it != null && it != l.url }) || partMissing(l, meta, store)
    }

    /**
     * A part [l] pulls in, or a part of a part (as deep as [fetchParts] goes), that would be
     * downloaded (same host) but is not on disk.
     */
    private fun partMissing(l: FilterList, meta: FilterMeta, store: FilterStore): Boolean {
        val m = meta.lists[l.id] ?: return false
        // Parts left out for a reason another try soon cannot change wait for the hourly check.
        if (permanentFailure(m.error)) return false
        var level = m.scan?.includes.orEmpty()
        if (level.isEmpty()) return false
        val base = runCatching { URL(l.url) }.getOrNull() ?: return false
        val dir = store.includes(l.id)
        val seen = HashSet<String>()
        var parts = 0
        var depth = 0
        while (level.isNotEmpty() && depth < MAX_INCLUDE_DEPTH) {
            val next = mutableListOf<String>()
            for (name in level) {
                if (!seen.add(name) || runCatching { URL(base, name) }.getOrNull()?.host != base.host) continue
                // The parts past the limit are never downloaded (see [fetchParts]).
                if (++parts > MAX_INCLUDES) return false
                val file = File(dir, name)
                if (!file.exists()) return true
                // A part kept without its scan (a failed download of a part stored before) is read.
                next += (m.parts[name]?.scan ?: scanOf(file, null)).includes
            }
            level = next
            depth++
        }
        return false
    }

    /** Whether list [l] is downloaded by an update that checks [check]. */
    internal fun due(l: FilterList, meta: FilterMeta, store: FilterStore, check: Check, now: Long): Boolean {
        if (l.asset != null) return false
        val missing = isMissing(l, meta, store)
        val prev = meta.lists[l.id]?.takeIf { it.url == l.url }
        return when (check) {
            Check.MISSING -> missing
            Check.STALE -> missing || prev == null || prev.checkedAt > now || now - prev.checkedAt >= RECHECK_MS
            Check.ALL -> true
        }
    }

    /**
     * Checks the lists [check] calls for and rebuilds what changed. All due lists download in
     * parallel while [progress] counts only the lists the user sees; then the DNS table is
     * compiled and [onDns] told (`:core` loads it at once), followed by the page engine when page
     * filtering can run.
     */
    fun update(
        context: Context,
        readSettings: suspend () -> Settings,
        check: Check,
        onDns: (Boolean) -> Unit = {},
        progress: (FilterJobs.Progress) -> Unit = {},
    ): Result =
        // One update at a time (the periodic one and "Update now" may overlap): each reads what
        // meta.json knows of the files before it downloads and records it after, and two at once
        // would record each other's files with the wrong facts or remove each other's parts. The
        // second waits; it then finds the lists just checked.
        updating.withLock {
            appContext = context.applicationContext
            val store = FilterStore(context)
            updateStore(
                store = store,
                readSettings = readSettings,
                check = check,
                webWanted = { webWanted(context, it) },
                compileDns = { compileLocked(context, store, it, force = false) },
                compileWeb = { compileWebLocked(context, store, it, force = false) },
                onDns = onDns,
                onExclusionsChanged = { app.aduster.vpn.AdusterVpnService.notifySettingsChanged(context) },
                progress = progress,
            )
        }

    internal val updating = java.util.concurrent.locks.ReentrantLock()

    internal fun updateStore(
        store: FilterStore,
        readSettings: suspend () -> Settings,
        check: Check,
        webWanted: (Settings) -> Boolean,
        compileDns: (Settings) -> Boolean,
        compileWeb: (Settings) -> Boolean,
        dnsListsOf: (Settings) -> List<FilterList> = { FilterCatalog.enabledDns(it) },
        webListsOf: (Settings) -> List<FilterList> = { FilterCatalog.enabledWeb(it) + FilterCatalog.exclusionLists },
        onDns: (Boolean) -> Unit = {},
        onExclusionsChanged: () -> Unit = {},
        progress: (FilterJobs.Progress) -> Unit = {},
    ): Result {
        // Read current settings under the lock so a custom list added while waiting is not removed.
        val initial = store.locked {
            runBlocking { readSettings() }.also { cleanup(store, it) }
        }
        val web = webWanted(initial)
        val dnsLists = dnsListsOf(initial)
        val webLists = if (web) webListsOf(initial) else emptyList()
        val now = System.currentTimeMillis()
        val t0 = android.os.SystemClock.elapsedRealtime()
        val meta = store.readMeta()
        val dueDns = dnsLists.filter { due(it, meta, store, check, now) }
        val dueWeb = webLists.filter { due(it, meta, store, check, now) }
        val total = dueDns.size + dueWeb.size
        val visibleTotal = (dueDns + dueWeb).count(::isVisible)
        var visibleDone = 0
        val visibleFailed = mutableListOf<String>()
        var lastDone = t0
        // Lists of every kind checked so far, and whether the DNS rules are being built: the last
        // list in during that build turns the strip to "Applying DNS rules" (under [shown]).
        var allDone = 0
        var dnsBuilding = false
        val shown = Any()
        val limits = Limits()
        var dnsCompiled = false
        var webCompiled = false
        var dnsMs = 0L
        var dnsReady = 0L
        var webMs = 0L
        if (total > 0) progress(FilterJobs.Progress(UpdatePhase.CHECKING, 0, visibleTotal, withPages = web))
        val checked = runBlocking(Dispatchers.IO) {
            fun start(lists: List<FilterList>) = lists.map { l ->
                async {
                    checkOne(store, l, meta.lists[l.id], limits, now).also {
                        synchronized(shown) {
                            lastDone = android.os.SystemClock.elapsedRealtime()
                            allDone++
                            if (isVisible(l)) {
                                visibleDone++
                                if (it.fetch is Fetch.Failed || it.fetch is Fetch.Shrunk || it.inc?.error != null) visibleFailed += l.name
                                progress(FilterJobs.Progress(UpdatePhase.CHECKING, visibleDone, visibleTotal, withPages = web, failed = visibleFailed.toList()))
                            }
                            if (allDone == total && dnsBuilding) {
                                progress(FilterJobs.Progress(UpdatePhase.APPLYING_DNS, visibleDone, visibleTotal, withPages = web, failed = visibleFailed.toList()))
                            }
                        }
                    }
                }
            }
            val dnsJobs = start(dueDns)
            val webJobs = start(dueWeb)
            val dnsChecked = dnsJobs.awaitAll()
            // The DNS table is compiled while page lists may still be downloading; the strip says
            // "Applying DNS rules" only once nothing is left to check (now, or when the last list
            // comes in during the build), so its count stays true.
            synchronized(shown) {
                dnsBuilding = true
                if (allDone == total) {
                    progress(FilterJobs.Progress(UpdatePhase.APPLYING_DNS, visibleDone, visibleTotal, withPages = web, failed = visibleFailed.toList()))
                }
            }
            // Signatures (size + mtime of every input) decide what needs rebuilding: an updated
            // DNS list does not recompile the page engine unless it changes what the engine
            // relies on, and vice versa. Re-read settings under the lock so changes saved while
            // downloading (lists switched, DNS settings) are never reverted.
            store.locked {
                record(store, dnsChecked, now)
                val current = runBlocking { readSettings() }
                val t = android.os.SystemClock.elapsedRealtime()
                dnsCompiled = compileDns(current)
                dnsMs = android.os.SystemClock.elapsedRealtime() - t
            }
            synchronized(shown) { dnsBuilding = false }
            dnsReady = android.os.SystemClock.elapsedRealtime() - t0
            onDns(dnsCompiled)
            val webChecked = webJobs.awaitAll()
            val failedNow = synchronized(shown) { visibleFailed.toList() }
            // The page engine goes second: it leaves hosts the DNS table already blocks to it.
            // Re-read settings under the lock so a page rule saved and compiled while downloads
            // ran is kept instead of reverted by an older snapshot.
            store.locked {
                record(store, webChecked, now)
                val current = runBlocking { readSettings() }
                val buildWeb = webWanted(current)
                if (buildWeb) {
                    progress(FilterJobs.Progress(UpdatePhase.BUILDING_PAGES, visibleDone, visibleTotal, withPages = true, failed = failedNow))
                    val t = android.os.SystemClock.elapsedRealtime()
                    webCompiled = compileWeb(current)
                    webMs = android.os.SystemClock.elapsedRealtime() - t
                }
                store.writeMeta(store.readMeta().copy(lastRun = now))
            }
            dnsChecked + webChecked
        }
        // A list counts as failed when one of its `!#include` parts did too (it misses that part's
        // rules), and as unreachable when that part could not be downloaded: "Update now" retries.
        val failedChecked = checked.filter { it.fetch is Fetch.Failed || it.fetch is Fetch.Shrunk || it.inc?.error != null }
        val failed = failedChecked.map { it.list.name }
        val changedIds = checked.filter { it.fetch !is Fetch.Failed && it.fetch !is Fetch.Shrunk && (it.fetch is Fetch.Updated || it.inc?.changed == true) }.map { it.list.id }
        val failedUnchanged = failedChecked.count { it.list.id !in changedIds }
        // A changed never-decrypt list reaches the proxy through a settings reload (:core reads
        // the files when it builds the proxy config).
        if (FilterCatalog.exclusionLists.any { it.id in changedIds }) {
            onExclusionsChanged()
        }
        val all = dnsLists.size + webLists.size
        android.util.Log.i(
            "Aduster",
            "update: $all lists, ${changedIds.size} changed $changedIds, ${failed.size} failed in ${lastDone - t0} ms ($total checked); " +
                "DNS ${if (dnsCompiled) "compiled" else "unchanged"} $dnsMs ms, ready at $dnsReady ms, web ${if (webCompiled) "compiled" else "unchanged"} $webMs ms",
        )
        return Result(changedIds.size, all - changedIds.size - failedUnchanged, failed, dnsCompiled, webCompiled, checked = total, unreachable = checked.count { (it.fetch as? Fetch.Failed)?.let { f -> !permanentFailure(f.reason) } == true || it.inc?.unreachable == true })
    }

    /** Downloads list [l] and its parts ([prev]: what its last check stored). */
    internal suspend fun checkOne(store: FilterStore, l: FilterList, prev: ListMeta?, limits: Limits, now: Long): Checked {
        val raw = store.raw(l.id)
        // Validators only count for the URL they came from; what is known of the stored file
        // holds whatever URL it came from.
        val same = prev?.takeIf { it.url == l.url }
        // A list that names its patches is brought up to date by them; a full download when
        // that does not work out, and every few days anyway. Each answer awaited holds a place
        // (see [Limits]); applying a patch does not.
        val r = (if (same != null && raw.exists()) patched(limits, l.url, raw, same, now) else null)
            ?: limits.run(l.url) {
                fetch(l.url, raw, same?.etag, same?.lastModified, prev?.scan, same?.let { Held(it.heldBack, it.heldRules, it.heldSince) } ?: Held(), now)
            }
        val inc = if (r !is Fetch.Failed && r !is Fetch.Shrunk && raw.exists()) {
            val names = when (r) {
                is Fetch.Updated -> r.scan.includes
                is Fetch.Same -> r.scan.includes
                is Fetch.NotModified -> (r.scan ?: scanOf(raw, prev?.scan)).includes
                else -> emptyList()
            }
            fetchParts(names, store.includes(l.id), l.url, same?.parts.orEmpty(), limits, now)
        } else {
            null
        }
        return Checked(l, r, inc)
    }

    /** Writes what [checked] found into meta.json: one read and one write (under the lock). */
    internal fun record(store: FilterStore, checked: List<Checked>, now: Long) {
        if (checked.isEmpty()) return
        val meta = store.readMeta()
        val lists = meta.lists.toMutableMap()
        for (c in checked) lists[c.list.id] = nextMeta(lists[c.list.id] ?: ListMeta(), c.fetch, c.inc, c.list.url, now)
        store.writeMeta(meta.copy(lists = lists))
    }

    /** The lists [check] calls for, downloaded as [update] does (no compile): for tests. */
    internal fun checkAll(store: FilterStore, lists: List<FilterList>, check: Check, now: Long = System.currentTimeMillis()): List<Checked> {
        val meta = store.readMeta()
        val limits = Limits()
        val checked = runBlocking(Dispatchers.IO) { lists.filter { due(it, meta, store, check, now) }.map { l -> async { checkOne(store, l, meta.lists[l.id], limits, now) } }.awaitAll() }
        store.locked { record(store, checked, now) }
        return checked
    }

    /** How many of the lists [ids] have a failed download (their rows say why). */
    internal fun failedOf(meta: FilterMeta, ids: List<String>): Int = ids.count { meta.lists[it]?.error != null }

    /** Whether [l] is a downloaded list with a row of its own on Filters (not built-in, companion or never-decrypt). */
    internal fun isVisible(l: FilterList): Boolean = l.asset == null && !l.neverDecrypt && l.adguardTrustedOf == null

    /**
     * The lists in use that an update downloads ([web]: page filtering runs) and that have a row
     * on Filters, which says why one failed: not the app's own lists (they come with it), the
     * never-decrypt lists or the lists that ride along with another.
     */
    fun downloaded(settings: Settings, web: Boolean, device: Device = Device.current()): List<String> {
        val rows = FilterCatalog.all(settings).map { it.id }.toSet()
        return (FilterCatalog.enabledDns(settings, device) + if (web) FilterCatalog.enabledWeb(settings, device) else emptyList())
            .filter { isVisible(it) && it.id in rows }.map { it.id }
    }

    /** A list's metadata after one download ([r]) of it and its parts ([inc]) from [url]. */
    internal fun nextMeta(old: ListMeta, r: Fetch, inc: Includes?, url: String, now: Long): ListMeta {
        val changed = r is Fetch.Updated || inc?.changed == true
        val m = when (r) {
            is Fetch.Updated -> old.copy(etag = r.etag, lastModified = r.lastModified, bytes = r.bytes, scan = r.scan)
            is Fetch.Same -> old.copy(etag = r.etag, lastModified = r.lastModified, scan = r.scan)
            is Fetch.NotModified -> if (r.scan != null) old.copy(scan = r.scan) else old
            is Fetch.Failed -> old
            is Fetch.Shrunk -> old
        }
        return m.copy(
            url = if (r is Fetch.Failed || r is Fetch.Shrunk) m.url else url,
            parts = inc?.parts ?: m.parts,
            checkedAt = now,
            updatedAt = if (changed) now else m.updatedAt,
            error = (r as? Fetch.Failed)?.reason ?: (r as? Fetch.Shrunk)?.reason ?: inc?.error,
            // A failed download says nothing about the list: a hold-back goes on as it was (its
            // 7 days do not start over), as a part's does.
            heldBack = (r as? Fetch.Shrunk)?.held?.bytes ?: if (r is Fetch.Failed) old.heldBack else 0,
            heldRules = (r as? Fetch.Shrunk)?.held?.rules ?: if (r is Fetch.Failed) old.heldRules else 0,
            heldSince = (r as? Fetch.Shrunk)?.held?.since ?: if (r is Fetch.Failed) old.heldSince else 0,
            // A full answer from the list's own address (a download, the same bytes, or "not modified").
            fullAt = when (r) {
                is Fetch.Updated -> if (r.patched) old.fullAt else now
                is Fetch.NotModified -> if (r.patched) old.fullAt else now
                is Fetch.Same -> now
                else -> old.fullAt
            },
        )
    }

    /**
     * Browser lists are fetched and compiled only when page filtering can run: switched on and
     * the certificate trusted. The first trust triggers a compile (the UI's
     * certificate check and :core's trust-store receiver send SETTINGS_CHANGED / a compile).
     */
    fun webWanted(context: Context, settings: Settings): Boolean =
        settings.httpsFiltering && app.aduster.https.CaManager.isInstalled(context)

    /** The app version whose job last checked the engines (see [needsCheck]). */
    fun noteAppVersion(context: Context) {
        val store = FilterStore(context)
        val v = appVersion(context)
        store.locked { store.readMeta().let { if (it.appVersion != v) store.writeMeta(it.copy(appVersion = v)) } }
    }

    /**
     * Whether an app start must schedule a compile job: after an app update (a new compiler, new
     * bundled lists), when no table exists, or when the user's page-engine pair on disk does not
     * match what [FilterMeta.webUserFiles] recorded; everything else that changes the engines
     * schedules its own job, so an ordinary app open starts none.
     */
    fun needsCheck(context: Context): Boolean = needsCheck(FilterStore(context), appVersion(context))

    internal fun needsCheck(store: FilterStore, appVersion: Long): Boolean {
        if (!store.dnsTable.exists()) return true
        val meta = store.readMeta()
        return meta.appVersion != appVersion || userPairMismatch(store, meta)
    }

    private fun fileSig(f: File) = "${f.length()}:${f.lastModified()}"

    private fun userFilesSig(store: FilterStore) = "${fileSig(store.webUserTable)}|${fileSig(store.webUserExtra)}"

    /**
     * True when `web-user.dat` / `web-user.extra` on disk do not match [FilterMeta.webUserFiles]
     * (e.g. a kill between the two renames), so the next compile rebuilds the user pair.
     */
    internal fun userPairMismatch(store: FilterStore, meta: FilterMeta): Boolean {
        val hasDat = store.webUserTable.exists()
        val hasExtra = store.webUserExtra.exists()
        if (meta.webUserFiles.isEmpty()) return hasDat || hasExtra
        return !hasDat || !hasExtra || userFilesSig(store) != meta.webUserFiles
    }

    private fun appVersion(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

    /** Recompiles only if the set of sources or their contents changed (or [force]). */
    fun compile(context: Context, readSettings: suspend () -> Settings, force: Boolean = false): Boolean {
        val store = FilterStore(context)
        // A compile job also clears what a cut-short write left (an update does it in cleanup).
        return exclusive(store) {
            store.removeLeftovers()
            compileLocked(context, store, runBlocking { readSettings() }, force)
        }
    }

    fun compileWeb(context: Context, readSettings: suspend () -> Settings, force: Boolean = false): Boolean {
        val store = FilterStore(context)
        return exclusive(store) {
            store.removeLeftovers()
            val settings = runBlocking { readSettings() }
            webWanted(context, settings) && compileWebLocked(context, store, settings, force)
        }
    }

    /**
     * [block] with no update running and under the store's lock (see [FilterStore.locked]): a
     * compile waits for an update, which compiles what it downloaded itself, instead of running
     * in the middle of its downloads. The same order as [update] takes them.
     */
    internal fun <T> exclusive(store: FilterStore, block: () -> T): T = updating.withLock { store.locked(block) }

    /**
     * Removes files and metadata of lists that are no longer in the catalog or custom lists, and
     * downloads left half-done by a crash. A download in progress (another update running at the
     * same time: the periodic one and "Update now") has its own temporary file and is left alone.
     */
    private fun cleanup(store: FilterStore, settings: Settings) {
        store.removeLeftovers()
        val known = FilterCatalog.stored(settings).map { it.id }.toSet()
        val now = System.currentTimeMillis()
        store.rawDir.listFiles()?.forEach { f ->
            if (f.name.contains(".part")) {
                if (now - f.lastModified() > RECHECK_MS) f.deleteRecursively()
                return@forEach
            }
            val id = f.name.removeSuffix(".txt").removeSuffix(".inc")
            if (id !in known) f.deleteRecursively()
        }
        val meta = store.readMeta()
        val kept = meta.lists.filterKeys { it in known }
        if (kept.size != meta.lists.size) store.writeMeta(meta.copy(lists = kept))
    }

    /**
     * Downloads the files the list stored in [raw] (from [listUrl]) pulls in with `!#include`
     * (same host, relative, nested up to 3) into [dir]. A part that shrank is held back once like
     * a whole list.
     */
    internal fun fetchIncludes(raw: File, dir: File, listUrl: String, prev: Map<String, PartMeta>, now: Long = System.currentTimeMillis()): Includes =
        runBlocking(Dispatchers.IO) { fetchParts(scanFile(raw).includes, dir, listUrl, prev, Limits(), now) }

    /**
     * [fetchIncludes] for the parts [names] a list names; each level's parts download at once.
     * [MAX_INCLUDES] parts at most over every level, and [includeBytes] for all of them together
     * (what a part downloads counts as it streams, a part kept unchanged by its size).
     */
    internal suspend fun fetchParts(names: List<String>, dir: File, listUrl: String, prev: Map<String, PartMeta>, limits: Limits, now: Long, includeBytes: Long = MAX_INCLUDE_BYTES): Includes = coroutineScope {
        val base = URL(listUrl)
        val parts = linkedMapOf<String, PartMeta>()
        var changed = false
        val updated = HashSet<String>()
        var error: String? = null
        var unreachable = false
        var level = names
        var depth = 0
        // Every part asked for once (one that failed too), and the bytes left for them.
        val asked = HashSet<String>()
        val left = java.util.concurrent.atomic.AtomicLong(includeBytes)
        while (level.isNotEmpty() && depth < MAX_INCLUDE_DEPTH) {
            val named = level.distinct().filter { it !in asked }.mapNotNull { name -> URL(base, name).takeIf { it.host == base.host }?.let { name to it } }
            val todo = named.take(MAX_INCLUDES - asked.size)
            if (todo.size < named.size) error = "more than $MAX_INCLUDES included files; the rest were left out"
            todo.forEach { asked += it.first }
            if (todo.isNotEmpty()) dir.mkdirs()
            val results = todo.map { (name, url) ->
                async {
                    val file = File(dir, name)
                    // A stored part without metadata (a catalog URL change, an unreadable meta.json)
                    // is still the good copy: a failed download keeps it.
                    val p = prev[name]?.takeIf { file.exists() } ?: if (file.exists()) PartMeta() else null
                    // Once over budget, keep already-stored deeper parts for keepWithin to decide
                    // (new parts drop first) instead of aborting the walk and deleting them.
                    if (left.get() < 0) {
                        val r = if (p != null) {
                            left.addAndGet(-file.length())
                            Fetch.NotModified(null)
                        } else {
                            Fetch.Failed(PARTS_TOO_LARGE)
                        }
                        return@async Triple(name, p, r)
                    }
                    val r = limits.run(url.toString()) { fetch(url.toString(), file, p?.etag, p?.lastModified, p?.scan, p?.let { Held(it.heldBack, it.heldRules, it.heldSince) } ?: Held(), now, left) }
                    // A part kept as it is still takes its room.
                    if (r is Fetch.NotModified) left.addAndGet(-file.length())
                    Triple(name, p, r)
                }
            }.awaitAll()
            val next = mutableListOf<String>()
            for ((name, p, r) in results) {
                when (r) {
                    is Fetch.Updated -> {
                        updated += name
                        parts[name] = PartMeta(r.etag, r.lastModified, scan = r.scan)
                    }
                    is Fetch.NotModified -> parts[name] = (p ?: PartMeta()).let { if (r.scan != null) it.copy(scan = r.scan) else it }
                    is Fetch.Same -> parts[name] = PartMeta(r.etag, r.lastModified, scan = r.scan)
                    is Fetch.Shrunk -> {
                        error = "$name: ${r.reason}"
                        if (p != null) parts[name] = p.copy(heldBack = r.held.bytes, heldRules = r.held.rules, heldSince = r.held.since)
                    }
                    is Fetch.Failed -> {
                        error = "$name: ${r.reason}"
                        // Trying again soon cannot help these (see [permanentFailure]).
                        if (!permanentFailure(r.reason)) unreachable = true
                        if (p != null) parts[name] = p
                    }
                }
                // A stored copy kept by a failed or held-back check takes its room too.
                if ((r is Fetch.Failed || r is Fetch.Shrunk) && name in parts) left.addAndGet(-File(dir, name).length())
                val file = File(dir, name)
                if (file.exists()) next += scanOf(file, parts[name]?.scan).includes
            }
            level = next
            depth++
        }
        if (left.get() < 0) error = PARTS_TOO_LARGE
        // What stays on disk holds the limit, kept copies counted: the parts new in this check go
        // first, then the last ones (two kept parts and a new one stayed at 1.5 times the limit,
        // and the compiler read only part of them).
        if (keepWithin(parts, prev.keys, dir, includeBytes)) error = PARTS_TOO_LARGE
        // Changed: a part kept is new on disk, or the parts are others (a new part dropped again
        // by the limit leaves the disk as it was).
        if (updated.any { it in parts }) changed = true
        // Files the list no longer includes (a download of a concurrent update is left alone).
        dir.listFiles()?.forEach {
            if (it.name in parts) return@forEach
            if (!isDownloadTemp(it.name) || now - it.lastModified() > RECHECK_MS) it.delete()
        }
        if (parts.keys != prev.keys) changed = true
        Includes(parts, changed, error, unreachable)
    }

    /**
     * Takes parts out of [parts] until their files in [dir] hold [limit] together: those not in
     * [before] (new in this check) first, then from the last; true when any went (their files go
     * with the clean-up of parts no longer listed).
     */
    private fun keepWithin(parts: MutableMap<String, PartMeta>, before: Set<String>, dir: File, limit: Long): Boolean {
        var total = parts.keys.sumOf { File(dir, it).length() }
        if (total <= limit) return false
        val order = parts.keys.filter { it !in before }.asReversed() + parts.keys.filter { it in before }.asReversed()
        for (name in order) {
            if (total <= limit) break
            total -= File(dir, name).length()
            parts.remove(name)
        }
        return true
    }

    /** A download's temporary file: the file's name, ".part-" and the download's numbers (see [fetch]). */
    private fun isDownloadTemp(name: String) = TEMP_NAME.containsMatchIn(name)

    private val TEMP_NAME = Regex("""\.part-\d+-\d+-\d+$""")

    /** [stored] if it still describes [f] (same size), else [f] read once. */
    private fun scanOf(f: File, stored: FileScan?): FileScan = stored?.takeIf { it.describes(f) } ?: scanFile(f)

    /** Reads a stored file once for its [FileScan] (a file stored before these facts were kept). */
    internal fun scanFile(f: File): FileScan {
        val s = ListScanner()
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                s.feed(buf, n)
            }
        }
        return s.finish().copy(mtime = f.lastModified())
    }

    /** Builds the browsers' page-filtering engine from the enabled web lists. */
    private fun compileWebLocked(context: Context, store: FilterStore, settings: Settings, force: Boolean): Boolean {
        // Aduster's own lists: the app's copy (rewritten only when it differs, so its size and
        // mtime, part of the signature, change only with an app update that changed it).
        FilterCatalog.enabledWeb(settings).forEach { l ->
            val asset = l.asset ?: return@forEach
            syncAsset(context, asset, store.raw(l.id))
            val m = store.readMeta()
            if (m.lists[l.id] == null) store.writeMeta(m.copy(lists = m.lists + (l.id to ListMeta(url = l.url))))
        }
        val lists = FilterCatalog.enabledWeb(settings).filter { store.raw(it.id).exists() }
        return compileWebFiles(store, lists, UserRules.webPart(settings.userRules), force)
    }

    /** The page compiler, as [compileWebFiles] calls it (a stand-in in tests). */
    internal interface WebNative {
        fun compile(spec: String, out: String, dns: String): String
        fun digest(dat: String, dns: String): String
    }

    private object NativeWeb : WebNative {
        override fun compile(spec: String, out: String, dns: String): String = NativeCore.nativeCompileWeb(spec, out, dns)
        override fun digest(dat: String, dns: String): String = NativeCore.nativeWebDnsDigest(dat, dns)
    }

    private fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun dnsSourceSetKey(compiledSignature: String): String =
        compiledSignature
            .substringBeforeLast("|format=", "")
            .split('|')
            .filter { it.isNotEmpty() }
            .joinToString(",") { part ->
                val name = part.substringBefore(':')
                if (part.endsWith(":allow")) "$name:allow" else name
            }

    /**
     * Builds the page engine from the stored [lists] and the user's page rules [userWeb], unless
     * nothing it is built from changed (or [force]). The lists and the user's rules compile into
     * separate pairs so a rule change rebuilds only the user's rules. Under the store's lock.
     */
    internal fun compileWebFiles(store: FilterStore, lists: List<FilterList>, userWeb: String, force: Boolean, native: WebNative = NativeWeb): Boolean {
        var meta = store.readMeta()
        var metaDirty = false
        // The user's own element-hiding and URL rules compile into a separate small pair beside
        // the lists' engine, so editing a rule does not rebuild every list.
        val userFile = File(store.dir, "user-web.txt")
        if (userWeb.isEmpty()) userFile.delete() else if (!userFile.exists() || userFile.readText() != userWeb) userFile.writeText(userWeb)
        // Every browser list off and no browser rules of the user: the old engines must go too, or
        // lists switched off would keep filtering. :core then runs the proxy without
        // a page engine.
        if (lists.isEmpty() && userWeb.isEmpty()) {
            val files = listOf(store.webTable, store.webExtra, store.webCount, store.webUserTable, store.webUserExtra, store.webUserCount)
            val existed = files.any { it.exists() }
            files.forEach { it.delete() }
            // Clear stale metadata (including a prior compile error after reverting a failed
            // change) even when no engine files exist on disk yet.
            if (existed || meta.webSignature.isNotEmpty() || meta.webRules != 0 ||
                meta.webDigestKey.isNotEmpty() || meta.webDigest.isNotEmpty() ||
                meta.webUserSignature.isNotEmpty() || meta.webUserRules != 0 ||
                meta.webUserDependsDns || meta.webUserFiles.isNotEmpty() || meta.webError != null
            ) {
                store.writeMeta(
                    meta.copy(
                        webSignature = "", webRules = 0, webDigestKey = "", webDigest = "",
                        webUserSignature = "", webUserRules = 0, webUserDependsDns = false, webUserFiles = "",
                        webError = null,
                    ),
                )
            }
            return existed
        }
        val dns = if (store.dnsTable.exists()) store.dnsTable.path else ""
        val dnsSet = dnsSourceSetKey(meta.compiledSignature)
        val base = lists.joinToString("|") { l ->
            val inc = store.includes(l.id).listFiles()?.sortedBy { it.name }?.joinToString(",") { "${it.name}:${fileSig(it)}" }.orEmpty()
            "${l.id}:${fileSig(store.raw(l.id))}[$inc]"
        } + (if (dnsSet.isNotEmpty()) "|dnsSet=$dnsSet" else "") + "|format=$WEB_FORMAT"
        // Of the DNS table, the lists' engine only depends on which hosts named by page-list
        // exceptions it blocks (native side): other DNS list updates leave the engine, and with it
        // every cached page's revalidation marker, alone. Working that out takes ~2 s of CPU on a
        // test phone, so it is done only when it decides something: the page lists are unchanged
        // and the DNS table (or the engine's side table) is not the one it was worked out for.
        // A compile hands back the digest of what it built.
        // The engine file too: one replaced without its side table (a compile cut short between
        // its renames) is asked about again, and the engine says the pair does not match.
        fun digestKey() = "${fileSig(store.webTable)}|${fileSig(store.webExtra)}|${fileSig(store.dnsTable)}"
        var listsCompiled = false
        var listsError: String? = null
        var listRules = (meta.webRules - meta.webUserRules).coerceAtLeast(0)
        val listsUpToDate = if (!force && store.webTable.exists() && meta.webSignature.substringBeforeLast("|dns=", "") == base) {
            val key = digestKey()
            val digest = if (key == meta.webDigestKey && meta.webDigest.isNotEmpty()) meta.webDigest else native.digest(store.webTable.path, dns)
            if (meta.webSignature == "$base|dns=$digest") {
                if (meta.webDigestKey != key) {
                    meta = meta.copy(webDigestKey = key, webDigest = digest)
                    metaDirty = true
                }
                true
            } else {
                false
            }
        } else {
            false
        }
        if (!listsUpToDate) {
            // When lists are empty but the user has page rules, an empty lists' engine keeps
            // web.dat as the single presence check for :core and preserves pair mismatch checks.
            val spec = buildJsonArray {
                lists.forEach { l ->
                    add(buildJsonObject {
                        put("name", l.id)
                        put("path", store.raw(l.id).path)
                        put("trusted", l.trusted)
                        put("drop_image_hosts", l.dropImageHosts)
                        // Only its trusted scriptlets, in uBO syntax.
                        if (l.adguardTrustedOf != null) put("adguard_trusted", true)
                        // Its element exceptions exempt elements.
                        if (l.unblock) put("unblock", true)
                        val inc = store.includes(l.id)
                        if (inc.isDirectory) put("includes", inc.path)
                    })
                }
            }
            val out = Json.parseToJsonElement(native.compile(spec.toString(), store.webTable.path, dns)).jsonObject
            val expectedIds = lists.map { it.id }.toSet()
            val returnedIds = (out["lists"] as? JsonArray)?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.toSet().orEmpty()
            val missingIds = expectedIds - returnedIds
            if (out["ok"]?.jsonPrimitive?.content != "true" || missingIds.isNotEmpty()) {
                listsError = if (out["ok"]?.jsonPrimitive?.content != "true") {
                    out["error"]?.jsonPrimitive?.content ?: "compile failed"
                } else {
                    "missing lists in compile output: ${missingIds.sorted().joinToString(", ")}"
                }
                // Never pair a user pair with a missing, mismatched or older-format lists' engine;
                // only continue updating the user pair when a valid current-format lists' engine
                // is already on disk.
                val hasValidListsEngine = !force &&
                    store.webTable.exists() &&
                    store.webExtra.exists() &&
                    meta.webSignature.substringBeforeLast("|dns=", "").endsWith("|format=$WEB_FORMAT") &&
                    meta.webDigestKey.substringBeforeLast('|', "") == "${fileSig(store.webTable)}|${fileSig(store.webExtra)}"
                if (!hasValidListsEngine) {
                    store.writeMeta(meta.copy(webError = listsError))
                    return false
                }
            } else {
                val updated = meta.lists.toMutableMap()
                (out["lists"] as? JsonArray)?.forEach { e ->
                    val o = e.jsonObject
                    val id = o["name"]?.jsonPrimitive?.content ?: return@forEach
                    val m = updated[id] ?: return@forEach
                    updated[id] = m.copy(rules = o["rules"]?.jsonPrimitive?.int ?: m.rules, dnsCovered = o["dns"]?.jsonPrimitive?.int ?: 0)
                }
                // The digest of what the compile built against (an engine without it: worked out here).
                val newDigest = out["dns_digest"]?.jsonPrimitive?.content ?: native.digest(store.webTable.path, dns)
                listRules = out["rules"]?.jsonPrimitive?.int ?: 0
                meta = meta.copy(
                    lists = updated,
                    webCompiledAt = System.currentTimeMillis(),
                    webRules = listRules + meta.webUserRules,
                    webSignature = "$base|dns=$newDigest",
                    webError = null,
                    webDigestKey = digestKey(),
                    webDigest = newDigest,
                )
                metaDirty = true
                listsCompiled = true
            }
        }

        var userChanged = false
        if (userWeb.isEmpty()) {
            val userFiles = listOf(store.webUserTable, store.webUserExtra, store.webUserCount)
            val existed = userFiles.any { it.exists() }
            userFiles.forEach { it.delete() }
            if (existed || meta.webUserSignature.isNotEmpty() || meta.webUserRules != 0 || meta.webUserDependsDns || meta.webUserFiles.isNotEmpty() || meta.webError != listsError) {
                meta = meta.copy(
                    webRules = listRules,
                    webUserRules = 0,
                    webUserSignature = "",
                    webUserDependsDns = false,
                    webUserFiles = "",
                    webError = listsError,
                )
                metaDirty = true
                userChanged = existed
            }
        } else {
            val userBase = "user=${sha256(userWeb)}|format=$WEB_FORMAT"
            fun userSig(dependsDns: Boolean) = if (dependsDns) "$userBase|dns=${fileSig(store.dnsTable)}" else userBase
            val userUpToDate = !force &&
                store.webUserTable.exists() &&
                store.webUserExtra.exists() &&
                meta.webUserSignature == userSig(meta.webUserDependsDns) &&
                meta.webUserFiles == userFilesSig(store)
            if (!userUpToDate) {
                val userSpec = buildJsonArray {
                    add(buildJsonObject {
                        put("name", "user")
                        put("path", userFile.path)
                        put("user", true)
                    })
                }
                val out = Json.parseToJsonElement(native.compile(userSpec.toString(), store.webUserTable.path, dns)).jsonObject
                val returnedUserIds = (out["lists"] as? JsonArray)?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.toSet().orEmpty()
                if (out["ok"]?.jsonPrimitive?.content != "true" || "user" !in returnedUserIds) {
                    val err = if (out["ok"]?.jsonPrimitive?.content != "true") {
                        out["error"]?.jsonPrimitive?.content ?: "compile failed"
                    } else {
                        "missing user rules in compile output"
                    }
                    store.writeMeta(meta.copy(webError = err))
                    return listsCompiled
                }
                val userRules = out["rules"]?.jsonPrimitive?.int ?: 0
                val dependsDns = (out["exception_candidates"]?.jsonPrimitive?.int ?: 0) > 0
                meta = meta.copy(
                    webCompiledAt = System.currentTimeMillis(),
                    webRules = listRules + userRules,
                    webUserRules = userRules,
                    webUserSignature = userSig(dependsDns),
                    webUserDependsDns = dependsDns,
                    webUserFiles = userFilesSig(store),
                    webError = listsError,
                )
                metaDirty = true
                userChanged = true
            } else if (meta.webError != listsError) {
                // Both pairs are up to date (e.g. a failed change was reverted), or the lists'
                // compile failed while the existing user pair stayed up to date.
                meta = meta.copy(webError = listsError)
                metaDirty = true
            }
        }
        if (metaDirty) store.writeMeta(meta)
        return listsCompiled || userChanged
    }

    private fun compileLocked(context: Context, store: FilterStore, settings: Settings, force: Boolean): Boolean {
        val sources = mutableListOf<Source>()
        fun builtin(asset: String, name: String) {
            val f = File(store.builtinDir, asset)
            syncAsset(context, "builtin/$asset", f)
            sources += Source(name, f)
        }
        builtin("core.txt", "Aduster built-in")
        if (settings.blockDnsBypass) builtin("dns-bypass.txt", "Aduster DNS bypass guard")
        val device = Device.current()
        if (device.brandList == FilterCatalog.XIAOMI_LIST && FilterCatalog.deviceProfile(settings, device) == DeviceProfile.SAFE) {
            builtin("xiaomi-safe.txt", "Aduster Xiaomi safe profile")
        }
        val lists = FilterCatalog.enabledDns(settings, device).filter { store.raw(it.id).exists() }
        // Profile Off on Xiaomi: its list lifts every other list's block of its domains (HaGeZi
        // PRO and AdGuard DNS block nearly all of them, push and Find Device included).
        val allow = FilterCatalog.deviceListAllows(settings, device)
        lists.forEach { sources += Source(it.id, store.raw(it.id), allow = allow && it.id == FilterCatalog.XIAOMI_LIST) }

        val signature = sources.joinToString("|") { "${it.name}:${it.file.length()}:${it.file.lastModified()}${if (it.allow) ":allow" else ""}" } + "|format=$DNS_FORMAT"
        val meta = store.readMeta()
        if (!force && store.dnsTable.exists() && meta.compiledSignature == signature) return false

        val spec = buildJsonArray {
            sources.forEach { s ->
                add(buildJsonObject {
                    put("name", s.name)
                    put("path", s.file.path)
                    if (s.allow) put("allow", true)
                })
            }
        }
        val out = Json.parseToJsonElement(NativeCore.nativeCompile(spec.toString(), store.dnsTable.path)).jsonObject
        if (out["ok"]?.jsonPrimitive?.content != "true") return false

        val perSource = (out["per_source"] as? JsonArray)?.map { it.jsonPrimitive.int } ?: emptyList()
        val updatedLists = meta.lists.toMutableMap()
        sources.forEachIndexed { i, s ->
            val count = perSource.getOrNull(i) ?: return@forEachIndexed
            if (FilterCatalog.byId(s.name) != null || settings.customLists.any { it.id == s.name }) {
                updatedLists[s.name] = (updatedLists[s.name] ?: ListMeta()).copy(rules = count)
            }
        }
        val total = out["unique"]?.jsonPrimitive?.int ?: 0
        store.writeMeta(meta.copy(lists = updatedLists, compiledAt = System.currentTimeMillis(), compiledRules = total, compiledSignature = signature))
        return true
    }

    /** Rewrites [to] only when the asset differs, so its mtime (part of the signature) stays stable. */
    private fun syncAsset(context: Context, asset: String, to: File) {
        val bytes = try {
            context.assets.open(asset).use { it.readBytes() }
        } catch (_: IOException) {
            return
        }
        if (to.exists() && to.readBytes().contentEquals(bytes)) return
        val tmp = File(to.path + ".part")
        tmp.writeBytes(bytes)
        tmp.renameTo(to)
    }

    private fun copyAsset(context: Context, asset: String, to: File): Boolean =
        try {
            context.assets.open(asset).use { input ->
                val tmp = File(to.path + ".part")
                tmp.outputStream().use { input.copyTo(it) }
                tmp.renameTo(to)
            }
        } catch (_: IOException) {
            false
        }

    /**
     * A download with under half the rule lines of the stored copy (when that has over 1,000)
     * is held back once: a list published truncated must not silently weaken protection. A list
     * really cut by its maintainer passes on the next download that confirms the last one held
     * ([held]): the same size, or a rule count within 10 % of it (a list that changes between
     * updates rarely comes twice with the same size), and any shrunk download once hold-backs
     * have lasted 7 days.
     */
    private fun fetch(url: String, target: File, etag: String?, lastModified: String?, stored: FileScan?, held: Held, now: Long, left: java.util.concurrent.atomic.AtomicLong? = null): Fetch {
        // Unique per download: two updates running at once never write or delete each other's file.
        val tmp = File(target.path + ".part-" + android.os.Process.myPid() + "-" + downloads.incrementAndGet() + "-" + System.nanoTime())
        var conn: HttpURLConnection? = null
        // Room in [left] this download took: given back when it is not kept (the stored copy it
        // leaves in place takes its room in [fetchParts]).
        var streamed = 0L
        return try {
            conn = connect(url) { c ->
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", "Aduster/1.0 (Android)")
                if (target.exists()) {
                    etag?.let { c.setRequestProperty("If-None-Match", it) }
                    lastModified?.let { c.setRequestProperty("If-Modified-Since", it) }
                }
            }
            when (val code = conn.responseCode) {
                // A stored file whose facts are not known yet (meta.json of an older version) is
                // read this once.
                HttpURLConnection.HTTP_NOT_MODIFIED -> Fetch.NotModified(if (target.exists() && stored?.describes(target) != true) scanFile(target) else null)
                HttpURLConnection.HTTP_OK -> {
                    // One pass: written to the temporary file while its hash, rule lines and
                    // includes are taken.
                    val scanner = ListScanner()
                    streamed = 0L
                    conn.inputStream.use { input ->
                        tmp.outputStream().buffered().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (scanner.size + n > MAX_BYTES) throw IOException(LIST_TOO_LARGE)
                                // The parts of one list together (see [fetchParts]).
                                if (left != null) {
                                    streamed += n
                                    if (left.addAndGet(-n.toLong()) < 0) throw IOException(PARTS_TOO_LARGE)
                                }
                                scanner.feed(buf, n)
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val scan = scanner.finish()
                    if (!scanner.looksLikeFilterList()) {
                        tmp.delete()
                        left?.addAndGet(streamed)
                        return Fetch.Failed("not a filter list")
                    }
                    val old = if (target.exists()) lazy { scanOf(target, stored) } else null
                    // Same measure on both copies (rule lines of this file, includes apart).
                    val before = if (old != null && scan.size != held.bytes) old.value.lines else 0
                    if (before > 1000) {
                        val n = scan.lines
                        val confirmed = (held.rules > 0 && Math.abs(n - held.rules) * 10 <= held.rules) ||
                            (held.since > 0 && now - held.since >= HOLD_MAX_MS)
                        if (n * 2 < before && !confirmed) {
                            tmp.delete()
                            left?.addAndGet(streamed)
                            val since = if (held.since > 0) held.since else now
                            return Fetch.Shrunk("the list shrank from ${"%,d".format(java.util.Locale.US, before)} to ${"%,d".format(java.util.Locale.US, n)} rules; kept the previous copy", Held(scan.size, n, since))
                        }
                    }
                    // Some servers answer every request in full (no validators, or they change
                    // them): the same bytes again must not touch the stored file, whose size and
                    // mtime decide whether the engines are rebuilt.
                    if (old != null && target.length() == scan.size && old.value.sha256 == scan.sha256) {
                        tmp.delete()
                        return Fetch.Same(conn.getHeaderField("ETag"), conn.getHeaderField("Last-Modified"), scan.copy(mtime = target.lastModified()))
                    }
                    // rename(2) on Android; also replaces the stored copy on a PC's JVM (the tests).
                    java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    Fetch.Updated(conn.getHeaderField("ETag"), conn.getHeaderField("Last-Modified"), scan.size, scan.copy(mtime = target.lastModified()))
                }
                else -> Fetch.Failed("HTTP $code")
            }
        } catch (e: Exception) {
            tmp.delete()
            left?.addAndGet(streamed)
            Fetch.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private const val PARTS_TOO_LARGE = "the list's included files are larger than 128 MiB together"

    private val downloads = java.util.concurrent.atomic.AtomicLong()

    /** A full download at least this often, patches or not (a broken chain of patches heals). */
    private const val FULL_EVERY_MS = 4L * 24 * 3600 * 1000

    /** Patches applied in one check at most (a list a day behind needs one or two). */
    private const val MAX_PATCHES = 8

    /**
     * [raw] brought up to date by the patches its header names ([DiffUpdates]): [Fetch.Updated]
     * when one or more applied, [Fetch.NotModified] when the next one is not out yet; null when
     * the list should be downloaded in full instead: no patches named, the last full download
     * too long ago, a patch that does not apply or whose result fails the list's checksum, a
     * result that looks wrong (the shrink guard's measure), or a network error.
     */
    /** True when the last full download is too old or recorded in the future (clock rollback). */
    internal fun fullRefreshDue(fullAt: Long, now: Long): Boolean =
        fullAt > now || now - fullAt > FULL_EVERY_MS

    private suspend fun patched(limits: Limits, url: String, raw: File, prev: ListMeta, now: Long): Fetch? {
        if (fullRefreshDue(prev.fullAt, now)) return null
        val head = raw.inputStream().use { it.readNBytes(4096) }.decodeToString()
        var path = DiffUpdates.diffPath(head) ?: return null
        if ((DiffUpdates.dueAt(path) ?: return null) > now) return Fetch.NotModified(patched = true)
        // More patches may be out than one check applies (hourly patches and a daily check, or
        // the first check after an app update). The first one still says whether the list
        // changed at all (a quiet list keeps its copy); once it did, asking for the rest and
        // applying each to the whole list would end in the full download anyway, after up to 8
        // requests in a row.
        val far = (DiffUpdates.dueCount(path, now) ?: return null) > MAX_PATCHES
        var cur: ByteArray? = null
        // A result not yet checked: patches without their own SHA-1 are checked by the list's
        // own checksum once, on the chain's result, the only copy that is stored (each check
        // reads the whole list).
        var unchecked = false
        for (n in 0 until MAX_PATCHES) {
            val patchUrl = DiffUpdates.patchUrl(url, path) ?: return null
            val body = limits.run(patchUrl) { patchBody(patchUrl) } ?: return null
            if (body.isEmpty()) break
            if (far) return null
            val (sha, rcs) = DiffUpdates.split(body)
            val next = DiffUpdates.applyRcs(cur ?: raw.readBytes(), rcs, MAX_BYTES) ?: return null
            if (sha != null) {
                if (DiffUpdates.sha1(next) != sha) return null
                unchecked = false
            } else {
                unchecked = true
            }
            cur = next
            val nextPath = DiffUpdates.diffPath(next.copyOfRange(0, minOf(next.size, 4096)).decodeToString()) ?: break
            if (nextPath == path) break
            path = nextPath
            if ((DiffUpdates.dueAt(path) ?: break) > now) break
            // More due than one check applies (hourly patches, a daily check): left a few behind
            // at every check, the list would never catch up. The full list instead.
            if (n == MAX_PATCHES - 1) return null
        }
        val result = cur ?: return Fetch.NotModified(patched = true)
        if (unchecked && DiffUpdates.checksumHolds(result) != true) return null
        val scanner = ListScanner()
        scanner.feed(result, result.size)
        val scan = scanner.finish()
        if (!scanner.looksLikeFilterList()) return null
        val before = scanOf(raw, prev.scan).lines
        if (before > 1000 && scan.lines * 2 < before) return null
        val tmp = File(raw.path + ".part-" + android.os.Process.myPid() + "-" + downloads.incrementAndGet() + "-" + System.nanoTime())
        return try {
            tmp.writeBytes(result)
            java.nio.file.Files.move(tmp.toPath(), raw.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            // The list's validators describe the old copy: the next full download is a full one.
            Fetch.Updated(null, null, scan.size, scan.copy(mtime = raw.lastModified()), patched = true)
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    /** A patch's bytes; empty when it is not out yet (204, 404 or an empty answer); null on any other answer or error. */
    private fun patchBody(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = connect(url) { c ->
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", "Aduster/1.0 (Android)")
            }
            when (conn.responseCode) {
                HttpURLConnection.HTTP_OK -> conn.inputStream.use { s ->
                    val b = s.readNBytes(MAX_PATCH_BYTES + 1)
                    if (b.size > MAX_PATCH_BYTES) null else b
                }
                HttpURLConnection.HTTP_NO_CONTENT, HttpURLConnection.HTTP_NOT_FOUND -> ByteArray(0)
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** A patch larger than this is not a patch: the full list instead. */
    private const val MAX_PATCH_BYTES = 4 * 1024 * 1024
}

/**
 * Reads a list file as it streams by, once: its SHA-256, its rule lines (not blank, not a
 * comment or a header: the shrink guard's measure), the names it pulls in with `!#include` and
 * its first 4 KB (HTML error pages, captive-portal answers and binary junk are refused).
 */
internal class ListScanner {
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    private val head = ByteArray(4096)
    private var headLen = 0
    var size = 0L
        private set
    private var lines = 0
    private val includes = mutableListOf<String>()

    // The line being read: what its first non-blank characters say it is.
    private var state = START
    private val bang = java.io.ByteArrayOutputStream(256)

    fun feed(buf: ByteArray, n: Int) {
        digest.update(buf, 0, n)
        if (headLen < head.size) {
            val k = minOf(n, head.size - headLen)
            System.arraycopy(buf, 0, head, headLen, k)
            headLen += k
        }
        size += n
        for (i in 0 until n) step(buf[i])
    }

    private fun step(b: Byte) {
        // A line ends at LF, CR or CRLF, as the line reader split it.
        if (b == NL || b == CR) {
            endLine()
            return
        }
        state = when (state) {
            START -> when {
                b == SPACE || b == TAB || b == CR || b == VT || b == FF -> START
                b == BANG -> { bang.reset(); bang.write(b.toInt()); BANG_LINE }
                b == BRACKET -> OTHER
                b == HASH -> HASH1
                else -> { lines++; OTHER }
            }
            // `##`, `#@#` and `#?#` start element rules; any other `#` line is a comment.
            HASH1 -> when (b) {
                HASH -> { lines++; OTHER }
                AT, QUESTION -> HASH2
                else -> OTHER
            }
            HASH2 -> { if (b == HASH) lines++; OTHER }
            // A `!` line too long for any include name (4 KB) is a comment, never a cut-off name.
            BANG_LINE -> if (bang.size() < 4096) { bang.write(b.toInt()); BANG_LINE } else OTHER
            else -> OTHER
        }
    }

    private fun endLine() {
        if (state == BANG_LINE) {
            // One past the limit, so the download can say that some were left out.
            if (includes.size <= FilterUpdater.MAX_INCLUDES) INCLUDE.matchEntire(bang.toByteArray().decodeToString().trim())?.let { includes += it.groupValues[1] }
        }
        state = START
    }

    fun finish(): FileScan {
        endLine()
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return FileScan(size, hex, lines, includes.toList())
    }

    fun looksLikeFilterList(): Boolean {
        if (size == 0L) return false
        val h = head.copyOf(headLen)
        if (h.any { it == 0.toByte() }) return false
        val text = h.decodeToString().trimStart().lowercase()
        return !(text.startsWith("<!doctype html") || text.startsWith("<html"))
    }

    private companion object {
        const val START = 0
        const val OTHER = 1
        const val HASH1 = 2
        const val HASH2 = 3
        const val BANG_LINE = 4
        const val NL: Byte = 10
        const val CR: Byte = 13
        const val SPACE: Byte = 32
        const val TAB: Byte = 9
        const val VT: Byte = 11
        const val FF: Byte = 12
        const val BANG: Byte = 33
        const val HASH: Byte = 35
        const val AT: Byte = 64
        const val QUESTION: Byte = 63
        const val BRACKET: Byte = 91
        val INCLUDE = Regex("""^!#include\s+([A-Za-z0-9][A-Za-z0-9._-]*)\s*$""")
    }
}
