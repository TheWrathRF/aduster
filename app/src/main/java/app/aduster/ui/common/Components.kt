package app.aduster.ui.common

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.ui.theme.Type
import app.aduster.ui.theme.switchEdge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The screen's side margin: cards and fields sit this far in. */
val Gutter = 20.dp

/** Where text starts inside a card (and a grouped card's hairlines). */
val CardInset = 16.dp

/** Where a row's text starts after a [RowIcon] (16 + 34 + 14): the hairlines of such a card start there. */
val IconRowText = 64.dp

/** Where a row's text starts after an [AppIcon] (16 + 28 + 14): the hairlines of such a card start there. */
val AppRowText = 58.dp

/** Corner radii: cards and grouped cards 16, controls 10, small marks 5, a sheet's top 24. */
object Corners {
    val card = 16.dp
    val outer = 10.dp
    val inner = 5.dp
    val sheet = 24.dp
}

/** Row [index] of a grouped card of [count]: the card's corners where it ends, square where two rows meet. */
fun segmentShape(index: Int, count: Int): Shape {
    val top = if (index == 0) Corners.card else 0.dp
    val bottom = if (index == count - 1) Corners.card else 0.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

/**
 * One row's share of a grouped card's 1 dp edge (its sides, the top or bottom only where the card
 * ends there) and, above every row but the first, the hairline between rows.
 */
fun Modifier.cardEdge(index: Int, count: Int, edge: Color, divider: Color = edge, dividerStart: Dp = CardInset): Modifier = drawWithContent {
    drawContent()
    val w = 1.dp.toPx()
    val r = Corners.card.toPx()
    // The card's outline as if this row ran on past its ends, cut to the row.
    val top = if (index == 0) w / 2 else -r - w
    val bottom = if (index == count - 1) size.height - w / 2 else size.height + r + w
    clipRect {
        drawRoundRect(edge, Offset(w / 2, top), Size(size.width - w, bottom - top), CornerRadius(r - w / 2), style = Stroke(w))
    }
    if (index > 0) {
        val start = dividerStart.toPx()
        val end = CardInset.toPx()
        val left = if (layoutDirection == LayoutDirection.Rtl) end else start
        drawRect(divider, Offset(left, 0f), Size(size.width - start - end, w))
    }
}

/** A standalone card: 16 dp corners, a hairline edge, 16 dp padding, inside the screen gutter. */
@Composable
fun Card(
    modifier: Modifier = Modifier,
    color: Color = LocalPalette.current.surface,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Corners.card)
    Column(
        modifier
            .padding(horizontal = Gutter)
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .border(1.dp, LocalPalette.current.line, shape)
            .padding(CardInset),
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

class GroupScope internal constructor() {
    internal val rows = mutableListOf<@Composable () -> Unit>()

    fun row(content: @Composable () -> Unit) {
        rows += content
    }
}

/**
 * Rows grouped into one inset card (16 dp corners, hairline edge, hairlines between rows).
 * [dividerStart]: where row dividers start ([IconRowText] for rows leading with a [RowIcon]).
 */
@Composable
fun Group(modifier: Modifier = Modifier, dividerStart: Dp = CardInset, content: GroupScope.() -> Unit) {
    val p = LocalPalette.current
    val rows = GroupScope().apply(content).rows
    Column(modifier.padding(horizontal = Gutter).fillMaxWidth()) {
        rows.forEachIndexed { i, row ->
            Box(Modifier.fillMaxWidth().clip(segmentShape(i, rows.size)).background(p.surface).cardEdge(i, rows.size, p.line, dividerStart = dividerStart)) { row() }
        }
    }
}

/**
 * The lazy form of [Group], for lists that can grow long (top lists, sites, filter lists): each
 * item is one segment, drawn only while on screen.
 */
fun <T> LazyListScope.groupItems(
    items: List<T>,
    key: (T) -> Any,
    dividerStart: Dp = CardInset,
    content: @Composable LazyItemScope.(T) -> Unit,
) {
    itemsIndexed(items, key = { _, it -> key(it) }) { i, item ->
        GroupSegment(i, items.size, Modifier.animateItem(), dividerStart = dividerStart) { content(item) }
    }
}

/** One row of a grouped card drawn lazily: its corners and edge from its place. */
@Composable
fun GroupSegment(index: Int, count: Int, modifier: Modifier = Modifier, dividerStart: Dp = CardInset, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    Box(
        modifier
            .padding(horizontal = Gutter)
            .fillMaxWidth()
            .clip(segmentShape(index, count))
            .background(p.surface)
            .cardEdge(index, count, p.line, dividerStart = dividerStart),
    ) { content() }
}

/**
 * Horizontal tabs on a bottom hairline, the chosen tab marked by a 2 dp Signal Teal underline.
 * Scrolls sideways when tabs do not fit (large fonts). [trailing] sits at the right edge (such
 * as the Log's filter icon).
 */
@Composable
fun UnderlineTabs(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val p = LocalPalette.current
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Gutter)
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                options.forEachIndexed { i, label ->
                    val on = i == selected
                    val ink by animateColorAsState(if (on) p.text else p.muted, tween(Motion.MEDIUM), label = "tab ink")
                    Box(
                        Modifier
                            .selectable(selected = on, role = Role.Tab) { onSelect(i) }
                            .heightIn(min = 48.dp)
                            .drawWithContent {
                                drawContent()
                                if (on) {
                                    val h = 2.dp.toPx()
                                    drawRoundRect(p.accent, Offset(0f, size.height - h), Size(size.width, h), CornerRadius(h / 2))
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            style = (if (on) Type.bodyStrong else Type.body).copy(fontSize = 14.5.sp),
                            color = ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                trailing()
            }
        }
        Box(Modifier.padding(horizontal = Gutter).fillMaxWidth().height(1.dp).background(p.line))
    }
}

/** Wrapping single-choice chips (filled when selected, outlined otherwise). */
@Composable
fun ChipTabs(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    FlowRow(
        modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { i, o ->
            val on = i == selected
            val fill by animateColorAsState(if (on) p.surfaceHigh else Color.Transparent, tween(Motion.MEDIUM), label = "chip fill")
            val ink by animateColorAsState(if (on) p.text else p.muted, tween(Motion.MEDIUM), label = "chip ink")
            Text(
                o,
                style = Type.bodyStrong.copy(fontSize = 14.sp),
                color = ink,
                maxLines = 1,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(Corners.outer))
                    .background(fill)
                    .then(if (on) Modifier else Modifier.border(1.dp, p.edge, RoundedCornerShape(Corners.outer)))
                    .selectable(selected = on, role = Role.Tab) { onSelect(i) }
                    .heightIn(min = 36.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

/** A chip that narrows a list and combines with the others: filled while on. */
@Composable
fun FilterChip(text: String, on: Boolean, onToggle: (Boolean) -> Unit) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(Corners.outer)
    val fill by animateColorAsState(if (on) p.surfaceHigh else Color.Transparent, tween(Motion.MEDIUM), label = "chip fill")
    val ink by animateColorAsState(if (on) p.text else p.muted, tween(Motion.MEDIUM), label = "chip ink")
    Text(
        text,
        style = Type.bodyStrong.copy(fontSize = 14.sp),
        color = ink,
        maxLines = 1,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(shape)
            .background(fill)
            .then(if (on) Modifier else Modifier.border(1.dp, p.edge, shape))
            .toggleable(value = on, role = Role.Checkbox, onValueChange = onToggle)
            .heightIn(min = 36.dp)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** A row's icon (19 dp, monochrome) on a quiet 34 dp tile, as Home's shortcuts; muted while the row is unavailable. */
@Composable
fun RowIcon(icon: ImageVector, enabled: Boolean = true, tint: Color = LocalPalette.current.text2) {
    val p = LocalPalette.current
    Box(Modifier.size(34.dp).clip(RoundedCornerShape(Corners.outer)).background(p.surfaceHigh), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = if (enabled) tint else p.muted, modifier = Modifier.size(19.dp))
    }
}

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        modifier.fillMaxWidth().padding(start = Gutter + 4.dp, end = 8.dp, top = 24.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Type.screenTitle, color = LocalPalette.current.text, modifier = Modifier.weight(1f).semantics { heading() })
        trailing()
    }
}

/** A screen- or section-level note aligned with [ScreenTitle] and [SectionHeading] (24 dp). */
@Composable
fun ScreenNote(text: String, modifier: Modifier = Modifier, color: Color = LocalPalette.current.muted) {
    Text(
        text,
        style = Type.small,
        color = color,
        modifier = modifier.padding(start = Gutter + 4.dp, end = Gutter + 4.dp, top = 6.dp, bottom = 6.dp),
    )
}

/** A group's heading, in sentence case and quiet muted ink, a little in from its card's edge. */
@Composable
fun SectionHeading(text: String, modifier: Modifier = Modifier) {
    val inset = Gutter + 4.dp
    Text(
        text,
        style = Type.heading,
        color = LocalPalette.current.muted,
        modifier = modifier
            .padding(start = inset, end = inset, top = 18.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

/** A [SectionHeading] that folds its rows away, with how many are on; the chevron turns with it. */
@Composable
fun FoldLabel(text: String, expanded: Boolean, summary: String? = null, onToggle: () -> Unit) {
    val p = LocalPalette.current
    val turn by animateFloatAsState(if (expanded) 90f else 0f, tween(Motion.MEDIUM, easing = Motion.Emphasized), label = "chevron")
    Row(
        Modifier
            .padding(horizontal = Gutter)
            .fillMaxWidth()
            .padding(top = 12.dp)
            .clip(RoundedCornerShape(Corners.inner))
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand", onClick = onToggle)
            .heightIn(min = 48.dp)
            .padding(start = 4.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Type.heading, color = p.muted, modifier = Modifier.weight(1f).semantics { heading() })
        if (summary != null) Text(summary, style = Type.small, color = p.muted)
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        Icon(AdIcons.Chevron, null, tint = p.muted, modifier = Modifier.padding(start = 8.dp).size(16.dp).rotate(if (rtl) -turn else turn))
    }
}

/** Standard list row inside a [Group]: optional icon, title, optional detail, optional trailing control. */
@Composable
fun ListRow(
    title: String,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    titleColor: Color = LocalPalette.current.text,
    leading: (@Composable () -> Unit)? = null,
    detailColor: Color = LocalPalette.current.muted,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = CardInset, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.body, color = titleColor)
            if (detail != null) {
                Spacer(Modifier.height(2.dp))
                Text(detail, style = Type.small, color = detailColor)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(16.dp))
            trailing()
        }
    }
}

/** An app's icon (28 dp), or a quiet placeholder on the row's card when none is available. */
@Composable
fun AppIcon(icon: ImageBitmap?, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    if (icon != null) {
        Image(icon, null, modifier.size(28.dp))
    } else {
        Box(
            modifier.size(28.dp).clip(CircleShape).background(p.surfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AdIcons.Phone, null, tint = p.muted, modifier = Modifier.fillMaxSize(0.54f))
        }
    }
}

@Composable
fun Chevron(turned: Boolean = false) {
    // Turned down while what it opens is shown (negated in RTL because the icon is auto-mirrored).
    val dir = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val angle by animateFloatAsState(if (turned) 90f * dir else 0f, tween(Motion.MEDIUM), label = "chevron")
    Icon(AdIcons.Chevron, null, tint = LocalPalette.current.muted, modifier = Modifier.size(18.dp).rotate(angle))
}

@Composable
fun ToggleRow(
    title: String,
    detail: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    onChange: (Boolean) -> Unit,
) {
    val view = LocalView.current
    // One switch element for TalkBack, named by its row: the row toggles, the switch only shows.
    Box(
        Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch) { Haptics.toggle(view, it); onChange(it) },
    ) {
        ListRow(title, detail, onClick = null, leading = leading, titleColor = if (enabled) LocalPalette.current.text else LocalPalette.current.muted) {
            AdusterSwitch(checked, enabled)
        }
    }
}

/**
 * A 44 x 26 dp visual switch indicator; its enclosing row owns the toggle gesture and semantics.
 * [muted]: checked but waiting for a parent setting (neutral track instead of Signal Teal, while
 * the row stays legible and interactive).
 */
@Composable
fun AdusterSwitch(checked: Boolean, enabled: Boolean = true, muted: Boolean = false) {
    val p = LocalPalette.current
    val onTrack = if (muted) p.chart else p.accent
    val onThumb = if (muted) (if (p.dark) p.bg else Color.White) else p.onAccent
    val track by animateColorAsState(if (checked) onTrack else if (p.dark) OffTrackDark else OffTrackLight, tween(Motion.SHORT * 2), label = "switch track")
    val thumb by animateColorAsState(if (checked) onThumb else if (p.dark) OffThumbDark else Color.White, tween(Motion.SHORT * 2), label = "switch thumb")
    val x by animateDpAsState(if (checked) 21.dp else 3.dp, tween(Motion.SHORT * 2, easing = Motion.Emphasized), label = "switch thumb place")
    val shape = CircleShape
    Box(
        Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .size(44.dp, 26.dp)
            .clip(shape)
            .background(track)
            .then(if (checked) Modifier else Modifier.border(1.dp, p.switchEdge, shape)),
    ) {
        val thumbEdge by animateColorAsState(if (!checked && !p.dark) OffThumbEdgeLight else Color.Transparent, tween(Motion.SHORT * 2), label = "switch thumb edge")
        Box(Modifier.offset(x = x, y = 3.dp).size(20.dp).shadow(1.dp, CircleShape).clip(CircleShape).background(thumb).border(1.dp, thumbEdge, CircleShape))
    }
}

private val OffTrackDark = Color(0xFF2E323D)
internal val OffTrackLight = Color(0xFFCBD0DC)
private val OffThumbDark = Color(0xFFD4D7E0)

/** The light theme's off thumb is white on a light track (1.54:1): this edge sets it apart. */
internal val OffThumbEdgeLight = Color(0xFF5E6575)

@Composable
fun ValueText(text: String, color: Color = LocalPalette.current.muted) {
    Text(text, style = Type.small, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = ValueMax))
}

/** The widest a value may be beside its row's title. */
val ValueMax = 170.dp

/** A value goes under its row's title when it does not fit beside it, or at large fonts. */
fun stackValue(valuePx: Int, limitPx: Int, fontScale: Float): Boolean = fontScale > 1.5f || valuePx > limitPx

/**
 * The room a value has beside its title: the row ([rowPx], 0 before it is measured) less the
 * title on one line and the rest ([otherPx]: padding, gap, chevron), at most [capPx].
 */
fun valueRoom(rowPx: Int, titlePx: Int, otherPx: Int, capPx: Int): Int =
    if (rowPx <= 0) capPx else minOf(capPx, (rowPx - titlePx - otherPx).coerceAtLeast(0))

/**
 * A row with a value: beside the title when it fits, else under it (never cut, as "Network
 * def…" was at 200 %). [note]: a warning line under it (an invalid custom DNS address).
 * [chevron]: the row opens something.
 */
@Composable
fun ValueRow(
    title: String,
    value: String,
    onClick: (() -> Unit)? = null,
    valueColor: Color = LocalPalette.current.muted,
    note: String? = null,
    chevron: Boolean = onClick != null,
    leading: (@Composable () -> Unit)? = null,
) {
    val p = LocalPalette.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val valuePx = remember(value, density.fontScale) { measurer.measure(value, Type.small, maxLines = 1).size.width }
    val titlePx = remember(title, density.fontScale) { measurer.measure(title, Type.body, maxLines = 1).size.width }
    var rowPx by remember { mutableIntStateOf(0) }
    val otherPx = with(density) { (CardInset * 2 + 16.dp + (if (chevron) 22.dp else 0.dp) + (if (leading != null) 48.dp else 0.dp)).roundToPx() }
    val stack = stackValue(valuePx, valueRoom(rowPx, titlePx, otherPx, with(density) { ValueMax.roundToPx() }), density.fontScale)
    Row(
        Modifier
            .fillMaxWidth()
            .onSizeChanged { rowPx = it.width }
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = CardInset, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.body, color = p.text)
            if (stack) {
                Spacer(Modifier.height(2.dp))
                Text(value, style = Type.small, color = valueColor)
            }
            if (note != null) {
                Spacer(Modifier.height(2.dp))
                Text(note, style = Type.small, color = p.warn)
            }
        }
        if (!stack) {
            Spacer(Modifier.width(16.dp))
            ValueText(value, valueColor)
        }
        if (chevron) {
            Spacer(Modifier.width(4.dp))
            Chevron()
        }
    }
}

