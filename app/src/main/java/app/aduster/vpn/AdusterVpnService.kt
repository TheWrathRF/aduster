package app.aduster.vpn

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.security.KeyChain
import android.service.quicksettings.TileService
import android.util.Log
import app.aduster.ICore
import app.aduster.core.EngineConfig
import app.aduster.core.NativeCore
import app.aduster.filters.FilterStore
import app.aduster.filters.FilterUpdater
import app.aduster.https.CaManager
import app.aduster.https.HttpsConfig
import app.aduster.settings.Settings
import app.aduster.settings.SettingsStore
import app.aduster.settings.updateOrKeep
import app.aduster.tile.ProtectionTileService
import app.aduster.ui.MainActivity
import app.aduster.widget.StatsWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.TimeZone
import kotlinx.serialization.json.putJsonArray

internal enum class PauseAtStart { NONE, STILL_PAUSED, ENDED }

/**
 * The wall-clock end a timed pause shows ([pausedUntil], read by Home, the tile, the widget and
 * the card), realigned to its boot-clock end ([deadlineBoot], 0 = none) when the wall clock
 * moved: now plus what is left, or 0 once it is over (a second look at a wall clock set back
 * meanwhile took "now" for an end still to come). A pause until Resume, or none, keeps its value.
 */
internal fun realignedPauseEnd(pausedUntil: Long, deadlineBoot: Long, nowWall: Long, nowBoot: Long): Long = when {
    pausedUntil == 0L || pausedUntil == Long.MAX_VALUE || deadlineBoot <= 0 -> pausedUntil
    nowBoot >= deadlineBoot -> 0
    else -> nowWall + (deadlineBoot - nowBoot)
}

/**
 * Whether a timed pause ending at [pausedUntil] has run out: by its boot-clock end when known
 * ([deadlineBoot] > 0), else by the wall clock. With the same readings, a pause not over always
 * has an end to show ([realignedPauseEnd] is 0 only once it is over).
 */
internal fun pauseOverAt(pausedUntil: Long, deadlineBoot: Long, nowWall: Long, nowBoot: Long): Boolean =
    if (deadlineBoot > 0) nowBoot >= deadlineBoot else nowWall >= pausedUntil

/**
 * What a start does with the pause saved before it ([over]: a timed pause's end has passed). A
 * pause until Resume, or a timed one still running, is "still paused" in the timeline; a timed
 * one that ran out while protection was stopped is cleared without an entry (as "still paused"
 * it would show as an open pause in Diagnostics).
 */
internal fun pauseAtStart(pausedUntil: Long, over: Boolean): PauseAtStart = when {
    pausedUntil == 0L -> PauseAtStart.NONE
    pausedUntil != Long.MAX_VALUE && over -> PauseAtStart.ENDED
    else -> PauseAtStart.STILL_PAUSED
}

/** What a settings change does to a running tunnel, once the proxy has been set up for it. */
internal enum class TunnelStep { KEEP, REPLACE, STOP }

/**
 * [changed]: the tunnel's routes, exclusions or proxy differ from the running one; [built]: a
 * new tunnel could be made. One that cannot be made while the proxy it named has already
 * changed must stop protection: the old tunnel would keep sending browsers to a stopped proxy
 * (every page failing under "Protected").
 */
internal fun tunnelStep(changed: Boolean, built: Boolean): TunnelStep = when {
    !changed -> TunnelStep.KEEP
    built -> TunnelStep.REPLACE
    else -> TunnelStep.STOP
}

/**
 * The tunnel a settings change calls for: [wanted] is its signature, [running] the running
 * tunnel's, [build] makes the new one (and records its signature as running).
 */
internal fun <T : Any> planTunnel(wanted: String, running: () -> String?, build: () -> T?): Pair<TunnelStep, T?> {
    // Asked before the build, which records the new tunnel as running.
    val changed = wanted != running()
    val tun = if (changed) build() else null
    return tunnelStep(changed, built = tun != null) to tun
}

/**
 * The boot-clock end of a timed pause that ends at wall time [pausedUntil] (0: no pause, or one
 * until Resume). A pause read back from the settings is anchored this way at once, as the engine
 * anchors what is left of it, so a wall clock moved afterwards changes neither its end nor when
 * it is over.
 */
internal fun pauseDeadline(pausedUntil: Long, nowWall: Long, nowBoot: Long): Long =
    if (pausedUntil == 0L || pausedUntil == Long.MAX_VALUE) 0 else nowBoot + (pausedUntil - nowWall).coerceAtLeast(0)

/**
 * Whether a command that ends with protection off takes the card away and ends the service:
 * unless protection runs again or a start waits ([startsQueued] counts the start commands not
 * finished). A later command (a second tap on Turn off, the card's re-post, the pause alarm)
 * used to keep the card up under a stopped protection while the app held the service bound, or
 * end the service under a start still on its way.
 */
internal fun serviceEnds(running: Boolean, startsQueued: Int): Boolean = !running && startsQueued <= 0

/**
 * [serviceEnds] for a command that ends with protection off in the turn of the start holding
 * [ownStart] (null: no start holds the turn). Every stop in a start's turn is that start's
 * outcome, whichever step stopped (a failed rebuild of a running protection too), so the start's
 * own place in [startsQueued] is given back first, once; only other starts keep the service.
 */
internal fun endsAfterStop(running: Boolean, startsQueued: java.util.concurrent.atomic.AtomicInteger, ownStart: java.util.concurrent.atomic.AtomicBoolean?): Boolean {
    if (ownStart?.getAndSet(false) == true) startsQueued.decrementAndGet()
    return serviceEnds(running, startsQueued.get())
}

/**
 * Whether the screen-on certificate check, run after the tasks queued before it, rebuilds the
 * protection: only while it runs with page filtering on, and when the certificate's trust
 * ([trustedNow]) differs from what was last read ([trustedBefore], null: not read yet).
 */
internal fun caRecheckChanges(running: Boolean, httpsFiltering: Boolean, trustedNow: Boolean, trustedBefore: Boolean?): Boolean =
    running && httpsFiltering && trustedNow != trustedBefore

/**
 * Whether ending a pause goes into the timeline: only while protection runs. A resume while it
 * is off (the end-of-pause alarm after the filtering process ended during a pause) clears the
 * pause silently, as a start does with one that ran out.
 */
internal fun resumeIsLogged(running: Boolean, pausedUntil: Long): Boolean = running && pausedUntil != 0L

/**
 * Whether a command's answer keeps the service sticky (restarted by Android after its process
 * ends): while protection runs or a start is on its way. The answer to the latest command is the
 * one Android keeps.
 */
internal fun staysSticky(running: Boolean, startsQueued: Int): Boolean = running || startsQueued > 0

/**
 * Whether an `onTrimMemory` level means the system is about to kill processes, so the page
 * engine drops its caches too: RUNNING_CRITICAL (sent up to Android 13; since 14 apps get only
 * UI_HIDDEN and BACKGROUND) and BACKGROUND or worse. Not UI_HIDDEN: :core shows no UI, and it is
 * no shortage.
 */
@Suppress("DEPRECATION")
internal fun trimIsSevere(level: Int): Boolean =
    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

/** A DNS table load's answer: `{"ok":true,...}`; anything else (an unreadable table) failed. */
internal fun dnsTableLoaded(result: String): Boolean =
    runCatching { Json.parseToJsonElement(result).jsonObject["ok"]?.jsonPrimitive?.content == "true" }.getOrDefault(false)

