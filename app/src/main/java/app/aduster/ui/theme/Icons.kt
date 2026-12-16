package app.aduster.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Line icons on a 24-unit grid with 1.8-unit round strokes, monochrome, tinted where used.
 */
object AdIcons {
    /** One path of an icon: stroked at [width], or filled ([fill]). */
    private class Part(val d: String, val width: Float = 1.8f, val fill: Boolean = false, val evenOdd: Boolean = false)

    private fun s(d: String, width: Float = 1.8f) = Part(d, width)
    private fun f(d: String, evenOdd: Boolean = false) = Part(d, fill = true, evenOdd = evenOdd)

    private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"

    private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
        "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}a$r $r 0 0 1 ${-r} ${r}h${-(w - 2 * r)}a$r $r 0 0 1 ${-r} ${-r}v${-(h - 2 * r)}a$r $r 0 0 1 $r ${-r}z"

    /** [mirror]: the icon points along the reading direction and is flipped in right-to-left languages. */
    private fun icon(name: String, vararg parts: Part, mirror: Boolean = false): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror).apply {
            val ink = SolidColor(Color.Black)
            for (p in parts) {
                addPath(
                    pathData = addPathNodes(p.d),
                    pathFillType = if (p.evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
                    fill = if (p.fill) ink else null,
                    stroke = if (p.fill) null else ink,
                    strokeLineWidth = p.width,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()

    private const val HOME = "M4 12c0-4.5 2.4-6.5 8-6.5s8 2 8 6.5v2q0 5-6 5h-4q-6 0-6-5Zm4-6L6 3M2 11v4m20-4v4M9 11.5v2.3m6-2.3v2.3"
    private const val LOG = "M6.7 3H18q2 0 2 2v14q0 2-2 2H6.7Q5 21 5 19V5q0-2 1.7-2ZM3 8h4m-4 8h4m3-8h6m-6 4h6m-6 4h3"
    private const val FILTERS = "M3 5q9-3 18 0v2q-2 3-7 7v5l-4 2v-7Q5 10 3 7ZM4 7q8 2 16 0"
    private const val SETTINGS = "M3 7h9m6 0h3M3 17h3m6 0h9"

    /** Home: the robot's head. */
    val Home = icon("home", s(HOME))
    val Log = icon("log", s(LOG), mirror = true)
    val Filters = icon("filters", s(FILTERS))
    val Settings = icon("settings", s(SETTINGS), s(rect(12f, 4f, 6f, 6f, 2f)), s(rect(6f, 14f, 6f, 6f, 2f)))

    /** The bottom bar's icon for the tab on screen: the same lines, heavier, so the tab reads at a glance in one colour. */
    private const val ON = 2.4f
    val HomeOn = icon("home_on", s(HOME, ON))
    val LogOn = icon("log_on", s(LOG, ON), mirror = true)
    val FiltersOn = icon("filters_on", s(FILTERS, ON))
    val SettingsOn = icon("settings_on", s(SETTINGS, ON), s(rect(12f, 4f, 6f, 6f, 2f), ON), s(rect(6f, 14f, 6f, 6f, 2f), ON))

    private const val LOGO_TOP = "M1.99 11.14A10.13 10.13 0 0 1 22.01 11.14L18.51 11.14A6.69 6.69 0 0 0 5.49 11.14Z"
    private const val LOGO_BOTTOM = "M22.01 14.2A10.13 10.13 0 0 1 1.99 14.2L5.49 14.2A6.69 6.69 0 0 0 18.51 14.2Z"
    private const val LOGO_STEM = "M18.69 2.92a1.72 1.72 0 0 1 3.44 0v18.16a1.72 1.72 0 0 1 -3.44 0z"
    private const val LOGO_BAR = "M7.22 11.71h4.21a0.96 0.96 0 0 1 0 1.91h-4.21a0.96 0.96 0 0 1 0 -1.91z"

    /** Outer ring and rounded stem of the Aduster "a" monogram (matching `ic_launcher_fg.xml`). */
    val LogoBody = icon("logo_body", f(LOGO_TOP), f(LOGO_BOTTOM), f(LOGO_STEM))
    /** Floating horizontal filter bar inside the Aduster mark. */
    val LogoBar = icon("logo_bar", f(LOGO_BAR))

    val Allow = icon("allow", s("M4 12.5 9.5 18l11-12"))
    val Block = icon("block", s(circle(12f, 12f, 9f)), s("m5.5 18.5 13-13"))
    val Apps = icon("apps", s("M10 5H7q-4 0-4 4v8q0 4 4 4h8q4 0 4-4v-3M10 14 21 3m-7 0h7v7"), mirror = true)
    val Back = icon("back", s("M20 12H4m7-7-7 7 7 7"), mirror = true)
    val Chevron = icon("chevron", s("m9 6 6 6-6 6"), mirror = true)
    val Browser = icon("browser", s(rect(2f, 4f, 20f, 16f, 3f)), s("M2 9h20M6 6.5h.1M9 6.5h.1"))
    val Check = icon("check", s("m4 12 5 5L20 6"))
    val Code = icon("code", s("m7 7-5 5 5 5m10-10 5 5-5 5M14 3l-4 18"))
    val Dns = icon("dns", s(rect(3f, 3f, 18f, 7f, 2.5f)), s(rect(3f, 10f, 18f, 7f, 2.5f)), s("M7 6.5h.1M7 13.5h.1M12 17v4m-5 0h10m-3-14.5h3m-3 7h3"))
    val Lists = icon("lists", s("m2 7 10-5 10 5-10 5zM2 12l10 5 10-5M2 17l10 5 10-5"))
    val Lock = icon("lock", s(rect(5f, 10f, 14f, 11f, 3f)), s("M8 10V7a4 4 0 0 1 8 0v3m-4 5v1"))
    val More = icon("more", s("M5 12h.1M12 12h.1M19 12h.1", 3.6f))
    val Pause = icon("pause", s("M8 5v14M16 5v14", 3.2f))
    val Play = icon("play", f("m6 4 13 8-13 8z"), s("m6 4 13 8-13 8z"))
    val Plus = icon("plus", s("M12 4v16M4 12h16"))
    val Pulse = icon("pulse", s("M2 12h5l3-9 4 18 3-9h5"))
    val Refresh = icon("refresh", s("M20 9A8.5 8.5 0 0 0 5 7l-2 3m0-6v6h6m-5 5a8.5 8.5 0 0 0 15 2l2-3m0 6v-6h-6"))
    val Search = icon("search", s(circle(10.5f, 10.5f, 7f)), s("m16 16 5 5"))
    val Shield = icon("shield", s("M12 2 3.5 5.5v6q.4 6.5 8.5 10.5 8.1-4 8.5-10.5v-6zM8.5 12l2.5 2.5 5-5"))
    val Time = icon("time", s(circle(12f, 12f, 9.5f)), s("M12 6v6l4 2"))
    val Tune = icon("tune", s("M3 7h4m5 0h9M3 17h9m5 0h4"), s(circle(9.5f, 7f, 2.5f)), s(circle(14.5f, 17f, 2.5f)))
    val Close = icon("close", s("m6 6 12 12M18 6 6 18"))
    val Warn = icon("warn", s(circle(12f, 12f, 9f)), s("M12 7.5v5M12 16.2h.1"))
    val Power = icon("power", s("M12 3v8.5M7.2 6.2a7.5 7.5 0 1 0 9.6 0"))
    val Phone = icon("phone", s(rect(6f, 2.5f, 12f, 19f, 2.5f)), s("M10.5 18h3"))
    val Up = icon("up", s("M12 20V4m-7 7 7-7 7 7"))

    internal val all: Map<String, ImageVector> by lazy {
        listOf(
            Home, Log, Filters, Settings, LogoBody, LogoBar, Allow, Block, Apps, Back, Chevron, Browser, Check, Code, Dns, Lists, Lock,
            More, Pause, Play, Plus, Pulse, Refresh, Search, Shield, Time, Tune, Close, Warn, Power, Phone, Up,
        ).associateBy { it.name }
    }
}
