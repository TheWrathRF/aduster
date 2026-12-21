package app.aduster.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.aduster.ui.theme.LocalPalette
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * The robot on Home. Coordinates are those of a 360 x 203 artboard (x from -180 to 180), times
 * in seconds. Its idle motion runs on a 12-second cycle; a tap waves (awake) or peeks (asleep);
 * asleep and awake morph into each other. Frames are drawn only while the robot is on screen
 * and the app is in front; otherwise it stands still and costs nothing.
 */

private fun clip01(x: Double) = min(1.0, max(0.0, x))

/** Smoothstep from [a] to [b]. */
private fun ease(a: Double, b: Double, t: Double): Double {
    val x = clip01((t - a) / (b - a))
    return x * x * (3 - 2 * x)
}

/** Up over [up], held for [hold], down over [down], starting at [start]. */
private fun pulse(t: Double, start: Double, up: Double, hold: Double, down: Double) =
    ease(start, start + up, t) * (1 - ease(start + up + hold, start + up + hold + down, t))

/** What the robot is doing: [sleep] 0 awake to 1 asleep; times since the last wave, peek and wake. */
internal data class MascotState(
    val sleep: Double,
    val greet: Double = 99.0,
    val stir: Double = 99.0,
    val wake: Double = 99.0,
    val lookX: Double = 0.0,
    val lookY: Double = 0.0,
    val focus: Double = 0.0,
    val still: Boolean = false,
)

/** One frame: where each moving part is and how visible. Angles in degrees. */
internal class MascotPose(
    val scarf: Float,
    val lungs: Float,
    val headX: Float,
    val headY: Float,
    val tilt: Float,
    val antenna: Float,
    val light: Float,
    val flare: Float,
    val visorX: Float,
    val visorY: Float,
    val irisX: Float,
    val irisY: Float,
    val openScale: Float,
    var openAlpha: Float,
    var grin: Float,
    val leftLid: Float,
    val rightLid: Float,
    val leftEye: Float,
    val arm: Float,
    val elbowX: Float,
    val elbowY: Float,
    val tipX: Float,
    val tipY: Float,
    val handX: Float,
    val handY: Float,
    val wrist: Float,
    /** The mitten's outline, 18 points along [THUMB_REST]'s path. */
    val thumb: FloatArray,
    val fingers: FloatArray,
    val palm: Float,
    val rim: Float,
    val hello: Float,
    val sparkY: Float,
    /** Per Z: x, y, alpha, scale. */
    val z: Array<FloatArray>,
)

private val THUMB_REST = floatArrayOf(-15f, 13f, -21f, 12f, -21f, 3f, -21f, -2f, -20f, -5f, -18f, -7f, -17f, -8f, -14f, -13f, -6f, -13f, 0f, -13f, 6f, -13f, 20f, -13f, 21f, 0f, 21f, 4f, 21f, 14f, 10f, 14f, -7f, 14f, -15f, 13f)
private val THUMB_OPEN = floatArrayOf(-12f, 11f, -17f, 7f, -20f, 0f, -23f, -7f, -17f, -10f, -14f, -6f, -13f, -12f, -12f, -19f, -5f, -17f, 0f, -21f, 5f, -17f, 13f, -18f, 14f, -10f, 15f, 0f, 15f, 11f, 6f, 13f, -5f, 16f, -12f, 11f)
private val FINGERS_REST = floatArrayOf(-6f, 13f, -6f, 6f, 6f, 13f, 6f, 6f)
private val FINGERS_OPEN = floatArrayOf(-5f, -16f, -5f, -9f, 5f, -16f, 5f, -9f)
private val BLINK_TIMES = doubleArrayOf(.39, 2.12, 4.94, 7.06, 7.33, 10.92)

private fun morph(a: FloatArray, b: FloatArray, turn: Double) = FloatArray(a.size) { (a[it] + (b[it] - a[it]) * turn).toFloat() }

