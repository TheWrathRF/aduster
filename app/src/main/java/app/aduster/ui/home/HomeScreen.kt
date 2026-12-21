package app.aduster.ui.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.aduster.core.Upstreams
import app.aduster.filters.Device
import app.aduster.filters.FilterCatalog
import app.aduster.filters.FilterMeta
import app.aduster.filters.FilterUpdater
import app.aduster.https.HttpsConfig
import app.aduster.settings.Settings
import app.aduster.ui.DayStat
import app.aduster.ui.MainViewModel
import app.aduster.ui.Stats
import app.aduster.ui.Sub
import app.aduster.ui.ago
import app.aduster.ui.appName
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.AppIcon
import app.aduster.ui.common.AppRowText
import app.aduster.ui.common.Card
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.Corners
import app.aduster.ui.common.Group
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.Haptics
import app.aduster.ui.common.IconRowText
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.Motion
import app.aduster.ui.common.PillButton
import app.aduster.ui.common.Protection
import app.aduster.ui.common.RollingNumber
import app.aduster.ui.common.RowIcon
import app.aduster.ui.common.SectionHeading
import app.aduster.ui.common.SheetRow
import app.aduster.ui.common.ValueText
import app.aduster.ui.common.groupItems
import app.aduster.ui.filters.listsNothingNew
import app.aduster.ui.fmt
import app.aduster.ui.historySlots
import app.aduster.ui.hm
import app.aduster.ui.settings.DnsServerSheet
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import app.aduster.ui.theme.pastBar
import app.aduster.vpn.Timeline
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

