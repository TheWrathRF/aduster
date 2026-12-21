package app.aduster.ui.log

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Process
import android.widget.Toast
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import app.aduster.filters.FilterCatalog
import app.aduster.https.HttpsConfig
import app.aduster.settings.Settings
import app.aduster.ui.LogItem
import app.aduster.ui.MainViewModel
import app.aduster.ui.QueryAction
import app.aduster.ui.SiteCheck
import app.aduster.ui.Sub
import app.aduster.ui.appName
import app.aduster.ui.clock
import app.aduster.ui.common.ActionButton
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.AppIcon
import app.aduster.ui.common.ChoiceSheet
import app.aduster.ui.common.ClearLogDialog
import app.aduster.ui.common.Corners
import app.aduster.ui.common.FilterChip
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.Haptics
import app.aduster.ui.common.InputField
import app.aduster.ui.common.InputKind
import app.aduster.ui.common.Motion
import app.aduster.ui.common.PillButton
import app.aduster.ui.common.ScreenTitle
import app.aduster.ui.common.SheetRow
import app.aduster.ui.common.TextAction
import app.aduster.ui.common.UnderlineTabs
import app.aduster.ui.counted
import app.aduster.ui.filters.NEVER_DECRYPT_ADDED
import app.aduster.ui.filters.filterAgainText
import app.aduster.ui.fmt
import app.aduster.ui.micros
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