/** The pose at [t] seconds into the idle cycle. */
internal fun mascotPose(t: Double, s: MascotState): MascotPose {
    val tau = PI * 2
    val phase = t * tau / 12
    val cycle = t % 12
    val rhythm = if (s.still) 0.0 else 1.0
    val sleep = s.sleep
    val awake = 1 - sleep
    val greet = s.greet
    val breath = sin(phase * 3 - .35) * rhythm
    val slow = sin(phase * 2 + .12) * rhythm
    fun at(time: Double, hold: Double) = pulse(cycle, time, .19, hold, .32)
    val gaze = (at(.46, .81) * -1 + at(1.53, .62) * .78 + at(4.34, .71) * .58 - at(7.13, 1.12) * .6 + at(9.93, .5) * .94) * rhythm
    val glance = (at(.52, .72) * .3 - at(1.55, .64) * .31 + at(4.25, .7) * .52 - at(7.19, 1.05) * .64 + at(9.93, .47) * .22) * rhythm
    val blink = BLINK_TIMES.sumOf { pulse(cycle, it, .068, .015, .102) } * rhythm
    val hello = pulse(greet, .065, .23, 1.0, .24) * awake
    val wave = pulse(greet, .09, .36, .72, .41) * awake
    val windup = pulse(greet, -.001, .108, 0.0, .13) * awake
    val hop = pulse(greet, .09, .21, .02, .35) * awake
    val waveTwist = sin((greet - .45) * tau * 2.1) * pulse(greet, .32, .16, .57, .25) * awake
    val stretch = pulse(s.wake, .14, .24, 0.0, .32)
    val flutter = sin(s.wake * 22) * exp(-max(s.wake - .28, 0.0) * 5) * pulse(s.wake, .2, .08, .62, .16)
    val peek = pulse(s.stir, .04, .18, .28, .31) * sleep
    val lx = awake * ((1 - s.focus) * gaze + s.focus * s.lookX) * (1 - hello)
    val ly = awake * ((1 - s.focus) * glance + s.focus * s.lookY) * (1 - hello)
    val tx = 3 * lx + 1.8 * sleep + hello * (-6 + waveTwist * .4)
    val ty = 102 + 11 * sleep - (2.3 * breath + 1.05 * slow) * awake - 2.4 * slow * sleep + ly * 2.6 + windup * 5.4 - hop * 4.4 - hello * 1.6 - 5 * stretch - 4.3 * peek + 2 * flutter
    val tilt = 3.35 * awake - 9 * sleep + lx * 4.0 + rhythm * (1.15 * sin(phase * 2 - .4) + .7 * breath) + hello * (-9 + waveTwist * .84) + 3.5 * stretch + 2.5 * flutter + 3 * peek
    val antenna = 3.1 * breath + 2.1 * slow + lx * 5 + waveTwist * 3 + windup * 6 - 11 * hop - 4 * peek + flutter * 12
    val scarf = 4.2 * sin(phase * 5 + .5) * rhythm + 2 * slow + 8 * hop - 4 * windup + 6 * stretch + waveTwist * 1.8
    val curve = sleep * (1 - peek)
    val joy = hello
    val lid = clip01((1 - ease(0.0, .55, curve + joy)) * (1 - blink) * (1 - .95 * pulse(s.wake, .44, .067, 0.0, .12)))
    val full = lid * (1 + .13 * stretch)
    // One rigid, foreshortened cuff and a wrist pivot behind the mitten.
    val elbowX = 58 + 12 * wave
    val elbowY = 172 - 4 * wave
    val angle = (79 - 50 * wave + 7 * waveTwist) * PI / 180
    val reach = 6 + 20 * wave
    val tipX = elbowX + reach * sin(angle)
    val tipY = elbowY - reach * cos(angle)
    val sparkle = clip01(.6 + .35 * rhythm * sin(phase * 5 - .5) + .18 * hop)
    val turn = ease(.18, .9, wave)
    val z = Array(2) { i ->
        val a = (t / 2 + i * .5) % 1
        floatArrayOf(
            (83 + 27 * a + 3.5 * sin(a * PI)).toFloat(),
            (102 - 55 * a).toFloat(),
            (sleep * (1 - peek) * pulse(a, 0.0, .19, .52, .29)).toFloat(),
            (.56 + .7 * a).toFloat(),
        )
    }
    return MascotPose(
        scarf = scarf.toFloat(),
        lungs = (1 + (.048 * breath * awake + .037 * slow * sleep + .10 * hop + .06 * stretch - .04 * windup)).toFloat(),
        headX = tx.toFloat(),
        headY = ty.toFloat(),
        tilt = tilt.toFloat(),
        antenna = antenna.toFloat(),
        light = (awake * (.65 + sparkle * .35)).toFloat(),
        flare = (.23 * awake * sparkle + .37 * hop + .31 * stretch).toFloat(),
        visorX = (lx * 4.2).toFloat(),
        visorY = (ly * 2.3).toFloat(),
        irisX = (lx * 9).toFloat(),
        irisY = (ly * 6 - 1).toFloat(),
        openScale = max(.035, full).toFloat(),
        openAlpha = ease(0.0, .25, lid).toFloat(),
        grin = ease(.42, .86, joy).toFloat(),
        leftLid = ease(.33, .7, sleep).toFloat(),
        rightLid = ease(.33, .7, curve).toFloat(),
        leftEye = (1 - ease(.18, .65, peek)).toFloat(),
        arm = ease(0.0, .16, wave).toFloat(),
        elbowX = elbowX.toFloat(),
        elbowY = elbowY.toFloat(),
        tipX = tipX.toFloat(),
        tipY = tipY.toFloat(),
        handX = (tipX + 1.5 * wave).toFloat(),
        handY = (tipY + 12 - 20 * wave).toFloat(),
        wrist = (3 + 10 * wave + 17.5 * waveTwist).toFloat(),
        thumb = if (turn <= 0.0) THUMB_REST else morph(THUMB_REST, THUMB_OPEN, turn),
        fingers = if (turn <= 0.0) FINGERS_REST else morph(FINGERS_REST, FINGERS_OPEN, turn),
        palm = turn.toFloat(),
        rim = (1 - turn).toFloat(),
        hello = ease(.8, 1.0, wave).toFloat(),
        sparkY = (1.3 * waveTwist).toFloat(),
        z = z,
    )
}

