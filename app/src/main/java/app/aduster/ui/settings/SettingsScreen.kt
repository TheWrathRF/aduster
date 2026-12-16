package app.aduster.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.aduster.BuildConfig
import app.aduster.core.Upstreams
import app.aduster.filters.UserRules
import app.aduster.https.HttpsConfig
import app.aduster.settings.BlockMode
import app.aduster.settings.SettingsBackup
import app.aduster.settings.ThemeMode
import app.aduster.ui.BackBar
import app.aduster.ui.MainViewModel
import app.aduster.ui.Sub
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.ChoiceSheet
import app.aduster.ui.common.ClearLogDialog
import app.aduster.ui.common.Corners
import app.aduster.ui.common.Group
import app.aduster.ui.common.InputField
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.ScreenTitle
import app.aduster.ui.common.SectionHeading
import app.aduster.ui.common.SheetRow
import app.aduster.ui.common.ToggleRow
import app.aduster.ui.common.ValueRow
import app.aduster.ui.common.ValueText
import app.aduster.ui.pageFilteringStatus
import app.aduster.ui.fmt
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import kotlinx.coroutines.launch

private enum class Dialog { UPSTREAM, INTERVAL, THEME, BACKUP, ABOUT, LICENCES }

@Composable
fun SettingsScreen(vm: MainViewModel, open: (Sub) -> Unit) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val siteCount = remember(s.userRules) { UserRules.sites(s.userRules).let { it.allowed.size + it.blocked.size } }
    var dialog by rememberSaveable { mutableStateOf<Dialog?>(null) }
    val stats by vm.stats.collectAsStateWithLifecycle()
    val caInstalled by vm.caInstalled.collectAsStateWithLifecycle()
    var confirmUndo by rememberSaveable { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = vm.exportSettings(uri)
                Toast.makeText(ctx, if (ok) "Settings exported" else "Could not write the file", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val preview by vm.importPreview.collectAsStateWithLifecycle()
    val undoImport by vm.undoImport.collectAsStateWithLifecycle()
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                when (val r = vm.readImport(uri)) {
                    is SettingsBackup.Read.Ok -> vm.setImportPreview(r.preview)
                    SettingsBackup.Read.Newer -> Toast.makeText(ctx, "Update Aduster to import this backup", Toast.LENGTH_LONG).show()
                    SettingsBackup.Read.NotSettings -> Toast.makeText(ctx, "Not an Aduster settings file", Toast.LENGTH_SHORT).show()
                    SettingsBackup.Read.TooLarge -> Toast.makeText(ctx, "Too large for a settings backup", Toast.LENGTH_SHORT).show()
                    SettingsBackup.Read.Unreadable -> Toast.makeText(ctx, "Could not read the file", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        ScreenTitle("Settings")

        SectionHeading("Protection")
        Group {
            row {
                ValueRow(
                    "DNS server",
                    Upstreams.shortLabel(s.upstream, s.customUpstream),
                    onClick = { dialog = Dialog.UPSTREAM },
                    note = if (Upstreams.customInvalid(s.upstream, s.customUpstream)) Upstreams.INVALID_CUSTOM_NOTE else null,
                )
            }
            row {
                val status = pageFilteringStatus(HttpsConfig.available, s.httpsFiltering, caInstalled, stats, s.isPaused())
                ValueRow("Page filtering", status, onClick = { open(Sub.HTTPS) }, valueColor = if (pageStatusFine(status, HttpsConfig.available)) p.muted else p.warn)
            }
            row { ValueRow("Excluded apps", if (s.excludedApps.isEmpty()) "None" else fmt(s.excludedApps.size), onClick = { open(Sub.APPS) }) }
            row { ValueRow("Sites", if (siteCount == 0) "None" else fmt(siteCount), onClick = { open(Sub.SITES) }) }
        }

        SectionHeading("Filter updates")
        Group {
            row { ToggleRow("Automatic updates", checked = s.autoUpdate) { v -> vm.update { it.copy(autoUpdate = v) } } }
            if (s.autoUpdate) {
                row { ValueRow("Update frequency", interval(s.updateIntervalHours), onClick = { dialog = Dialog.INTERVAL }) }
                row { ToggleRow("Only on Wi-Fi", checked = s.updateWifiOnly) { v -> vm.update { it.copy(updateWifiOnly = v) } } }
                row { ToggleRow("Only while charging", checked = s.updateWhileCharging) { v -> vm.update { it.copy(updateWhileCharging = v) } } }
            }
        }

        SectionHeading("App")
        Group {
            row { ValueRow("Theme", s.theme.label, onClick = { dialog = Dialog.THEME }) }
            row { ValueRow("Request log", if (s.logEnabled) "On" else "Off", onClick = { open(Sub.LOG_SETTINGS) }) }
            row { ListRow("Backup", onClick = { dialog = Dialog.BACKUP }) { Chevron() } }
            row { ListRow("Diagnostics", onClick = { open(Sub.DIAGNOSTICS) }) { Chevron() } }
            row { ListRow("About Aduster", onClick = { dialog = Dialog.ABOUT }) { Chevron() } }
        }
        Spacer(Modifier.height(32.dp))
    }

    preview?.let { pv ->
        AdSheet(
            "Replace current settings?",
            onDismiss = { vm.setImportPreview(null) },
            confirm = "Import",
            dismiss = "Cancel",
            onConfirm = {
                vm.setImportPreview(null)
                scope.launch {
                    val ok = vm.applyImport(pv.settings)
                    Toast.makeText(ctx, if (ok) "Settings imported" else MainViewModel.NOT_SAVED, Toast.LENGTH_SHORT).show()
                }
            },
        ) {
            pv.summary.forEach { Text(it, style = Type.small, color = p.muted) }
        }
    }

    if (confirmUndo) {
        AdSheet(
            "Restore previous settings?",
            onDismiss = { confirmUndo = false },
            text = "Changes made since the import will also be lost.",
            confirm = "Restore settings",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                confirmUndo = false
                scope.launch {
                    val ok = vm.undoImport()
                    Toast.makeText(ctx, undoImportText(ok), Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    when (dialog) {
        Dialog.UPSTREAM -> DnsServerSheet(
            vm = vm,
            onDismiss = { dialog = null },
            onAdvanced = {
                dialog = null
                open(Sub.DNS_OPTIONS)
            },
        )
        Dialog.INTERVAL -> ChoiceSheet("Update frequency", listOf(12, 24, 48, 168), s.updateIntervalHours, { interval(it) }, onDismiss = { dialog = null }) { h ->
            dialog = null
            vm.update { it.copy(updateIntervalHours = h) }
        }
        Dialog.THEME -> ChoiceSheet("Theme", ThemeMode.entries, s.theme, { it.label }, onDismiss = { dialog = null }) { t ->
            dialog = null
            vm.update { it.copy(theme = t) }
        }
        Dialog.BACKUP -> AdSheet("Backup", onDismiss = { dialog = null }) {
            Text("Includes your rules, excluded apps, and custom lists", style = Type.small, color = p.muted, modifier = Modifier.padding(bottom = 4.dp))
            SheetRow("Export settings") {
                dialog = null
                runCatching { exporter.launch("aduster-settings.json") }
                    .onFailure { Toast.makeText(ctx, "No file picker available", Toast.LENGTH_SHORT).show() }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow("Import settings") {
                dialog = null
                runCatching { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                    .onFailure { Toast.makeText(ctx, "No file picker available", Toast.LENGTH_SHORT).show() }
            }
            if (undoImport) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
                SheetRow("Undo import", titleColor = p.accent) {
                    dialog = null
                    // Changed since the import: those changes go too, so it asks first. Read from
                    // the store, not the screen's copy: a save another screen just started counts.
                    scope.launch {
                        val imported = vm.importedSettings()
                        if (imported != null && SettingsBackup.changedSinceImport(vm.storedSettings(), imported)) {
                            confirmUndo = true
                        } else {
                            val ok = vm.undoImport()
                            Toast.makeText(ctx, undoImportText(ok), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        Dialog.ABOUT -> AdSheet("Aduster", onDismiss = { dialog = null }) {
            SheetInfoRow("Version", BuildConfig.VERSION_NAME)
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow("Website", value = WEBSITE.removePrefix("https://")) { openLink(ctx, WEBSITE) }
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow("Source code", value = "GitHub") { openLink(ctx, SOURCE) }
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
            SheetRow("Open-source licences", showChevron = true) { dialog = Dialog.LICENCES }
        }
        Dialog.LICENCES -> LicencesDialog { dialog = null }
        null -> {}
    }
}

/** Shared DNS server picker sheet opened from Home and Settings, with link to DNS options. */
@Composable
fun DnsServerSheet(vm: MainViewModel, onDismiss: () -> Unit, onAdvanced: () -> Unit) {
    val p = LocalPalette.current
    val s by vm.settings.collectAsStateWithLifecycle()
    var custom by rememberSaveable { mutableStateOf(false) }

    if (custom) {
        var value by rememberSaveable { mutableStateOf(s.customUpstream) }
        val valid = Upstreams.validCustom(value)
        val invalid = value.isNotBlank() && !valid
        val apply = {
            if (valid) {
                onDismiss()
                vm.update { it.copy(upstream = "custom", customUpstream = value) }
            }
        }
        AdSheet(
            "Custom DNS server",
            onDismiss = { custom = false },
            confirm = "Use",
            confirmEnabled = valid,
            onConfirm = apply,
        ) {
            InputField(
                value,
                { value = it.trim() },
                "https://dns.example/dns-query",
                Modifier.fillMaxWidth(),
                label = "DNS server address",
                error = invalid,
                color = p.bg,
                onSubmit = apply,
            )
            Text(
                if (invalid) "Enter a valid https:// or tls:// address" else "https:// for DoH, tls:// for DoT",
                style = Type.small,
                color = if (invalid) p.warn else p.muted,
                modifier = Modifier.padding(start = 4.dp, top = 8.dp),
            )
        }
        return
    }

    val effective = if (s.upstream == "custom" && !Upstreams.validCustom(s.customUpstream)) Upstreams.SYSTEM else Upstreams.byId(s.upstream)
    ChoiceSheet(
        title = "DNS server",
        options = Upstreams.presets,
        selected = effective,
        label = { Upstreams.sheetTitle(it) },
        detail = { Upstreams.sheetDetail(it) },
        onDismiss = onDismiss,
        footer = {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Corners.outer))
                    .clickable(role = Role.Button, onClick = onAdvanced)
                    .heightIn(min = 52.dp)
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(AdIcons.Tune, null, tint = p.text2, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(12.dp))
                Text("Advanced DNS settings", style = Type.body, color = p.text, modifier = Modifier.weight(1f))
                Chevron()
            }
        },
    ) { preset ->
        if (preset.id == "custom") {
            custom = true
        } else {
            onDismiss()
            vm.update { it.copy(upstream = preset.id) }
        }
    }
}

/** Advanced DNS options sub-screen (reached from the DNS server sheet). */
@Composable
fun DnsOptionsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var blockModeDialog by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BackBar("DNS options", onBack)

        SectionHeading("Blocked requests")
        Group {
            row { ValueRow("Reply to blocked lookups", s.blockMode.label, onClick = { blockModeDialog = true }) }
            row { ToggleRow("Check aliases", "Checks CNAME aliases for blocked domains", s.cnameCheck) { v -> vm.update { it.copy(cnameCheck = v) } } }
        }

        SectionHeading("Connection")
        Group {
            row { ToggleRow("Block DNS bypass", "Stops apps from using their own encrypted DNS", s.blockDnsBypass) { v -> vm.update(fetch = v) { it.copy(blockDnsBypass = v) } } }
            row { ToggleRow("Optimistic cache", "Uses cached answers while fetching fresh ones", s.optimisticCache) { v -> vm.update { it.copy(optimisticCache = v) } } }
            row { ToggleRow("IPv4-only answers", "Drops IPv6 answers, even while paused", s.ipv4Only) { v -> vm.update { it.copy(ipv4Only = v) } } }
        }
        Spacer(Modifier.height(32.dp))
    }

    if (blockModeDialog) {
        ChoiceSheet("Blocked requests", BlockMode.entries, s.blockMode, { it.label }, { it.detail }, onDismiss = { blockModeDialog = false }) { m ->
            blockModeDialog = false
            vm.update { it.copy(blockMode = m) }
        }
    }
}

/** Request log & statistics sub-screen (reached from Settings › Request log and Log › Log options). */
@Composable
fun LogSettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    var sizeDialog by rememberSaveable { mutableStateOf(false) }
    var clearDialog by rememberSaveable { mutableStateOf(false) }
    var resetDialog by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BackBar("Log settings", onBack)

        SectionHeading("History")
        Group {
            row {
                ToggleRow("Request log", "Stored in memory only", s.logEnabled) { v ->
                    vm.update { it.copy(logEnabled = v) }
                    if (!v) vm.clearCachedLog()
                }
            }
            if (s.logEnabled) {
                row { ValueRow("Log size", "${fmt(s.logSize)} entries", onClick = { sizeDialog = true }) }
                row { ToggleRow("Show app names", checked = s.resolveApps) { v -> vm.update { it.copy(resolveApps = v) } } }
            }
        }

        SectionHeading("Data")
        Group {
            row { ListRow("Clear log", onClick = { clearDialog = true }) }
            row { ListRow("Reset statistics", onClick = { resetDialog = true }, titleColor = p.blocked) }
        }
        Spacer(Modifier.height(32.dp))
    }

    if (sizeDialog) {
        ChoiceSheet("Log size", listOf(500, 2000, 5000, 10000), s.logSize, { "${fmt(it)} entries" }, onDismiss = { sizeDialog = false }) { n ->
            sizeDialog = false
            vm.update { it.copy(logSize = n) }
        }
    }

    if (clearDialog) {
        ClearLogDialog(vm.viewModelScope, { vm.clearLog() }) { clearDialog = false }
    }

    if (resetDialog) {
        AdSheet(
            "Reset statistics?",
            onDismiss = { resetDialog = false },
            text = "Clears all daily block counts.",
            confirm = "Reset statistics",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                resetDialog = false
                vm.viewModelScope.launch {
                    val ok = vm.resetStats()
                    Toast.makeText(ctx, if (ok) "Statistics reset" else "Could not reset statistics", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun SheetInfoRow(title: String, value: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = Type.body, color = LocalPalette.current.text, modifier = Modifier.weight(1f))
        ValueText(value)
    }
}

private const val WEBSITE = "https://www.aduster.site"
private const val SOURCE = "https://github.com/TheWrathRF/aduster"

/** In the phone's browser; a phone without one gets a short message instead of a crash. */
private fun openLink(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { Toast.makeText(ctx, "No browser to open $url", Toast.LENGTH_SHORT).show() }
}

/** Page filtering's states that need nothing from the user (the rest are said in amber). */
internal val PAGE_STATES_FINE = setOf("On", "Off", "Paused", "No browser")

/** A build without the page engine is no problem to fix: its "Unavailable" is quiet. */
internal fun pageStatusFine(status: String, available: Boolean): Boolean = !available || status in PAGE_STATES_FINE

private fun undoImportText(ok: Boolean) = if (ok) "Previous settings restored" else "Could not restore settings"

private fun interval(h: Int) = when (h) {
    24 -> "Daily"
    48 -> "Every 2 days"
    168 -> "Weekly"
    else -> "Every $h hours"
}
