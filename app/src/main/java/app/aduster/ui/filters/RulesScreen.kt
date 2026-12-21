package app.aduster.ui.filters

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aduster.filters.UserRules
import app.aduster.ui.BackBar
import app.aduster.ui.MainViewModel
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.Corners
import app.aduster.ui.common.Group
import app.aduster.ui.common.Gutter
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.Motion
import app.aduster.ui.common.RowIcon
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.TextAction
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Palette
import app.aduster.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Syntax card: a rule and what it does. */
internal val RULE_SYNTAX: List<Pair<String, String>> = listOf(
    "||ads.example.com^" to "Block this domain and its subdomains",
    "@@||shop.example.com^" to "Allow this domain and its subdomains",
    "|exact.example.com^|" to "Only this exact name",
    "/^ad[0-9]+\\./" to "Regular expression",
    "example.com##.ad-box" to "Hide a page element",
    "||example.com/ads/*" to "Block a URL path in pages",
    "! note" to "Comment",
)

/** Where each line of [text] starts: one entry per line, the first 0. */
internal fun lineStarts(text: String): IntArray {
    val out = ArrayList<Int>()
    out += 0
    text.forEachIndexed { i, c -> if (c == '\n') out += i + 1 }
    return out.toIntArray()
}

/** How many digits the line-number gutter is wide: the last line's, at least two. */
internal fun gutterDigits(lines: Int): Int = maxOf(2, lines.toString().length)

/** Placeholder shown inside an empty rules editor; syntax help lives in the Rule examples sheet. */
internal fun rulesEditorPlaceholder(text: String): String? = if (text.isEmpty()) "||example.org^" else null


/**
 * An editor's [text] and the stored text it was last in step with ([base], as [toSave] writes
 * it; null while it is read again after a recreation), and a save of it on its way ([pending]).
 * Leaving the screen saves only what the user changed ([changed]); a change stored elsewhere
 * meanwhile (Share to Aduster, a Log row's Allow) is taken into the editor while the user has
 * changed nothing and no save is on its way, so it is never saved over. [trimStart]: the text is
 * saved trimmed at both ends (the never-decrypt list), else at its end (My rules).
 */
internal data class EditorDraft(val text: String, val base: String?, val trimStart: Boolean = false, val pending: String? = null) {
    private fun norm(t: String) = if (trimStart) t.trim() else t.trimEnd()

    /** What a save writes. */
    val toSave: String get() = norm(text)

    /** The user's text differs from the stored one and from a save on its way. */
    val changed: Boolean get() = toSave != (pending ?: base)

    fun typed(t: String): EditorDraft = copy(text = t)

    /**
     * The stored text is now [now]: a save on its way landed; taken into the editor while the
     * user has changed nothing and nothing is being saved; the user's own text stays (leaving
     * saves it). Read while a save is on its way (an older save landed, a recreation, another
     * change) it is only noted as the stored text: the text stays, and a failed save then
     * compares with what is really stored.
     */
    fun stored(now: String): EditorDraft {
        val n = norm(now)
        return when {
            n == pending -> copy(base = n, pending = null)
            n == base -> this
            n == toSave -> copy(base = n)
            pending != null -> copy(base = n)
            !changed -> copy(text = now, base = n)
            else -> this
        }
    }

    /**
     * A save of [toSave] starts: leaving right after (the app's stop, then the screen's end)
     * does not save the same text twice.
     */
    fun saving(): EditorDraft = copy(pending = toSave)

    /**
     * A save of [want] ended: written, it is the stored text; failed ([written] false), the
     * user's text counts as changed again and is not replaced. Only while that save is the one
     * on its way: a newer save took over.
     */
    fun afterSave(want: String, written: Boolean): EditorDraft = when {
        pending != want -> this
        written -> copy(base = want, pending = null)
        else -> copy(pending = null)
    }

    /** The stored text read again after a recreation that could not keep [base]. */
    fun based(stored: String): EditorDraft = if (base == null) copy(base = norm(stored)) else this

    /**
     * For a recreation (a bigger saved state would crash the app when it goes to the background,
     * Android's transaction limit): text and base up to 100,000 characters together; above that
     * the user's text alone up to 100,000 when it has changes ([based] reads the stored text
     * again; an untouched one kept that way counted as changed and was saved over a change
     * stored meanwhile); null otherwise, and the text is read from the settings again (saved
     * there when the app was left). A save on its way is not kept: the stored text read after it
     * decides.
     */
    fun saveable(): List<String>? = when {
        base != null && text.length + base.length <= 100_000 -> listOf(text, base, trimStart.toString())
        (changed || pending != null) && text.length <= 100_000 -> listOf(text, trimStart.toString())
        else -> null
    }