/**
 * A compact pill button: [height] tall to see, 48 dp to touch. Neutral outlined unless [filled],
 * which uses the accent (or [color]). Disabled filled pills stay filled on [Palette.surfaceHigh]
 * rather than flipping into an outlined button.
 */
@Composable
fun PillButton(
    text: String,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    color: Color? = null,
    inkColor: Color? = null,
    height: Dp = 40.dp,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    val neutral = if (p.dark) p.surfaceHigh else p.surface
    val targetFill = when {
        filled && enabled -> color ?: p.accent
        filled -> p.surfaceHigh
        else -> neutral
    }
    val fill by animateColorAsState(targetFill, tween(Motion.LONG, easing = Motion.Emphasized), label = "button fill")
    val ink by animateColorAsState(if (!enabled) p.muted else if (filled) inkColor ?: p.onAccent else p.text, tween(Motion.LONG, easing = Motion.Emphasized), label = "button ink")
    Row(
        modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(fill)
            .then(if (filled) Modifier else Modifier.border(1.dp, if (enabled) p.edge else p.line, CircleShape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = height)
            .padding(horizontal = if (icon != null) 14.dp else 18.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, tint = ink, modifier = Modifier.size(18.dp))
        Text(text, style = Type.bodyStrong, color = ink, textAlign = TextAlign.Center)
    }
}

/**
 * A full-width or sheet action button (48 dp tall, 12 dp corners): filled [color] when primary
 * and enabled, quiet tonal [Palette.surfaceHigh] when primary and disabled (never flipping into
 * an outlined button), or outlined when secondary ([filled] false).
 */
@Composable
fun ActionButton(
    text: String,
    modifier: Modifier = Modifier,
    filled: Boolean = true,
    color: Color = LocalPalette.current.accent,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(12.dp)
    val bg = when {
        filled && enabled -> color
        filled -> p.surfaceHigh
        else -> Color.Transparent
    }
    val ink = when {
        !enabled -> p.muted
        filled -> p.onAccent
        else -> p.text
    }
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .then(if (filled) Modifier else Modifier.border(1.dp, if (enabled) p.edge else p.line, shape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Type.bodyStrong, color = ink, textAlign = TextAlign.Center)
    }
}

/**
 * An informational banner card (16 dp corners, 26 dp icon on the left, bold title and muted
 * subtitle), used at the top of Page filtering, Diagnostics, and About.
 */
@Composable
fun InfoBanner(
    icon: ImageVector,
    title: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
    iconTint: Color = LocalPalette.current.accent,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val p = LocalPalette.current
    val shape = RoundedCornerShape(Corners.card)
    Row(
        modifier
            .padding(horizontal = Gutter)
            .fillMaxWidth()
            .clip(shape)
            .background(p.surface)
            .border(1.dp, p.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(CardInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = iconTint, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.bodyStrong, color = p.text)
            if (detail != null) {
                Spacer(Modifier.height(2.dp))
                Text(detail, style = Type.small, color = p.muted)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

/**
 * Every question, menu, and form: a bottom sheet with a header row (title + × close button),
 * optional [text] and/or [content], and optional full-width CTA ([confirm]) + [dismiss] button.
 * Picker and menu sheets omit bottom buttons and dismiss via the top × or scrim tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdSheet(
    title: String,
    onDismiss: () -> Unit,
    text: String? = null,
    confirm: String? = null,
    confirmEnabled: Boolean = true,
    destructive: Boolean = false,
    dismiss: String? = null,
    onConfirm: () -> Unit = {},
    scrollable: Boolean = true,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val p = LocalPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = p.surface,
        contentColor = p.text,
        shape = RoundedCornerShape(topStart = Corners.sheet, topEnd = Corners.sheet),
        dragHandle = null,
    ) {
        Column(Modifier.navigationBarsPadding().imePadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // At most three lines (a 253-character domain at 200 % font): the content below keeps the room to scroll.
                Text(title, style = Type.dialogTitle, color = p.text, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClickLabel = "Close", onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AdIcons.Close, "Close", tint = p.muted, modifier = Modifier.size(22.dp))
                }
            }
            if (text != null || content != null) {
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                        .padding(top = 6.dp),
                ) {
                    if (text != null) Text(text, style = Type.body, color = p.text2)
                    if (text != null && content != null) Spacer(Modifier.height(14.dp))
                    content?.invoke(this)
                }
            }
            if (confirm != null || dismiss != null) {
                Spacer(Modifier.height(18.dp))
                if (confirm != null) {
                    ActionButton(
                        confirm,
                        Modifier.fillMaxWidth(),
                        filled = true,
                        color = if (destructive) p.blocked else p.accent,
                        enabled = confirmEnabled,
                        onClick = onConfirm,
                    )
                }
                if (confirm != null && dismiss != null) Spacer(Modifier.height(8.dp))
                if (dismiss != null) {
                    ActionButton(dismiss, Modifier.fillMaxWidth(), filled = false, onClick = onDismiss)
                }
            }
        }
    }
}

/** One tappable row inside an [AdSheet], separated from neighbours by a 1 dp [Palette.line] hairline. */
@Composable
fun SheetRow(
    title: String,
    value: String? = null,
    titleColor: Color = LocalPalette.current.text,
    enabled: Boolean = true,
    showChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Corners.outer))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = Type.body, color = if (enabled) titleColor else p.muted, modifier = Modifier.weight(1f))
        if (value != null) {
            Spacer(Modifier.width(12.dp))
            ValueText(value, p.muted)
        }
        if (showChevron) {
            Spacer(Modifier.width(6.dp))
            Chevron()
        }
    }
}

/**
 * Clearing the log asks first (it cannot be undone), from the Log and from Settings alike, and
 * then says what happened.
 */
@Composable
fun ClearLogDialog(scope: CoroutineScope, clear: suspend () -> Boolean, onDismiss: () -> Unit) {
    // [scope]: the view model's, which outlives this dialog and the screen.
    val ctx = LocalContext.current
    AdSheet(
        "Clear log?",
        onDismiss = onDismiss,
        text = "All saved requests will be removed.",
        confirm = "Clear log",
        destructive = true,
        dismiss = "Cancel",
        onConfirm = {
            onDismiss()
            scope.launch {
                val ok = clear()
                Toast.makeText(ctx, if (ok) "Log cleared" else "Could not clear the log", Toast.LENGTH_SHORT).show()
            }
        },
    )
}

/** Single choice: clean rows separated by hairlines, Signal Teal checkmark on the right. */
@Composable
fun <T> ChoiceSheet(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    detail: (T) -> String? = { null },
    onDismiss: () -> Unit,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    onSelect: (T) -> Unit,
) {
    val p = LocalPalette.current
    AdSheet(title, onDismiss) {
        Column(Modifier.selectableGroup()) {
            options.forEachIndexed { idx, o ->
                if (idx > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
                val on = o == selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Corners.outer))
                        .selectable(selected = on, role = Role.RadioButton) { onSelect(o) }
                        .heightIn(min = 52.dp)
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(label(o), style = Type.body, color = p.text)
                        detail(o)?.let {
                            Spacer(Modifier.height(2.dp))
                            Text(it, style = Type.small, color = p.muted)
                        }
                    }
                    if (on) {
                        Spacer(Modifier.width(12.dp))
                        Icon(AdIcons.Check, null, tint = p.accent, modifier = Modifier.size(20.dp))
                    }
                }
            }
            if (footer != null) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(p.line))
                footer()
            }
        }
    }
}

