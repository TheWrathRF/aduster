package app.aduster.ui.filters

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.filters.UserRules
import app.aduster.ui.BackBar
import app.aduster.ui.MainViewModel
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.Corners
import app.aduster.ui.common.GroupSegment
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.Haptics
import app.aduster.ui.common.InputField
import app.aduster.ui.common.InputKind
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.Motion
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.UnderlineTabs
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Whole sites the user allows or blocks everywhere, managed without writing rules: an allowed
 * site becomes `@@||site^`, a blocked one `||site^`. Both live among "My rules".
 */
@Composable
fun SitesScreen(vm: MainViewModel, onBack: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val s by vm.settings.collectAsStateWithLifecycle()
    val sites = remember(s.userRules) { UserRules.sites(s.userRules) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var addSheet by rememberSaveable { mutableStateOf(false) }
    val undoBar = remember { SnackbarHostState() }

    val list = if (tab == 0) sites.allowed else sites.blocked

    fun remove(h: String, wasAllowed: Boolean) {
        Haptics.confirm(view)
        val saved = vm.setSite(h, null)
        scope.launch {
            if (!saved.await()) return@launch
            undoBar.currentSnackbarData?.dismiss()
            val r = undoBar.showSnackbar("Site removed", actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) vm.restoreSiteIfAbsent(h, wasAllowed)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            BackBar("Sites", onBack)
            ScreenNote("Site rules take priority over filter lists")
            UnderlineTabs(
                options = listOf("Allow", "Block"),
                selected = tab,
                onSelect = { tab = it },
            )
            val total = list.size + 1
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 14.dp, bottom = 32.dp)) {
                itemsIndexed(list, key = { _, h -> "$tab-$h" }) { i, h ->
                    GroupSegment(i, total, Modifier.animateItem()) {
                        SiteRow(h) { remove(h, wasAllowed = tab == 0) }
                    }
                }
                item(key = "add-site") {
                    GroupSegment(list.size, total) {
                        ListRow(
                            "Add a site",
                            leading = { Icon(AdIcons.Plus, null, tint = p.accent, modifier = Modifier.size(18.dp)) },
                            onClick = { addSheet = true },
                            titleColor = p.accent,
                        )
                    }
                }
            }
        }
        SnackbarHost(undoBar, Modifier.align(Alignment.BottomCenter).padding(horizontal = Gutter, vertical = 12.dp)) { d ->
            Snackbar(d, containerColor = p.surfaceHigh, contentColor = p.text, actionColor = p.accent, shape = RoundedCornerShape(Corners.outer))
        }
    }

    if (addSheet) {
        AddSiteSheet(
            allow = tab == 0,
            onDismiss = { addSheet = false },
            onAdd = { h ->
                addSheet = false
                Haptics.confirm(view)
                vm.setSite(h, tab == 0)
            },
        )
    }
}

@Composable
private fun AddSiteSheet(allow: Boolean, onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val p = LocalPalette.current
    var input by rememberSaveable { mutableStateOf("") }
    val host = UserRules.siteHostOrIdn(input)
    var notASite by remember { mutableStateOf(false) }
    LaunchedEffect(input) {
        if (input.isBlank() || host != null) {
            notASite = false
            return@LaunchedEffect
        }
        delay(250)
        notASite = true
    }
    AdSheet(
        title = if (allow) "Allow a site" else "Block a site",
        onDismiss = onDismiss,
        confirm = "Add",
        confirmEnabled = host != null,
        onConfirm = { if (host != null) onAdd(host) },
    ) {
        InputField(
            input,
            { input = it },
            "example.org",
            Modifier.fillMaxWidth(),
            label = "Domain",
            error = notASite,
            color = p.bg,
            kind = InputKind.ADDRESS,
            onSubmit = { if (host != null) onAdd(host) },
        )
        AnimatedVisibility(visible = notASite, enter = fadeIn(tween(Motion.MEDIUM)), exit = fadeOut(tween(Motion.SHORT))) {
            Text(NOT_A_SITE_HINT, style = Type.small, color = p.warn, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
        }
    }
}

@Composable
private fun SiteRow(host: String, onRemove: () -> Unit) {
    val p = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(host, style = Type.domain, color = p.text, modifier = Modifier.weight(1f))
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AdIcons.Close, "Remove $host", tint = p.muted, modifier = Modifier.size(18.dp))
        }
    }
}
