package app.aduster.ui.common

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints

/**
 * Motion rules: transitions explain state changes, stay short (<= 350 ms), and never run while
 * idle. Compose follows the system animation scale, so "remove animations" turns them off.
 */
object Motion {
    /** Material emphasized easing: quick start, soft landing. */
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    const val SHORT = 90
    const val MEDIUM = 210
    const val LONG = 300

    /** Tabs: the old screen fades out quickly, the new one fades in and settles from 98 %. */
    fun fadeThrough(): ContentTransform =
        (fadeIn(tween(MEDIUM, delayMillis = SHORT, easing = Emphasized)) + scaleIn(tween(MEDIUM, delayMillis = SHORT, easing = Emphasized), initialScale = 0.98f)) togetherWith
            fadeOut(tween(SHORT, easing = EmphasizedAccelerate))
}

/** Haptic confirmation for state changes the user made (pause, resume, switches). */
object Haptics {
    fun confirm(view: View) = view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    fun toggle(view: View, on: Boolean) = view.performHapticFeedback(if (on) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF)
    fun tick(view: View) = view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
    fun longPress(view: View) = view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
}

/**
 * A number that rolls: each changed character slides in from below (value up) or above (value
 * down) while the old one leaves; unchanged characters stay still. Characters are matched from
 * the right so tabular digits stay in their columns.
 */
@Composable
fun RollingNumber(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, value: Long = 0, animate: Boolean = true) {
    // Shrink to fit so large counts at 200 % font never overflow narrow screens.
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val textPx = remember(text, style) { measurer.measure(text, style, maxLines = 1, softWrap = false).size.width }
        val scale = fitScale(textPx, constraints.maxWidth)
        val fitted = if (scale < 1f) style.copy(fontSize = style.fontSize * scale, letterSpacing = style.letterSpacing * scale, lineHeight = style.lineHeight * scale) else style
        RollingText(text, fitted, color, value, animate)
    }
}

/** How much a text [textPx] wide shrinks to fit [maxPx] (1 when it fits or width is unbounded). */
fun fitScale(textPx: Int, maxPx: Int): Float =
    if (textPx <= 0 || maxPx <= 0 || maxPx == Constraints.Infinity || textPx <= maxPx) 1f else maxPx.toFloat() / textPx

@Composable
private fun RollingText(text: String, style: TextStyle, color: Color, value: Long, animate: Boolean) {
    val lastValue = remember { longArrayOf(value) }
    val up = value >= lastValue[0]
    lastValue[0] = value
    if (!animate) {
        Text(text, style = style, color = color, maxLines = 1)
        return
    }
    Row(Modifier.clearAndSetSemantics { contentDescription = text }) {
        val width = text.length
        for (i in 0 until width) {
            val ch = text[i]
            key(width - i) {
                AnimatedContent(
                    targetState = ch,
                    transitionSpec = {
                        val dir = if (up) 1 else -1
                        (slideInVertically(tween(180, easing = Motion.Emphasized)) { h -> dir * h / 2 } + fadeIn(tween(180))) togetherWith
                            (slideOutVertically(tween(140, easing = Motion.EmphasizedAccelerate)) { h -> -dir * h / 2 } + fadeOut(tween(120)))
                    },
                    label = "digit",
                ) { c -> Text(c.toString(), style = style, color = color, maxLines = 1) }
            }
        }
    }
}

enum class Protection { ON, PAUSED, OFF }