@Composable
fun HomeScreen(
    vm: MainViewModel,
    onStart: () -> Unit,
    open: (Sub) -> Unit,
    openFilters: () -> Unit,
    openLog: () -> Unit = {},
) {
    val p = LocalPalette.current
    val view = LocalView.current
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val known by vm.stats.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val meta by vm.filterMeta.collectAsStateWithLifecycle()
    val labels by vm.labels.collectAsStateWithLifecycle()
    val iconVersion by vm.iconVersion.collectAsStateWithLifecycle()
    var pauseSheet by rememberSaveable { mutableStateOf(false) }
    var offDialog by rememberSaveable { mutableStateOf(false) }
    var dnsSheet by rememberSaveable { mutableStateOf(false) }

    // Until the core answers, the state comes from what the user last chose and the
    // buttons wait: no false "Off" and no tap on a "Turn on" that is not real. Before even
    // that is read (the first frames of a cold start), nothing is drawn.
    val settingsRead by vm.settingsRead.collectAsStateWithLifecycle()
    if (known == null && !settingsRead) return
    val stats = known ?: Stats.EMPTY.copy(running = s.enabled)
    val unknown = known == null
    val running = stats.running
    val paused = running && s.isPaused()
    val state = when {
        paused -> Protection.PAUSED
        running -> Protection.ON
        else -> Protection.OFF
    }

    // Re-checked when returning from system Settings or Page filtering.
    var localPrivateDnsStrict by remember { mutableStateOf(false) }
    val caInstalled by vm.caInstalled.collectAsStateWithLifecycle()
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            localPrivateDnsStrict = withContext(Dispatchers.IO) { vm.privateDnsStrict() }
        }
    }

    // Timeline while off: explains an unexpected stop and tells whether protection has ever run.
    var timeline by remember { mutableStateOf<List<Timeline.Entry>?>(null) }
    LaunchedEffect(known) {
        timeline = if (unknown || running) null else withContext(Dispatchers.IO) { vm.timeline() }
    }
    val stopped = timeline?.let { stopNote(it) }?.takeIf { !running }
    val firstRun = !unknown && timeline != null && isFirstRun(running, stats, timeline!!)
    val privateDnsStrict = stats.privateDnsStrict || localPrivateDnsStrict
    val warnings = if (unknown) emptyList() else listOfNotNull(stopped?.let { Warning(it, Fix.DIAGNOSTICS) }) +
        homeWarnings(stats, s.httpsFiltering, privateDnsStrict)

    val device = remember { Device.current() }
    val pagesActive = HttpsConfig.available && s.httpsFiltering && caInstalled != false
    val activeLists = remember(s, pagesActive, device) { activeListCount(s, pagesActive, device) }
    val inUse = remember(s, pagesActive) { FilterUpdater.downloaded(s, pagesActive) }

    val now = System.currentTimeMillis()
    val today = if (stats.day > 0) stats.day else Math.floorDiv(now + TimeZone.getDefault().getOffset(now), 86_400_000L)
    val days = remember(stats.history, stats.day, stats.queries, stats.blocked) {
        historySlots(stats.history, DayStat(stats.day, stats.queries, stats.blocked), WEEK)
    }
    val hasChart = remember(days) { days.any { (it?.blocked ?: 0L) > 0L } }
    // The chosen day by its date, not its slot: at midnight the slots move one day on.
    var selectedEpoch by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(hasChart) { if (!hasChart) selectedEpoch = null }
    val activeDay = selectedEpoch?.takeIf { hasChart }?.let { e -> (days.lastIndex - (today - e)).toInt().takeIf { it in 0 until days.lastIndex } }
    val activeIndex = activeDay ?: days.lastIndex
    val shownDay = days.getOrNull(activeIndex)
    val heroCount = if (activeDay == null) stats.blocked else (shownDay?.blocked ?: 0L)
    val heroCaption = blockedDayCaption(activeIndex, days.lastIndex, today)

    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 28.dp)) {
        item(key = "status") {
            // The hero header on the subtle tone surface with the robot standing on its horizon.
            // The robot's paws hang 17 units below its box: the 18 dp bottom padding below the
            // tone fill keeps them inside this item without clipping.
            Column(Modifier.fillMaxWidth()) {
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .background(p.tone)
                        .padding(start = Gutter, end = Gutter, top = 8.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    // The mark sits with the title like a letter: the centre of its ring on the centre
                    // of the title's capitals, measured from the title's first baseline. Centred on
                    // the whole block it hung below "Protected" and floated between "Paused" and its
                    // detail line. The title's size is turned into pixels before the cap ratio: Android
                    // scales large font sizes non-linearly, so a scaled-down sp value grows more than
                    // the title does (at 200 % the ring sat 6.9 px above the capitals' centre).
                    val capHalf = with(LocalDensity.current) { Type.dialogTitle.fontSize.toPx() * CAP_HEIGHT / 2 }
                    Row(
                        Modifier.padding(end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(HeaderMark).alignBy { (it.measuredHeight * RING_CENTRE + capHalf).roundToInt() }) {
                            Icon(AdIcons.LogoBody, null, tint = p.text, modifier = Modifier.size(HeaderMark))
                            Icon(AdIcons.LogoBar, null, tint = p.text, modifier = Modifier.size(HeaderMark))
                        }
                        val detail = statusDetail(state, s.pausedUntil)
                        Column(Modifier.alignBy(FirstBaseline)) {
                            AnimatedContent(
                                targetState = state,
                                transitionSpec = { fadeIn(tween(Motion.MEDIUM, delayMillis = Motion.SHORT)) togetherWith fadeOut(tween(Motion.SHORT)) },
                                label = "state title",
                            ) { st ->
                                Text(
                                    stateTitle(st),
                                    // TalkBack says the new state when it changes, also when a tap elsewhere changed it.
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    style = Type.dialogTitle,
                                    color = if (st == Protection.OFF) p.muted else p.text,
                                )
                            }
                            if (detail != null) {
                                Text(detail, style = Type.small, color = p.muted)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        when {
                            unknown -> PillButton("…", height = HeroButtonHeight, enabled = false) {}
                            paused -> {
                                PillButton("Resume", filled = true, color = p.text, inkColor = p.bg, height = HeroButtonHeight, icon = AdIcons.Play) {
                                    Haptics.confirm(view)
                                    vm.resume()
                                }
                                OffButton { offDialog = true }
                            }
                            running -> {
                                PillButton("Pause", filled = false, height = HeroButtonHeight, icon = AdIcons.Pause) { pauseSheet = true }
                                OffButton { offDialog = true }
                            }
                            else -> PillButton("Turn on", filled = true, height = HeroButtonHeight, icon = AdIcons.Play) {
                                Haptics.toggle(view, true)
                                onStart()
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
                    Box(Modifier.fillMaxWidth().height(MascotHeight).background(p.tone))
                    AdusterMascot(
                        sleeping = paused || !running,
                        modifier = Modifier.fillMaxWidth().height(MascotHeight),
                    )
                }
            }
        }

        if (firstRun) {
            item(key = "first-run") {
                Card(Modifier.padding(top = 6.dp)) { FirstRunNote() }
            }
        }

        if (warnings.isNotEmpty()) {
            item(key = "warnings") {
                Group(Modifier.padding(top = 8.dp), dividerStart = IconRowText) {
                    warnings.forEach { w ->
                        row {
                            ListRow(
                                title = w.text,
                                leading = { RowIcon(AdIcons.Warn, tint = p.warn) },
                                onClick = {
                                    when (w.fix) {
                                        Fix.HTTPS -> open(Sub.HTTPS)
                                        Fix.DIAGNOSTICS -> open(Sub.DIAGNOSTICS)
                                        Fix.PRIVATE_DNS -> openPrivateDnsSettings(ctx)
                                        Fix.VPN_SETTINGS -> runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                        Fix.RELEASE -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES))) }
                                    }
                                },
                            ) { Chevron() }
                        }
                    }
                }
            }
        }

        item(key = "numbers") {
            // Today's (or selected day's) blocked count, View log link, and quiet 7-day chart directly on the canvas.
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                val trend = remember(stats.history, stats.day, stats.queries, stats.blocked) {
                    weekTrend(historySlots(stats.history, DayStat(stats.day, stats.queries, stats.blocked), 14))
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = Gutter + 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        Modifier.clearAndSetSemantics {
                            contentDescription = listOfNotNull("$heroCaption: ${fmt(heroCount)}", if (activeDay == null) trend else null).joinToString(", ")
                        },
                    ) {
                        RollingNumber(fmt(heroCount), Type.hero, p.text, value = heroCount, animate = !unknown)
                        Text(heroCaption, style = Type.small, color = p.text2)
                    }
                    Row(
                        Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(Corners.outer))
                            .clickable(role = Role.Button, onClick = openLog)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("View log", style = Type.bodyStrong.copy(fontSize = 14.sp), color = p.text2)
                        Spacer(Modifier.width(2.dp))
                        Icon(AdIcons.Chevron, null, tint = p.text2, modifier = Modifier.size(16.dp))
                    }
                }
                Spacer(Modifier.height(14.dp))
                WeekChart(
                    days = days,
                    today = today,
                    selected = activeDay,
                    onSelect = { i -> selectedEpoch = i?.let { today - (days.lastIndex - it) } },
                )
            }
        }

        item(key = "shortcuts") {
            val stackShortcut = LocalDensity.current.fontScale > 1.5f
            val dnsLabel = Upstreams.shortLabel(s.upstream, s.customUpstream)
            Group(Modifier.padding(top = 16.dp), dividerStart = IconRowText) {
                row {
                    val age = homeListsDetail(meta, inUse)
                    ListRow(
                        "Filter lists",
                        detail = if (stackShortcut) "$activeLists active, ${age.replaceFirstChar { it.lowercase() }}" else age,
                        leading = { RowIcon(AdIcons.Lists) },
                        onClick = openFilters,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!stackShortcut) {
                                ValueText("$activeLists active")
                                Spacer(Modifier.width(4.dp))
                            }
                            Chevron()
                        }
                    }
                }
                row {
                    val dnsNote = if (Upstreams.customInvalid(s.upstream, s.customUpstream)) Upstreams.INVALID_CUSTOM_NOTE else null
                    ListRow(
                        "DNS server",
                        detail = dnsNote ?: if (stackShortcut) dnsLabel else null,
                        detailColor = if (dnsNote != null) p.warn else p.muted,
                        leading = { RowIcon(AdIcons.Dns) },
                        onClick = { dnsSheet = true },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!stackShortcut) {
                                ValueText(dnsLabel)
                                Spacer(Modifier.width(4.dp))
                            }
                            Chevron()
                        }
                    }
                }
                row {
                    val excludedList = remember(s.excludedApps) { s.excludedApps.sorted() }
                    ListRow(
                        "Excluded apps",
                        detail = if (stackShortcut && excludedList.isEmpty()) "None" else null,
                        leading = { RowIcon(AdIcons.Apps) },
                        onClick = { open(Sub.APPS) },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (excludedList.isEmpty()) {
                                if (!stackShortcut) ValueText("None")
                            } else {
                                excludedList.take(2).forEach { pkg ->
                                    val icon = remember(iconVersion, pkg) { vm.appIcon(pkg) }
                                    AppIcon(icon, Modifier.size(19.dp))
                                }
                                if (excludedList.size > 2) {
                                    Text("+${excludedList.size - 2}", style = Type.small, color = p.muted)
                                }
                            }
                            Chevron()
                        }
                    }
                }
            }
        }

        if (stats.topBlocked.isNotEmpty()) {
            // Room above it: the first fold ends under the shortcuts, the top lists a scroll below.
            item(key = "top-label") { SectionHeading("Top blocked today", Modifier.padding(top = 14.dp)) }
            groupItems(stats.topBlocked.take(8), key = { "b" + it.first }) { (name, n) ->
                CountRow(name, fmt(n)) {
                    vm.openLogFilter(query = name)
                    openLog()
                }
            }
        }

        val apps = stats.apps.filter { it.blocked > 0 }.sortedByDescending { it.blocked }.take(6)
        if (apps.isNotEmpty()) {
            item(key = "apps-label") { SectionHeading("Top apps") }
            groupItems(apps, key = { "a" + it.uid }, dividerStart = AppRowText) { a ->
                val icon = remember(iconVersion, a.uid) { vm.appIconForUid(a.uid) }
                CountRow(appName(labels, a.uid), "${fmt(a.blocked)} of ${fmt(a.queries)}", leading = { AppIcon(icon) }) {
                    vm.openLogFilter(appUid = a.uid)
                    openLog()
                }
            }
        }
    }

    val refused by vm.vpnRefused.collectAsStateWithLifecycle()
    if (refused) {
        AdSheet(
            "VPN not allowed",
            onDismiss = { vm.vpnRefused.value = false },
            text = "Allow the VPN connection to start protection. If another VPN is always on, check VPN settings.",
            confirm = "VPN settings",
            dismiss = "Close",
            onConfirm = {
                vm.vpnRefused.value = false
                runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
        )
    }

    if (offDialog) {
        AdSheet(
            "Turn off protection?",
            onDismiss = { offDialog = false },
            text = "Filtering stops until you turn protection back on.",
            confirm = "Turn off",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                offDialog = false
                Haptics.toggle(view, false)
                vm.stop()
            },
        )
    }

    if (dnsSheet) {
        DnsServerSheet(
            vm = vm,
            onDismiss = { dnsSheet = false },
            onAdvanced = {
                dnsSheet = false
                open(Sub.DNS_OPTIONS)
            },
        )
    }

    if (pauseSheet) {
        PauseSheet(
            note = pauseSheetNote(s.ipv4Only),
            onDismiss = { pauseSheet = false },
            onSelect = { minutes ->
                pauseSheet = false
                Haptics.confirm(view)
                vm.pause(minutes)
            },
        )
    }
}

