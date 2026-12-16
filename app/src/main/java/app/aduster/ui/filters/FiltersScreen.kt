package app.aduster.ui.filters

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.filters.Device
import app.aduster.filters.FilterCatalog
import app.aduster.filters.FilterJobs
import app.aduster.filters.FilterList
import app.aduster.filters.FilterMeta
import app.aduster.filters.FilterUpdater
import app.aduster.filters.Group
import app.aduster.filters.ListMeta
import app.aduster.filters.UserRules
import app.aduster.https.HttpsConfig
import app.aduster.settings.CustomList
import app.aduster.settings.DeviceProfile
import app.aduster.settings.Settings
import app.aduster.settings.isHttpsListUrl
import app.aduster.ui.DomainCheck
import app.aduster.ui.MainViewModel
import app.aduster.ui.SiteCheck
import app.aduster.ui.Sub
import app.aduster.ui.ago
import app.aduster.ui.common.IconRowText
import app.aduster.ui.pageFilteringStatus
import app.aduster.ui.common.ActionButton
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.AdusterSwitch
import app.aduster.ui.common.Card
import app.aduster.ui.common.ChipTabs
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.ChoiceSheet
import app.aduster.ui.common.Corners
import app.aduster.ui.common.FoldLabel
import app.aduster.ui.common.Group as CardGroup
import app.aduster.ui.common.GroupSegment
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.Haptics
import app.aduster.ui.common.InputField
import app.aduster.ui.common.InputKind
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.Motion
import app.aduster.ui.common.PillButton
import app.aduster.ui.common.ProgressStrip
import app.aduster.ui.common.RowIcon
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.ScreenTitle
import app.aduster.ui.common.SectionHeading
import app.aduster.ui.common.UnderlineTabs
import app.aduster.ui.common.ValueRow
import app.aduster.ui.common.ValueText
import app.aduster.ui.common.groupItems
import app.aduster.ui.counted
import app.aduster.ui.endTime
import app.aduster.ui.fmt
import app.aduster.ui.log.listLabel
import app.aduster.ui.settings.pageStatusFine
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import app.aduster.ui.share.SHARE_PAUSE_MINUTES
import app.aduster.ui.share.ShareAction
import app.aduster.ui.share.shareActions
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Filters' three views: what filters every app, what filters pages in browsers, and the user's own. */
internal enum class FilterTab(val label: String) { DNS("All apps"), PAGES("Browsers"), YOURS("Custom") }

/**
 * The list groups a view shows, in order. The Device group holds only the phone maker's own
 * list ([deviceList]); a build without the page engine has no page lists to show.
 */
internal fun tabGroups(tab: FilterTab, all: List<FilterList>, deviceList: String?, pagesAvailable: Boolean): List<Pair<Group, List<FilterList>>> = when (tab) {
    FilterTab.DNS -> listOf(Group.ADS, Group.SECURITY).map { g -> g to all.filter { it.group == g && !it.web } } +
        listOfNotNull(all.firstOrNull { it.group == Group.DEVICE && it.id == deviceList }?.let { Group.DEVICE to listOf(it) })
    FilterTab.PAGES -> if (!pagesAvailable) emptyList() else listOf(Group.WEB, Group.WEB_REGIONAL, Group.WEB_ANNOYANCES).map { g -> g to all.filter { it.group == g } }
    FilterTab.YOURS -> listOf(Group.CUSTOM to all.filter { it.group == Group.CUSTOM })
}

/** The Update button is disabled while an update or compile job runs. */
internal fun updateButtonEnabled(progress: FilterJobs.Progress?): Boolean = progress == null

/** Page rules are active when this build includes the page engine, it is switched on, and its CA is trusted. */
internal fun showPageRulesSummary(available: Boolean, httpsFiltering: Boolean, caTrusted: Boolean): Boolean =
    available && httpsFiltering && caTrusted

/** Fix a site's reason line: the rule and the list it is from, by the list's name. */
internal fun fixSiteWhy(rule: String?, list: String?, s: Settings): String =
    listOfNotNull(rule, list?.let { "from ${listLabel(it, s)}" }).joinToString(" ")

/** Visible list names whose last download failed (companion and never-decrypt lists excluded). */
internal fun failedListNames(meta: FilterMeta, settings: Settings, web: Boolean, device: Device = Device.current()): List<String> {
    val ids = FilterUpdater.downloaded(settings, web, device).toSet()
    return FilterCatalog.all(settings)
        .filter { it.id in ids && meta.lists[it.id]?.error != null }
        .map { it.name }
}

