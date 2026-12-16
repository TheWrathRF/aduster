package app.aduster.ui.share

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.filters.UserRules
import app.aduster.https.HttpsConfig
import app.aduster.settings.Settings
import app.aduster.ui.MainActivity
import app.aduster.ui.MainViewModel
import app.aduster.ui.SiteCheck
import app.aduster.ui.common.Corners
import app.aduster.ui.common.Group
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.IconRowText
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.RowIcon
import app.aduster.ui.filters.NEVER_DECRYPT_ADDED
import app.aduster.ui.filters.allowSiteRule
import app.aduster.ui.filters.browserLines
import app.aduster.ui.filters.filterAgainText
import app.aduster.ui.filters.pauseSiteText
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.AdusterTheme
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import app.aduster.ui.theme.initialTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the share sheet and Fix a site offer for a site, in order: the one temporary action (a
 * 15-minute page pause), then the lasting ones, each named by its reach.
 */
internal enum class ShareAction(val label: String) {
    PAUSE("Pause page filtering for 15 min"),
    FILTER_AGAIN("Filter again"),
    ALLOW("Allow this site everywhere"),
    NEVER_DECRYPT("Never decrypt"),
}

/** How long "Pause page filtering for 15 min" lasts. */
internal const val SHARE_PAUSE_MINUTES = 15

/**
 * The site of the first web address in what was shared ("Title\nhttps://…"), in its DNS form
 * (`münchen.de` gives `xn--mnchen-3ya.de`), or null. A user name before the host, an address
 * literal or a name longer than DNS allows never gives a wrong site.
 */
internal fun sharedHost(text: String?): String? {
    val url = Regex("""https?://[^\s<>"'()\[\]{}]+""", RegexOption.IGNORE_CASE).find(text ?: return null)?.value ?: return null
    val name = UserRules.authorityOf(url.substringAfter("://"))
        .substringAfterLast('@').substringBefore(':').trimEnd('.', ',', ';', '!')
    val ascii = UserRules.idnToAscii(name) ?: return null
    val host = UserRules.siteHost(ascii) ?: return null
    if (host.length > 253 || host.split('.').all { label -> label.all(Char::isDigit) }) return null
    return host
}

/**
 * Actions offered for [host] in the share sheet and Fix a site, in priority order: a 15-minute
 * page pause while the page is actively filtered, Filter again while bypassed, Allow this site
 * everywhere, and Never decrypt.
 */
internal fun shareActions(host: String, settings: Settings, site: SiteCheck?, pagesAvailable: Boolean, userExcluded: Boolean): List<ShareAction> = buildList {
    // A site the user allowed is not filtered in pages: nothing to pause.
    val filtered = site != null && site.decrypted && site.filteringActive && site.reasons.none { it.kind == "user_allowed" }
    if (pagesAvailable && settings.httpsFiltering && filtered) add(ShareAction.PAUSE)
    if (site?.bypassed == true) add(ShareAction.FILTER_AGAIN)
    val alreadyAllowed = UserRules.sites(settings.userRules).allowed.any { host == it || host.endsWith(".$it") } ||
        site?.reasons?.any { it.kind == "user_allowed" } == true
    if (!alreadyAllowed) add(ShareAction.ALLOW)
    val alreadyExcluded = userExcluded || site?.reasons?.any { it.kind == "never_decrypt" } == true
    if (pagesAvailable && settings.httpsFiltering && !alreadyExcluded) add(ShareAction.NEVER_DECRYPT)
}

/**
 * Whether the sheet asks the protection process about the site: only with page filtering on in a
 * build that has it. Otherwise the answer is always "no page filter", for which the sheet waited
 * up to 3 s while the process bound.
 */
internal fun shareAsksTheCore(settings: Settings, pagesAvailable: Boolean): Boolean = pagesAvailable && settings.httpsFiltering

/** What the sheet says when it has nothing to offer. */
internal fun nothingToChange(settings: Settings, pagesAvailable: Boolean): String =
    if (pagesAvailable && settings.httpsFiltering) "Already allowed and never decrypted" else "Already allowed"

/**
 * Share › Aduster from a browser: a sheet over the page with what can be done for its site. The
 * actions are the app's own (a timed pause the engine ends by itself, the user's rules, the
 * never-decrypt list); nothing here is a new switch.
 */
class ShareActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Shared text is a CharSequence (styled from some apps); an odd extra must not crash the sheet.
        val shared = runCatching { intent?.takeIf { it.action == Intent.ACTION_SEND }?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
        val host = sharedHost(shared)
        if (host == null) {
            Toast.makeText(this, "No web address found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val lightWindow = MainActivity.lightWindowPref(this)
        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            val read by vm.settingsRead.collectAsStateWithLifecycle()
            AdusterTheme(initialTheme(read, settings.theme, lightWindow)) {
                ShareSheet(vm, host, settings, onDone = { text ->
                    if (text != null) Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
                    finish()
                })
            }
        }
    }

    // Like the main window: bound while visible, so the sheet can ask the protection process
    // about the site and pause it (unbound, every answer was "page filtering is not running").
    override fun onStart() {
        super.onStart()
        vm.client.bind()
    }

    override fun onStop() {
        vm.client.unbind()
        super.onStop()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareSheet(vm: MainViewModel, host: String, settings: Settings, onDone: (String?) -> Unit) {
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()
    var site by remember { mutableStateOf<SiteCheck?>(null) }
    var checked by remember { mutableStateOf(false) }
    // The actions depend on the stored settings, not the placeholder shown before they are read.
    val read by vm.settingsRead.collectAsStateWithLifecycle()
    LaunchedEffect(host) {
        // Decided on the stored settings, not the placeholder shown before they are read.
        if (shareAsksTheCore(vm.storedSettings(), HttpsConfig.available)) {
            site = withContext(Dispatchers.IO) {
                vm.awaitCore()
                vm.checkSite(host)
            }
        }
        checked = true
    }
    val userExcluded = vm.userExcludes(host, settings)
    // One action at a time: a second tap while the first saves would act (and say so) twice.
    var busy by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { onDone(null) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = p.surface,
        contentColor = p.text,
        shape = RoundedCornerShape(topStart = Corners.sheet, topEnd = Corners.sheet),
        dragHandle = null,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(top = 16.dp, bottom = 20.dp).navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = Gutter + 4.dp, end = Gutter), verticalAlignment = Alignment.CenterVertically) {
                Text(host, style = Type.dialogTitle, color = p.text, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClickLabel = "Close") { onDone(null) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AdIcons.Close, "Close", tint = p.muted, modifier = Modifier.size(22.dp))
                }
            }
            if (!checked || !read) {
                // Up to 3 s while the protection process binds: a line, not an empty sheet.
                Text("Checking…", style = Type.small, color = p.muted, modifier = Modifier.padding(horizontal = Gutter + 4.dp))
                return@Column
            }
            browserLines(site, settings, HttpsConfig.available, userExcluded).forEach { (line, warn) ->
                Text(line, style = Type.small, color = if (warn) p.warn else p.muted, modifier = Modifier.padding(horizontal = Gutter + 4.dp))
            }
            Spacer(Modifier.height(14.dp))
            val actions = shareActions(host, settings, site, HttpsConfig.available, userExcluded)
            if (actions.isEmpty()) {
                Text(nothingToChange(settings, HttpsConfig.available), style = Type.body, color = p.muted, modifier = Modifier.padding(horizontal = Gutter + 4.dp, vertical = 14.dp))
            } else {
                Group(dividerStart = IconRowText) {
                    actions.forEach { action ->
                        val icon = when (action) {
                            ShareAction.PAUSE -> AdIcons.Time
                            ShareAction.FILTER_AGAIN -> AdIcons.Refresh
                            ShareAction.ALLOW -> AdIcons.Allow
                            ShareAction.NEVER_DECRYPT -> AdIcons.Lock
                        }
                        row {
                            ListRow(
                                title = action.label,
                                leading = { RowIcon(icon, enabled = !busy) },
                                onClick = if (!busy) ({
                                    busy = true
                                    when (action) {
                                        ShareAction.PAUSE -> scope.launch {
                                            val ok = vm.pauseSite(host, SHARE_PAUSE_MINUTES)
                                            onDone(pauseSiteText(ok))
                                        }
                                        ShareAction.FILTER_AGAIN -> scope.launch {
                                            val ok = vm.unbypass(host)
                                            onDone(filterAgainText(ok))
                                        }
                                        // Saved before the sheet closes: closing ends the view model's work.
                                        // Not saved (a full disk): the app already said so, nothing more.
                                        ShareAction.ALLOW -> scope.launch {
                                            val ok = vm.addUserRule(allowSiteRule(host)).await()
                                            onDone(if (ok) "Allowed in Settings › Sites" else null)
                                        }
                                        ShareAction.NEVER_DECRYPT -> scope.launch {
                                            val ok = vm.update { it.copy(httpsExclusions = HttpsConfig.withNeverDecrypt(it.httpsExclusions, host)) }.await()
                                            onDone(if (ok) NEVER_DECRYPT_ADDED else null)
                                        }
                                    }
                                }) else null,
                            )
                        }
                    }
                }
            }
        }
    }
}
