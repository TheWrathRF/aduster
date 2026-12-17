package app.aduster

import app.aduster.ui.home.MascotMotion
import app.aduster.ui.home.MascotPose
import app.aduster.ui.home.MascotState
import app.aduster.ui.home.mascotAnimates
import app.aduster.ui.home.mascotPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MascotTest {
    private fun MascotPose.numbers(): List<Float> = listOf(
        scarf, lungs, headX, headY, tilt, antenna, light, flare, visorX, visorY, irisX, irisY,
        openScale, openAlpha, grin, leftLid, rightLid, leftEye, arm, elbowX, elbowY, tipX, tipY, handX, handY, wrist,
    ) + thumb.toList() + fingers.toList() + listOf(palm, rim, hello, sparkY) + z.flatMap { it.toList() }

    /** Snapshot geometry for key states: still, asleep, waving, peeking, waking, and gaze tracking. */
    @Test
    fun poseSnapshotsMatchKeyStates() {
        val states = listOf(
            MascotState(sleep = 0.0, still = true),
            MascotState(sleep = 1.0, still = true),
            MascotState(sleep = 0.0, greet = 0.5),
            MascotState(sleep = 1.0, stir = 0.3),
            MascotState(sleep = 0.4, wake = 0.35, focus = 0.6, lookX = 0.5, lookY = -0.3),
            MascotState(sleep = 0.0, greet = 0.9),
            MascotState(sleep = 0.0, greet = 1.2, focus = 1.0, lookX = -1.0, lookY = 1.0),
        )
        val expected = listOf(
        0f to floatArrayOf(0f, 1f, 0f, 102f, 3.35f, 0f, 0.86f, 0.14f, 0f, 0f, 0f, -1f, 1f, 1f, 0f, 0f, 0f, 1f, 0f, 58f, 172f, 63.89f, 170.86f, 63.89f, 182.86f, 3f, -15f, 13f, -21f, 12f, -21f, 3f, -21f, -2f, -20f, -5f, -18f, -7f, -17f, -8f, -14f, -13f, -6f, -13f, 0f, -13f, 6f, -13f, 20f, -13f, 21f, 0f, 21f, 4f, 21f, 14f, 10f, 14f, -7f, 14f, -15f, 13f, -6f, 13f, -6f, 6f, 6f, 13f, 6f, 6f, 0f, 1f, 0f, 0f, 83f, 102f, 0f, 0.56f, 100f, 74.5f, 0f, 0.91f),
        0f to floatArrayOf(0f, 1f, 1.8f, 113f, -9f, 0f, 0f, 0f, 0f, 0f, 0f, -1f, 0.04f, 0f, 0f, 1f, 1f, 1f, 0f, 58f, 172f, 63.89f, 170.86f, 63.89f, 182.86f, 3f, -15f, 13f, -21f, 12f, -21f, 3f, -21f, -2f, -20f, -5f, -18f, -7f, -17f, -8f, -14f, -13f, -6f, -13f, 0f, -13f, 6f, -13f, 20f, -13f, 21f, 0f, 21f, 4f, 21f, 14f, 10f, 14f, -7f, 14f, -15f, 13f, -6f, 13f, -6f, 6f, 6f, 13f, 6f, 6f, 0f, 1f, 0f, 0f, 83f, 102f, 0f, 0.56f, 100f, 74.5f, 1f, 0.91f),
        3.7f to floatArrayOf(0.53f, 1.01f, -5.75f, 100.77f, -6.02f, -7.28f, 0.92f, 0.35f, 0f, 0f, 0f, -1f, 0.04f, 0f, 1f, 0f, 0f, 1f, 1f, 70f, 168f, 84.27f, 146.27f, 85.77f, 138.27f, 23.73f, -12f, 11f, -17f, 7f, -20f, 0f, -23f, -7f, -17f, -10f, -14f, -6f, -13f, -12f, -12f, -19f, -5f, -17f, 0f, -21f, 5f, -17f, 13f, -18f, 14f, -10f, 15f, 0f, 15f, 11f, 6f, 13f, -5f, 16f, -12f, 11f, -5f, -16f, -5f, -9f, 5f, -16f, 5f, -9f, 1f, 0f, 1f, 0.8f, 107.54f, 55.25f, 0f, 1.16f, 95.57f, 82.75f, 0f, 0.81f),
        5.2f to floatArrayOf(2.88f, 0.98f, 1.8f, 110.28f, -6.39f, -2.28f, 0f, 0f, 0f, 0f, 0f, -1f, 1f, 1f, 0f, 1f, 0f, 0f, 0f, 58f, 172f, 63.89f, 170.86f, 63.89f, 182.86f, 3f, -15f, 13f, -21f, 12f, -21f, 3f, -21f, -2f, -20f, -5f, -18f, -7f, -17f, -8f, -14f, -13f, -6f, -13f, 0f, -13f, 6f, -13f, 20f, -13f, 21f, 0f, 21f, 4f, 21f, 14f, 10f, 14f, -7f, 14f, -15f, 13f, -6f, 13f, -6f, 6f, 6f, 13f, 6f, 6f, 0f, 1f, 0f, 0f, 102.53f, 69f, 0f, 0.98f, 86.78f, 96.5f, 0f, 0.63f),
        7.1f to floatArrayOf(8.64f, 1.04f, 1.26f, 102.56f, 4.32f, 8.22f, 0.47f, 0.35f, 0.76f, -0.25f, 1.62f, -1.65f, 0.08f, 0.18f, 0f, 0.09f, 0.09f, 1f, 0f, 58f, 172f, 63.89f, 170.86f, 63.89f, 182.86f, 3f, -15f, 13f, -21f, 12f, -21f, 3f, -21f, -2f, -20f, -5f, -18f, -7f, -17f, -8f, -14f, -13f, -6f, -13f, 0f, -13f, 6f, -13f, 20f, -13f, 21f, 0f, 21f, 4f, 21f, 14f, 10f, 14f, -7f, 14f, -15f, 13f, -6f, 13f, -6f, 6f, 6f, 13f, 6f, 6f, 0f, 1f, 0f, 0f, 101.31f, 71.75f, 0.4f, 0.94f, 84.9f, 99.25f, 0.07f, 0.6f),
        9.95f to floatArrayOf(1.74f, 1.02f, -6.14f, 100.39f, -6.29f, -1.61f, 0.91f, 0.17f, 0f, 0f, 0f, -1f, 0.04f, 0f, 1f, 0f, 0f, 1f, 1f, 70f, 168f, 81.65f, 144.76f, 83.15f, 136.76f, 7.07f, -12f, 11f, -17f, 7f, -20f, 0f, -23f, -7f, -17f, -10f, -14f, -6f, -13f, -12f, -12f, -19f, -5f, -17f, 0f, -21f, 5f, -17f, 13f, -18f, 14f, -10f, 15f, 0f, 15f, 11f, 6f, 13f, -5f, 16f, -12f, 11f, -5f, -16f, -5f, -9f, 5f, -16f, 5f, -9f, 1f, 0f, 1f, -0.44f, 109.6f, 48.38f, 0f, 1.24f, 99.31f, 75.88f, 0f, 0.89f),
        1.53f to floatArrayOf(-2.42f, 1.04f, -6.06f, 97.32f, -4.09f, 4.34f, 0.82f, 0.11f, 0f, 0f, 0f, -1f, 0.04f, 0f, 1f, 0f, 0f, 1f, 1f, 69.82f, 168.06f, 82.13f, 145.51f, 83.61f, 137.82f, 10.05f, -12f, 11f, -17f, 7f, -20f, 0f, -23f, -7f, -17f, -10f, -14f, -6f, -13f, -12f, -12f, -19f, -5f, -17f, 0f, -21f, 5f, -17f, 13f, -18f, 14f, -10f, 15f, 0f, 15f, 11f, 6f, 13f, -5f, 16f, -12f, 11f, -5f, -16f, -5f, -9f, 5f, -16f, 5f, -9f, 1f, 0f, 0.98f, -0.21f, 106.01f, 59.93f, 0f, 1.1f, 92.74f, 87.43f, 0f, 0.75f),
        )
        assertEquals(states.size, expected.size)
        for ((i, s) in states.withIndex()) {
            val (t, want) = expected[i]
            val got = mascotPose(t.toDouble(), s).numbers()
            assertEquals("case $i: count", want.size, got.size)
            for (j in want.indices) assertEquals("case $i, value $j", want[j], got[j], 0.006f)
        }
    }

    /** Both visibility and lifecycle gate frames in mascotAnimates: no idle cost off-screen or backgrounded. */
    @Test
    fun mascotAnimatesRequiresVisibleResumedApp() {
        assertTrue(mascotAnimates(resumed = true, onScreen = true))
        assertFalse(mascotAnimates(resumed = false, onScreen = true))
        assertFalse(mascotAnimates(resumed = true, onScreen = false))
    }

    @Test
    fun aTapWavesWhenAwakeAndPeeksWhenAsleep() {
        val m = MascotMotion(0.0)
        m.setSleeping(false, 0.0)
        m.quiet = false
        assertNotNull(m.frame(1.0))
        assertNull("under 1/45 s after the last frame", m.frame(1.01))
        m.tap(2.0)
        val waving = m.frame(2.4)!!
        assertTrue("the arm is up", waving.arm > 0.9f)
        assertTrue(waving.grin > 0.9f)

        val s = MascotMotion(0.0)
        s.setSleeping(true, 0.0)
        s.quiet = false
        s.frame(5.0)
        s.tap(5.0)
        val peeking = s.frame(5.3)!!
        assertEquals("asleep: no wave", 0f, peeking.arm, 0f)
        assertTrue("one eye opens", peeking.rightLid < 0.5f && peeking.openAlpha > 0.5f)
    }

    /** With animations off the robot stands still, in the state's pose; a tap only makes it smile, briefly. */
    @Test
    fun withAnimationsOffTheRobotStandsStill() {
        val m = MascotMotion(0.0)
        m.setSleeping(false, 0.0)
        val still = m.still(10.0)
        val reference = mascotPose(0.0, MascotState(sleep = 0.0, still = true))
        assertEquals(reference.headY, still.headY, 0f)
        assertEquals(1f, still.openAlpha, 0f)
        m.quiet = true
        m.tap(10.0)
        val smiling = m.still(10.5)
        assertEquals(0f, smiling.openAlpha, 0f)
        assertEquals(1f, smiling.grin, 0f)
        assertEquals("the smile ends", 1f, m.still(10.9).openAlpha, 0f)
        m.setSleeping(true, 11.0)
        assertEquals("paused: asleep at once", 1f, m.still(11.0).leftLid, 0f)
    }

    /** Opened while paused, the robot is asleep from its first frame: no awake flash, no falling-asleep morph. */
    @Test
    fun openedWhilePausedItIsAsleepAtOnce() {
        val m = MascotMotion(0.0)
        m.still(0.0)
        m.setSleeping(true, 0.0)
        assertEquals(1f, m.frame(0.1)!!.leftLid, 0f)
    }

    /** MascotMotion reads its current quiet flag at each tap. */
    @Test
    fun mascotMotionReadsQuietAtEachTap() {
        val m = MascotMotion(0.0)
        m.setSleeping(false, 0.0)
        m.quiet = true
        m.quiet = false
        m.frame(1.0)
        m.tap(1.0)
        assertTrue(m.frame(1.4)!!.arm > 0.9f)
    }

    /** Pausing protection morphs the robot to sleep over 0.79 s; resuming wakes it in 0.38 s with a stretch. */
    @Test
    fun sleepAndWakeMorph() {
        val m = MascotMotion(0.0)
        m.setSleeping(false, 0.0)
        m.frame(0.5)
        m.setSleeping(true, 1.0)
        val half = m.frame(1.4)!!
        assertTrue(half.leftLid in 0.05f..0.95f)
        assertEquals(1f, m.frame(2.0)!!.leftLid, 0f)
        m.setSleeping(false, 3.0)
        m.frame(3.0)
        assertEquals("awake again", 0f, m.frame(3.5)!!.leftLid, 0f)
    }

    /** Idle animation paces down to 20 fps (50 ms); gestures and morphs boost to 30 fps (33 ms) briefly. */
    @Test
    fun adaptiveFramePacingSlowsWhenIdleAndBoostsOnInteraction() {
        val m = MascotMotion(0.0)
        m.setSleeping(false, 0.0)
        m.quiet = false
        assertFalse(m.isActive(2.0))
        assertEquals(50L, m.frameIntervalMs(2.0))
        m.tap(2.0)
        assertTrue(m.isActive(2.5))
        assertEquals(33L, m.frameIntervalMs(2.5))
        assertFalse(m.isActive(4.5))
        assertEquals(50L, m.frameIntervalMs(4.5))
    }
}
