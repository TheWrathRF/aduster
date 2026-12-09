package app.aduster.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.ui.BackBar
import app.aduster.ui.InstalledApp
import app.aduster.ui.MainViewModel
import app.aduster.ui.common.AppIcon
import app.aduster.ui.common.Group
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.groupItems
import app.aduster.ui.common.InputField
import app.aduster.ui.common.ToggleRow
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type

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
        scope.launch { saved = exclusionsSavedAfter(saved, want, before, write.await()) }
    }
    LaunchedEffect(excluded) {
        if (excluded == null) return@LaunchedEffect
        delay(1000)
        flush()
    }
    val latestFlush by rememberUpdatedState(::flush)
    // Not on a rotation: the set is kept across it, and each save rebuilds the VPN for every app.
    val activity = androidx.activity.compose.LocalActivity.current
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
        BackBar("Excluded apps", onBack)
        Text(
            "Excluded apps skip Aduster completely.",
            style = Type.small,
            color = p.muted,
            modifier = Modifier.padding(horizontal = Gutter, vertical = 8.dp),
        )
        InputField(query, { query = it }, "Search apps", Modifier.fillMaxWidth().padding(horizontal = Gutter), icon = app.aduster.ui.theme.AdIcons.Search)
        Spacer(Modifier.height(12.dp))
        Group { row { ToggleRow("Show background apps", checked = showBackground) { showBackground = it } } }
        Spacer(Modifier.height(12.dp))
        if (apps == null) {
            Text("Loading apps…", style = Type.small, color = p.muted, modifier = Modifier.padding(horizontal = Gutter + 16.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            groupItems(shown, key = { it.pkg }) { a ->
                val isExcluded = a.pkg in current
                val toggle = { v: Boolean ->
                    val e = excluded
                    if (e != null) excluded = if (v) e + a.pkg else e - a.pkg
                }
                val icon = remember(iconVersion, a.pkg) { vm.appIcon(a.pkg) }
                // An app without a network of its own: excluding it would change nothing (its
                // note names the app to exclude instead); one excluded anyway can be switched back.
                ToggleRow(a.label, a.note ?: a.pkg, checked = isExcluded, enabled = a.network || isExcluded, leading = { AppIcon(icon) }, onChange = toggle)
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

/** A set of package names in the saved state, as a list (null: not read yet, nothing saved). */
private val NullableSetSaver = androidx.compose.runtime.saveable.Saver<Set<String>?, ArrayList<String>>(
    save = { it?.let { s -> ArrayList(s) } },
    restore = { it.toSet() },
)

private val SetSaver = androidx.compose.runtime.saveable.Saver<Set<String>, ArrayList<String>>(
    save = { ArrayList(it) },
    restore = { it.toSet() },
)