/**
 * The robot's state between frames: where it looks, what it last did, and the morph between
 * awake and asleep. Times are seconds on one monotonic clock.
 */
internal class MascotMotion(private val start: Double) {
    private var hi = -100.0
    private var peek = -100.0
    private var woke = -100.0
    private var attention = -100.0
    private var x = 0.0
    private var y = 0.0
    private var fx = 0.0
    private var fy = 0.0
    private var amount = 0.0
    private var target: Double? = null
    private var from = 0.0
    private var change = -100.0
    private var current: Double? = null
    private var last = 0.0
    private var freezeUntil = -100.0

    /** Animations do not run (off, or the robot not on screen): a tap only smiles. Kept current by the composable. */
    var quiet = true

    /** The app's protection state: asleep while paused or off. */
    fun setSleeping(sleeping: Boolean, now: Double) {
        val dest = if (sleeping) 1.0 else 0.0
        if (target == dest) return
        from = current ?: dest
        change = now
        target = dest
        if (dest == 0.0 && from > 0) woke = now
        hi = -100.0
        peek = -100.0
        attention = -100.0
    }

    /** A finger on the robot at [x], [y] (each -1 to 1 across it): it looks there for a moment. */
    fun glance(x: Double, y: Double, now: Double) {
        this.x = x.coerceIn(-1.0, 1.0)
        this.y = y.coerceIn(-1.0, 1.0)
        attention = now
    }

    /** The finger left: the robot goes back to its own glances. */
    fun leave(now: Double) {
        attention = min(attention, now - .85)
    }

    /** A tap: a wave when awake, a peek when asleep; with animations off, a brief smile. */
    fun tap(now: Double) {
        if (quiet) freezeUntil = now + .85
        else if ((target ?: 0.0) > 0) { if (now - peek > .78) peek = now }
        else if (now - hi > 1.64) hi = now
    }

    /** The robot standing still (animations off, or not on screen yet): no idle motion. */
    fun still(now: Double): MascotPose {
        val sleep = target ?: 0.0
        // Before the state is known nothing is settled: the first state is then taken as it is, not morphed into.
        if (target != null) current = sleep
        return mascotPose(0.0, MascotState(sleep = sleep, still = true)).also {
            if (freezeUntil > now && sleep == 0.0) {
                it.openAlpha = 0f
                it.grin = 1f
            }
        }
    }