/**
 * The user's rules must be loaded into the DNS engine again: they differ from the ones it was
 * last given ([loaded]; null: none yet). Compared with what the engine has, not with the settings
 * read before: a write of this process (a pause, a start) hands back the settings with a rule the
 * app saved meanwhile, and the reload that followed found the rules unchanged. Only once the
 * tables are loaded ([initialized]): they are loaded with the rules.
 */
internal fun userRulesToLoad(initialized: Boolean, loaded: String?, now: String): Boolean = initialized && loaded != now

/**
 * A host check needs the filter tables only while the page filter runs ([proxyPort] > 0): without
 * it the engine answers "no proxy" at once, and loading the tables into this process for that
 * answer held their memory for nothing.
 */
internal fun hostCheckNeedsTables(proxyPort: Int): Boolean = proxyPort > 0

/**
 * Which DNS engine run is the current one. An exit is reported on the run's own thread; one of a
 * run already replaced is not acted on (it tore down the run started after it).
 */
internal class EngineRuns {
    @Volatile
    private var current = 0L

    /**
     * Starts a run through [nativeStart], counted before it: the new run's thread can exit before
     * the native start returns, and counted after, that exit read the old run and was dropped
     * (a tunnel up with no DNS engine). An old run that exits on its own while the start stops it
     * reads the new run: one rebuild more, never an exit missed.
     */
    fun start(nativeStart: () -> Boolean): Boolean {
        current++
        return nativeStart()
    }

    /** The current run, read where an exit is reported. */
    fun now(): Long = current

    fun isCurrent(run: Long): Boolean = run == current
}

/**
 * The protection card's id ([primary] or [alternate]) and when it was first posted (boot clock, 0:
 * none); see [AdusterVpnService]'s postCard. A post that Android refuses changes neither.
 */
internal class CardState(private val primary: Int, private val alternate: Int) {
    var id = primary
        private set
    var bornAt = 0L
        private set

    /**
     * Posts through [show] (`foreground`: the call must be `startForeground`): a new card when it
     * is not [shown] or older than [renewAfter], else an update of the one shown. [cancel] takes
     * an old card away.
     */
    fun post(shown: Boolean, now: Long, foreground: Boolean, renewAfter: Long, show: (id: Int, foreground: Boolean) -> Unit, cancel: (Int) -> Unit) {
        val fresh = !shown || bornAt == 0L || now - bornAt >= renewAfter
        val old = id
        val next = if (shown && fresh) (if (old == primary) alternate else primary) else old
        show(next, fresh || foreground)
        // Only once Android took it: a refused post left the id on a card never posted.
        id = next
        if (next != old) cancel(old)
        if (fresh) bornAt = now
    }
}

/**
 * Runs in the :core process. Owns the TUN device and the Rust engine. Every task that reads or
 * changes the protection's state goes through [serially] (the [lifecycle] lock on the serial
 * dispatcher, which alone lets the next task run while one waits), and a command's end decides
 * the card and `stopSelf` together ([serviceEnds]).
 */
class AdusterVpnService : VpnService() {

