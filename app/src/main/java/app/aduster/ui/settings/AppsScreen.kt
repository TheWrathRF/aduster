package app.aduster.ui.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.ui.BackBar
import app.aduster.ui.InstalledApp
import app.aduster.ui.MainViewModel
import app.aduster.ui.common.AppIcon
import app.aduster.ui.common.AppRowText
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.InputField
import app.aduster.ui.common.InputKind
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.ToggleRow
import app.aduster.ui.common.groupItems
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette

@Composable
fun AppsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val p = LocalPalette.current
    val iconVersion by vm.iconVersion.collectAsStateWithLifecycle()
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var showBackground by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { apps = vm.installedApps() }

    // Toggles are collected and saved together a second after the last one (and on leaving):
    // each saved change rebuilds the VPN for every app.
    // Null until the stored set is read: after the main process was killed this screen is
    // restored before DataStore's first read, and starting from the placeholder settings would
    // save an empty set over the user's exclusions (the same guard as My rules).
    // Kept across a rotation: read again from the store, a toggle whose save had not landed yet
    // would come back as the old set and be saved over the new one a second later.
    var excluded by rememberSaveable(stateSaver = NullableSetSaver) { mutableStateOf<Set<String>?>(null) }
    // The set as last saved (null until read): leaving without a change saves nothing.
    var saved by rememberSaveable(stateSaver = NullableSetSaver) { mutableStateOf<Set<String>?>(null) }
    // The exclusions as the screen opened: the order follows them, so a row does not jump away
    // from under the finger that toggled it.
    var opened by rememberSaveable(stateSaver = SetSaver) { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(Unit) {
        if (excluded == null) excluded = vm.storedSettings().excludedApps.also { opened = it; saved = it }
    }
    val current = excluded ?: emptySet()
    val scope = rememberCoroutineScope()
    fun flush() {
        val want = exclusionsToSave(excluded, saved) ?: return
        val before = saved
        // Marked saved at once (the three triggers below must not each write it), taken back when
        // the write failed: the next change or leaving the screen writes it again.
        saved = want
        val write = vm.update { it.copy(excludedApps = want) }
        scope.launch {
            val written = write.await()
            saved = exclusionsSavedAfter(saved, want, before, written)
        }
    }
    LaunchedEffect(excluded) {
        if (excluded == null) return@LaunchedEffect
        delay(1000)
        flush()
    }
    val latestFlush by rememberUpdatedState(::flush)
    // Not on a rotation: the set is kept across it, and each save rebuilds the VPN for every app.
    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations != true) latestFlush()
        }
    }
    // Leaving the app saves too (as My rules does): an app excluded and opened within the second
    // would otherwise still go through Aduster.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) latestFlush()
    }

    // Filtered and sorted only when its inputs change, not for every icon that loads. An
    // excluded app stays listed, also one excluded since the screen opened; the apps excluded
    // when it opened come first, so the state is visible at a glance and a row does not jump.
    val shown = remember(apps, query, showBackground, opened, current) {
        shownApps(apps.orEmpty(), query, showBackground, opened + current).sortedByDescending { it.pkg in opened }
    }

    // Above the keyboard while searching: the last results stay reachable.
    Column(Modifier.fillMaxSize().imePadding()) {
        BackBar("Excluded apps", onBack) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .then(if (showBackground) Modifier.background(p.surfaceHigh).border(1.dp, p.edge, CircleShape) else Modifier)
                    .toggleable(value = showBackground, role = Role.Switch) { showBackground = it }
                    .semantics { contentDescription = "Show background apps" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(AdIcons.Tune, null, tint = if (showBackground) p.accent else p.muted, modifier = Modifier.size(20.dp))
            }
        }
        ScreenNote("Selected apps bypass protection")
        InputField(query, { query = it }, "Search apps", Modifier.fillMaxWidth().padding(horizontal = Gutter), icon = AdIcons.Search, kind = InputKind.SEARCH)
        Spacer(Modifier.height(14.dp))
        if (apps == null) {
            ScreenNote("Loading apps…")
        } else if (shown.isEmpty()) {
            ScreenNote(if (query.isNotBlank()) "No matching apps" else "No apps found")
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            groupItems(shown, key = { it.pkg }, dividerStart = AppRowText) { a ->
                val isExcluded = uidExcluded(a, current, apps.orEmpty())
                val toggle = { v: Boolean ->
                    val e = excluded
                    if (e != null) excluded = withSharedUid(e, a, v, apps.orEmpty())
                }
                val icon = remember(iconVersion, a.pkg) { vm.appIcon(a.pkg) }
                ToggleRow(a.label, a.note, checked = isExcluded, enabled = a.network || isExcluded, leading = { AppIcon(icon) }, onChange = toggle)
            }
        }
    }
}

/**
 * What Excluded apps saves: the edited set when it differs from the one last saved, null when
 * there is nothing to save (not read yet, or no change).
 */
internal fun exclusionsToSave(edited: Set<String>?, saved: Set<String>?): Set<String>? =
    edited?.takeIf { saved != null && it != saved }

/**
 * What counts as saved once a write of [want] ended: [want] when [written], else what was saved
 * [before]. Only while [now] (the mark as the screen holds it) is still that write's own: a newer
 * write took over the mark when it started, and an older one ending late must not set it back.
 */
internal fun exclusionsSavedAfter(now: Set<String>?, want: Set<String>, before: Set<String>?, written: Boolean): Set<String>? =
    if (now != want) now else if (written) want else before

/**
 * [excluded] with [app] switched [on], together with every listed package of its UID: Android
 * excludes an app from a VPN by its UID, so the packages that share one go together (as the Log's
 * Exclude does), and the screen shows them all as they are.
 */
internal fun withSharedUid(excluded: Set<String>, app: InstalledApp, on: Boolean, apps: List<InstalledApp>): Set<String> {
    val same = apps.filter { it.uid == app.uid }.map { it.pkg }.toSet() + app.pkg
    return if (on) excluded + same else excluded - same
}

/** [app] is excluded: it, or a package sharing its UID (Android excludes the whole UID). */
internal fun uidExcluded(app: InstalledApp, excluded: Set<String>, apps: List<InstalledApp>): Boolean =
    app.pkg in excluded || apps.any { it.uid == app.uid && it.pkg in excluded }

/** A set of package names in the saved state, as a list (null: not read yet, nothing saved). */
private val NullableSetSaver = Saver<Set<String>?, ArrayList<String>>(
    save = { it?.let { s -> ArrayList(s) } },
    restore = { it.toSet() },
)

private val SetSaver = Saver<Set<String>, ArrayList<String>>(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)