/** What a field holds, which sets its keyboard: no autocorrect or capitals for addresses and searches. */
enum class InputKind(val keyboard: KeyboardOptions) {
    /** A site's name or an address: example.com, https://... */
    ADDRESS(KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)),
    /** A search across domains and app names. */
    SEARCH(KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Text, imeAction = ImeAction.Search)),
    /** A name a person gives (a list's). */
    NAME(KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, autoCorrectEnabled = true, keyboardType = KeyboardType.Text, imeAction = ImeAction.Next)),
}

/**
 * A one-line field: 12 dp corners, an edge of at least 3:1 (the accent while focused, amber on
 * [error]); on the card colour on screens, on the page colour ([color]) inside a sheet. [label]:
 * its name for TalkBack (the placeholder when that names it; an example value such as
 * "example.com" does not); the placeholder itself is not read. [onSubmit]: the keyboard's action
 * key (Done, Search), after which the keyboard closes.
 */
@Composable
fun InputField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    label: String = placeholder,
    style: TextStyle = Type.body,
    icon: ImageVector? = null,
    error: Boolean = false,
    color: Color = LocalPalette.current.surface,
    kind: InputKind = InputKind.ADDRESS,
    onSubmit: (() -> Unit)? = null,
) {
    val p = LocalPalette.current
    val focus = remember { MutableInteractionSource() }
    val focused by focus.collectIsFocusedAsState()
    val keyboard = LocalSoftwareKeyboardController.current
    val edge by animateColorAsState(if (error) p.warn else if (focused) p.accent else p.edge, tween(Motion.MEDIUM), label = "field edge")
    val clearable = icon != null && value.isNotEmpty()
    val shape = RoundedCornerShape(12.dp)
    // The same height with and without the clear button: its 48 dp target fills the field's
    // height instead of adding to the text's padding (the field grew from 48 to 72 dp on typing).
    Row(
        modifier
            .clip(shape)
            .background(color)
            .border(1.dp, edge, shape)
            .heightIn(min = 48.dp)
            .padding(start = 14.dp, end = if (clearable) 0.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = p.muted, modifier = Modifier.size(19.dp))
            Spacer(Modifier.width(10.dp))
        }
        Box(Modifier.weight(1f).padding(vertical = 12.dp)) {
            if (value.isEmpty()) Text(placeholder, style = style, color = p.muted, modifier = Modifier.clearAndSetSemantics {})
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = style.copy(color = p.text),
                cursorBrush = SolidColor(p.accent),
                keyboardOptions = kind.keyboard,
                // Done and Search act; Next keeps its own move to the following field.
                keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke(); keyboard?.hide() }, onSearch = { onSubmit?.invoke(); keyboard?.hide() }),
                interactionSource = focus,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
        if (clearable) {
            Box(
                Modifier.padding(start = 4.dp).size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Clear") { onChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(AdIcons.Close, "Clear", tint = p.muted, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** A text link: ink by default, or the accent for save/add/clear/undo actions; muted and inert while [enabled] is false. */
@Composable
fun TextAction(text: String, color: Color = LocalPalette.current.text, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        style = Type.bodyStrong,
        color = if (enabled) color else LocalPalette.current.muted,
        // At least 48 dp tall to touch, the text centred in it.
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .wrapContentHeight(Alignment.CenterVertically)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}