private fun openPrivateDnsSettings(ctx: Context) {
    val wireless = Intent(AndroidSettings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val fallback = Intent(AndroidSettings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { ctx.startActivity(wireless) }.onFailure { runCatching { ctx.startActivity(fallback) } }
}

private val HeroButtonHeight = 38.dp

/** The header's mark, and where the centre of its ring sits in the 24-unit icon (`AdIcons.LogoBody`). */
private val HeaderMark = 21.dp
private const val RING_CENTRE = 12.695f / 24f

/** Google Sans Medium's cap height as a share of its size (the "H" measured from the bundled font). */
private const val CAP_HEIGHT = 0.716f
private val MascotHeight = 176.dp

/** Compact neutral Turn off button beside Pause/Resume: 38 dp circle, 48 dp touch target. */
@Composable
private fun OffButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val p = LocalPalette.current
    val fill = if (p.dark) p.surfaceHigh else p.surface
    // Asks first: a mis-tap would leave protection off.
    Box(
        modifier
            .minimumInteractiveComponentSize()
            .size(HeroButtonHeight)
            .clip(CircleShape)
            .background(fill)
            .border(1.dp, p.edge, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Turn off" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(AdIcons.Power, null, tint = p.text, modifier = Modifier.size(18.dp))
    }
}

/** In-app pause choices as plain tappable rows: one tap pauses. */
@Composable
private fun PauseSheet(note: String?, onDismiss: () -> Unit, onSelect: (Int) -> Unit) {
    val p = LocalPalette.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000L)
            now = System.currentTimeMillis()
        }
    }
    AdSheet("Pause protection", onDismiss = onDismiss) {
        PAUSE_CHOICES.forEachIndexed { idx, choice ->
            if (idx > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow(
                choice.label,
                value = if (choice.minutes > 0) hm(now + choice.minutes * 60_000L) else null,
            ) { onSelect(choice.minutes) }
        }
        if (note != null) {
            Spacer(Modifier.height(10.dp))
            Text(note, style = Type.small, color = p.muted)
        }
    }
}