    companion object {
        fun loaded(stored: String, trimStart: Boolean = false) = EditorDraft(stored, null, trimStart).let { it.copy(base = it.norm(stored)) }

        fun restored(saved: List<String>?): EditorDraft? = when (saved?.size) {
            3 -> EditorDraft(saved[0], saved[1], saved[2] == "true")
            2 -> EditorDraft(saved[0], null, saved[1] == "true")
            else -> null
        }
    }
}

/** [EditorDraft] across a recreation (rotation, theme, the UI process restored); see [EditorDraft.saveable]. */
internal val EditorDraftSaver = Saver<EditorDraft?, List<String>>(save = { it?.saveable() }, restore = { EditorDraft.restored(it) })

@Composable
fun RulesScreen(vm: MainViewModel, onBack: () -> Unit) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val s by vm.settings.collectAsStateWithLifecycle()
    // Null until the stored rules are read: editing must never start from placeholder settings,
    // or saving would replace the user's rules with an empty list.
    // Kept across a recreation (rotation, theme, the UI process restored).
    var draft by rememberSaveable(stateSaver = EditorDraftSaver) { mutableStateOf<EditorDraft?>(null) }
    LaunchedEffect(Unit) {
        val stored = vm.storedSettings().userRules
        val restored = vm.takeRetainedDraft("rules") ?: draft
        draft = restored?.based(stored) ?: EditorDraft.loaded(stored)
    }
    // A rule stored elsewhere while this screen is open (Share to Aduster, a Log row's Allow) is
    // taken in while the user has typed nothing: leaving must not save the old text over it.
    val read by vm.settingsRead.collectAsStateWithLifecycle()
    LaunchedEffect(s.userRules, read, draft == null) { if (read) draft = draft?.stored(s.userRules) }
    val text = draft?.text.orEmpty()
    var analysis by remember { mutableStateOf(UserRules.Analysis(emptyMap(), emptyList())) }
    val dirty = draft?.changed == true
    val scope = rememberCoroutineScope()

    /** Saves what the user changed, once; a failed write leaves it changed (see [EditorDraft.afterSave]). */
    fun save(toast: String? = null) {
        val d = draft?.takeIf { it.changed } ?: return
        val want = d.toSave
        draft = d.saving()
        val write = vm.saveUserRules(want, saved = toast)
        scope.launch {
            val written = write.await()
            draft = draft?.afterSave(want, written)
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // The gutter is as wide as the last line's number at the current font size (a fixed 36 dp
    // cut two-digit numbers at 200 %), and each number is measured once, not on every redraw.
    val starts = remember(text) { lineStarts(text) }
    val digits = gutterDigits(starts.size)
    val numberWidth = remember(digits, density) { measurer.measure("8".repeat(digits), Type.mono).size.width }
    val numbers = remember(p, density) { HashMap<Long, TextLayoutResult>() }

    LaunchedEffect(text) {
        delay(300)
        analysis = withContext(Dispatchers.Default) { vm.analyzeRules(text) }
    }

    // Leaving the screen (back gesture, back button) keeps the edits: they are saved, not lost.
    // A rotation or theme change recreates the screen and must not save half-typed rules.
    val activity = ctx as? android.app.Activity
    DisposableEffect(Unit) {
        onDispose {
            if (activity?.isChangingConfigurations == true) {
                val d = draft
                if (d != null && d.changed && d.saveable() == null) vm.retainDraft("rules", d)
            } else {
                vm.retainDraft("rules", null)
                save("Rules saved")
            }
        }
    }
    // Leaving the app (Home, switching to a browser) saves too: the rules apply at once, and an
    // ended UI process loses nothing. The screen's end right after finds nothing left to save.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) save()
    }

    val errorLines = analysis.errors.map { it.first }.toSet()
    val highlight = remember(p, errorLines) { RuleHighlight(p, errorLines) }
    var examplesSheet by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().imePadding()) {
        BackBar("My rules", onBack) {
            if (dirty) TextAction("Save", color = p.accent) { save("Rules saved") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ScreenNote("One rule per line")
            val editorShape = RoundedCornerShape(Corners.card)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Gutter)
                    .clip(editorShape)
                    .background(p.surface)
                    .border(1.dp, p.edge, editorShape)
                    .padding(vertical = 16.dp)
                    // Line numbers at the top of each rule line (a long rule may wrap), drawn in
                    // one pass (one Text per line makes long rule lists slow to edit).
                    .drawBehind {
                        val l = layout ?: return@drawBehind
                        val len = l.layoutInput.text.length
                        val right = GUTTER_PAD.toPx() + numberWidth
                        starts.forEachIndexed { i, start ->
                            if (start <= len) {
                                val top = l.getLineTop(l.getLineForOffset(start))
                                val n = i + 1
                                val warn = n in errorLines
                                val m = numbers.getOrPut(n * 2L + if (warn) 1 else 0) {
                                    measurer.measure("$n", Type.mono.copy(color = if (warn) p.warn else p.muted))
                                }
                                drawText(m, topLeft = Offset(right - m.size.width, top))
                            }
                        }
                    },
            ) {
                Spacer(Modifier.width(GUTTER_PAD * 2 + with(density) { numberWidth.toDp() }))
                BasicTextField(
                    value = text,
                    onValueChange = { v -> draft = draft?.typed(v) },
                    textStyle = Type.mono.copy(color = p.text),
                    cursorBrush = SolidColor(p.accent),
                    visualTransformation = highlight,
                    onTextLayout = { layout = it },
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 14.dp)
                        .heightIn(min = 240.dp)
                        .semantics { contentDescription = "My rules" },
                    decorationBox = { inner ->
                        rulesEditorPlaceholder(text)?.let { Text(it, style = Type.mono, color = p.muted) }
                        inner()
                    },
                )
            }
            AnimatedVisibility(visible = analysis.errors.isNotEmpty(), enter = fadeIn(tween(Motion.MEDIUM)), exit = fadeOut(tween(Motion.SHORT))) {
                Column(Modifier.padding(horizontal = Gutter + 4.dp, vertical = 10.dp)) {
                    analysis.errors.take(6).forEach { (line, why) ->
                        Row {
                            Text("Line $line  ", style = Type.small, color = p.warn)
                            Text(why, style = Type.small, color = p.muted)
                        }
                    }
                    Text("Invalid rules are ignored", style = Type.small, color = p.muted)
                }
            }
            Spacer(Modifier.height(14.dp))
            Group {
                row {
                    ListRow(
                        "Rule examples",
                        leading = { RowIcon(AdIcons.Code) },
                        onClick = { examplesSheet = true },
                    ) { Chevron() }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (examplesSheet) {
        AdSheet("Rule examples", onDismiss = { examplesSheet = false }) {
            SyntaxHelp()
        }
    }
}

/** Space before the line numbers and between them and the text. */
private val GUTTER_PAD = 10.dp

/**
 * Each rule beside what it does, the descriptions in a column of their own (one monospace block
 * wrapped "subdomains" under the rules); one under the other when both do not fit (large fonts).
 */
@Composable
private fun SyntaxHelp() {
    val p = LocalPalette.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val ruleWidth = remember(density) { with(density) { RULE_SYNTAX.maxOf { measurer.measure(it.first, Type.mono).size.width }.toDp() } }
        val sideBySide = ruleWidth + 16.dp + 120.dp <= maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(if (sideBySide) 6.dp else 10.dp)) {
            RULE_SYNTAX.forEach { (rule, what) ->
                if (sideBySide) {
                    Row {
                        Text(rule, style = Type.mono, color = p.text2, modifier = Modifier.width(ruleWidth).alignByBaseline())
                        Spacer(Modifier.width(16.dp))
                        Text(what, style = Type.small, color = p.muted, modifier = Modifier.weight(1f).alignByBaseline())
                    }
                } else {
                    Column {
                        Text(rule, style = Type.mono, color = p.text2)
                        Text(what, style = Type.small, color = p.muted)
                    }
                }
            }
        }
    }
}