    /** The next frame at [now], or null when the last one was under 1/45 s ago. */
    fun frame(now: Double): MascotPose? {
        if (last != 0.0 && now - last < 1.0 / 45) return null
        val dt = if (last != 0.0) now - last else .034
        last = now
        val blend = 1 - exp(-dt * 12)
        fx += blend * (x - fx)
        fy += blend * (y - fy)
        amount += blend * ((if (now - attention < 1.15) 1.0 else 0.0) - amount)
        val dest = target ?: 0.0
        val sleep = from + (dest - from) * ease(0.0, if (dest > 0) .79 else .38, now - change)
        current = sleep
        // The idle cycle repeats every 12 s (the Zs every 2 s): kept small, the angles stay exact.
        val t = (now - start) % 12.0
        return mascotPose(t, MascotState(sleep, greet = now - hi, stir = now - peek, wake = now - woke, lookX = fx, lookY = fy, focus = amount))
    }

    /** True during a tap gesture, wake/sleep morph, or finger glance (short bursts needing higher fps). */
    fun isActive(now: Double): Boolean =
        (now - hi < 1.85) || (now - peek < 0.90) || (now - woke < 1.15) ||
            (now - change < 0.85) || (now - attention < 1.25) || amount > 0.01

    /** Target delay between frames: 33 ms (~30 fps) during gestures/morphs, 50 ms (20 fps) while idle. */
    fun frameIntervalMs(now: Double): Long = if (isActive(now)) 33L else 50L

    /** The animation stopped: the next frame starts from a normal step, not from a long gap. */
    fun pause() {
        last = 0.0
    }
}

/** Frames are drawn only while each of these holds (no idle wakeups otherwise). */
internal fun mascotAnimates(resumed: Boolean, onScreen: Boolean) = resumed && onScreen

/** Colours that change with the theme; the robot's own colours are the same in both. */
private class Scene(val halo: Color, val halo2: Color, val horizon: Color, val accent: Color)

private val DarkScene = Scene(Color(0xFF181C26), Color(0xFF202736), Color(0xFF252934), Color(0xFF5ED4C7))
private val LightScene = Scene(Color(0xFFE0E6EF), Color(0xFFD4DDEB), Color(0xFFD6DCE6), Color(0xFF0F766E))

private fun now() = System.nanoTime() / 1e9

/**
 * The robot, sized to its box (360:203, centred, standing on the box's bottom edge, where a
 * hairline marks the horizon 17 units above the artboard's foot). [sleeping]: protection is
 * paused or off. A tap plays with the robot only.
 */