/** The pause sheet's quiet line while IPv4-only answers are on: a network workaround, not a filter, so a pause leaves it on. */
internal fun pauseSheetNote(ipv4Only: Boolean): String? = if (ipv4Only) "IPv4-only answers stay on" else null

/**
 * One row of a top list: name and count; a tap opens the Log filtered to it. Stacks the count
 * beneath the name at large font scales (>= 150 %) so app names are never crushed.
 */
@Composable
private fun CountRow(
    name: String,
    value: String,
    leading: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val p = LocalPalette.current
    val stack = LocalDensity.current.fontScale > 1.5f
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = Type.body, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stack) {
                Spacer(Modifier.height(2.dp))
                Text(value, style = Type.number, color = p.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!stack) {
            Spacer(Modifier.width(12.dp))
            Text(value, style = Type.number, color = p.muted, maxLines = 1)
        }
        if (onClick != null) {
            Spacer(Modifier.width(4.dp))
            Chevron()
        }
    }
}

/** Weekday names under the week chart, always English to match "Today". */
private val weekdayFormat = DateTimeFormatter.ofPattern("EEE", Locale.US)
private val weekdayLetter = DateTimeFormatter.ofPattern("EEEEE", Locale.US)
private val fullWeekdayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.US)

internal fun weekDayLabel(epochDay: Long, isToday: Boolean, narrow: Boolean): String = when {
    narrow -> LocalDate.ofEpochDay(epochDay).format(weekdayLetter)
    isToday -> "Today"
    else -> LocalDate.ofEpochDay(epochDay).format(weekdayFormat)
}