/** Compiled once, not per line per keystroke. */
private val COSMETIC_SEP = Regex("#@?[?$]?#")
private val ANCHORS = Regex("""\|\||\||\^""")

/**
 * Colours rule syntax without changing the text: exceptions (`@@`) and cosmetic separators in
 * the accent, anchors, comments, and `$options` muted, invalid lines struck in amber.
 */
private class RuleHighlight(private val p: Palette, private val errorLines: Set<Int>) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        val out = buildAnnotatedString {
            append(raw)
            var start = 0
            raw.split('\n').forEachIndexed { i, line ->
                style(this, line, start, i + 1)
                start += line.length + 1
            }
        }
        return TransformedText(out, OffsetMapping.Identity)
    }

    private fun style(b: AnnotatedString.Builder, line: String, at: Int, number: Int) {
        fun span(from: Int, to: Int, color: Color, deco: TextDecoration? = null) {
            if (to > from) b.addStyle(SpanStyle(color = color, textDecoration = deco), at + from, at + to)
        }
        val t = line.trimStart()
        val lead = line.length - t.length
        if (t.isEmpty()) return
        if (number in errorLines) {
            span(lead, line.length, p.warn, TextDecoration.LineThrough)
            return
        }
        if (UserRules.isComment(t)) {
            span(lead, line.length, p.muted)
            return
        }
        val cosmetic = COSMETIC_SEP.find(line)
        if (cosmetic != null) {
            span(0, cosmetic.range.first, p.muted)
            span(cosmetic.range.first, cosmetic.range.last + 1, p.accent)
            return
        }
        if (t.startsWith("/") && t.length > 1) {
            span(lead, line.length, p.muted)
            return
        }
        if (t.startsWith("@@")) span(lead, lead + 2, p.accent)
        ANCHORS.findAll(line).forEach { m -> span(m.range.first, m.range.last + 1, p.muted) }
        val dollar = line.lastIndexOf('$')
        if (dollar > 0) span(dollar, line.length, p.muted)
    }
}