private val KINDS = listOf("All", "Blocked", "Allowed")

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LogScreen(vm: MainViewModel, open: (Sub) -> Unit = {}) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val view = LocalView.current
    val entries by vm.log.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val labels by vm.labels.collectAsStateWithLifecycle()
    val browsers by vm.browserUids.collectAsStateWithLifecycle()
    // A browser installed while the app ran belongs in Browsers and Pages from the next look.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshBrowsers() }
    // Kept across tab switches and recreation.
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableIntStateOf(0) }
    val activeKind = kind.coerceIn(0, KINDS.lastIndex)
    var inBrowsers by rememberSaveable { mutableStateOf(false) }
    var pages by rememberSaveable { mutableStateOf(false) }
    var app by rememberSaveable { mutableStateOf<Int?>(null) }
    var appDialog by rememberSaveable { mutableStateOf(false) }
    var optionsSheet by rememberSaveable { mutableStateOf(false) }
    var daySheet by rememberSaveable { mutableStateOf(false) }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    var clearDialog by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<LogLine.Query?>(null) }
    val iconVersion by vm.iconVersion.collectAsStateWithLifecycle()
    val pendingFilter by vm.pendingLogFilter.collectAsStateWithLifecycle()
    LaunchedEffect(pendingFilter) {
        val req = pendingFilter ?: return@LaunchedEffect
        query = req.query
        app = req.appUid
        kind = 0
        inBrowsers = false
        pages = false
        vm.consumeLogFilter()
    }

    // Poll only while this screen is shown (not while the app sits in the background), and not
    // at all while the log is off.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, s.logEnabled) {
        if (!s.logEnabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                vm.pollLog()
                delay(1000)
            }
        }
    }

    // The ledger is rebuilt at every poll over up to 10,000 entries: off the main thread. Null
    // until the first one is ready (no "Nothing logged yet" flash). Skip full rebuilds when only
    // new non-matching tail entries arrived under unchanged filter criteria.
    var ledger by remember { mutableStateOf(LedgerCache()) }
    val logRead by vm.logRead.collectAsStateWithLifecycle()
    val clearVersion by vm.logClearVersion.collectAsStateWithLifecycle()
    var lastClearVersion by rememberSaveable { mutableIntStateOf(clearVersion) }
    LaunchedEffect(entries, query, activeKind, inBrowsers, pages, app, labels, browsers, logRead, clearVersion) {
        // Capture immutable snapshots for this effect invocation so a suspend/resume across a
        // state change never publishes old rows against a newer `entries` list.
        val snapEntries = entries
        val snapQuery = query
        val snapKind = activeKind
        val snapInBrowsers = inBrowsers
        val snapPages = pages
        val snapApp = app
        val snapLabels = labels
        val snapBrowsers = browsers
        val snapLogRead = logRead
        val snapClearVersion = clearVersion
        // Not read from the core yet: an empty log is not "Nothing logged yet".
        if (snapEntries.isEmpty() && !snapLogRead) return@LaunchedEffect
        val filterKey = listOf(snapQuery, snapKind, snapInBrowsers, snapPages, snapApp, snapLabels, snapBrowsers, snapClearVersion)
        val cur = ledger
        val cleared = cur.filterKey != null && cur.filterKey.lastOrNull() != snapClearVersion
        if (cleared) {
            ledger = LedgerCache()
        }
        val rebuild = cleared || shouldRebuildLedger(cur.entries, snapEntries, cur.filterKey != filterKey || cur.rows == null) { e ->
            logMatches(e, snapKind, snapInBrowsers, snapPages, snapApp, snapQuery, snapBrowsers) { uid -> appName(snapLabels, uid) }
        }
        if (!rebuild) {
            ledger = cur.copy(entries = snapEntries, filterKey = filterKey)
            return@LaunchedEffect
        }
        val built = withContext(Dispatchers.Default) {
            ledgerOf(snapEntries.filter { logMatches(it, snapKind, snapInBrowsers, snapPages, snapApp, snapQuery, snapBrowsers) { uid -> appName(snapLabels, uid) } })
        }
        ledger = LedgerCache(rows = built, entries = snapEntries, filterKey = filterKey)
    }
    val rows = ledger.rows
    val lines = rows.orEmpty()

    // New rows: at the top of the list they slide in; further down the list stays put and the
    // line above it counts them instead.
    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val scope = rememberCoroutineScope()
    if (clearDialog) ClearLogDialog(vm.viewModelScope, { vm.clearLog() }) { clearDialog = false }
    val undoBar = remember { SnackbarHostState() }
    // Saved with the list's place: coming back to the tab (or turning the phone) found it pinned
    // again and jumped to the top.
    var pinnedTop by rememberSaveable { mutableStateOf(listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 24) }
    var seenSeq by rememberSaveable { mutableLongStateOf(0L) }
    val topSeq = topKeyOf(lines)
    // Pinned while the user's scroll ends at the top: read during the scroll and once more where
    // a fling comes to rest (read only while scrolling, a fling ending at the top left it unpinned).
    LaunchedEffect(listState) {
        var wasScrolling = false
        snapshotFlow { Triple(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, listState.isScrollInProgress) }
            .collect { (i, o, scrolling) ->
                if (scrolling || wasScrolling) pinnedTop = i == 0 && o < 24
                wasScrolling = scrolling
            }
    }
    // "Top" instead of a count of new rows: the entries' numbers start from the boot clock, so
    // after a reboot older rows can carry higher numbers and any count said "N new" wrongly.
    val awayFromTop by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset >= 24 } }
    LaunchedEffect(clearVersion) {
        if (clearVersion != lastClearVersion) {
            lastClearVersion = clearVersion
            pinnedTop = true
            seenSeq = 0L
            listState.scrollToItem(0)
        }
    }
    LaunchedEffect(entries.isEmpty(), logRead, rows != null, topSeq) {
        if (rows == null && entries.isNotEmpty()) return@LaunchedEffect
        val next = logPinAfterUpdate(LogScrollPin(pinnedTop, seenSeq), entries.isEmpty(), logRead, topSeq)
        val wasPinned = pinnedTop
        pinnedTop = next.pinnedTop
        seenSeq = next.seenSeq
        if ((entries.isEmpty() && logRead) || (wasPinned && next.pinnedTop)) {
            listState.scrollToItem(0)
        }
    }
    // A changed filter starts at the top; coming back to the tab keeps the place.
    var lastFilters by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(query, activeKind, inBrowsers, pages, app) {
        val key = "$query|$activeKind|$inBrowsers|$pages|$app"
        if (lastFilters.isNotEmpty() && lastFilters != key) {
            pinnedTop = true
            seenSeq = topSeq
            listState.scrollToItem(0)
        }
        lastFilters = key
    }
    val extraActive = inBrowsers || pages || app != null

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Log") {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "Log options") { optionsSheet = true }
                    .semantics { contentDescription = "Log options" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(AdIcons.More, null, tint = p.text2, modifier = Modifier.size(22.dp))
            }
        }
        if (s.logEnabled) {
        InputField(query, { query = it }, "Search domains or apps", Modifier.fillMaxWidth().padding(horizontal = Gutter), icon = AdIcons.Search, kind = InputKind.SEARCH)
        Spacer(Modifier.height(4.dp))
        UnderlineTabs(
            options = KINDS,
            selected = activeKind,
            onSelect = { kind = it },
            trailing = {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClickLabel = if (showFilters) "Hide filters" else "Show filters") { showFilters = !showFilters }
                        .semantics { contentDescription = "Filter log" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AdIcons.Tune, null, tint = if (extraActive || showFilters) p.accent else p.text2, modifier = Modifier.size(20.dp))
                }
            },
        )
        }
        if (s.logEnabled && (showFilters || extraActive)) {
            FlowRow(
                Modifier.fillMaxWidth().padding(start = Gutter, end = Gutter, top = 8.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                // All the chips while the bar is open; folded, only those in use, so what narrows
                // the Log stays in view and can be cleared.
                if (showFilters || inBrowsers) FilterChip("Browsers", inBrowsers) { inBrowsers = it }
                if (showFilters || pages) FilterChip("Pages", pages) { pages = it }
                if (showFilters || app != null) {
                    AppFilter(app?.let { appName(labels, it) }, enabled = app != null || entries.any { !it.action.marker }, onPick = { appDialog = true }, onClear = { app = null })
                }
                if (extraActive) {
                    TextAction("Clear", color = p.accent) {
                        inBrowsers = false
                        pages = false
                        app = null
                    }
                }
            }
        }

        if (!s.logEnabled) {
            Empty("Log is off") {
                PillButton("Log settings", filled = true) { open(Sub.LOG_SETTINGS) }
            }
        } else if (rows == null) {
            Box(Modifier.fillMaxSize())
        } else if (lines.none { it !is LogLine.Day }) {
            if (entries.isEmpty()) {
                Empty("No requests yet")
            } else {
                Empty("No matching requests") {
                    TextAction("Clear filters", color = p.accent) {
                        query = ""
                        kind = 0
                        inBrowsers = false
                        pages = false
                        app = null
                    }
                }
            }
        } else {
            val today = localDay(System.currentTimeMillis())
            Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                for (r in lines) {
                    when (r) {
                        // The day stays at the top while its rows scroll under it.
                        is LogLine.Day -> stickyHeader(key = r.key, contentType = "day") {
                            DayHeading(dayLabel(r.day, today))
                        }
                        is LogLine.Marker -> item(key = r.key, contentType = "marker") { MarkerRow(r.e, Modifier.animateItem(fadeInSpec = tween(Motion.MEDIUM), placementSpec = tween(Motion.LONG, easing = Motion.Emphasized), fadeOutSpec = tween(Motion.SHORT))) }
                        is LogLine.Offline -> item(key = r.key, contentType = "offline") { OfflineRow(r, Modifier.animateItem(fadeInSpec = tween(Motion.MEDIUM), placementSpec = tween(Motion.LONG, easing = Motion.Emphasized), fadeOutSpec = tween(Motion.SHORT))) }
                        is LogLine.Query -> item(key = r.key, contentType = "row") {
                            val mod = Modifier.animateItem(fadeInSpec = tween(Motion.MEDIUM), placementSpec = tween(Motion.LONG, easing = Motion.Emphasized), fadeOutSpec = tween(Motion.SHORT))
                            val icon = remember(iconVersion, r.e.uid) { vm.appIconForUid(r.e.uid) }
                            LogRow(
                                r, appName(labels, r.e.uid), icon, mod,
                                onLongClick = {
                                    Haptics.longPress(view)
                                    copy(ctx, r.e.name)
                                },
                            ) { selected = r }
                        }
                    }
                }
            }
            // Scrolled down, a small "Top" over the list takes the user back to the newest rows.
            if (awayFromTop) {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 4.dp)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(Corners.outer))
                        .clickable(role = Role.Button, onClickLabel = "Back to top") {
                            scope.launch {
                                listState.animateScrollToItem(0)
                                pinnedTop = true
                            }
                        }
                        .semantics { contentDescription = "Back to top" },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(Corners.outer))
                            .background(p.surfaceHigh)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(AdIcons.Up, null, tint = p.accent, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Top", style = Type.bodyStrong.copy(fontSize = Type.small.fontSize), color = p.accent, maxLines = 1)
                    }
                }
            }
            }
        }
    }
    // Under an action from the Log: what changed, with Undo.
    SnackbarHost(undoBar, Modifier.align(Alignment.BottomCenter).padding(horizontal = Gutter, vertical = 12.dp)) { d ->
        Snackbar(d, containerColor = p.surfaceHigh, contentColor = p.text, actionColor = p.accent, shape = RoundedCornerShape(Corners.outer))
    }
    }

    val days = remember(rows) { logDays(rows.orEmpty()) }
    if (optionsSheet) {
        val canClear = s.logEnabled && entries.isNotEmpty()
        AdSheet("Log options", onDismiss = { optionsSheet = false }) {
            if (s.logEnabled && days.size > 1) {
                SheetRow("Choose day", showChevron = true) {
                    optionsSheet = false
                    daySheet = true
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            }
            SheetRow("Log settings", showChevron = true) {
                optionsSheet = false
                open(Sub.LOG_SETTINGS)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow("Clear log", titleColor = p.blocked, enabled = canClear) {
                optionsSheet = false
                clearDialog = true
            }
        }
    }

    if (daySheet) {
        val today = localDay(System.currentTimeMillis())
        ChoiceSheet(
            "Choose day",
            days,
            Long.MIN_VALUE,
            label = { dayLabel(it, today) },
            onDismiss = { daySheet = false },
        ) { d ->
            daySheet = false
            val at = lines.indexOfFirst { it is LogLine.Day && it.day == d }
            if (at >= 0) {
                pinnedTop = at == 0
                scope.launch { listState.animateScrollToItem(at) }
            }
        }
    }

    if (appDialog) {
        // Apps seen in the log, busiest first.
        // Counted once per log, not once per app row on every redraw (up to 10,000 entries each).
        val counts = remember(entries) { entries.filterNot { it.action.marker }.groupingBy { it.uid }.eachCount() }
        val apps = counts.entries.sortedByDescending { it.value }.map { it.key }
        ChoiceSheet(
            "Show one app",
            apps,
            app ?: Int.MIN_VALUE,
            label = { appName(labels, it) },
            detail = { uid -> counted(counts[uid] ?: 0, "entry", "entries") },
            onDismiss = { appDialog = false },
        ) {
            appDialog = false
            app = it
        }
    }

    selected?.let { r ->
        Details(
            r, appName(labels, r.e.uid), vm,
            onOnlyApp = { app = r.e.uid; selected = null },
            onChanged = { text, saved, undo ->
                // The actions act at once; the bar says what changed, once saved, and takes it back.
                scope.launch {
                    if (!saved.await()) return@launch
                    undoBar.currentSnackbarData?.dismiss()
                    val r2 = undoBar.showSnackbar(text, actionLabel = "Undo", duration = SnackbarDuration.Long)
                    if (r2 == SnackbarResult.ActionPerformed) undo()
                }
            },
        ) { selected = null }
    }
}

@Composable
private fun AppFilter(name: String?, enabled: Boolean = true, onPick: () -> Unit, onClear: () -> Unit) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(Corners.outer)
    if (name == null) {
        Row(
            Modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .border(1.dp, p.edge, shape)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Show one app", onClick = onPick)
                .heightIn(min = 36.dp)
                .padding(start = 14.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("App", style = Type.bodyStrong.copy(fontSize = 14.sp), color = p.muted, maxLines = 1)
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Icon(AdIcons.Chevron, null, tint = p.muted, modifier = Modifier.padding(start = 4.dp).size(16.dp).rotate(if (rtl) -90f else 90f))
        }
        return
    }
    // Sibling touch targets: tapping the name changes the app, tapping × clears it, never nested.
    Row(
        Modifier
            .clip(shape)
            .background(p.surfaceHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .minimumInteractiveComponentSize()
                .clickable(role = Role.Button, onClickLabel = "Show one app", onClick = onPick)
                .heightIn(min = 36.dp)
                .padding(start = 14.dp, end = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(name, style = Type.bodyStrong.copy(fontSize = 14.sp), color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
        }
        Box(
            Modifier
                .minimumInteractiveComponentSize()
                .size(36.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Show all apps", onClick = onClear),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AdIcons.Close, "Show all apps", tint = p.muted, modifier = Modifier.size(18.dp))
        }
    }
}

/** Log scroll-pinning state across new entries and clears. */
internal data class LogScrollPin(val pinnedTop: Boolean, val seenSeq: Long)

/**
 * Updates scroll-pinning when entries change: clearing the log (empty once read) re-pins at top
 * with sequence 0 so new entries never trigger a stale "N new" banner; an empty or rewound log
 * never leaves [seenSeq] above [topSeq].
 */
internal fun logPinAfterUpdate(pin: LogScrollPin, entriesEmpty: Boolean, logRead: Boolean, topSeq: Long): LogScrollPin = when {
    !logRead && entriesEmpty -> pin
    entriesEmpty && logRead -> LogScrollPin(pinnedTop = true, seenSeq = 0L)
    pin.pinnedTop -> LogScrollPin(pinnedTop = true, seenSeq = topSeq)
    topSeq < pin.seenSeq -> LogScrollPin(pinnedTop = false, seenSeq = topSeq)
    else -> pin
}

/**
 * A line of the Log: a day's divider, a row of lookups (a name's A, AAAA and HTTPS records, its
 * repeats within a minute and the browser connection that went with it), a stretch of lookups
 * that failed without a network, or a pause/resume marker. Keys stay the same as newer entries
 * arrive, so rows do not jump.
 */
internal sealed class LogLine(val key: Any) {
    /** [day]: local epoch day. */
    class Day(val day: Long, key: Any) : LogLine(key)

    /** [entries]: newest first; keyed by the oldest, which a later entry never changes. */
    class Query(val entries: List<LogItem>) : LogLine(entries.last().seq) {
        /** The row's lookup or page request: its connections only fold into it. */
        val e: LogItem = entries.firstOrNull { !it.connection } ?: entries.first()
        val newest: LogItem get() = entries.first()
        val oldest: LogItem get() = entries.last()
        /** Record types, the connection last: "A, AAAA, Connection". */
        val types: String by lazy {
            entries.sortedWith(compareBy({ it.connection }, { it.qtype })).map { it.typeName }.distinct().joinToString(", ")
        }
        /** How many times it happened: a lookup of three record types counts once. */
        val count: Int by lazy {
            entries.filter { !it.connection }.ifEmpty { entries }.groupingBy { it.qtype }.eachCount().values.max()
        }
    }

    /** Keyed by its oldest failure, which later ones never change. */
    class Offline(val newest: LogItem, val oldest: LogItem, val count: Int) : LogLine(oldest.seq)
    class Marker(val e: LogItem) : LogLine(e.seq)
}

/** A browser's connection to a host, as the page filter records it (not a lookup, not a request blocked in a page). */
internal val LogItem.connection: Boolean get() = qtype == 0 && action != QueryAction.FILTERED

/**
 * Whether [e] is shown: [kind] 0 all, 1 blocked (DNS and page blocks), 2 allowed (answered: a
 * failed lookup was never allowed); [inBrowsers] only browsers' lookups and what the page filter
 * saw; [pages] only what the page filter saw (connections and requests in pages); [app] one app;
 * [query] part of the domain or the app's name. Pause and resume markers divide the list whatever
 * the view, but not a search or one app's rows.
 */
/** Published ledger rows paired with the exact entries and filter key they were built from. */
internal data class LedgerCache(
    val rows: List<LogLine>? = null,
    val entries: List<LogItem>? = null,
    val filterKey: List<Any?>? = null,
)

/**
 * True when [ledgerOf] must run again: on first load, filter/label/clear changes, a shrunk or
 * reset list, or when any newly prepended entry (or dropped ring tail) matches the active filter.
 */
internal fun shouldRebuildLedger(
    prev: List<LogItem>?,
    next: List<LogItem>,
    force: Boolean,
    matches: (LogItem) -> Boolean,
): Boolean {
    if (force || prev == null) return true
    if (next === prev) return false
    if (prev.isEmpty()) return next.isNotEmpty()
    if (next.isEmpty()) return true
    val prevHead = prev.first()
    // Find where the previous newest item sits in `next` (entries are newest-first).
    val headIdx = next.indexOfFirst { it === prevHead }
    if (headIdx < 0) return true
    // Same head: only rebuild if size changed and a removed tail item matched.
    val prevKept = next.size - headIdx
    if (prevKept > prev.size) return true
    for (i in 0 until headIdx) {
        if (matches(next[i])) return true
    }
    for (i in prevKept until prev.size) {
        if (matches(prev[i])) return true
    }
    return false
}

internal fun logMatches(e: LogItem, kind: Int, inBrowsers: Boolean, pages: Boolean, app: Int?, query: String, browsers: Set<Int>, appName: (Int) -> String): Boolean {
    val q = query.trim().lowercase()
    if (e.action.marker) return q.isEmpty() && app == null
    if (kind == 1 && !e.action.blocked) return false
    if (kind == 2 && !e.action.answered) return false
    // Other apps' connections go through the proxy too (qtype 0): only browsers' rows count.
    val browser = e.uid in browsers || e.action == QueryAction.FILTERED
    if (pages && (e.qtype != 0 || !browser)) return false
    if (inBrowsers && !browser) return false
    if (app != null && e.uid != app) return false
    return q.isEmpty() || e.name.contains(q, ignoreCase = true) || e.page?.contains(q, ignoreCase = true) == true || appName(e.uid).lowercase().contains(q)
}

/** Blocked, answered, or neither (failed): only entries of one kind share a row; an AAAA left out by IPv4-only answers keeps a row of its own. */
private fun kind(a: QueryAction) = if (a.blocked) 0 else if (a == QueryAction.NO_IPV6) 3 else if (a.answered) 1 else 2

/** One row's entries: the same name, app and outcome; for a page request, the same page too. */
private fun rowKey(e: LogItem): String = when {
    e.action == QueryAction.FILTERED -> "p|${e.name}|${e.uid}|${e.page}"
    e.connection -> "c|${e.name}|${e.uid}|${kind(e.action)}"
    else -> "d|${e.name}|${e.uid}|${kind(e.action)}"
}

/**
 * Whether connection [c] belongs with the row of [row]: an allowed connection with the name's
 * answered lookup or a page request on it, a refused one with the name's blocked lookup. A
 * connection with another outcome than its lookup (answered, then refused) is news: a row of its own.
 */
private fun fits(row: LogItem, c: LogItem): Boolean = when {
    c.action.blocked -> row.action != QueryAction.FILTERED && !row.connection && row.action.blocked
    c.action.answered -> row.action == QueryAction.FILTERED || (!row.connection && kind(row.action) == 1)
    else -> false
}

/** A row's repeats are counted from its first entry for a minute; its connections within a few seconds of it. */
private const val REPEAT_MS = 60_000L
private const val CONNECTION_MS = 5_000L

private class Group(first: LogItem, var key: String) {
    val items = arrayListOf(first)
    val start = first.time
    var main: LogItem? = first.takeIf { !it.connection }
    val last: LogItem get() = items.last()

    fun add(e: LogItem) {
        items += e
        if (!e.connection) main = e
    }
}

/**
 * The Log as a ledger, from [shown] (newest first): rows as [LogLine.Query] says, newest activity
 * first, a day's divider wherever the day changes (again after a marker). Built from the oldest
 * entry on, so a row's members and its key never change as newer entries arrive.
 */
internal fun ledgerOf(shown: List<LogItem>): List<LogLine> {
    val units = ArrayList<Any>(shown.size)
    val open = HashMap<String, Group>()
    // The latest row of a name and app, for the connections that go with it.
    val latest = HashMap<String, Group>()
    var offline: ArrayList<LogItem>? = null
    // The app's own restart marker has no number of the core's (it is negative): it sorts with
    // the newest entry older than it, just above it.
    var olderSeq = Long.MIN_VALUE
    val markerSeq = java.util.IdentityHashMap<LogItem, Long>()
    for (i in shown.indices.reversed()) {
        val e = shown[i]
        if (e.action.marker) {
            if (e.seq < 0) markerSeq[e] = olderSeq
            open.clear()
            latest.clear()
            offline = null
            units += e
            continue
        }
        olderSeq = e.seq
        if (e.offline) {
            val stretch = offline ?: ArrayList<LogItem>().also { offline = it; units.add(it) }
            stretch += e
            continue
        }
        offline = null
        val who = "${e.name}|${e.uid}"
        val prev = latest[who]?.takeIf { e.time - it.last.time <= CONNECTION_MS }
        if (e.connection) {
            val main = prev?.main
            if (prev != null && main != null && fits(main, e)) {
                prev.add(e)
                continue
            }
        }
        val key = rowKey(e)
        var g = open[key]?.takeIf { e.time - it.start <= REPEAT_MS }
        if (g == null && !e.connection && prev != null && prev.main == null && fits(e, prev.items.first())) {
            // The connection came first (a page's own, then a request in it blocked): it joins this row.
            open.remove(prev.key)
            prev.key = key
            g = prev
        }
        if (g == null) {
            g = Group(e, key)
            units += g
        } else {
            g.add(e)
        }
        open[key] = g
        latest[who] = g
    }
    val lines = units.map { u ->
        @Suppress("UNCHECKED_CAST")
        when (u) {
            is Group -> LogLine.Query(u.items.asReversed().toList())
            is LogItem -> LogLine.Marker(u)
            else -> (u as ArrayList<LogItem>).let { LogLine.Offline(it.last(), it.first(), it.size) }
        }
    }.sortedWith(
        compareByDescending<LogLine> { l -> if (l is LogLine.Marker) markerSeq[l.e] ?: l.e.seq else newestSeq(l) }
            .thenByDescending { it is LogLine.Marker },
    )

    val out = ArrayList<LogLine>(lines.size + 8)
    val keys = HashSet<Any>()
    var day = Long.MIN_VALUE
    var marker: Long? = null
    for (l in lines) {
        if (l is LogLine.Marker) {
            out += l
            day = Long.MIN_VALUE
            marker = l.e.seq
            continue
        }
        val d = localDay(newestTime(l))
        if (d != day) {
            // A clock set back can bring a day round again: its divider then takes the row's key.
            val base = if (marker == null) "d$d" else "d$d-$marker"
            out += LogLine.Day(d, if (keys.add(base)) base else "$base-${l.key}".also { keys += it })
            day = d
        }
        out += l
    }
    return out
}

private fun newestSeq(l: LogLine): Long = when (l) {
    is LogLine.Query -> l.newest.seq
    is LogLine.Offline -> l.newest.seq
    is LogLine.Marker -> l.e.seq
    is LogLine.Day -> Long.MIN_VALUE
}

private fun newestTime(l: LogLine): Long = when (l) {
    is LogLine.Query -> l.newest.time
    is LogLine.Offline -> l.newest.time
    is LogLine.Marker -> l.e.time
    is LogLine.Day -> 0
}

/** A row's first entry's sequence (its key, which later entries never change); null for other lines. */
private fun firstSeq(l: LogLine): Long? = when (l) {
    is LogLine.Query -> l.oldest.seq
    is LogLine.Offline -> l.oldest.seq
    else -> null
}

/** The newest row in [rows] by its first entry: every row up to it is accounted for. */
internal fun topKeyOf(rows: List<LogLine>): Long = rows.maxOfOrNull { firstSeq(it) ?: Long.MIN_VALUE }?.takeIf { it != Long.MIN_VALUE } ?: 0L

/** The days the Log's [lines] hold, newest first, once each (Log options › Choose day). */
internal fun logDays(lines: List<LogLine>): List<Long> = lines.filterIsInstance<LogLine.Day>().map { it.day }.distinct()

internal fun localDay(ms: Long): Long = Math.floorDiv(ms + TimeZone.getDefault().getOffset(ms), 86_400_000L)

/** A day divider's words: "Today", "Yesterday", or the date ("27 Sep", with the year when it is another). */
internal fun dayLabel(day: Long, today: Long): String = when (day) {
    today -> "Today"
    today - 1 -> "Yesterday"
    else -> {
        val d = LocalDate.ofEpochDay(day)
        d.format(if (d.year == LocalDate.ofEpochDay(today).year) dayFormat else yearFormat)
    }
}

private val dayFormat = DateTimeFormatter.ofPattern("d MMM", Locale.US)
private val yearFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

/** A list's name for its id as the engines record it ("hagezi-pro" → "HaGeZi Pro"); "user" is My rules. */
internal fun listLabel(id: String, s: Settings): String = when (id) {
    "user" -> "My rules"
    else -> FilterCatalog.all(s).firstOrNull { it.id == id }?.name ?: FilterCatalog.byIdAny(id)?.name ?: id
}

/** What happened, in a word at the row's right, matching what [DecisionTag] draws. */
internal fun rowTag(a: QueryAction): String = when {
    a == QueryAction.BLOCKED || a == QueryAction.BLOCKED_CNAME -> "Blocked"
    a == QueryAction.FILTERED -> "Filtered"
    a == QueryAction.NO_IPV6 -> "IPv4 only"
    a.answered -> "Allowed"
    a == QueryAction.FAILED -> "Failed"
    a == QueryAction.UNKNOWN -> "Other"
    else -> ""
}

/** What happened, in a word at the row's right; matches [rowTag]. */
internal fun statusWord(r: LogLine.Query): String = rowTag(r.e.action)

/** Single spoken line for a Log row so TalkBack never repeats the tag or reads internal labels. */
internal fun logRowSpeech(r: LogLine.Query, app: String): String = buildString {
    append(r.e.name)
    val tag = if (r.e.action == QueryAction.FILTERED) "Blocked in a page" else rowTag(r.e.action)
    if (tag.isNotEmpty()) append(", ").append(tag)
    append(", ").append(app)
    logPageHost(r.e)?.let { append(" on ").append(it) }
    append(", ").append(clock(r.newest.time))
    if (r.count > 1) append(", ").append(r.count).append(" times")
}

/** How a row's word is drawn: blocked (coral, with its icon), answered (teal, "Allowed"), a failure (amber), or quiet. */
internal enum class Tone { BLOCKED, ALLOWED, WARN, QUIET }

/** The specific outcomes first: a page block is a block, an AAAA left out by IPv4-only answers is not "Allowed". */
internal fun decisionTone(a: QueryAction): Tone = when {
    a.blocked -> Tone.BLOCKED
    a == QueryAction.NO_IPV6 -> Tone.QUIET
    a.answered -> Tone.ALLOWED
    a == QueryAction.FAILED -> Tone.WARN
    else -> Tone.QUIET
}

/** The host page shown on its own quiet line when a subresource was blocked inside a different page. */
internal fun logPageHost(e: LogItem): String? =
    if (e.action == QueryAction.FILTERED && e.page != null && e.page != e.name) e.page else null

@Composable
private fun OfflineRow(r: LogLine.Offline, modifier: Modifier) {
    val p = LocalPalette.current
    Column(modifier.fillMaxWidth().padding(start = Gutter + IconColumn, end = Gutter, top = 10.dp, bottom = 10.dp)) {
        Text("No network: ${counted(r.count, "lookup", "lookups")} failed", style = Type.bodyStrong, color = p.muted)
        Text(if (r.count == 1) clock(r.newest.time) else "${clock(r.oldest.time)} – ${clock(r.newest.time)}", style = Type.time, color = p.muted)
    }
}

@Composable
private fun MarkerRow(e: LogItem, modifier: Modifier) {
    val p = LocalPalette.current
    val paused = e.action == QueryAction.PAUSED
    val what = when (e.action) {
        QueryAction.PAUSED -> "Paused"
        QueryAction.RESTARTED -> "Protection restarted"
        else -> "Resumed"
    }
    Row(modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(if (paused) p.warn else p.line))
        Text(
            "$what at ${clock(e.time)}",
            style = Type.small, color = if (paused) p.warn else p.muted,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
        Box(Modifier.weight(1f).height(1.dp).background(if (paused) p.warn else p.line))
    }
}

private fun copy(ctx: Context, text: String) {
    ctx.getSystemService(Context.CLIPBOARD_SERVICE).let { it as ClipboardManager }.setPrimaryClip(ClipData.newPlainText("domain", text))
    Toast.makeText(ctx, COPIED, Toast.LENGTH_SHORT).show()
}

/** Said after a copy: never the domain itself (a long or private name flashing on screen). */
internal const val COPIED = "Domain copied"

/** The app icon's column: 28 dp and the space after it; texts and hairlines start after it. */
private val IconColumn: Dp = 40.dp

/** A day's divider on the page colour, at the screen's gutter (lined up with the rows' app icons). */
@Composable
private fun DayHeading(label: String) {
    val p = LocalPalette.current
    Text(
        label,
        style = Type.heading,
        color = p.muted,
        modifier = Modifier
            .fillMaxWidth()
            .background(p.bg)
            .padding(start = Gutter, end = Gutter, top = 16.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

/**
 * One row of the ledger, flat on the page with a bottom hairline indented to the text column:
 * the app's icon, the domain (with repeat count), the app name (plus host page for page blocks),
 * and the decision tag with timestamp aligned at the right.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogRow(r: LogLine.Query, app: String, icon: ImageBitmap?, modifier: Modifier, onLongClick: () -> Unit, onClick: () -> Unit) {
    val p = LocalPalette.current
    val e = r.e
    val tone = decisionTone(e.action)
    val word = statusWord(r)
    val pageHost = logPageHost(e)
    val time = clock(r.newest.time)
    // From 130 %: stack status and time below the text column so narrow rows never clip.
    val stack = LocalDensity.current.fontScale > 1.3f
    Row(
        modifier
            .fillMaxWidth()
            .drawBehind {
                val inset = (Gutter + IconColumn).toPx()
                val gutter = Gutter.toPx()
                val left = if (layoutDirection == LayoutDirection.Rtl) gutter else inset
                val right = if (layoutDirection == LayoutDirection.Rtl) size.width - inset else size.width - gutter
                drawRect(p.line, topLeft = Offset(left, size.height - 1f), size = Size((right - left).coerceAtLeast(0f), 1f))
            }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Copy domain")
            .clearAndSetSemantics { contentDescription = logRowSpeech(r, app) }
            .heightIn(min = 62.dp)
            .padding(start = Gutter, end = Gutter, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(icon, Modifier.size(28.dp))
        Spacer(Modifier.width(IconColumn - 28.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(e.name, style = Type.domain, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (r.count > 1) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(p.surfaceHigh)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "×${fmt(r.count)}",
                            style = Type.nav.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp, fontFeatureSettings = "tnum"),
                            color = p.text2,
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(app, style = Type.small, color = p.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (pageHost != null) {
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(AdIcons.Browser, null, tint = p.muted, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(pageHost, style = Type.nav, color = p.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (stack) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    DecisionTag(tone, word)
                    Text(time, style = Type.time, color = p.muted, maxLines = 1)
                }
            }
        }
        if (!stack) {
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                DecisionTag(tone, word)
                Spacer(Modifier.height(2.dp))
                Text(time, style = Type.time, color = p.muted, maxLines = 1)
            }
        }
    }
}

@Composable
private fun DecisionTag(tone: Tone, word: String, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    val strong = Type.small.copy(fontWeight = FontWeight.Medium)
    when (tone) {
        Tone.BLOCKED -> Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Icon(AdIcons.Block, null, tint = p.blocked, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(word, style = strong, color = p.blocked, maxLines = 1)
        }
        Tone.ALLOWED -> Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Icon(AdIcons.Allow, null, tint = p.accent, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(word, style = strong, color = p.accent, maxLines = 1)
        }
        Tone.WARN -> if (word.isNotEmpty()) Text(word, style = Type.small, color = p.warn, maxLines = 1, modifier = modifier)
        Tone.QUIET -> if (word.isNotEmpty()) Text(word, style = Type.small, color = p.muted, maxLines = 1, modifier = modifier)
    }
}

@Composable
private fun Empty(title: String, detail: String? = null, action: (@Composable () -> Unit)? = null) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(Gutter).padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = Type.dialogTitle, color = p.text)
        if (detail != null) {
            Spacer(Modifier.height(6.dp))
            Text(detail, style = Type.small, color = p.muted)
        }
        if (action != null) {
            Spacer(Modifier.height(8.dp))
            action()
        }
    }
}

/** The site host the page filter handled for [r], or null for plain DNS rows and other apps' connections. */
internal fun proxySiteOf(r: LogLine.Query, browsers: Set<Int>): String? =
    if (r.entries.any { it.qtype == 0 && (it.action == QueryAction.FILTERED || it.uid in browsers) }) r.e.page ?: r.e.name else null

/**
 * Whether Log Details offers "Never decrypt" for [site]: only while page filtering runs (the page
 * engine answered [check], and it is not paused) and [check] does not already skip the site as a
 * sensitive one, and the user's own list does not hold it.
 */
internal fun offersNeverDecrypt(site: String?, s: Settings, check: SiteCheck?, userExcluded: Boolean): Boolean =
    site != null && s.httpsFiltering && check != null && check.filteringActive && !userExcluded && check.reasons.none { it.kind == "never_decrypt" }

@Composable
private fun Details(r: LogLine.Query, app: String, vm: MainViewModel, onOnlyApp: () -> Unit, onChanged: (String, Deferred<Boolean>, () -> Unit) -> Unit, onDismiss: () -> Unit) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val view = LocalView.current
    val e = r.e
    fun rule(text: String, said: String) {
        Haptics.confirm(view)
        val (saved, undo) = vm.addUserRuleWithUndo(text)
        onChanged(said, saved, undo)
        onDismiss()
    }
    val s by vm.settings.collectAsStateWithLifecycle()
    val browsers by vm.browserUids.collectAsStateWithLifecycle()
    val proxySite = proxySiteOf(r, browsers)
    var siteCheck by remember(proxySite) { mutableStateOf<SiteCheck?>(null) }
    LaunchedEffect(proxySite) {
        if (proxySite != null) siteCheck = withContext(Dispatchers.IO) { vm.checkSite(proxySite) }
    }
    val whenText = buildString {
        val day = dayLabel(localDay(r.newest.time), localDay(System.currentTimeMillis()))
        append("$day at ${clock(r.newest.time)}")
        if (r.count > 1) append(" (×${fmt(r.count)})")
    }
    AdSheet(e.name, onDismiss = onDismiss) {
        Text(whenText, style = Type.small, color = p.muted)
        Spacer(Modifier.height(12.dp))
        // The title stops at three lines: a long name is also given whole, where it scrolls.
        if (e.name.length > 32) Field("Domain", e.name, mono = true)
        Field("App", app)
        Field(
            "Result", e.action.label,
            valueColor = when (decisionTone(e.action)) {
                Tone.BLOCKED -> p.blocked
                Tone.ALLOWED -> p.accent
                else -> p.text
            },
        )
        Field("Type", r.types)
        e.list?.takeIf { it != "?" }?.let { Field("Matched list", listLabel(it, s)) }
        e.page?.let { Field("On page", it) }
        e.path?.let { Field("Request", it, mono = true) }
        e.rule?.let { Field("Rule", it, mono = true) }
        if (e.micros > 0) Field("Response", micros(e.micros))
        Spacer(Modifier.height(18.dp))
        val page = e.page
        if (e.action == QueryAction.FILTERED && page != null) {
            ActionButton("Allow on $page", Modifier.fillMaxWidth(), filled = true) {
                rule("@@||${e.name}^\$domain=$page", "Allowed on $page")
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("Allow everywhere", Modifier.weight(1f), filled = false) {
                    rule("@@||${e.name}^", "Allowed everywhere")
                }
                ActionButton("Copy", filled = false) {
                    copy(ctx, e.name)
                    onDismiss()
                }
            }
        } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (e.action.blocked) {
                ActionButton("Allow this site", Modifier.weight(1f), filled = true) { rule("@@||${e.name}^", "Site allowed") }
            } else {
                ActionButton("Block this site", Modifier.weight(1f), filled = true) { rule("||${e.name}^", "Site blocked") }
            }
            ActionButton("Copy", filled = false) {
                copy(ctx, e.name)
                onDismiss()
            }
        }
        val packages by produceState(emptySet<String>(), e.uid) {
            value = if (e.uid >= Process.FIRST_APPLICATION_UID) withContext(Dispatchers.IO) { vm.packagesOf(e.uid) } else emptySet()
        }
        val added = packages - s.excludedApps
        val site = proxySite
        val secondary = buildList<Triple<String, Color, () -> Unit>> {
            if (e.uid >= 0) add(Triple("Show only $app", p.text, onOnlyApp))
            if (added.isNotEmpty()) {
                add(
                    Triple("Exclude $app", p.text) {
                        Haptics.confirm(view)
                        val saved = vm.update { it.copy(excludedApps = it.excludedApps + added) }
                        onChanged("$app excluded", saved) { vm.update { it.copy(excludedApps = it.excludedApps - added) } }
                        onDismiss()
                    },
                )
            }
            if (site != null && offersNeverDecrypt(site, s, siteCheck, vm.userExcludes(site, s))) {
                add(
                    Triple("Never decrypt $site", p.text) {
                        Haptics.confirm(view)
                        val saved = vm.update { it.copy(httpsExclusions = HttpsConfig.withNeverDecrypt(it.httpsExclusions, site)) }
                        onChanged(NEVER_DECRYPT_ADDED, saved) {
                            vm.update { cur -> cur.copy(httpsExclusions = HttpsConfig.withoutNeverDecrypt(cur.httpsExclusions, site)) }
                        }
                        onDismiss()
                    },
                )
            }
            if (proxySite != null && siteCheck?.bypassed == true) {
                add(
                    Triple("Filter again", p.accent) {
                        Haptics.confirm(view)
                        onDismiss()
                        vm.viewModelScope.launch {
                            val ok = vm.unbypass(proxySite)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(ctx, filterAgainText(ok), Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
            }
        }
        if (secondary.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            secondary.forEachIndexed { idx, (label, color, act) ->
                if (idx > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
                SheetRow(label, titleColor = color, onClick = act)
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, mono: Boolean = false, valueColor: Color = LocalPalette.current.text) {
    val p = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Type.small, color = p.muted, modifier = Modifier.width(104.dp))
        Text(value, style = if (mono) Type.mono else Type.body, color = valueColor, modifier = Modifier.weight(1f))
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
}