internal fun blockedDayCaption(selectedIndex: Int, lastIndex: Int, todayEpochDay: Long): String =
    if (selectedIndex == lastIndex) "Requests blocked today"
    else "Requests blocked on ${LocalDate.ofEpochDay(todayEpochDay - (lastIndex - selectedIndex)).format(fullWeekdayFormat)}"

/** How many visible filter lists are enabled for this install. */
internal fun activeListCount(s: Settings, pagesActive: Boolean, device: Device = Device.current()): Int {
    val dns = FilterCatalog.enabledDns(s, device)
    val web = if (pagesActive) FilterCatalog.enabledWeb(s, device) else emptyList()
    return (dns + web).count(FilterUpdater::isVisible)
}

/**
 * The last seven days as quiet bars: past days in the neutral chart grey, the chosen day (today
 * by default) in Signal Teal with only its count above it, and a baseline hairline above the day
 * labels. The bars rise from the baseline when the chart first shows. A week without a block keeps
 * the same footprint: the baseline, the day labels and one quiet line where the bars would be.
 * Each day is its own element for TalkBack (its date, its count, whether it is chosen).
 */
@Composable
private fun WeekChart(days: List<DayStat?>, today: Long, selected: Int?, onSelect: (Int?) -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val empty = days.all { (it?.blocked ?: 0L) == 0L }
    var grown by rememberSaveable { mutableStateOf(false) }
    val appear = remember { Animatable(if (grown) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!grown) {
            appear.animateTo(1f, tween(700, easing = Motion.Emphasized))
            grown = true
        }
    }
    val max = days.maxOf { it?.blocked ?: 0L }.coerceAtLeast(1L)
    val shown = selected?.coerceIn(0, days.lastIndex) ?: days.lastIndex
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val todayPx = remember(density.fontScale) { measurer.measure("Today", Type.small).size.width }
    var rowPx by remember { mutableIntStateOf(0) }
    val columnPx = if (rowPx == 0) Int.MAX_VALUE else (rowPx - with(density) { 48.dp.roundToPx() }) / 7
    val narrow = density.fontScale > 1.3f || todayPx > columnPx
    Box(Modifier.fillMaxWidth().padding(horizontal = Gutter)) {
        Row(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { rowPx = it.width },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            days.forEachIndexed { i, d ->
                val isToday = i == days.lastIndex
                val active = i == shown && !empty
                val epochDay = today - (days.lastIndex - i)
                val choose = {
                    val next = if (selected == i || isToday || d == null) null else i
                    onSelect(next)
                    if (next != null) Haptics.tick(view)
                }
                Column(
                    Modifier
                        .weight(1f)
                        .clickable(
                            enabled = !empty,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { choose() }
                        .clearAndSetSemantics {
                            contentDescription = dayDescription(epochDay, isToday, d, active && selected != null)
                            if (!empty && d != null) {
                                role = Role.Button
                                onClick { choose(); true }
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (!empty) {
                        val count = if (active && d != null) fmt(d.blocked) else ""
                        val wide = count.isNotEmpty() && measurer.measure(count, Type.small).size.width > columnPx
                        val align = when {
                            wide && isToday -> Alignment.End
                            wide && i == 0 -> Alignment.Start
                            else -> Alignment.CenterHorizontally
                        }
                        Text(
                            count,
                            style = Type.small.copy(fontWeight = FontWeight.Medium),
                            color = p.accent,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.fillMaxWidth().wrapContentWidth(align, unbounded = true),
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Canvas(Modifier.fillMaxWidth().height(if (empty) EmptyWeekChartHeight else WeekChartHeight)) {
                        val baseH = 1.dp.toPx()
                        val plotH = size.height - baseH
                        val fraction = d?.let { barFraction(it.blocked, max) } ?: 0f
                        // A day without a block has no bar, only the baseline under it.
                        if (fraction > 0f) {
                            val grow = ((appear.value - i / 7f * 0.4f) / 0.6f).coerceIn(0f, 1f)
                            val h = (fraction * plotH * grow).coerceAtLeast(6.dp.toPx())
                            val barW = (size.width * 0.68f).coerceAtMost(28.dp.toPx())
                            val left = (size.width - barW) / 2f
                            val color = if (active) p.accent else p.pastBar()
                            drawRoundRect(color, Offset(left, plotH - h), Size(barW, h), CornerRadius(6.dp.toPx(), 6.dp.toPx()))
                        }
                        drawRect(p.line, Offset(-4.dp.toPx(), plotH), Size(size.width + 8.dp.toPx(), baseH))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        weekDayLabel(epochDay, isToday, narrow),
                        style = Type.small.copy(fontWeight = if (active || (empty && isToday)) FontWeight.Medium else FontWeight.Normal),
                        color = if (active || (empty && isToday)) p.text else p.muted,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/** A bar's height as a share of the chart: none for a day without a block. */
internal fun barFraction(blocked: Long, max: Long): Float = if (blocked <= 0 || max <= 0) 0f else blocked.toFloat() / max

/** One day of the week chart for TalkBack: "Monday, 12 blocked, selected". */
internal fun dayDescription(epochDay: Long, isToday: Boolean, d: DayStat?, selected: Boolean): String {
    val name = if (isToday) "Today" else LocalDate.ofEpochDay(epochDay).format(fullWeekdayFormat)
    val what = if (d == null) "no data" else "${fmt(d.blocked)} blocked"
    return listOfNotNull(name, what, if (selected) "selected" else null).joinToString(", ")
}

private const val WEEK = 7
private val WeekChartHeight = 84.dp
private val EmptyWeekChartHeight = 20.dp

/**
 * This week against the one before, for TalkBack on today's blocked count ("+18% vs last week"):
 * [days] are the last 14 days, oldest first. Null until the earlier week is a whole week (every
 * day recorded) with something blocked.
 */
internal fun weekTrend(days: List<DayStat?>): String? {
    if (days.size < 2 * WEEK) return null
    val before = days.take(WEEK).filterNotNull()
    val now = days.takeLast(WEEK).filterNotNull()
    val was = before.sumOf { it.blocked }
    if (before.size < WEEK || was == 0L || now.isEmpty()) return null
    val change = Math.round((now.sumOf { it.blocked } - was) * 100.0 / was)
    return when {
        change > 0 -> "+${fmt(change)}% vs last week"
        change < 0 -> "−${fmt(-change)}% vs last week"
        else -> "Same as last week"
    }
}

/** Shown until protection has run once: what Android's VPN prompt means. */
@Composable
private fun FirstRunNote() {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RowIcon(AdIcons.Phone)
        Column(Modifier.weight(1f)) {
            Text(FIRST_RUN_TITLE, style = Type.bodyStrong, color = p.text)
            Spacer(Modifier.height(2.dp))
            Text(FIRST_RUN_VPN_NOTE, style = Type.small, color = p.text2)
        }
    }
}

internal const val FIRST_RUN_TITLE = "Filtering stays on this phone"

/** The first-run note's line on Android's two prompts at the first Turn on: notifications, then the VPN. */
internal const val FIRST_RUN_VPN_NOTE =
    "Android asks for notification and local VPN permission to filter DNS locally."

/** One pause choice in the in-app pause sheet ([minutes] 0 means until you resume). */
internal data class PauseChoice(val label: String, val minutes: Int)

internal val PAUSE_CHOICES = listOf(
    PauseChoice("5 min", 5),
    PauseChoice("15 min", 15),
    PauseChoice("1 hour", 60),
    PauseChoice("Until you resume", 0),
)

/** State word on Home's hero header. */
internal fun stateTitle(state: Protection): String = when (state) {
    Protection.PAUSED -> "Paused"
    Protection.ON -> "Protected"
    Protection.OFF -> "Off"
}

/** Detail line shown under Home's hero title while paused; null when active or off. */
internal fun statusDetail(state: Protection, pausedUntil: Long): String? = when (state) {
    Protection.PAUSED -> if (pausedUntil == Long.MAX_VALUE) "Until you resume" else "Resumes at ${hm(pausedUntil)}"
    Protection.ON, Protection.OFF -> null
}

/**
 * Protection has never run on this install: off, an empty timeline and no lookup ever counted
 * ([Stats.day] is today's date even then, so it says nothing about a first run).
 */
internal fun isFirstRun(running: Boolean, stats: Stats, timeline: List<Timeline.Entry>): Boolean =
    !running && timeline.isEmpty() && stats.queries == 0L && stats.history.none { it.queries > 0 }

/**
 * Home's Filter lists line, matching Filters' header: "Update failed" when every list in use
 * ([inUse]) failed its last download, "Updated" when the last check brought a new version,
 * "Checked" when it found nothing new; before the first check, when the rules were built.
 */
internal fun homeListsDetail(meta: FilterMeta, inUse: List<String>, now: Long = System.currentTimeMillis()): String {
    if (meta.lastRun <= 0) return rulesDetail(meta.compiledAt, now)
    val failed = FilterUpdater.failedOf(meta, inUse)
    if (inUse.isNotEmpty() && failed >= inUse.size) return "Update failed"
    return if (listsNothingNew(meta, inUse)) "Checked ${ago(meta.lastRun, now)}" else "Updated ${ago(meta.lastRun, now)}"
}

/** Detail line under Home's Filter lists row before the first update check. */
internal fun rulesDetail(ageMs: Long, now: Long = System.currentTimeMillis()): String =
    if (ageMs <= 0) "Not updated yet" else "Updated ${ago(ageMs, now)}"

/** Why browser pages are not filtered, from `Stats.httpsState`. */
internal fun httpsProblem(state: String): String = when (state) {
    "unavailable" -> "Not in this build"
    "no_browser" -> "No browsers installed"
    "ca_missing" -> "Certificate not installed"
    "ca_untrusted" -> "Certificate not trusted"
    "ca_key_unreadable" -> "Certificate unreadable"
    "ca_mismatch" -> "Certificate does not match"
    "start_failed" -> "Page filtering failed"
    else -> "Pages not filtered"
}

/**
 * Why protection is off when the user did not turn it off (another VPN took over, the engine
 * failed, the process ended), from the protection timeline, newest last; null otherwise.
 */
internal fun stopNote(entries: List<Timeline.Entry>, now: Long = System.currentTimeMillis()): String? {
    val last = entries.lastOrNull() ?: return null
    if (last.event != Timeline.STOPPED) return null
    // Turned off in the app; entries from before codes existed match by their text.
    if (last.code == "user_off" || (last.code == null && last.reason == "turned off in the app")) return null
    val why = last.reason?.takeIf { it.isNotBlank() } ?: return "Stopped ${ago(last.time, now)}"
    return "Stopped ${ago(last.time, now)}: $why"
}

/** Where a warning on Home leads. */
internal enum class Fix { HTTPS, DIAGNOSTICS, PRIVATE_DNS, VPN_SETTINGS, RELEASE }

/** Where the official release is. */
internal const val RELEASES = "https://github.com/TheWrathRF/aduster/releases/latest"

internal data class Warning(val text: String, val fix: Fix)

/**
 * Actionable problems shown on Home: an altered build, page filtering that should run but cannot,
 * a browser refusing the certificate, strict Private DNS (also detected while protection is off),
 * and VPN lockdown.
 */
internal fun homeWarnings(stats: Stats, httpsOn: Boolean, privateDnsStrict: Boolean = stats.privateDnsStrict): List<Warning> = buildList {
    if (!stats.intact) add(Warning("This copy was modified: install the official release", Fix.RELEASE))
    if (httpsOn && stats.running && !stats.httpsActive && stats.httpsState != "unavailable") {
        add(Warning(httpsProblem(stats.httpsState), if (stats.httpsState == "start_failed") Fix.DIAGNOSTICS else Fix.HTTPS))
    }
    if (stats.running && stats.httpsActive) stats.untrustedBrowsers.forEach { add(Warning("$it: certificate not trusted", Fix.HTTPS)) }
    if (privateDnsStrict) add(Warning("Strict Private DNS bypasses filtering", Fix.PRIVATE_DNS))
    if (stats.lockdown) add(Warning("Block connections without VPN is on", Fix.VPN_SETTINGS))
}