@Composable
fun AdusterMascot(sleeping: Boolean, modifier: Modifier = Modifier) {
    val dark = LocalPalette.current.dark
    val scene = if (dark) DarkScene else LightScene
    val motion = remember { MascotMotion(now()).apply { setSleeping(sleeping, now()) } }
    val scratch = remember { MascotScratch() }
    val wakeSignal = remember { Channel<Unit>(Channel.CONFLATED) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    var onScreen by remember { mutableStateOf(false) }
    val animate = mascotAnimates(resumed, onScreen)
    // Quiet taps (animations off): each one smiles for a moment.
    var smiles by remember { mutableIntStateOf(0) }
    var pose by remember { mutableStateOf(motion.still(now())) }
    val animating by rememberUpdatedState(animate)

    SideEffect {
        motion.setSleeping(sleeping, now())
        motion.quiet = !animate
    }
    LaunchedEffect(sleeping) {
        if (animating) wakeSignal.trySend(Unit)
    }
    LaunchedEffect(animate, sleeping) {
        if (!animate) {
            motion.pause()
            pose = motion.still(now())
        }
    }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        while (true) {
            val t = now()
            motion.frame(t)?.let { pose = it }
            withTimeoutOrNull(motion.frameIntervalMs(t)) { wakeSignal.receive() }
        }
    }
    LaunchedEffect(smiles) {
        if (smiles == 0 || animating) return@LaunchedEffect
        // The smile ends by itself: one wait, only after a tap.
        pose = motion.still(now())
        delay(880)
        pose = motion.still(now())
    }
    fun tapped() {
        motion.tap(now())
        if (motion.quiet) smiles++ else wakeSignal.trySend(Unit)
    }

    val label = if (sleeping) "Nudge the robot" else "Wave to the robot"
    Canvas(
        modifier
            .onGloballyPositioned { onScreen = it.boundsInWindow().let { b -> b.width > 0f && b.height > 0f } }
            .semantics {
                role = Role.Button
                contentDescription = label
                onClick { tapped(); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun look(p: Offset) {
                        motion.glance(2.0 * p.x / size.width - 1, 2.0 * p.y / size.height - 1, now())
                        wakeSignal.trySend(Unit)
                    }
                    look(down.position)
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                        look(change.position)
                    }
                    motion.leave(now())
                    if (!moved) tapped()
                }
            },
    ) {
        val k = min(size.width / 360f, size.height / 186f)
        val horizon = size.height - 0.5.dp.toPx()
        drawRect(scene.horizon, topLeft = Offset(0f, horizon), size = Size(size.width, 1.dp.toPx()))
        // The artboard's foot hangs 17 units below the horizon.
        withTransform({
            translate(size.width / 2, horizon - 186f * k)
            scale(k, k, Offset.Zero)
        }) { drawRobot(pose, scene, scratch) }
    }
}

private val Outline = Color(0xFF0C1331)
private val ShellStops = arrayOf(0f to Color.White, .5f to Color(0xFFE5EBFF), 1f to Color(0xFFB4C2EB))
private val GlassStops = arrayOf(0f to Color(0xFF283152), .55f to Color(0xFF131B38), 1f to Color(0xFF0A1029))

private fun svg(d: String, evenOdd: Boolean = false): Path = PathParser().parsePathString(d).toPath().also {
    if (evenOdd) it.fillType = PathFillType.EvenOdd
}

private val HaloPath = svg("M-95 185a102 102 0 1 1 190 0")
private val Halo2Path = svg("M-76 185a85 85 0 1 1 152 0")
private val HemPath = svg("M-28 142q-29-2-44-16 0 11 9 20-10 8-28 10 24 16 63-1z")
private val HemShade = svg("M-32 150q-30 12-49 7 21 9 45-1Z")
private val ChestShell = svg("M-48 185v-14q0-23 23-23h50q23 0 23 23v14Z")
private val ChestShade = svg("M-43 162q40 18 86 1l-7-11h-71Z")
private val Collar = svg("M-39 139h78q8 0 8 10 0 11-44 11-50 0-50-10 0-11 8-11Z")
private val LogoBody = svg("M1.99 11.14A10.13 10.13 0 0 1 22.01 11.14L18.51 11.14A6.69 6.69 0 0 0 5.49 11.14ZM22.01 14.2A10.13 10.13 0 0 1 1.99 14.2L5.49 14.2A6.69 6.69 0 0 0 18.51 14.2ZM18.69 2.92a1.72 1.72 0 0 1 3.44 0v18.16a1.72 1.72 0 0 1 -3.44 0z")
private val LogoBar = svg("M7.22 11.71h4.21a0.96 0.96 0 0 1 0 1.91h-4.21a0.96 0.96 0 0 1 0 -1.91z")
private val ChinShade = svg("M-64 23Q-53 43-24 43H27Q59 43 69 18 62 48 29 49H-31Q-53 49-64 23Z")
private val Gleam = svg("M-57-31q9-12 31-12h19")
private val Aerial = svg("M-48-39l-9-20 5-3 10 21q-1 4-6 2Z")
private val VisorGleam = svg("M-57-6q2-26 29-26h56q8 0 14 4Q-14-24-57-6Z")
private val EyeGlint = svg("M-1-7v3")
private val LeftLid = svg("M-29 1q9 10 18 0")
private val RightLid = svg("M11 1q9 10 18 0")
private val Grin = svg("M-30 3q10-16 20 0M10 3q10-16 20 0")
private val EarLine = svg("M74-5V8")
private val Vents = svg("M-5 42v1m5-1v1m5-1v1")
private val Paw = svg("M-21 2q0-15 16-15H4q17 0 17 15v2q0 10-11 10h-19Q-21 14-21 2Z")
private val PawRim = svg("M-18 5q3 6 13 5H9q8 0 10-6 0 8-10 8H-8q-9 0-10-7")
private val PawLines = svg("M-6 6v7M6 6v7")
private val PalmLine = svg("M-14-6q6 2 7 7")
private val PalmShade = svg("M-10 10Q3 13 12 5Q10 14-1 12Z")
private val Spark = svg("M103 107l4-7m4 16 8-3")
private val Zee = svg("M0 0h12L0 14h12")