    companion object {
        private const val TAG = "Aduster"
        const val ACTION_START = "app.aduster.action.START"
        const val ACTION_STOP = "app.aduster.action.STOP"
        const val ACTION_PAUSE = "app.aduster.action.PAUSE"
        const val ACTION_RESUME = "app.aduster.action.RESUME"
        const val ACTION_RENOTIFY = "app.aduster.action.RENOTIFY"
        const val ACTION_BIND = "app.aduster.action.BIND"
        const val ACTION_SETTINGS_CHANGED = "app.aduster.action.SETTINGS_CHANGED"
        const val ACTION_FILTERS_CHANGED = "app.aduster.action.FILTERS_CHANGED"
        /** PAUSE: minutes, or 0 / absent for a pause that lasts until Resume. */
        const val EXTRA_MINUTES = "minutes"
        /** START: who turned protection on (for the timeline). */
        const val EXTRA_FROM = "from"
        /** RESUME: sent by the end-of-pause alarm, not by the user. */
        private const val EXTRA_AUTO = "auto"
        /** FILTERS_CHANGED: which engines were rebuilt (both when absent). */
        const val EXTRA_DNS = "dns"
        const val EXTRA_WEB = "web"

        /** Valid inside the :core process only. */
        @Volatile
        var running = false
            private set

        /**
         * Current pause end (unix ms; 0 = not paused, [Long.MAX_VALUE] = until Resume), for the
         * tile in the same process.
         */
        @Volatile
        var pausedUntil = 0L
            private set

        /**
         * The boot-clock end of a timed pause (0: none): set by a pause in this process, or
         * anchored when the pause is read back from the settings (see [pauseDeadline]).
         */
        @Volatile
        var pauseDeadlineBoot = 0L
            private set

        /**
         * The pause's end on today's wall clock ([pausedUntil] moved by the boot clock): a wall
         * clock set back or forward moves neither the end nor whether it is over.
         */
        fun pauseEnd(): Long = realignedPauseEnd(pausedUntil, pauseDeadlineBoot, System.currentTimeMillis(), SystemClock.elapsedRealtime())

        fun isPaused() = running && pauseEnd() > System.currentTimeMillis()

        /** How often a screen-on may double-check that the certificate is still trusted. */
        private const val CERT_RECHECK_MS = 30 * 60 * 1000L
        /**
         * A card first posted longer ago than this is replaced by a new one, never updated:
         * Xiaomi's SystemUI folds an update of a card created over 6 h ago.
         */
        private const val CARD_RENEW_MS = 5 * 60 * 60 * 1000L

        /** At most this many tunnel rebuilds after DNS engine exits within the window. */
        private const val ENGINE_REBUILDS_MAX = 3
        private const val ENGINE_REBUILD_WINDOW_MS = 60_000L

        /** [from]: who asked, as the timeline shows it ("from the app", "at boot", …). */
        fun start(ctx: Context, from: String = "from the app") {
            ctx.startForegroundService(Intent(ctx, AdusterVpnService::class.java).setAction(ACTION_START).putExtra(EXTRA_FROM, from))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AdusterVpnService::class.java).setAction(ACTION_STOP))
        }

        /** Pauses filtering for [minutes], or until [resume] when 0. */
        fun pause(ctx: Context, minutes: Int = 0) {
            ctx.startService(Intent(ctx, AdusterVpnService::class.java).setAction(ACTION_PAUSE).putExtra(EXTRA_MINUTES, minutes))
        }

        fun resume(ctx: Context) {
            ctx.startService(Intent(ctx, AdusterVpnService::class.java).setAction(ACTION_RESUME))
        }

        fun notifySettingsChanged(ctx: Context) {
            ctx.sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(ctx.packageName))
        }

        /** Tells :core which compiled engines changed, so only those are loaded again. */
        fun notifyFiltersChanged(ctx: Context, dns: Boolean, web: Boolean) {
            if (!dns && !web) return
            ctx.sendBroadcast(Intent(ACTION_FILTERS_CHANGED).setPackage(ctx.packageName).putExtra(EXTRA_DNS, dns).putExtra(EXTRA_WEB, web))
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.IO.limitedParallelism(1)
    /**
     * A task that fails (an I/O error not handled where it happened) must not end this process,
     * which would take protection down with it. It is logged and protection is left as it was;
     * a start that fails half-way is taken down by the start itself (see [startProtection]).
     */
    private val failed: kotlinx.coroutines.CoroutineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "protection task failed", e)
    }
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + serial + failed)

    /**
     * Runs [block] on [serial] under [lifecycle]: every task that reads or changes the protection's
     * state runs whole, one at a time. [serial] alone lets the next task run while one waits on a
     * write (a stop ran inside a pause's write and the pause then came back; a settings reload
     * read before a resume brought the pause back after it).
     */
    private fun serially(block: suspend () -> Unit) = scope.launch { lifecycle.withLock { block() } }
    /**
     * Disk work a broadcast asks for (the stats written at screen-off, the widget redrawn at
     * screen-on): off the main thread, where a slow disk would hold up every other broadcast and
     * the system's calls into this service, and apart from [serial], so it never waits for a start.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val chores: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.e(TAG, "background task failed", e) },
    )
    private val store by lazy { SettingsStore.get(this) }

    @Volatile
    private var settings = Settings()
    /** This copy is the released one (a re-signed copy refuses to start protection); asked once. */
    private val intact by lazy { NativeCore.nativeIntact(this) }
    /** Settings read and the engine configured (stats, Home's counts): cheap, done at creation. */
    @Volatile
    private var engineReady = false
    /** Filter tables installed and loaded: only when protection starts or a check needs them. */
    @Volatile
    private var initialized = false
    /** The newest start id: a stop ends the service only if no command arrived after it. */
    @Volatile
    private var latestStartId = 0
    /** Start commands received whose start has not finished yet (see [serviceEnds]). */
    private val startsQueued = java.util.concurrent.atomic.AtomicInteger()
    /**
     * Starts and stops one at a time: [serial] runs one task at a time but lets the next run
     * while one waits (a start reading the settings let a stop find protection off, and the
     * start then turned it on).
     */
    private val lifecycle = kotlinx.coroutines.sync.Mutex()
    /** The running start's own place in [startsQueued], given back once: by a failing start's stop, else when it ends. */
    @Volatile
    private var ownStartCount: java.util.concurrent.atomic.AtomicBoolean? = null
    /** The newest card re-post answered while a start or a stop was on its way (see ACTION_RENOTIFY). */
    @Volatile
    private var reposted = 0
    /** Why page filtering is not running (Home's chip): on, off, unavailable, no_browser, ca_untrusted, ca_missing, ca_key_unreadable, ca_mismatch, start_failed. */
    @Volatile
    private var httpsState = "off"
    private var tunSignature: String? = null
    @Volatile
    private var monitor: NetworkMonitor? = null
    /** Port of the browsers' HTTPS filter, 0 when it is off. */
    @Volatile
    private var proxyPort = 0
    /** What the running proxy was started with; unchanged config means no native call. */
    private var proxySignature: String? = null
    /**
     * Whether our CA is trusted, with the fingerprint of the certificate it was read for (a new
     * certificate is read again); null = not checked yet. Invalidated by trust-store changes.
     */
    private var caTrusted: Pair<String, Boolean>? = null
    @Volatile
    private var caCheckedAt = 0L
    /** "Block connections without VPN" is on for us (see [Notifications.showLockdown]). */
    @Volatile
    private var lockdown = false
    /** UTC offset (ms) the engine's "today" was last configured with. */
    @Volatile
    private var tzOffset = Int.MIN_VALUE
    /** Boot-clock times of the recent tunnel rebuilds after a DNS engine exit (serial dispatcher only). */
    private val engineRebuilds = ArrayDeque<Long>()
    /** Which DNS engine run is the current one (an exit of a replaced run is ignored). */
    private val engineRuns = EngineRuns()
    /** The user's rules the DNS engine was last given (null: none yet; serial dispatcher only). */
    private var loadedUserRules: String? = null
    /** The card's current id ([Notifications.ID_PROTECTION] or its alternate) and when it was first posted. */
    private val card = CardState(Notifications.ID_PROTECTION, Notifications.ID_PROTECTION_ALT)
    /** Last observed system night-mode bits so the Follow-system widget redraws immediately on toggle. */
    private var nightMode = android.content.res.Configuration.UI_MODE_NIGHT_UNDEFINED

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_SETTINGS_CHANGED -> serially { reloadSettings() }
                ACTION_FILTERS_CHANGED -> {
                    val dns = intent.getBooleanExtra(EXTRA_DNS, true)
                    val web = intent.getBooleanExtra(EXTRA_WEB, true)
                    serially {
                        if (initialized) loadFilters(dns, web)
                        // A rebuilt page engine may be the first one (certificate just trusted).
                        if (web && running) reconfigure()
                    }
                }
                // A user CA was added, removed or disabled: re-check ours (browsers would otherwise
                // show certificate errors everywhere) and start or stop page filtering to match.
                KeyChain.ACTION_TRUST_STORE_CHANGED -> serially {
                    caTrusted = null
                    if (running) reconfigure()
                    // Browser lists are built only once the certificate is trusted:
                    // the first trust fetches and compiles them (a job in the main process).
                    if (settings.httpsFiltering && CaManager.isInstalled(this@AdusterVpnService)) {
                        if (FilterUpdater.missingLists(this@AdusterVpnService, settings)) app.aduster.filters.FilterJobs.runNow(this@AdusterVpnService, force = false)
                        else app.aduster.filters.FilterJobs.compile(this@AdusterVpnService)
                    }
                }
                // Browsing leaves freed buffers resident; give them back while the phone idles.
                Intent.ACTION_SCREEN_OFF -> chores.launch { NativeCore.nativeScreenOff() }
                Intent.ACTION_TIMEZONE_CHANGED -> serially { if (engineReady) initEngine() }
                // The wall clock was set: a timed pause keeps its boot-clock end, and so does its
                // alarm (on the boot clock). One that is over ends now; one that runs gets its
                // shown end moved with the clock.
                Intent.ACTION_TIME_CHANGED -> if (running && pausedUntil != 0L && pausedUntil != Long.MAX_VALUE) serially { resume(auto = true) }
                // The widget refreshes only when someone can actually see it. The trust-store
                // broadcast is the main signal; a rare, cheap alias check here is the safety net.
                Intent.ACTION_SCREEN_ON -> {
                    // In turn with the screen-off chore, so the engine ends up with the last state.
                    chores.launch { NativeCore.nativeScreenOn() }
                    // A timed pause that ran out while the screen was off: the engine already
                    // filters again (it compares times), the card and the timeline catch up now
                    // instead of when the inexact alarm runs. No new wakeup.
                    if (running && pausedUntil != 0L && pausedUntil != Long.MAX_VALUE && pauseOver()) serially { resume(auto = true) }
                    // "Today" (stats, widget) is the local day: a new UTC offset (summer time
                    // starts or ends without a time-zone broadcast) reaches the engine first.
                    if (engineReady && TimeZone.getDefault().getOffset(System.currentTimeMillis()) != tzOffset) serially { initEngine() }
                    chores.launch { StatsWidget.update(context) }
                    // The card can vanish while the protection runs on: Xiaomi's Android build
                    // removes an app's notifications when it cleans its other (UI) process in the
                    // background, and folds any card older than 6 h out of sight. One look when someone can see
                    // the screen puts it back or renews it (no timer, no wakeup). Off the main thread (a
                    // binder call into the notification service) and in turn with the protection's own
                    // tasks, so it never puts the card back between a stop's steps.
                    if (running) serially { if (running) ensureProtectionNotification() }
                    if (settings.httpsFiltering && running && SystemClock.elapsedRealtime() - caCheckedAt > CERT_RECHECK_MS) {
                        serially {
                            // Read again in turn: a stop queued before this one may have run.
                            if (!running || !settings.httpsFiltering) return@serially
                            caCheckedAt = SystemClock.elapsedRealtime()
                            if (caRecheckChanges(running, settings.httpsFiltering, CaManager.stillInstalled(this@AdusterVpnService), caTrusted?.second)) {
                                caTrusted = null
                                reconfigure()
                            }
                        }
                    }
                }
            }
        }
    }

    private val binder = object : ICore.Stub() {
        override fun isRunning() = running
        // Whether page filtering really runs (setting on and certificate trusted), and the system
        // settings that undo filtering, ride along (Home's status strip).
        override fun stats(): String {
            var s = withField(NativeCore.nativeStats(), "https_active", "${proxyPort > 0}")
            s = withField(s, "https_state", "\"$httpsState\"")
            // The browsers' names, for the UIDs the engine reports as filtered or refusing.
            if (proxyPort > 0) s = withField(s, "https_browsers", browserNames())
            // One binder call for Home and Diagnostics: the running state rides along.
            s = withField(s, "running", "$running")
            if (!intact) s = withField(s, "intact", "false")
            return withField(withField(s, "private_dns_strict", "${privateDnsStrict()}"), "lockdown", "$lockdown")
        }
        override fun log(since: Long, max: Int): String = NativeCore.nativeLog(since, max)
        override fun logAfter(since: Long, max: Int): String = NativeCore.nativeLogAfter(since, max)
        override fun startedAt(): Long = android.os.Process.getStartElapsedRealtime()
        // Splice in the Kotlin-side facts the engine cannot see.
        override fun diagnostics(): String =
            withField(withField(NativeCore.nativeDiagnostics(), "private_dns_strict", "${privateDnsStrict()}"), "lockdown", "$lockdown")
        // While protection is off the lists are loaded for the check (and not on every app
        // open); the answer says whether the engine runs.
        // In turn with the protection's tasks (see [serially]): loading the tables waits on the
        // settings, and a start running meanwhile prepared the engine and loaded them a second
        // time. Binder threads only, never the main thread a task may wait for.
        override fun checkDomain(name: String): String = runBlocking(serial) {
            lifecycle.withLock {
                initialize()
                withField(NativeCore.nativeCheckDomain(name), "running", "$running")
            }
        }
        // Without the page filter the engine answers "no proxy" at once: no tables for that.
        override fun explainHost(host: String): String = runBlocking(serial) {
            lifecycle.withLock {
                if (hostCheckNeedsTables(proxyPort)) initialize()
                withField(withField(NativeCore.nativeExplainHost(host), "running", "$running"), "https_state", "\"$httpsState\"")
            }
        }
        override fun clearLog() = NativeCore.nativeClearLog()
        override fun resetStats() = NativeCore.nativeResetStats()
        override fun saveReport(): String? = Reports.save(this@AdusterVpnService)
        override fun unbypass(host: String): Boolean = NativeCore.nativeUnbypass(host)
        override fun pauseSite(host: String, minutes: Int): Boolean = NativeCore.nativePauseSite(host, minutes)
    }

    /** Private DNS in strict mode: the running monitor's reading, else the system's (a binder thread's call). */
    private fun privateDnsStrict(): Boolean = privateDnsStrictOf(monitor?.privateDnsStrict) { systemPrivateDnsStrict(this) }

    /** Adds one raw JSON field to an object string (the engine returns "{}" before it starts). */
    private fun withField(json: String, key: String, raw: String): String {
        val body = json.trim().removePrefix("{").removeSuffix("}").trim()
        return if (body.isEmpty()) "{\"$key\":$raw}" else "{$body,\"$key\":$raw}"
    }

    /** The browsers as a JSON object of UID to name. */
    private fun browserNames(): String = buildJsonObject {
        HttpsConfig.browsers(this@AdusterVpnService).forEach { put(it.uid.toString(), it.name) }
    }.toString()

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val mode = newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        if (mode != nightMode) {
            nightMode = mode
            chores.launch { StatsWidget.update(this@AdusterVpnService) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        nightMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        Notifications.ensureChannels(this)
        NativeCore.connectivity = getSystemService(ConnectivityManager::class.java)
        val filter = IntentFilter().apply {
            addAction(ACTION_SETTINGS_CHANGED)
            addAction(ACTION_FILTERS_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(KeyChain.ACTION_TRUST_STORE_CHANGED)
        }
        // Not exported: only our own and protected system broadcasts get in.
        registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        // A browser installed, enabled, updated or removed: the proxy's UID set follows at once,
        // without a tunnel rebuild (the port does not change).
        registerReceiver(packages, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }, RECEIVER_NOT_EXPORTED)
        // The DNS thread exited on its own (see NativeCore.onEngineExit).
        NativeCore.engineExitListener = {
            // Read on the exiting thread: the run this exit belongs to (counted before its start,
            // see [EngineRuns.start]).
            val run = engineRuns.now()
            // The DNS thread died (TUN error): without it no app can resolve names. Rebuild.
            serially {
                // A run started since (a reconfigure queued before this) is not torn down for it.
                if (!engineRuns.isCurrent(run)) return@serially
                if (!running) return@serially
                // Revoked (the user, or another VPN took the slot): the engine ended because its
                // tunnel did. onRevoke stops protection; a rebuild here would race it.
                if (prepare(this@AdusterVpnService) != null) return@serially
                // A rebuild re-establishes the tunnel (AOSP keeps the same VPN network unless the
                // allowed/excluded apps change, but every app's DNS is interrupted): an engine
                // that keeps failing must not loop. The window slides, so a
                // rare exit after a minute of running is rebuilt again.
                val now = SystemClock.elapsedRealtime()
                while (engineRebuilds.isNotEmpty() && now - engineRebuilds.first() > ENGINE_REBUILD_WINDOW_MS) engineRebuilds.removeFirst()
                if (engineRebuilds.size >= ENGINE_REBUILDS_MAX) {
                    Log.w(TAG, "DNS engine exited ${engineRebuilds.size + 1} times within a minute; stopping")
                    stopProtection(userInitiated = false, reason = "the DNS engine kept stopping")
                    return@serially
                }
                engineRebuilds.addLast(now)
                Log.w(TAG, "DNS engine exited; rebuilding the tunnel")
                tunSignature = null
                reconfigure()
                if (!running) return@serially
                if (!NativeCore.nativeIsRunning()) {
                    stopProtection(userInitiated = false, reason = "the DNS engine stopped and could not be restarted")
                } else {
                    Timeline.add(this@AdusterVpnService, Timeline.STARTED, "again, after the DNS engine stopped")
                }
            }
        }
        // Only the cheap part here: a UI bind while protection is off must not load the lists.
        serially { prepareEngine() }
    }

    private val packages = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.data?.schemeSpecificPart == null) return
            serially {
                val before = HttpsConfig.browsers(this@AdusterVpnService).map { it.uid }
                HttpsConfig.forgetBrowsers()
                val after = HttpsConfig.browsers(this@AdusterVpnService).map { it.uid }
                if (running && after != before) reconfigure()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        chores.launch { NativeCore.nativeTrimMemory(trimIsSevere(level)) }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == SERVICE_INTERFACE) super.onBind(intent) else binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                // After a start on its way (one waiting on the settings let this run first, found
                // protection off and was then undone by the start).
                serially {
                    if (running) {
                        stopProtection(userInitiated = true, reason = "turned off in the app", startId = startId)
                    } else {
                        // Nothing runs: no "stopped" entry, no core start-up just to stop; only
                        // the wish to stay off is kept (the settings are read first: a fresh
                        // process knew none yet), and a pause it ends goes from memory and the
                        // engine too (a start later in this process found it again).
                        prepareEngine()
                        if (settings.enabled || settings.pausedUntil != 0L) settings = store.updateOrKeep(settings) { it.copy(enabled = false, pausedUntil = 0) }
                        if (pausedUntil != 0L) {
                            pausedUntil = 0
                            pauseDeadlineBoot = 0
                            scheduleResume(0)
                            initEngine()
                        }
                        withContext(Dispatchers.Main) { endStopped(startId) }
                    }
                }
                return START_NOT_STICKY
            }
            // The card was swiped away (Android 14+ lets users dismiss even a foreground service's
            // card): it comes straight back while protection runs; the service is the only way to
            // pause or turn it off from outside the app, so the card must stay.
            // A start on its way keeps its card too (ended here, the service went under it).
            ACTION_RENOTIFY -> {
                if (staysSticky(running, startsQueued.get())) {
                    // This command does not end itself: a stop or failed start after it ends the
                    // service by its id (theirs alone, older, would leave it started and sticky).
                    reposted = startId
                    // In turn with starts and stops and off the main thread (a binder call, and a
                    // post Android may refuse while the VPN is being revoked): a start on its way
                    // posts its card first, and one that failed leaves nothing to put back.
                    serially {
                        if (running) showProtectionNotification() else withContext(Dispatchers.Main) { endStopped(startId) }
                    }
                    return START_STICKY
                }
                endStopped(startId)
                return START_NOT_STICKY
            }
            // Notification actions and the end-of-pause alarm act on running protection. If it is
            // not running (stopped meanwhile, or the process was gone), the service started just
            // for them ends again: as a sticky service it would be restarted later and switch
            // protection on by itself.
            // Sticky while protection runs or a start is on its way; a sticky restart after a
            // stop meanwhile checks the setting before it starts anything.
            ACTION_PAUSE, ACTION_RESUME -> {
                val sticky = staysSticky(running, startsQueued.get())
                serially {
                    if (intent.action == ACTION_PAUSE) {
                        if (running) pause(intent.getIntExtra(EXTRA_MINUTES, 0))
                    } else {
                        resume(auto = intent.getBooleanExtra(EXTRA_AUTO, false))
                    }
                    if (!running) withContext(Dispatchers.Main) { endStopped(startId) }
                }
                return if (sticky) START_STICKY else START_NOT_STICKY
            }
            else -> {
                // ACTION_START, Always-on VPN (SERVICE_INTERFACE) or a sticky restart (null intent).
                try {
                    postCard(foreground = true)
                } catch (e: RuntimeException) {
                    // Android 14+ refuses a systemExempted service once the VPN consent is gone
                    // (another VPN app took the slot while :core was dead, and Android restarted
                    // it): ask for consent again instead of crashing in a loop.
                    Log.w(TAG, "foreground start refused: $e")
                    Notifications.showRevoked(this)
                    recordRefusedStart()
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                val from = when (intent?.action) {
                    null -> "restarted by Android"
                    SERVICE_INTERFACE -> "by Always-on VPN"
                    else -> intent.getStringExtra(EXTRA_FROM) ?: "from the app"
                }
                val counted = java.util.concurrent.atomic.AtomicBoolean(true)
                startsQueued.incrementAndGet()
                scope.launch {
                    try {
                        lifecycle.withLock {
                            ownStartCount = counted
                            try {
                                startProtection(from, startId, restart = intent == null)
                            } finally {
                                ownStartCount = null
                            }
                        }
                    } finally {
                        if (counted.getAndSet(false)) startsQueued.decrementAndGet()
                    }
                }
            }
        }
        return START_STICKY
    }

    /**
     * A start Android refused before it could run: when protection was on (the timeline's last
     * entry is no stop), Home and Diagnostics say why it is off now, after a stop the timeline
     * missed. Off the main thread (a binder call, file reads and synced writes), on a thread of
     * its own: the service's end, right after, cancels its scopes.
     */
    private fun recordRefusedStart() {
        Thread({
            runCatching {
                if (Timeline.read(this).lastOrNull()?.event == Timeline.STOPPED) return@runCatching
                val reason = if (prepare(this) != null) "the VPN permission is missing" else "Android did not let it start"
                Timeline.noteUnrecordedStop(this)
                Timeline.add(this, Timeline.STOPPED, reason, code = "failure")
            }
        }, "timeline").start()
    }

    override fun onRevoke() {
        // The user switched us off in system settings, or another VPN took the slot.
        val id = latestStartId
        serially {
            stopProtection(userInitiated = true, reason = "turned off in system settings, or another VPN took over", startId = id)
            Notifications.showRevoked(this@AdusterVpnService)
        }
    }

    override fun onDestroy() {
        NativeCore.engineExitListener = null
        unregisterReceiver(receiver)
        unregisterReceiver(packages)
        monitor?.stop()
        // Also what a start cut short by the end of the service had brought up before it counted
        // as running (the proxy first): nothing else stops it in this process.
        // (Stopping the engine stops the proxy too.)
        if (running || NativeCore.nativeIsRunning()) NativeCore.nativeStop() else NativeCore.nativeProxyStop()
        running = false
        NativeCore.nativePersist()
        scope.cancel()
        chores.cancel()
        refreshSurfaces()
        super.onDestroy()
    }

    /** Settings and engine configuration only: what Home and the widget read while protection is off. */
    private suspend fun prepareEngine() {
        if (engineReady) return
        settings = store.data.first()
        // A timed pause that outlived the last process is anchored to the boot clock now, with
        // the same rest the engine is given (see [pauseDeadline]).
        pausedUntil = settings.pausedUntil
        pauseDeadlineBoot = pauseDeadline(pausedUntil, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        initEngine()
        engineReady = true
        // While the screen is off the engine closes encrypted DNS connections as soon as no query
        // is on them; it learns the screen's state here, once, and from each screen-on and
        // screen-off. Read in turn with those chores, so the last change wins.
        chores.launch {
            if (getSystemService(PowerManager::class.java)?.isInteractive == false) NativeCore.nativeScreenOff() else NativeCore.nativeScreenOn()
        }
        // This process starts: if the last one ended while protecting, the timeline says so now
        // (Home explains why it is off), not only at the next start of protection.
        noteUnrecordedStop()
    }

    /**
     * The filter tables: installed on the very first run, then loaded. Never waits long for the
     * list lock (a compile in the main process holds it for seconds): without it, protection
     * starts with the tables already on disk and a compile job is asked for.
     */
    private suspend fun initialize() {
        if (initialized) return
        prepareEngine()
        if (FilterUpdater.ensureInstalled(this, settings) == null) {
            Log.w(TAG, "filter lock busy; starting with the tables on disk")
            app.aduster.filters.FilterJobs.compile(this)
        }
        loadFilters(dns = true, web = true)
        initialized = true
    }

    /**
     * Loads the compiled engines that changed: the DNS table (with the user's rules) and/or the
     * page engine. Reloading the page engine for a DNS-only update would rebuild it in memory
     * for nothing.
     */
    private fun loadFilters(dns: Boolean, web: Boolean) {
        val store = FilterStore(this)
        if (dns) {
            val rules = settings.userRules
            val r = NativeCore.nativeLoadFilters(store.dnsTable.path, rules)
            Log.i(TAG, "filters loaded: $r")
            if (dnsTableLoaded(r)) loadedUserRules = rules else askRebuild("dns_rebuild_for", "DNS table not loaded")
        }
        if (web && proxyPort > 0 && store.webTable.exists()) {
            Log.i(TAG, "web engine: " + NativeCore.nativeReloadWeb(store.webTable.path, store.resourcePaths(this)))
            checkWebEngine()
        }
    }

    /**
     * A `web.dat` the proxy could not load (format drift, a truncated file) would leave browsers
     * without page filtering, silently: a rebuild is asked for, at most once per app
     * version (a compiler that keeps producing an unloadable file must not loop).
     */
    private fun checkWebEngine() {
        if (proxyPort <= 0 || !FilterStore(this).webTable.exists() || NativeCore.nativeWebLoaded()) return
        askRebuild("web_rebuild_for", "page engine not loaded")
    }

    /**
     * Asks the main process for a forced rebuild of the filter engines, at most once per app
     * version under [key] (a compiler that keeps producing an unloadable file must not loop).
     * A DNS table that did not load leaves every lookup unfiltered under "Protected" until the
     * next list update.
     */
    private fun askRebuild(key: String, why: String) {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val prefs = getSharedPreferences("core_state", MODE_PRIVATE)
        if (prefs.getLong(key, -1) == version) return
        prefs.edit().putLong(key, version).apply()
        Log.w(TAG, "$why; asking for a rebuild")
        app.aduster.filters.FilterJobs.compile(this, force = true)
    }

    /** Warns (once per state change) when lockdown mode would cut everything but DNS. */
    private fun checkLockdown() {
        val now = running && isLockdownEnabled
        if (now == lockdown) return
        lockdown = now
        if (now) Notifications.showLockdown(this) else Notifications.cancelLockdown(this)
    }

    /**
     * Starts/updates the browsers' page filter when enabled and the certificate is trusted; returns
     * its port or 0. Cheap when nothing changed: the trust check is cached (invalidated by
     * trust-store broadcasts), the CA key is decrypted once per process, and an unchanged config
     * never reaches the native side.
     */
    private fun startProxy(s: Settings): Int {
        val enabled = s.httpsFiltering && HttpsConfig.available
        val uids = if (enabled) HttpsConfig.browsers(this).map { it.uid } else emptyList()
        val fingerprint = if (enabled) CaManager.fingerprint(this) else null
        val trusted = enabled && (CaManager.rememberedTrust(caTrusted, fingerprint) ?: CaManager.isInstalled(this).also {
            caTrusted = fingerprint?.let { f -> f to it }
            caCheckedAt = SystemClock.elapsedRealtime()
        })
        // Every failure goes through the same stop: a proxy left running with an old config
        // after the port went to 0 would be a stale listener.
        fun off(state: String): Int {
            httpsState = state
            if (proxyPort > 0 || proxySignature != null) NativeCore.nativeProxyStop()
            proxySignature = null
            return 0
        }
        HttpsConfig.blocker(HttpsConfig.available, s.httpsFiltering, uids.isNotEmpty(), enabled && CaManager.exists(this), trusted)?.let { return off(it) }
        val cert = CaManager.certPem(this) ?: return off("ca_missing")
        val store = FilterStore(this)
        val exclusions = HttpsConfig.exclusions(this, s)
        val web = if (store.webTable.exists()) store.webTable.path else ""
        val resources = store.resourcePaths(this)
        // Thousands of never-decrypt hosts (AdGuard's lists): their hash stands for them.
        val signature = "$uids|${exclusions.size}:${exclusions.hashCode()}|$web|$resources|${cert.hashCode()}"
        if (proxyPort > 0 && signature == proxySignature) return proxyPort
        // The private key is unwrapped only for this hand-off and not kept (the core keeps it
        // only inside its certificate authority). Certificate and key are read together and
        // must belong together: leaves signed by another key would fail in the browser on every
        // site; then the browser goes direct instead.
        val ca = CaManager.load(this) ?: return off("ca_key_unreadable")
        if (!CaManager.keyMatches(ca)) return off("ca_mismatch")
        val cfg = buildJsonObject {
            put("port", TunConfig.PROXY_PORT)
            put("ca_cert_pem", ca.certPem)
            put("ca_key_pem", ca.keyPem)
            putJsonArray("filter_uids") { uids.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("exclusions") { exclusions.forEach { add(JsonPrimitive(it)) } }
            put("web_engine", web)
            put("resources", resources)
        }
        val port = NativeCore.nativeProxyStart(cfg.toString())
        if (port <= 0) return off("start_failed")
        proxySignature = signature
        httpsState = "on"
        proxyPort = port
        checkWebEngine()
        return port
    }

    /** A timed pause has run out (by the boot clock when this process set it). */
    private fun pauseOver(): Boolean = pauseOverAt(pausedUntil, pauseDeadlineBoot, System.currentTimeMillis(), SystemClock.elapsedRealtime())

    /** (Re)configures the engine from [settings]; remembers the UTC offset "today" was based on. */
    private fun initEngine() {
        tzOffset = TimeZone.getDefault().getOffset(System.currentTimeMillis())
        // The engine gets what is left of a timed pause; it keeps its own boot-clock deadline.
        val left = when {
            settings.pausedUntil == 0L -> 0L
            settings.pausedUntil == Long.MAX_VALUE -> Long.MAX_VALUE
            pauseDeadlineBoot > 0 -> (pauseDeadlineBoot - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            else -> (settings.pausedUntil - System.currentTimeMillis()).coerceAtLeast(0)
        }
        NativeCore.nativeInit(EngineConfig.json(this, settings, left))
    }

    /**
     * Posts the card for the current state (protected or paused); called only on state changes.
     * A post Android refuses (the VPN being revoked meanwhile) is logged: thrown, it ended this
     * process, or stopped a start that was otherwise up.
     */
    private fun showProtectionNotification() {
        try {
            postCard(foreground = false)
        } catch (e: RuntimeException) {
            Log.w(TAG, "card not posted: $e")
        }
    }

    /**
     * Posts the card. Xiaomi's SystemUI folds the card out of sight (its status icon too) when an
     * update arrives for a card first posted over 6 h ago (`mHistoricalFoldingTimeout`; the system
     * still lists it as active). An update keeps the first post's time, so even a periodic re-post
     * folds an old card (its `FoldLogger` logs "logFoldLater" right after the update). A card
     * that is gone or older than [CARD_RENEW_MS] is therefore posted as a
     * new notification under the other id: `startForeground` with a new id makes it the
     * service's card and Android removes the old one. A younger card is updated in place.
     * [foreground]: the call must be `startForeground` (a start command).
     */
    @Synchronized
    private fun postCard(foreground: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        val notification = Notifications.protection(this, pauseEnd())
        card.post(
            shown = nm.activeNotifications.any { it.id == card.id },
            now = SystemClock.elapsedRealtime(),
            foreground = foreground,
            renewAfter = CARD_RENEW_MS,
            show = { id, viaForeground ->
                if (!viaForeground) {
                    nm.notify(id, notification)
                } else if (Build.VERSION.SDK_INT >= 34) {
                    // The type exists from Android 14; before it the manifest's type applies.
                    startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
                } else {
                    startForeground(id, notification)
                }
            },
            // Android removes the old card when the id changes; this only makes sure.
            cancel = { nm.cancel(it) },
        )
    }

    /**
     * The card on screen-on: posted again if it is gone (swiped away, or removed by the system),
     * renewed as a new notification if it is old (see [postCard]). Runs only on screen-on (no
     * timer, no wakeup); a young card is left alone. Under the card's lock, as [postCard]: the
     * card's id and age are read and changed together.
     */
    @Synchronized
    private fun ensureProtectionNotification() {
        val shown = getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == card.id }
        if (!shown || SystemClock.elapsedRealtime() - card.bornAt >= CARD_RENEW_MS) showProtectionNotification()
    }

    /**
     * [from]: who started it, for the timeline; [startId]: its command; [restart]: Android
     * restarted the sticky service (no command). A failure on the way (an I/O error not handled
     * where it happened) is taken down here like any stop nobody asked for (tunnel, engine, card;
     * the user is told), still in this start's turn: cleaned up later, it could stop a start that
     * came after it.
     */
    private suspend fun startProtection(from: String, startId: Int, restart: Boolean) {
        try {
            startSteps(from, startId, restart)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "protection start failed", e)
            stopProtection(userInitiated = false, reason = "an internal error (${e.javaClass.simpleName})", startId = startId)
        }
    }

    private suspend fun startSteps(from: String, startId: Int, restart: Boolean) {
        prepareEngine()
        if (restart && !running && !settings.enabled) {
            // Restarted after the user turned protection off (a command answered "sticky" just
            // before the stop): nothing starts and no list is loaded; the card and the service go.
            withContext(Dispatchers.Main) { endStopped(startId) }
            return
        }
        initialize()
        if (running) {
            reconfigure()
            return
        }
        if (prepare(this) != null) {
            // VPN consent is missing (never given, or revoked): the UI has to ask again.
            stopProtection(userInitiated = false, reason = "the VPN permission is missing", notify = false, startId = startId)
            Notifications.showRevoked(this)
            return
        }
        if (!intact) {
            // Trying again cannot help: the notification does not offer it, and Home says why.
            val reason = "this copy of Aduster was modified; install it from its official release"
            stopProtection(userInitiated = false, reason = reason, notify = false, startId = startId)
            Notifications.showStopped(this, reason, retry = false)
            return
        }
        // The network first: the engine's first lookups go to its resolvers (they failed with "no
        // upstream DNS servers" and recorded a network loss that never happened).
        monitor = NetworkMonitor(this).also { it.start() }
        proxyPort = startProxy(settings)
        val tun = buildTun(settings)
        if (tun == null || !startEngine(tun)) {
            stopProtection(userInitiated = false, reason = "the tunnel could not be set up", startId = startId)
            return
        }
        running = true
        noteUnrecordedStop()
        Timeline.add(this, Timeline.STARTED, from)
        // A pause that outlived a stop (an app update, a process end) opens again in the
        // timeline, so its Resume has a pause to close; one that ran out meanwhile is simply
        // over.
        // Both clocks read once: a pause that ends between two readings must not be "still
        // paused" with no end to show.
        val (nowWall, nowBoot) = System.currentTimeMillis() to SystemClock.elapsedRealtime()
        when (pauseAtStart(pausedUntil, pauseOverAt(pausedUntil, pauseDeadlineBoot, nowWall, nowBoot))) {
            PauseAtStart.STILL_PAUSED -> {
                Timeline.add(this, Timeline.PAUSED, "still paused")
                // A wall clock moved while protection was off: the end every screen shows
                // (Home and Diagnostics read the saved one) follows the boot-clock end.
                val end = realignedPauseEnd(pausedUntil, pauseDeadlineBoot, nowWall, nowBoot)
                if (end != pausedUntil) {
                    settings = store.updateOrKeep(settings) { it.copy(pausedUntil = end) }
                    pausedUntil = end
                }
            }
            PauseAtStart.ENDED -> {
                settings = store.updateOrKeep(settings) { it.copy(pausedUntil = 0) }
                pausedUntil = 0
                pauseDeadlineBoot = 0
                initEngine()
            }
            PauseAtStart.NONE -> {}
        }
        Notifications.cancelStopped(this)
        checkLockdown()
        // The notification was posted before settings were loaded; say what is actually on,
        // paused included (a restart during a pause keeps it). Alarms do not survive a reboot:
        // a timed pause gets its end-of-pause alarm again.
        showProtectionNotification()
        scheduleResume(pauseDeadlineBoot)
        if (!settings.enabled) settings = store.updateOrKeep(settings) { it.copy(enabled = true) }
        refreshSurfaces()
        // A pause that ran out during the writes above has no alarm left (it was past when set):
        // it ends now.
        if (pausedUntil != 0L && pausedUntil != Long.MAX_VALUE && pauseOver()) resume(auto = true)
    }

    /** A stop of this process while protecting that the timeline does not have yet (see [Timeline.noteUnrecordedStop]). */
    private fun noteUnrecordedStop() = Timeline.noteUnrecordedStop(this)

    /**
     * [reason] goes to the timeline; a stop nobody asked for is also announced ([notify]):
     * otherwise protection could be off for hours without anyone noticing. [startId]: the
     * command that stops (a stop without one, such as a failed rebuild, passes the newest);
     * In a start's turn, the stop ends that start (see [endsAfterStop]).
     */
    private suspend fun stopProtection(userInitiated: Boolean, reason: String, notify: Boolean = true, startId: Int = latestStartId) {
        // A pause ended by turning off is closed in the timeline first. Only turning off ends a
        // pause: after any other stop it goes on when protection starts again.
        if (running && pausedUntil != 0L && userInitiated) Timeline.add(this, Timeline.RESUMED, "turned off", code = "off")
        Timeline.add(this, Timeline.STOPPED, reason, code = stopCode(reason, userInitiated))
        if (!userInitiated && notify) Notifications.showStopped(this, reason)
        monitor?.stop()
        monitor = null
        // Also an engine a failed start left running before it was marked as running.
        if (running || NativeCore.nativeIsRunning()) NativeCore.nativeStop()
        NativeCore.nativeProxyStop()
        proxyPort = 0
        proxySignature = null
        httpsState = "off"
        running = false
        tunSignature = null
        checkLockdown()
        if (userInitiated && (settings.enabled || settings.pausedUntil != 0L)) {
            settings = store.updateOrKeep(settings) { it.copy(enabled = false, pausedUntil = 0) }
            pausedUntil = 0
            pauseDeadlineBoot = 0
            initEngine()
        }
        scheduleResume(0)
        refreshSurfaces()
        withContext(Dispatchers.Main) {
            // Not while a "Turn on" waits behind this stop: it must find the service alive and
            // its card up. The newest id ([startId] by default) may be that start's own.
            // A start whose turn this is gives its own place in [startsQueued] back here, on the
            // main thread with the decision: a card re-post after this must not count it as a
            // start still on its way (it would put the card back, sticky, over protection that is off).
            if (endsAfterStop(running, startsQueued, ownStartCount)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(maxOf(startId, reposted))
            }
        }
    }

    /**
     * Ends command [startId], which found protection off, with its card (see [endsAfterStop]: a
     * start ending this way gives its place back first). Main thread.
     */
    private fun endStopped(startId: Int) {
        if (!endsAfterStop(running, startsQueued, ownStartCount)) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(maxOf(startId, reposted))
    }

    /** The timeline's machine code for a stop (Diagnostics tests codes, not texts). */
    private fun stopCode(reason: String, userInitiated: Boolean): String = when {
        reason == "turned off in the app" -> "user_off"
        reason.startsWith("turned off in system settings") -> "revoked"
        userInitiated -> "user_off"
        else -> "failure"
    }

    /** Pauses for [minutes], or until Resume when 0. */
    private suspend fun pause(minutes: Int) {
        Timeline.add(this, Timeline.PAUSED, if (minutes > 0) "for $minutes min" else "until you resume")
        if (minutes > 0) setPause(System.currentTimeMillis() + minutes * 60_000L, SystemClock.elapsedRealtime() + minutes * 60_000L) else setPause(Long.MAX_VALUE, 0)
    }

    /** [auto]: the end-of-pause alarm or a screen-on after it ran out, not the user. */
    private suspend fun resume(auto: Boolean) {
        // A late alarm for a pause that was already resumed changes nothing. An early one (the
        // wall clock was moved forward past the end) leaves the pause running to its boot-clock
        // end, and the end every screen shows moves with the clock, so none says "Protected"
        // while filtering is still paused.
        // Both clocks read once: a pause that ends between two readings must not be realigned to
        // "now" (an alarm at once, cancelled as past) instead of resumed.
        val (nowWall, nowBoot) = System.currentTimeMillis() to SystemClock.elapsedRealtime()
        val over = pauseOverAt(pausedUntil, pauseDeadlineBoot, nowWall, nowBoot)
        if (auto && (pausedUntil == 0L || !over)) {
            val end = realignedPauseEnd(pausedUntil, pauseDeadlineBoot, nowWall, nowBoot)
            if (end != pausedUntil) {
                // The alarm is on the boot clock: only the shown end moves.
                settings = store.updateOrKeep(settings) { it.copy(pausedUntil = end) }
                pausedUntil = end
                if (running) showProtectionNotification()
                refreshSurfaces()
            }
            return
        }
        if (resumeIsLogged(running, pausedUntil)) Timeline.add(this, Timeline.RESUMED, if (auto) "the pause ran out" else "by you", code = if (auto) "auto" else "user")
        setPause(0, 0)
    }

    /**
     * [until]: the shown end (0: none, [Long.MAX_VALUE]: until Resume); [deadlineBoot]: a timed
     * pause's boot-clock end. Both change together once the write is done: the card, tile and
     * widget never see a new boot end with an old shown end (an old end on a wall clock set back
     * read as paused again for a moment), and a settings reload during the write finds the
     * stored end equal to the one in memory (set before the write, the old stored end read as
     * another process's change and cleared the pause).
     */
    private suspend fun setPause(until: Long, deadlineBoot: Long) {
        settings = store.updateOrKeep(settings) { it.copy(pausedUntil = until) }
        pausedUntil = until
        pauseDeadlineBoot = deadlineBoot
        initEngine()
        scheduleResume(deadlineBoot)
        if (running) showProtectionNotification()
        refreshSurfaces()
    }

    /**
     * The pause itself needs no timer (the engine keeps a boot-clock deadline), but the card and
     * the timeline must say when it ended, and browser connections opened during it are closed
     * (the engine refilters when a pause ends). For a timed pause one alarm at its end does
     * that (a pause until Resume has none); it is not a wake-up alarm: if the phone sleeps then,
     * it runs at the next wake, and a screen-on catches up even earlier. It is set on the boot
     * clock ([deadlineBoot]; 0 cancels it), as the engine's deadline is, so a wall clock moved
     * meanwhile cannot make it come early or late.
     * The window keeps it within a minute of the end instead of the inexact batching of `set`.
     */
    private fun scheduleResume(deadlineBoot: Long) {
        val am = getSystemService(android.app.AlarmManager::class.java)
        val pi = PendingIntent.getService(
            this, 6, Intent(this, AdusterVpnService::class.java).setAction(ACTION_RESUME).putExtra(EXTRA_AUTO, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (deadlineBoot > SystemClock.elapsedRealtime()) am.setWindow(android.app.AlarmManager.ELAPSED_REALTIME, deadlineBoot, 60_000L, pi) else am.cancel(pi)
    }

    private suspend fun reloadSettings() {
        settings = store.data.first()
        if (settings.pausedUntil != pausedUntil) {
            // A pause written by another process: anchored to the boot clock as it is read.
            pausedUntil = settings.pausedUntil
            pauseDeadlineBoot = pauseDeadline(pausedUntil, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            if (running) scheduleResume(pauseDeadlineBoot)
        }
        if (!engineReady) return
        initEngine()
        // The user may just have installed the certificate: a cached "not trusted" is checked
        // again on every settings change while it is false (cheap).
        if (caTrusted?.second == false && settings.httpsFiltering) caTrusted = null
        // List changes are compiled by a job in the main process, which then sends
        // FILTERS_CHANGED; compiling here (hundreds of thousands of lines) would hold this
        // process's memory and its command queue (Pause/Resume) for seconds. The user's rules
        // are small and loaded with the table: compared with the ones the engine has (see
        // [userRulesToLoad]).
        if (userRulesToLoad(initialized, loadedUserRules, settings.userRules)) loadFilters(dns = true, web = false)
        if (running) reconfigure()
    }

    /**
     * Rebuilds the tunnel only if something it was built from changed (routes, app exclusions,
     * proxy). Only while protection runs: called after a stop, it would build a tunnel and start
     * the DNS engine under a protection shown as off, with no network monitor and no card.
     */
    private suspend fun reconfigure() {
        if (!running) return
        checkLockdown()
        proxyPort = startProxy(settings)
        val (step, tun) = planTunnel(signature(settings), { tunSignature }) { buildTun(settings) }
        when (step) {
            TunnelStep.KEEP -> {}
            TunnelStep.STOP -> stopProtection(userInitiated = false, reason = "the tunnel could not be set up")
            // nativeStart stops (and joins) the old engine first, then starts the new one on the
            // new descriptor: DNS pauses for that moment only. If the new one does not start, no
            // engine runs: protection stops instead of showing Protected with no DNS.
            TunnelStep.REPLACE -> if (!startEngine(tun!!)) stopProtection(userInitiated = false, reason = "the DNS engine could not be restarted")
        }
    }

    private fun signature(s: Settings) = "${s.blockDnsBypass}|${s.excludedApps.sorted()}|$proxyPort"

    private fun buildTun(s: Settings): ParcelFileDescriptor? {
        val b = Builder()
            .setSession("Aduster")
            .setMtu(TunConfig.MTU)
            .setBlocking(false)
            // Inherit meteredness from the real network instead of marking everything metered.
            .setMetered(false)
            .addAddress(TunConfig.ADDRESS_V4, 32)
            .addAddress(TunConfig.ADDRESS_V6, 128)
            .addDnsServer(TunConfig.DNS_V4)
            .addDnsServer(TunConfig.DNS_V6)
            .addRoute(TunConfig.DNS_V4, 32)
            .addRoute(TunConfig.DNS_V6, 128)
            .setConfigureIntent(
                PendingIntent.getActivity(this, 13, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (s.blockDnsBypass) {
            TunConfig.PUBLIC_DNS_V4.forEach { b.addRoute(it, 32) }
            TunConfig.PUBLIC_DNS_V6.forEach { b.addRoute(it, 128) }
        }
        if (proxyPort > 0) {
            b.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", proxyPort, HttpsConfig.PROXY_BYPASS))
        }
        // Our own sockets (upstream DNS, list downloads) must use the real network.
        b.addDisallowedApplication(packageName)
        for (pkg in s.excludedApps) {
            try {
                b.addDisallowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return try {
            b.establish().also { if (it != null) tunSignature = signature(s) }
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e)
            null
        }
    }

    private fun startEngine(tun: ParcelFileDescriptor): Boolean {
        val fd = tun.detachFd()
        if (engineRuns.start { NativeCore.nativeStart(fd) }) return true
        ParcelFileDescriptor.adoptFd(fd).close()
        return false
    }

    private fun refreshSurfaces() {
        TileService.requestListeningState(this, ComponentName(this, ProtectionTileService::class.java))
        StatsWidget.update(this)
    }
}
