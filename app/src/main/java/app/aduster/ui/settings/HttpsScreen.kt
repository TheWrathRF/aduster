package app.aduster.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.aduster.filters.UpdatePhase
import app.aduster.https.Browser
import app.aduster.https.HttpsConfig
import app.aduster.ui.BackBar
import app.aduster.ui.MainViewModel
import app.aduster.ui.common.ActionButton
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.AppIcon
import app.aduster.ui.common.AppRowText
import app.aduster.ui.common.Card
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.Corners
import app.aduster.ui.common.Group
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.Haptics
import app.aduster.ui.common.InfoBanner
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.ProgressStrip
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.SectionHeading
import app.aduster.ui.common.TextAction
import app.aduster.ui.common.ToggleRow
import app.aduster.ui.common.ValueText
import app.aduster.ui.filters.EditorDraft
import app.aduster.ui.filters.EditorDraftSaver
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Page filtering in browsers: certificate state, toggle, supported browsers, and never-decrypted hosts. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HttpsScreen(vm: MainViewModel, onBack: () -> Unit) {
    if (!HttpsConfig.available) return Unavailable(onBack)
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val browsers by vm.browsers.collectAsStateWithLifecycle()
    val browsersRead by vm.browsersRead.collectAsStateWithLifecycle()
    val progress by vm.updateProgress.collectAsStateWithLifecycle()
    val iconVersion by vm.iconVersion.collectAsStateWithLifecycle()
    val installed by vm.caInstalled.collectAsStateWithLifecycle()
    var fingerprint by remember { mutableStateOf<String?>(null) }
    // Null until checked: the step waits for it, never showing Ready or Save on a guess.
    var needsNew by remember { mutableStateOf<Boolean?>(null) }
    var savedAs by remember { mutableStateOf<String?>(null) }
    var recreateDialog by rememberSaveable { mutableStateOf(false) }
    var showCertDetails by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(stateSaver = EditorDraftSaver) { mutableStateOf<EditorDraft?>(null) }
    LaunchedEffect(Unit) {
        val stored = vm.storedSettings().httpsExclusions
        val restored = vm.takeRetainedDraft("https_exclusions") ?: draft
        draft = restored?.based(stored) ?: EditorDraft.loaded(stored, trimStart = true)
    }
    val read by vm.settingsRead.collectAsStateWithLifecycle()
    LaunchedEffect(s.httpsExclusions, read, draft == null) { if (read) draft = draft?.stored(s.httpsExclusions) }
    val exclusions = draft?.text.orEmpty()
    val dirty = draft?.changed == true
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()

    fun save(toast: String? = null) {
        val d = draft?.takeIf { it.changed } ?: return
        val want = d.toSave
        draft = d.saving()
        val write = vm.update(saved = toast) { it.copy(httpsExclusions = want) }
        scope.launch {
            val written = write.await()
            draft = draft?.afterSave(want, written)
        }
    }

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.refreshCaInstalled()
            fingerprint = withContext(Dispatchers.IO) { vm.caFingerprint() }
            needsNew = withContext(Dispatchers.IO) { vm.caNeedsNew() }
            savedAs = withContext(Dispatchers.IO) { vm.caSavedName() }
            vm.refreshBrowsers()
        }
    }

    val activity = ctx as? android.app.Activity
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations == true) {
                val d = draft
                if (d != null && d.changed && d.saveable() == null) vm.retainDraft("https_exclusions", d)
            } else {
                vm.retainDraft("https_exclusions", null)
                save("Never-decrypt list saved")
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) save()
    }

    val step = certStep(installed, needsNew, savedAs)

    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())) {
        BackBar("Page filtering", onBack)
        Spacer(Modifier.height(10.dp))

        // One step at a time: what to do now and its one button, then the switch once it is done.
        when (step) {
            CertStep.READY -> {
                InfoBanner(
                    icon = AdIcons.Shield,
                    title = "Certificate installed",
                    detail = "Ready for browser filtering",
                    onClick = if (fingerprint != null) ({ showCertDetails = !showCertDetails }) else null,
                    trailing = if (fingerprint != null) ({ Chevron(turned = showCertDetails) }) else null,
                )
                if (showCertDetails) {
                    fingerprint?.let { fp ->
                        Card(Modifier.padding(top = 8.dp)) {
                            CertificateFingerprint(fp)
                        }
                    }
                }
            }
            CertStep.CHECKING -> InfoBanner(icon = AdIcons.Shield, title = "Checking certificate…")
            else -> {
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AdIcons.Warn, null, tint = p.warn, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(
                            if (step == CertStep.REPLACE) "Certificate unusable" else "Certificate required",
                            style = Type.bodyStrong,
                            color = p.text,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    when (step) {
                        CertStep.SAVE -> {
                            Text("Save Aduster's certificate to Downloads to filter ads inside browser pages.", style = Type.small, color = p.text2)
                            Spacer(Modifier.height(14.dp))
                            ActionButton("Save certificate", Modifier.fillMaxWidth(), filled = true) {
                                scope.launch {
                                    val name = vm.exportCa()
                                    fingerprint = withContext(Dispatchers.IO) { vm.caFingerprint() }
                                    if (name != null) savedAs = name
                                    Toast.makeText(ctx, if (name != null) "Saved as Downloads/$name" else "Could not save certificate", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        CertStep.INSTALL -> {
                            Text(installStep(savedAs), style = Type.small, color = p.text2)
                            Spacer(Modifier.height(14.dp))
                            ActionButton("Open Settings", Modifier.fillMaxWidth(), filled = true) {
                                runCatching { ctx.startActivity(Intent(AndroidSettings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                TextAction("Save again", color = p.muted) {
                                    scope.launch {
                                        val name = vm.exportCa()
                                        fingerprint = withContext(Dispatchers.IO) { vm.caFingerprint() }
                                        if (name != null) savedAs = name
                                        Toast.makeText(ctx, if (name != null) "Saved as Downloads/$name" else "Could not save certificate", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            fingerprint?.let { fp ->
                                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(1.dp).background(p.line))
                                CertificateFingerprint(fp)
                            }
                        }
                        else -> {
                            Text("Replace this certificate to resume page filtering.", style = Type.small, color = p.text2)
                            Spacer(Modifier.height(14.dp))
                            ActionButton("Create new certificate", Modifier.fillMaxWidth(), filled = true) { recreateDialog = true }
                        }
                    }
                }
            }
        }

        val certReady = installed == true && needsNew == false
        Spacer(Modifier.height(14.dp))
        Group {
            row {
                ToggleRow(
                    "Filter pages",
                    when {
                        certReady -> "Hide ads inside web pages"
                        needsNew == true -> "Create a new certificate first"
                        s.httpsFiltering -> "Certificate required"
                        else -> "Install certificate first"
                    },
                    checked = s.httpsFiltering,
                    enabled = certReady || s.httpsFiltering,
                ) { vm.setHttpsFiltering(it) }
            }
        }

        val work = progress?.takeIf { it.withPages || (s.httpsFiltering && it.phase == UpdatePhase.WAITING_NETWORK) }
        ProgressStrip(
            phase = work?.phase,
            done = work?.done ?: 0,
            total = work?.total ?: 0,
            failed = work?.failed.orEmpty(),
            withPages = true,
            modifier = Modifier.padding(top = 8.dp),
        )

        SectionHeading("Browsers")
        val pagesOn = s.httpsFiltering && certReady
        // Supported is not filtered: only while protection runs, unpaused, with the page engine up.
        val active = stats?.running == true && stats?.httpsActive == true && !s.isPaused()
        val browserRows = remember(browsers, stats?.filteredBrowsers, stats?.untrustedBrowsers, pagesOn, s.excludedApps, active) {
            browserFilterRows(browsers, stats?.filteredBrowsers.orEmpty(), stats?.untrustedBrowsers.orEmpty(), pagesOn, s.excludedApps, active)
        }
        if (!browsersRead) {
            ScreenNote("Checking browsers…")
        } else if (browserRows.isEmpty()) {
            ScreenNote("No browsers installed")
        } else {
            Group(dividerStart = AppRowText) {
                browserRows.forEach { r ->
                    row {
                        val icon = remember(iconVersion, r.browser.pkg) { vm.appIcon(r.browser.pkg) }
                        ListRow(r.browser.name, leading = { AppIcon(icon) }) {
                            ValueText(r.status, if (r.pageFiltered) p.accent else p.muted)
                        }
                    }
                }
            }
        }

        SectionHeading("Never decrypted")
        ScreenNote("One domain per line. Sensitive sites are already excluded.", Modifier.padding(top = 0.dp))
        val exclShape = RoundedCornerShape(Corners.card)
        BasicTextField(
            value = exclusions,
            onValueChange = { v -> draft = draft?.typed(v) },
            textStyle = Type.mono.copy(color = p.text),
            cursorBrush = SolidColor(p.accent),
            modifier = Modifier
                .padding(horizontal = Gutter)
                .fillMaxWidth()
                .clip(exclShape)
                .background(p.surface)
                .border(1.dp, p.edge, exclShape)
                .padding(16.dp)
                .heightIn(min = 100.dp)
                .semantics { contentDescription = "Never decrypted sites" },
            decorationBox = { inner ->
                if (exclusions.isEmpty()) Text("example.org", style = Type.mono, color = p.muted)
                inner()
            },
        )
        val invalid = remember(exclusions) { HttpsConfig.invalidExclusionLines(exclusions) }
        if (invalid.isNotEmpty()) {
            ScreenNote(invalidLinesNote(invalid.take(8)), color = p.warn)
        }
        if (dirty) {
            Row(Modifier.padding(horizontal = Gutter)) {
                Spacer(Modifier.weight(1f))
                TextAction("Save") { save() }
            }
        }
        Spacer(Modifier.height(32.dp))
    }

    if (recreateDialog) {
        AdSheet(
            "Create a new certificate?",
            onDismiss = { recreateDialog = false },
            text = "Replaces the current certificate. Install the new one to resume page filtering.",
            confirm = "Create",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                recreateDialog = false
                scope.launch {
                    val name = vm.recreateCa()
                    vm.notifyCore()
                    fingerprint = withContext(Dispatchers.IO) { vm.caFingerprint() }
                    needsNew = withContext(Dispatchers.IO) { vm.caNeedsNew() }
                    // The old file is of no use now: without the new one saved, the step is Save again.
                    savedAs = name
                    Toast.makeText(ctx, if (name != null) "Saved as Downloads/$name" else "Could not create certificate", Toast.LENGTH_LONG).show()
                }
            },
        )
    }
}

@Composable
private fun CertificateFingerprint(fp: String) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val view = LocalView.current
    val copy = {
        Haptics.confirm(view)
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("fingerprint", fp))
        Toast.makeText(ctx, "Fingerprint copied", Toast.LENGTH_SHORT).show()
    }
    Text("Certificate fingerprint (SHA-256)", style = Type.small, color = p.muted)
    Spacer(Modifier.height(4.dp))
    Text(
        formatFingerprint(fp),
        style = Type.mono,
        color = p.text2,
        modifier = Modifier
            .clip(RoundedCornerShape(Corners.inner))
            .clickable(onClickLabel = "Copy fingerprint", onClick = copy),
    )
}

/** Breaks a colon-separated hex fingerprint into 8-byte lines so wrapping never splits a byte or leaves a leading colon. */
internal fun formatFingerprint(fp: String): String {
    val bytes = fp.trim().split(':').filter { it.isNotEmpty() }
    if (bytes.size <= 8) return fp.trim()
    return bytes.chunked(8).joinToString("\n") { it.joinToString(":") }
}

/** Where the certificate's setup stands: each has one step to show and one button. */
internal enum class CertStep { CHECKING, SAVE, INSTALL, READY, REPLACE }

internal fun certStep(installed: Boolean?, needsNew: Boolean?, savedAs: String?): CertStep = when {
    needsNew == true -> CertStep.REPLACE
    installed == null || needsNew == null -> CertStep.CHECKING
    installed -> CertStep.READY
    !savedAs.isNullOrBlank() -> CertStep.INSTALL
    else -> CertStep.SAVE
}

internal fun installStep(saved: String?): String =
    "Search Android Settings for \"CA certificate\", tap Install anyway, and select ${saved?.takeIf { it.isNotBlank() } ?: "Aduster_CA.crt"} in Downloads."

/** The Never decrypted editor's note on lines it cannot use: "Invalid entry on line 2", "Invalid entries on lines 2, 5". */
internal fun invalidLinesNote(lines: List<Int>): String =
    if (lines.size == 1) "Invalid entry on line ${lines[0]}" else "Invalid entries on lines ${lines.joinToString(", ")}"

private val CHROMIUM_EXACT = setOf(
    "com.android.chrome",
    "com.chrome.beta",
    "com.chrome.dev",
    "com.chrome.canary",
    "org.chromium.chrome",
    "app.vanadium.browser",
    "org.cromite.cromite",
    "org.bromite.bromite",
    "com.brave.browser",
    "com.brave.browser_beta",
    "com.brave.browser_nightly",
    "com.microsoft.emmx",
    "com.microsoft.emmx.beta",
    "com.microsoft.emmx.dev",
    "com.microsoft.emmx.canary",
    "com.sec.android.app.sbrowser",
    "com.sec.android.app.sbrowser.beta",
    "com.vivaldi.browser",
    "com.vivaldi.browser.snapshot",
    "com.opera.browser",
    "com.opera.browser.beta",
    "com.opera.gx",
    "com.opera.touch",
    "com.kiwibrowser.browser",
    "com.yandex.browser",
    "com.yandex.browser.beta",
    "com.yandex.browser.alpha",
    "com.mi.globalbrowser",
)

private val CHROMIUM_PREFIXES = listOf(
    "org.chromium.",
    "org.ungoogled.chromium.",
    "com.chrome.",
    "com.brave.browser",
    "com.microsoft.emmx",
    "com.vivaldi.browser",
    "com.sec.android.app.sbrowser",
    "com.opera.browser",
)

internal fun isChromiumBrowser(pkg: String): Boolean {
    val id = pkg.lowercase()
    return id in CHROMIUM_EXACT || CHROMIUM_PREFIXES.any { id.startsWith(it) }
}

internal data class BrowserFilterRow(val browser: Browser, val pageFiltered: Boolean, val status: String)

internal fun browserFilterRows(
    browsers: List<Browser>,
    filteredBrowsers: List<String> = emptyList(),
    untrustedBrowsers: List<String> = emptyList(),
    pagesOn: Boolean = true,
    excludedApps: Set<String> = emptySet(),
    /** Page filtering runs now (protection on, not paused, the page engine up). */
    active: Boolean = true,
): List<BrowserFilterRow> = browsers.map { b ->
    if (b.pkg in excludedApps) return@map BrowserFilterRow(b, false, "Excluded")
    // What the browser can do, apart from whether page filtering runs now.
    val supported = when {
        b.name in untrustedBrowsers -> false
        b.name in filteredBrowsers -> true
        else -> isChromiumBrowser(b.pkg)
    }
    when {
        supported && pagesOn && active -> BrowserFilterRow(b, true, "Page filtering")
        supported -> BrowserFilterRow(b, false, "Supported")
        else -> BrowserFilterRow(b, false, "DNS only")
    }
}

@Composable
private fun Unavailable(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        BackBar("Page filtering", onBack)
        ScreenNote("Not in this build", Modifier.padding(top = 8.dp))
    }
}