private val Stroke2 = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke2_1 = Stroke(2.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke2_5 = Stroke(2.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke2_6 = Stroke(2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke3 = Stroke(3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke3_2 = Stroke(3.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke3_5 = Stroke(3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke4 = Stroke(4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke4_6 = Stroke(4.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke5_3 = Stroke(5.3f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke14 = Stroke(14f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke23 = Stroke(23f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val Stroke30 = Stroke(30f, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** A gradient laid over [r] as SVG's bounding-box units place it (from x1,y1 to x2,y2 as fractions). */
private fun boxGradient(r: Rect, x1: Float, y1: Float, x2: Float, y2: Float, stops: Array<Pair<Float, Color>>) =
    Brush.linearGradient(*stops, start = Offset(r.left + x1 * r.width, r.top + y1 * r.height), end = Offset(r.left + x2 * r.width, r.top + y2 * r.height))

private fun shell(r: Rect) = boxGradient(r, .36f, 0f, .65f, 1f, ShellStops)

private val ChestShellBrush = shell(ChestShell.getBounds())
private val HeadShellBrush = shell(Rect(-74f, -48f, 74f, 51f))
private val VisorGlassBrush = boxGradient(Rect(-61f, -35f, 61f, 35f), .6f, 0f, .6f, 1f, GlassStops)
private val EarShellBrush = shell(Rect(66f, -15f, 81f, 20f))
private val PawShellBrush = shell(Paw.getBounds())
private val RestHandPath = Path().also { fillThumbPath(it, THUMB_REST) }
private val RestHandBrush = shell(RestHandPath.getBounds())
private val RestFingersPath = Path().apply {
    moveTo(FINGERS_REST[0], FINGERS_REST[1]); lineTo(FINGERS_REST[2], FINGERS_REST[3])
    moveTo(FINGERS_REST[4], FINGERS_REST[5]); lineTo(FINGERS_REST[6], FINGERS_REST[7])
}
private val EyesLayerBounds = Rect(-45f, -20f, 45f, 20f)
private val SingleEyeLayerBounds = Rect(-12f, -16f, 12f, 16f)
private val PalmLayerBounds = Rect(-20f, -16f, 20f, 18f)

/** Reusable drawing scratch buffers so frames allocate zero native paths or paints. */
private class MascotScratch {
    val arm = Path()
    val thumb = Path()
    val fingers = Path()
    val layerPaint = Paint()
}

private fun DrawScope.fillStroke(p: Path, fill: Color, outline: Stroke = Stroke3_5) {
    drawPath(p, fill)
    drawPath(p, Outline, style = outline)
}

private fun DrawScope.roundRect(left: Float, top: Float, w: Float, h: Float, r: Float, fill: Brush, outline: Stroke) {
    drawRoundRect(fill, Offset(left, top), Size(w, h), CornerRadius(r))
    drawRoundRect(Outline, Offset(left, top), Size(w, h), CornerRadius(r), style = outline)
}

/** Draws [block] at [alpha] as one layer (overlapping parts do not show through each other). */
private inline fun DrawScope.layer(alpha: Float, bounds: Rect, paint: Paint, block: DrawScope.() -> Unit) {
    if (alpha <= 0.002f) return
    if (alpha >= 0.998f) {
        block()
        return
    }
    paint.alpha = alpha
    drawContext.canvas.saveLayer(bounds, paint)
    block()
    drawContext.canvas.restore()
}

private fun fillLine(out: Path, x1: Float, y1: Float, x2: Float, y2: Float): Path = out.apply {
    rewind()
    moveTo(x1, y1)
    lineTo(x2, y2)
}

private fun fillThumbPath(out: Path, n: FloatArray): Path = out.apply {
    rewind()
    moveTo(n[0], n[1])
    quadraticTo(n[2], n[3], n[4], n[5])
    cubicTo(n[6], n[7], n[8], n[9], n[10], n[11])
    lineTo(n[12], n[13])
    quadraticTo(n[14], n[15], n[16], n[17])
    quadraticTo(n[18], n[19], n[20], n[21])
    quadraticTo(n[22], n[23], n[24], n[25])
    lineTo(n[26], n[27])
    quadraticTo(n[28], n[29], n[30], n[31])
    quadraticTo(n[32], n[33], n[34], n[35])
    close()
}

private fun DrawScope.drawRobot(p: MascotPose, s: Scene, scratch: MascotScratch) {
    drawPath(HaloPath, s.halo)
    drawPath(Halo2Path, s.halo2)

    rotate(p.scarf, Offset(-30f, 149f)) {
        fillStroke(HemPath, Color(0xFF7788FF))
        drawPath(HemShade, Color(0xFF4D57C4))
    }

    // The raised arm, only while waving (no paths built for it otherwise).
    if (p.arm > 0.002f) {
        val sleeve = fillLine(scratch.arm, 38f, 170f, p.elbowX, p.elbowY)
        drawPath(sleeve, Outline, alpha = p.arm, style = Stroke30)
        drawPath(sleeve, Color(0xFFBDC9F5), alpha = p.arm, style = Stroke23)
        val elbowBounds = Rect(p.elbowX - 18f, p.elbowY - 18f, p.elbowX + 18f, p.elbowY + 18f)
        layer(p.arm, elbowBounds, scratch.layerPaint) {
            drawCircle(Color(0xFF8598CD), 14f, Offset(p.elbowX, p.elbowY))
            drawCircle(Outline, 14f, Offset(p.elbowX, p.elbowY), style = Stroke3_5)
        }
        val cuff = fillLine(scratch.arm, p.elbowX, p.elbowY, p.tipX, p.tipY)
        drawPath(cuff, Outline, alpha = p.arm, style = Stroke30)
        drawPath(cuff, Color(0xFFBDC9F5), alpha = p.arm, style = Stroke23)
        drawPath(cuff, Color(0xFFE3E8FF), alpha = p.arm, style = Stroke14)
    }

    // The chest breathes from its base.
    scale(1f, p.lungs, Offset(0f, 185f)) {
        drawPath(ChestShell, ChestShellBrush)
        drawPath(ChestShell, Outline, style = Stroke3_5)
        drawPath(ChestShade, Color(0xFF9BAEDC))
        fillStroke(Collar, Color(0xFF7181F3))
        withTransform({
            translate(-8.16f, 166f)
            scale(.68f, .68f, Offset.Zero)
        }) {
            drawPath(LogoBody, Color(0xFF2E3A5E))
            drawPath(LogoBar, Color(0xFF2E3A5E))
        }
    }

    withTransform({
        translate(p.headX, p.headY)
        rotate(p.tilt, Offset.Zero)
    }) {
        roundRect(-74f, -48f, 148f, 99f, 43f, HeadShellBrush, Stroke3_5)
        drawPath(ChinShade, Color(0xFF9AAEDD))
        drawPath(Gleam, Color.White, style = Stroke4)
        rotate(p.antenna, Offset(-45f, -40f)) {
            fillStroke(Aerial, Color(0xFF8799C7), Stroke2_6)
            drawCircle(Color(0xFFC4CEEE), 7f, Offset(-56f, -62f))
            drawCircle(Outline, 7f, Offset(-56f, -62f), style = Stroke3)
            drawCircle(Color(0xFF91EBFF), 12f, Offset(-56f, -62f), alpha = p.flare)
            drawCircle(Color(0xFF81F8FF), 5.6f, Offset(-56f, -62f), alpha = p.light)
            drawCircle(Color.White, 2f, Offset(-58f, -64f))
        }
        translate(p.visorX, p.visorY) {
            roundRect(-61f, -35f, 122f, 70f, 31f, VisorGlassBrush, Stroke3)
            drawPath(VisorGleam, Color(0xFF465283), alpha = .45f)
            translate(p.irisX, p.irisY) {
                layer(p.openAlpha, EyesLayerBounds, scratch.layerPaint) {
                    scale(1f, p.openScale, Offset.Zero) {
                        translate(-20f, 0f) {
                            layer(p.leftEye, SingleEyeLayerBounds, scratch.layerPaint) {
                                drawRoundRect(Color(0xFFA1F5FF), Offset(-5.5f, -12f), Size(11f, 24f), CornerRadius(5.5f))
                                drawPath(EyeGlint, Color(0xFFECFFFF), style = Stroke4_6)
                            }
                        }
                        translate(20f, 0f) {
                            drawRoundRect(Color(0xFFA1F5FF), Offset(-5.5f, -12f), Size(11f, 24f), CornerRadius(5.5f))
                            drawPath(EyeGlint, Color(0xFFECFFFF), style = Stroke4_6)
                        }
                    }
                }
                drawPath(LeftLid, Color(0xFFA3DFF8), alpha = p.leftLid, style = Stroke5_3)
                drawPath(RightLid, Color(0xFFA3DFF8), alpha = p.rightLid, style = Stroke5_3)
                drawPath(Grin, Color(0xFF9BF6FF), alpha = p.grin, style = Stroke5_3)
            }
        }
        scale(-1f, 1f, Offset.Zero) {
            roundRect(66f, -15f, 15f, 35f, 7f, EarShellBrush, Stroke3)
            drawPath(EarLine, Color(0xFF63739E), style = Stroke3)
        }
        roundRect(66f, -15f, 15f, 35f, 7f, EarShellBrush, Stroke3)
        drawPath(EarLine, Color(0xFF63739E), style = Stroke3)
        drawPath(Vents, Color(0xFF586893), style = Stroke2_5)
    }

    withTransform({
        translate(-64f, 183f)
        rotate(-3f, Offset.Zero)
    }) {
        drawPath(Paw, PawShellBrush)
        drawPath(Paw, Outline, style = Stroke3_5)
        drawPath(PawRim, Color(0xFFA2B2E0))
        drawPath(PawLines, Color(0xFF707DA8), style = Stroke2)
    }

    withTransform({
        translate(p.handX, p.handY)
        rotate(p.wrist, Offset(0f, 10f))
    }) {
        if (p.palm <= 0.001f) {
            drawPath(RestHandPath, RestHandBrush)
            drawPath(RestHandPath, Outline, style = Stroke3_5)
            drawPath(PawRim, Color(0xFFA2B2E0), alpha = p.rim)
            drawPath(RestFingersPath, Color(0xFF7585B1), style = Stroke2_1)
        } else {
            val handPath = fillThumbPath(scratch.thumb, p.thumb)
            drawPath(handPath, shell(handPath.getBounds()))
            drawPath(handPath, Outline, style = Stroke3_5)
            drawPath(PawRim, Color(0xFFA2B2E0), alpha = p.rim)
            val f = p.fingers
            val fingers = scratch.fingers.apply {
                rewind()
                moveTo(f[0], f[1]); lineTo(f[2], f[3])
                moveTo(f[4], f[5]); lineTo(f[6], f[7])
            }
            drawPath(fingers, Color(0xFF7585B1), style = Stroke2_1)
            layer(p.palm, PalmLayerBounds, scratch.layerPaint) {
                drawPath(PalmLine, Color(0xFF7585B1), style = Stroke2_1)
                drawPath(PalmShade, Color(0xFFA6B6E3))
            }
        }
    }

    translate(0f, p.sparkY) { drawPath(Spark, s.accent, alpha = p.hello, style = Stroke3_2) }

    for (z in p.z) {
        if (z[2] <= 0.002f) continue
        translate(z[0], z[1]) {
            scale(z[3], z[3], Offset.Zero) { drawPath(Zee, s.accent, alpha = z[2], style = Stroke3_2) }
        }
    }
}