/** The rule of "Allow this site everywhere": every page, every app. */
internal fun allowSiteRule(host: String): String = "@@||$host^"

/**
 * The browser part of "Fix a site" (and of the share sheet) as lines: (text, worth a look). While
 * protection is paused ([SiteCheck.filteringActive] false) the paused state comes first and no
 * line says the site is filtered.
 */
internal fun browserLines(
    c: SiteCheck?,
    s: Settings,
    pagesAvailable: Boolean,
    userExcluded: Boolean,
    now: Long = System.currentTimeMillis(),
): List<Pair<String, Boolean>> {
    if (!pagesAvailable) return listOf("Page filtering unavailable" to false)
    if (!s.httpsFiltering) return listOf("Page filtering off" to false)
    if (c == null) return listOf("Page filtering not running" to true)
    val out = ArrayList<Pair<String, Boolean>>()
    fun until(sec: Long?) = sec?.let { endTime(now + it * 1000, now) } ?: "?"
    if (!c.filteringActive) out += "Page filtering paused" to true
    for (r in c.reasons) {
        out += when (r.kind) {
            "never_decrypt" -> (if (userExcluded) "Never decrypted (your list)" else "Never decrypted (sensitive site)") to false
            "user_allowed" -> "Allowed by your rules" to false
            "bot_check" -> "Skipped until ${until(r.remainingS)} for a bot check" to true
            "paused_by_you" -> "Page filtering paused until ${until(r.remainingS)}" to false
            "media" -> "Skipped until ${until(r.remainingS)} (video or audio)" to false
            "opened_anyway" -> "Opened anyway, until ${until(r.remainingS)}" to false
            "network_block" -> "Blocked by your network" to false
            "passed_through" -> ("Passed through without filtering" + (r.detail?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")) to true
            else -> r.kind to false
        }
    }
    if (c.filteringActive && c.decrypted && c.reasons.none { it.kind == "user_allowed" }) out += "Page filtering active" to false
    // Neither decrypted nor explained: still one line under "Page filtering".
    if (out.isEmpty()) out += "Not filtered" to false
    return out
}

/**
 * Fix a site's DNS row as (label, value): live verdict while protection filters, else the saved
 * rule verdict (a paused or stopped engine blocks nothing).
 */
internal fun dnsVerdict(v: DomainCheck, paused: Boolean): Pair<String, String> =
    if (v.running && !paused) "DNS" to (if (v.blocked) "Blocked" else "Allowed")
    else "DNS rule" to (if (v.blocked) "Block" else "Allow")

/** Whether the first Fix a site action deserves a filled primary button (fixing an active block, page filter, or bypass). */
internal fun fixSitePrimaryFilled(action: ShareAction, v: DomainCheck): Boolean = when (action) {
    ShareAction.PAUSE, ShareAction.FILTER_AGAIN -> true
    ShareAction.ALLOW -> v.blocked
    ShareAction.NEVER_DECRYPT -> false
}

/** A [browserLines] line under Fix a site's own "Page filtering" heading: "Page filtering off" reads "Off" there. */
internal fun underPageHeading(line: String): String =
    if (line.startsWith("Page filtering ")) line.removePrefix("Page filtering ").replaceFirstChar { it.uppercase() } else line

/** The card on screen answers for what the field holds now: only then do its buttons act. */
internal fun fixSiteCurrent(domain: String, checked: String?): Boolean = checked != null && fixSiteHost(domain) == checked

@Composable
fun FiltersScreen(vm: MainViewModel, open: (Sub) -> Unit) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val s by vm.settings.collectAsStateWithLifecycle()
    val meta by vm.filterMeta.collectAsStateWithLifecycle()
    val progress by vm.updateProgress.collectAsStateWithLifecycle()
    val caInstalled by vm.caInstalled.collectAsStateWithLifecycle()
    val caTrusted = caInstalled == true
    val stats by vm.stats.collectAsStateWithLifecycle()
    var deviceDialog by rememberSaveable { mutableStateOf(false) }
    var addDialog by rememberSaveable { mutableStateOf(false) }
    var removeCandidateId by rememberSaveable { mutableStateOf<String?>(null) }
    val removeCandidate = removeCandidateId?.let { id -> s.customLists.firstOrNull { it.id == id } }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Folded groups, by name. Two browser groups start folded: many lists, rarely changed.
    var folded by rememberSaveable { mutableStateOf("${Group.WEB_REGIONAL.name},${Group.WEB_ANNOYANCES.name}") }
    fun isFolded(g: Group) = g.name in folded.split(',')
    fun toggle(g: Group) {
        val set = folded.split(',').filter { it.isNotEmpty() }.toMutableSet()
        if (!set.remove(g.name)) set += g.name
        folded = set.joinToString(",")
    }

    // State for "Fix a site" on the Custom tab, kept while scrolling.
    var domain by rememberSaveable { mutableStateOf("") }
    var checkedHost by remember { mutableStateOf<String?>(null) }
    var verdict by remember { mutableStateOf<DomainCheck?>(null) }
    var site by remember { mutableStateOf<SiteCheck?>(null) }
    var recheck by remember { mutableIntStateOf(0) }
    val undoBar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) { vm.refreshFilterMeta() }
    var notASite by remember { mutableStateOf(false) }
    // Asked again when the protection process binds: bound late (a restored screen), the first
    // check got no answer and the card stayed empty.
    val bound = vm.client.core.collectAsStateWithLifecycle().value != null
    // Asked again when protection pauses, stops or starts elsewhere (the tile, the notification).
    LaunchedEffect(domain, recheck, s.userRules, s.httpsExclusions, bound, s.pausedUntil, s.httpsFiltering, stats?.running, stats?.httpsActive) {
        if (domain.isBlank()) {
            checkedHost = null
            verdict = null
            site = null
            notASite = false
            return@LaunchedEffect
        }
        // A new name: the old name's card goes at once, so no button acts on it while the new
        // name is checked.
        if (fixSiteHost(domain) != checkedHost) {
            checkedHost = null
            verdict = null
            site = null
        }
        delay(250)
        when (siteCheckStep(domain, bound, checkedHost)) {
            SiteCheckStep.CLEAR, SiteCheckStep.CHECK -> Unit
            SiteCheckStep.KEEP -> {
                notASite = false
                return@LaunchedEffect
            }
            SiteCheckStep.NOT_A_SITE -> {
                checkedHost = null
                verdict = null
                site = null
                notASite = true
                return@LaunchedEffect
            }
            SiteCheckStep.WAIT -> {
                checkedHost = null
                verdict = null
                site = null
                notASite = false
                return@LaunchedEffect
            }
        }
        notASite = false
        // The name and its answers change together: while the answers were asked, the new name
        // stood beside the old name's verdict and buttons.
        val d = fixSiteHost(domain) ?: return@LaunchedEffect
        val v = withContext(Dispatchers.IO) { vm.checkDomain(d) }
        val c = withContext(Dispatchers.IO) { vm.checkSite(d) }
        checkedHost = d
        verdict = v
        site = c
    }

    val all = FilterCatalog.all(s)
    val device = remember { Device.current() }
    val profile = FilterCatalog.deviceProfile(s, device)
    // Off turns Xiaomi's list into allow rules; it also has the Safe profile.
    val allowlist = device.brandList == FilterCatalog.XIAOMI_LIST
    // Generic hiding rules (`##.ad`) count too.
    val ruleCount = remember(s.userRules) { UserRules.ruleCount(s.userRules) }
    val sites = remember(s.userRules) { UserRules.sites(s.userRules) }
    val filterTab = FilterTab.entries[tab]
    val groups = tabGroups(filterTab, all, device.brandList, HttpsConfig.available)
    val onChange = { l: FilterList, on: Boolean -> vm.setListEnabled(l.id, on) }
    val pagesActive = showPageRulesSummary(HttpsConfig.available, s.httpsFiltering, caTrusted)
    val inUse = remember(s, pagesActive) { FilterUpdater.downloaded(s, pagesActive) }
    val failedNames = remember(meta, s, pagesActive) { failedListNames(meta, s, pagesActive) }
    val updateEnabled = updateButtonEnabled(progress)

    /** Says [text] with an Undo once [saved] says the change is on disk (a full disk says so itself). */
    fun showUndo(text: String, saved: Deferred<Boolean>, undo: () -> Unit) {
        scope.launch {
            if (!saved.await()) return@launch
            undoBar.currentSnackbarData?.dismiss()
            val r = undoBar.showSnackbar(text, actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) undo()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenTitle("Filters") {
                PillButton(
                    text = "Update",
                    modifier = Modifier.padding(end = 12.dp).minimumInteractiveComponentSize(),
                    filled = false,
                    icon = AdIcons.Refresh,
                    enabled = updateEnabled,
                    height = 38.dp,
                ) { vm.updateFiltersNow() }
            }
            SummaryLine(meta, inUse, pagesActive, updating = !updateEnabled)
            ProgressStrip(
                phase = progress?.phase,
                done = progress?.done ?: 0,
                total = progress?.total ?: 0,
                failed = progress?.failed ?: failedNames,
                withPages = progress?.withPages ?: pagesActive,
            )
            UnderlineTabs(
                options = FilterTab.entries.map { it.label },
                selected = tab,
                onSelect = { tab = it },
                modifier = Modifier.padding(top = 4.dp),
            )

            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp)) {
                when (filterTab) {
                    FilterTab.DNS -> {
                        for ((g, lists) in groups) {
                            item(key = "h-" + g.name) { SectionHeading(g.title) }
                            if (g == Group.DEVICE) {
                                // The maker's own telemetry list: a profile to pick, then the list's state.
                                val list = lists.single()
                                item(key = "device") {
                                    CardGroup {
                                        row {
                                            ListRow(list.summary, profile.detail(allowlist), onClick = { deviceDialog = true }) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    ValueText(profile.label)
                                                    Spacer(Modifier.width(4.dp))
                                                    Chevron()
                                                }
                                            }
                                        }
                                        val x = meta.lists[list.id]
                                        if (x != null && FilterCatalog.isEnabled(list, s, device)) {
                                            row {
                                                Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 14.dp)) {
                                                    Text(list.name, style = Type.body, color = p.text)
                                                    Spacer(Modifier.height(3.dp))
                                                    if (allowlist && profile == DeviceProfile.OFF) Text("Used as an allowlist", style = Type.small, color = p.muted)
                                                    ListMetaText(listMetaLine(x, enabled = true), fallback = list.summary)
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                listCards(lists, s, meta, onChange, openDnsOptions = { open(Sub.DNS_OPTIONS) })
                            }
                        }
                        item(key = "dns-excluded") {
                            Spacer(Modifier.height(18.dp))
                            CardGroup {
                                row {
                                    ValueRow(
                                        "Excluded apps",
                                        if (s.excludedApps.isEmpty()) "None" else fmt(s.excludedApps.size),
                                        onClick = { open(Sub.APPS) },
                                        leading = { RowIcon(AdIcons.Apps) },
                                    )
                                }
                            }
                        }
                    }

                    FilterTab.PAGES -> {
                        if (!HttpsConfig.available) {
                            item(key = "pages-note") { ScreenNote("Not in this build", Modifier.padding(top = 10.dp)) }
                        } else {
                            item(key = "pages-status") {
                                Spacer(Modifier.height(14.dp))
                                val status = pageFilteringStatus(HttpsConfig.available, s.httpsFiltering, caInstalled, stats, s.isPaused())
                                CardGroup {
                                    row {
                                        ValueRow(
                                            "Page filtering",
                                            status,
                                            onClick = { open(Sub.HTTPS) },
                                            valueColor = if (pageStatusFine(status, HttpsConfig.available)) p.muted else p.warn,
                                            leading = { RowIcon(AdIcons.Browser) },
                                        )
                                    }
                                }
                                if (!pagesActive) {
                                    ScreenNote("Used when page filtering is on", Modifier.padding(top = 6.dp))
                                }
                            }
                        }
                        for ((g, lists) in groups) {
                            if (g == Group.WEB) {
                                item(key = "h-" + g.name) { SectionHeading(g.title) }
                                listCards(lists, s, meta, onChange, dimmed = !pagesActive)
                            } else {
                                // Many lists, rarely changed: folded until opened, with how many are on.
                                item(key = "h-" + g.name) {
                                    val on = lists.count { FilterCatalog.isEnabled(it, s) }
                                    FoldLabel(g.title, expanded = !isFolded(g), summary = "$on of ${lists.size} on") { toggle(g) }
                                }
                                if (!isFolded(g)) listCards(lists, s, meta, onChange, dimmed = !pagesActive)
                            }
                        }
                    }

                    FilterTab.YOURS -> {
                        item(key = "sites") {
                            SectionHeading("Exceptions")
                            val siteCount = sites.allowed.size + sites.blocked.size
                            CardGroup(dividerStart = IconRowText) {
                                row {
                                    ValueRow(
                                        "Sites",
                                        if (siteCount == 0) "None" else fmt(siteCount),
                                        onClick = { open(Sub.SITES) },
                                        leading = { RowIcon(AdIcons.Dns) },
                                    )
                                }
                                row {
                                    ValueRow(
                                        "My rules",
                                        if (ruleCount == 0) "None" else fmt(ruleCount),
                                        onClick = { open(Sub.RULES) },
                                        leading = { RowIcon(AdIcons.Code) },
                                    )
                                }
                            }
                        }
                        item(key = "h-custom") { SectionHeading("Custom lists") }
                        val custom = groups.single().second
                        val customTotal = custom.size + 1
                        // Custom lists toggle like catalog lists; a dedicated button manages removal.
                        itemsIndexed(custom, key = { _, it -> it.id }) { i, l ->
                            val on = FilterCatalog.isEnabled(l, s)
                            GroupSegment(i, customTotal, Modifier.animateItem()) {
                                CustomListRow(
                                    name = l.name,
                                    meta = meta.lists[l.id]?.let { listMetaLine(it, enabled = on) },
                                    fallback = if (l.web) "Browsers" else "All apps",
                                    checked = on,
                                    onToggle = { vm.setListEnabled(l.id, it) },
                                    onManage = { removeCandidateId = l.id },
                                )
                            }
                        }
                        item(key = "custom-add") {
                            GroupSegment(custom.size, customTotal) {
                                ListRow(
                                    "Add a list",
                                    leading = { Icon(AdIcons.Plus, null, tint = p.accent, modifier = Modifier.size(19.dp)) },
                                    onClick = { addDialog = true },
                                    titleColor = p.accent,
                                )
                            }
                        }
                        item(key = "fix-site") {
                            // Each action re-reads the field: a name typed after the card was
                            // drawn is never the one changed.
                            fun current(h: String) = fixSiteCurrent(domain, h)
                            FixSiteSection(
                                domain = domain,
                                onDomainChange = { domain = it },
                                notASite = notASite,
                                host = checkedHost,
                                verdict = verdict,
                                site = site,
                                settings = s,
                                paused = s.isPaused(),
                                userExcluded = checkedHost?.let { vm.userExcludes(it, s) } ?: false,
                                onAction = { action, h ->
                                    if (current(h)) {
                                        Haptics.confirm(view)
                                        when (action) {
                                            ShareAction.ALLOW -> {
                                                val (saved, undo) = vm.addUserRuleWithUndo(allowSiteRule(h))
                                                recheck++
                                                showUndo("Site allowed", saved) {
                                                    undo()
                                                    recheck++
                                                }
                                            }
                                            ShareAction.NEVER_DECRYPT -> {
                                                val saved = vm.update { it.copy(httpsExclusions = HttpsConfig.withNeverDecrypt(it.httpsExclusions, h)) }
                                                recheck++
                                                showUndo(NEVER_DECRYPT_ADDED, saved) {
                                                    vm.update { cur -> cur.copy(httpsExclusions = HttpsConfig.withoutNeverDecrypt(cur.httpsExclusions, h)) }
                                                    recheck++
                                                }
                                            }
                                            ShareAction.FILTER_AGAIN -> scope.launch {
                                                val ok = vm.unbypass(h)
                                                Toast.makeText(ctx, filterAgainText(ok), Toast.LENGTH_SHORT).show()
                                                recheck++
                                            }
                                            ShareAction.PAUSE -> scope.launch {
                                                val ok = vm.pauseSite(h, SHARE_PAUSE_MINUTES)
                                                Toast.makeText(ctx, pauseSiteText(ok), Toast.LENGTH_SHORT).show()
                                                recheck++
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        SnackbarHost(undoBar, Modifier.align(Alignment.BottomCenter).padding(horizontal = Gutter, vertical = 12.dp)) { d ->
            Snackbar(d, containerColor = p.surfaceHigh, contentColor = p.text, actionColor = p.accent, shape = RoundedCornerShape(Corners.outer))
        }
    }

    val deviceList = device.brandList?.let { FilterCatalog.byId(it) }
    if (deviceDialog && deviceList != null) {
        ChoiceSheet(
            deviceList.summary,
            // Safe needs a tested exceptions file, which only Xiaomi's list has.
            if (allowlist) DeviceProfile.entries else listOf(DeviceProfile.FULL, DeviceProfile.OFF),
            profile,
            label = { it.label },
            detail = { it.detail(allowlist) },
            onDismiss = { deviceDialog = false },
        ) {
            deviceDialog = false
            vm.setDeviceProfile(it)
        }
    }

    if (addDialog) AddListDialog(known = all.map { it.url.trim().lowercase() }.toSet(), onDismiss = { addDialog = false }) { name, url, web ->
        addDialog = false
        vm.addCustomList(CustomList("custom-" + UUID.randomUUID().toString().take(8), name, url, web))
    }

    removeCandidate?.let { l ->
        AdSheet(
            l.name,
            onDismiss = { removeCandidateId = null },
            text = l.url,
            confirm = "Remove list",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                vm.removeCustomList(l.id)
                removeCandidateId = null
            },
        )
    }
}

/** Pinned status line under the Filters title row. */
internal fun summaryLineText(meta: FilterMeta, inUse: List<String>, updating: Boolean = false, now: Long = System.currentTimeMillis()): String {
    if (updating) return "Updating lists…"
    if (meta.lastRun <= 0) return "Not updated yet"
    val n = FilterUpdater.failedOf(meta, inUse)
    return when {
        n <= 0 -> "Last ${if (listsNothingNew(meta, inUse)) "checked" else "updated"} ${ago(meta.lastRun, now)}"
        n >= inUse.size && inUse.isNotEmpty() -> "Checked ${ago(meta.lastRun, now)}, ${counted(n, "list")} failed"
        else -> "Last updated ${ago(meta.lastRun, now)}, ${counted(n, "list")} failed"
    }
}

@Composable
private fun SummaryLine(meta: FilterMeta, inUse: List<String>, pageRules: Boolean, updating: Boolean = false) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(start = Gutter + 4.dp, end = Gutter, bottom = 4.dp)) {
        Text(summaryLineText(meta, inUse, updating), style = Type.small, color = p.muted)
        if (pageRules && meta.webError != null) {
            Spacer(Modifier.height(2.dp))
            Text("Page rules failed to build: ${meta.webError}", style = Type.small, color = p.warn)
        }
    }
}

/** Check how one site is handled across DNS and browsers, with one-tap fixes. */
@Composable
private fun FixSiteSection(
    domain: String,
    onDomainChange: (String) -> Unit,
    notASite: Boolean,
    host: String?,
    verdict: DomainCheck?,
    site: SiteCheck?,
    settings: Settings,
    paused: Boolean,
    userExcluded: Boolean,
    onAction: (ShareAction, String) -> Unit,
) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxWidth()) {
        SectionHeading("Fix a site")
        InputField(
            domain,
            onDomainChange,
            "example.com",
            Modifier.fillMaxWidth().padding(horizontal = Gutter),
            label = "Site to check",
            icon = AdIcons.Search,
            error = notASite,
        )
        AnimatedVisibility(visible = notASite, enter = fadeIn(tween(Motion.MEDIUM)), exit = fadeOut(tween(Motion.SHORT))) {
            Text(NOT_A_SITE_HINT, style = Type.small, color = p.warn, modifier = Modifier.padding(start = Gutter + 4.dp, top = 6.dp))
        }
        AnimatedContent(
            targetState = Triple(host, verdict, site),
            transitionSpec = { fadeIn(tween(Motion.MEDIUM)) togetherWith fadeOut(tween(Motion.SHORT)) },
            label = "verdict",
        ) { (h, v, c) ->
            if (h != null && v != null) {
                val live = fixSiteCurrent(domain, h)
                val actions = shareActions(h, settings, c, HttpsConfig.available, userExcluded)
                Card(Modifier.padding(top = 10.dp)) {
                    // The name this card answers for, as checked (its DNS form).
                    Text(h, style = Type.domain, color = p.text)
                    Spacer(Modifier.height(10.dp))
                    val pausedNow = paused && v.running
                    val (dnsLabel, dnsValue) = dnsVerdict(v, pausedNow)
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(dnsLabel, style = Type.small, color = p.muted, modifier = Modifier.width(104.dp))
                        Text(
                            dnsValue,
                            style = Type.bodyStrong,
                            color = if (v.blocked && v.running && !pausedNow) p.blocked else p.text,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val why = fixSiteWhy(v.rule, v.list, settings)
                    if (why.isNotEmpty()) {
                        Text(why, style = Type.mono, color = p.muted, modifier = Modifier.padding(bottom = 8.dp))
                    }
                    if (!v.running) {
                        Text("Protection is off (showing saved rules)", style = Type.small, color = p.warn, modifier = Modifier.padding(bottom = 8.dp))
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.Top) {
                        Text("Page filtering", style = Type.small, color = p.muted, modifier = Modifier.width(104.dp))
                        Column(Modifier.weight(1f)) {
                            browserLines(c, settings, HttpsConfig.available, userExcluded).forEach { (line, warn) ->
                                Text(underPageHeading(line), style = Type.body, color = if (warn) p.warn else p.text)
                            }
                        }
                    }
                    if (actions.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        actions.forEachIndexed { i, action ->
                            if (i > 0) Spacer(Modifier.height(8.dp))
                            ActionButton(
                                action.label,
                                Modifier.fillMaxWidth(),
                                filled = i == 0 && fixSitePrimaryFilled(action, v),
                                enabled = live,
                            ) { onAction(action, h) }
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

/** What "Filter again" did, true to the state: it ends a temporary bypass, it does not claim pages are filtered. */
internal fun filterAgainText(ok: Boolean): String = if (ok) "Filtering resumed" else "No active bypass"

/** What a 15-minute page pause did. */
internal fun pauseSiteText(ok: Boolean): String = if (ok) "Page filtering paused for $SHARE_PAUSE_MINUTES min" else "Page filtering is not running"

internal const val NEVER_DECRYPT_ADDED = "Added to Never decrypted"

internal const val NOT_A_SITE_HINT = "Enter a domain like example.com"

internal const val BAD_LIST_URL_HINT = "Enter an HTTPS address"

/** Whether the list address field shows [BAD_LIST_URL_HINT]: not while what is typed can still become "https://". */
internal fun listUrlHint(url: String): Boolean =
    url.isNotBlank() && !isHttpsListUrl(url) && !"https://".startsWith(url.trim(), ignoreCase = true)

/** What Fix a site does with its field once the typing pauses. */
internal enum class SiteCheckStep {
    /** Nothing typed: no card. */
    CLEAR,

    /** Not a site name: no card, and the hint. */
    NOT_A_SITE,

    /** Ask the protection process. */
    CHECK,

    /** Not bound (the app went to the background): the card shown for this name stays. */
    KEEP,

    /** Not bound and no answer for this name yet: no card until it binds. */
    WAIT,
}

/**
 * The site Fix a site asks about: as typed or pasted, a name in its own script ("münchen.de") in
 * the ASCII form DNS uses.
 */
internal fun fixSiteHost(input: String): String? = UserRules.siteHostOrIdn(input)

/** [checked]: the name the card on screen answers for. */
internal fun siteCheckStep(input: String, bound: Boolean, checked: String?): SiteCheckStep {
    if (input.isBlank()) return SiteCheckStep.CLEAR
    val d = fixSiteHost(input) ?: return SiteCheckStep.NOT_A_SITE
    return when {
        bound -> SiteCheckStep.CHECK
        d == checked -> SiteCheckStep.KEEP
        else -> SiteCheckStep.WAIT
    }
}

/** A custom list row: toggling the row switches the list; the trailing icon opens removal (sibling targets). */
@Composable
private fun CustomListRow(name: String, meta: ListMetaLine?, fallback: String, checked: Boolean, onToggle: (Boolean) -> Unit, onManage: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .toggleable(value = checked, role = Role.Switch) { Haptics.toggle(view, it); onToggle(it) }
                .padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(name, style = Type.body, color = p.text)
                Spacer(Modifier.height(3.dp))
                ListMetaText(meta, fallback)
            }
            Spacer(Modifier.width(12.dp))
            AdusterSwitch(checked)
        }
        Box(
            Modifier
                .padding(end = 4.dp)
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Remove $name", onClick = onManage),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AdIcons.More, "Remove $name", tint = p.muted, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * A section's lists inside one grouped 16 dp card: name, rules and age (or what it is), and
 * switch. [dimmed]: the lists wait for page filtering (still switchable). [openDnsOptions]: where
 * a list that follows Block DNS bypass leads.
 */
private fun LazyListScope.listCards(
    lists: List<FilterList>,
    s: Settings,
    meta: FilterMeta,
    onChange: (FilterList, Boolean) -> Unit,
    dimmed: Boolean = false,
    openDnsOptions: () -> Unit = {},
) {
    groupItems(lists, key = { it.id }) { l ->
        ListToggle(l, meta.lists[l.id], FilterCatalog.isEnabled(l, s), dimmed, openDnsOptions) { onChange(l, it) }
    }
}

/**
 * The last check of the lists in use ([ids]) brought no new version of any: it checked, it did not
 * update. A run stamps the lists it brought before it ends, so within its hour they came with it.
 * Home and Filters' header say the same verb from this.
 */
internal fun listsNothingNew(m: FilterMeta, ids: List<String>): Boolean {
    val newest = ids.maxOfOrNull { m.lists[it]?.updatedAt ?: 0L } ?: 0L
    return !(newest > 0 && newest >= m.lastRun - 3_600_000L)
}

/**
 * A list's second line, the same on every kind of list row (catalog, custom, the Device list, one
 * that follows a setting): how many rules, and when it last changed or that its update failed.
 */
internal data class ListMetaLine(val rules: String?, val updated: String?, val failed: Boolean)

internal fun listMetaLine(m: ListMeta?, enabled: Boolean, now: Long = System.currentTimeMillis()): ListMetaLine {
    val count = (m?.rules ?: 0) + (m?.dnsCovered ?: 0)
    val updated = when {
        m?.error != null -> "Update failed"
        enabled && m != null && m.updatedAt > 0 -> "Updated ${ago(m.updatedAt, now)}"
        else -> null
    }
    return ListMetaLine(if (count > 0) counted(count, "rule") else null, updated, m?.error != null)
}

/** [meta] as one line with a hairline between its parts; at large fonts its parts on two lines, no hairline left over. */
@Composable
private fun ListMetaText(meta: ListMetaLine?, fallback: String?) {
    val p = LocalPalette.current
    val rules = meta?.rules
    val updated = meta?.updated
    if (rules == null && updated == null) {
        if (fallback != null) Text(fallback, style = Type.small, color = p.muted)
        return
    }
    val updatedColor = if (meta.failed) p.warn else p.muted
    if (LocalDensity.current.fontScale > 1.3f || rules == null || updated == null) {
        Column {
            rules?.let { Text(it, style = Type.small, color = p.muted) }
            updated?.let { Text(it, style = Type.small, color = updatedColor) }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(rules, style = Type.small, color = p.muted, maxLines = 1)
        Box(Modifier.width(1.dp).height(12.dp).background(p.line))
        Text(updated, style = Type.small, color = updatedColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ListToggle(l: FilterList, m: ListMeta?, enabled: Boolean, dimmed: Boolean, openDnsOptions: () -> Unit, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val line = listMetaLine(m, enabled)
    if (FilterCatalog.followsSetting(l)) {
        // On exactly when DNS options › Block DNS bypass is (no switch of its own): opens it.
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = "Open DNS options", onClick = openDnsOptions)
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(l.name, style = Type.body, color = p.text)
                Spacer(Modifier.height(3.dp))
                ListMetaText(line.takeIf { enabled }, "Follows Block DNS bypass")
            }
            Spacer(Modifier.width(16.dp))
            ValueText(if (enabled) "On" else "Off")
            Spacer(Modifier.width(4.dp))
            Chevron()
        }
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = enabled, role = Role.Switch) { Haptics.toggle(view, it); onChange(it) }
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(l.name, style = Type.body, color = if (dimmed) p.text2 else p.text)
            if (line.rules != null || line.updated != null) {
                Spacer(Modifier.height(3.dp))
                ListMetaText(line, fallback = null)
            }
        }
        Spacer(Modifier.width(16.dp))
        AdusterSwitch(enabled, muted = dimmed)
    }
}

@Composable
private fun AddListDialog(known: Set<String>, onDismiss: () -> Unit, onAdd: (String, String, Boolean) -> Unit) {
    val p = LocalPalette.current
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var web by rememberSaveable { mutableIntStateOf(0) }
    // The same list twice would be downloaded and compiled twice.
    val duplicate = url.trim().lowercase() in known
    val badUrl = listUrlHint(url)
    val valid = isHttpsListUrl(url) && name.isNotBlank() && !duplicate
    AdSheet(
        "Add a list",
        onDismiss = onDismiss,
        confirm = "Add",
        confirmEnabled = valid,
        onConfirm = { if (valid) onAdd(name.trim(), url.trim(), web == 1) },
    ) {
        InputField(name, { name = it }, "Name", Modifier.fillMaxWidth(), label = "List name", color = p.bg, kind = InputKind.NAME)
        Spacer(Modifier.height(10.dp))
        InputField(url, { url = it }, "https://…", Modifier.fillMaxWidth(), label = "List address", error = duplicate || badUrl, color = p.bg)
        if (duplicate) Text("List already added", style = Type.small, color = p.warn, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
        else if (badUrl) Text(BAD_LIST_URL_HINT, style = Type.small, color = p.warn, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
        if (HttpsConfig.available) {
            Spacer(Modifier.height(12.dp))
            ChipTabs(listOf("All apps (DNS)", "Browser pages"), web, { web = it })
        }
    }
}
