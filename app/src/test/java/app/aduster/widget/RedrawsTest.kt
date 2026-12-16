package app.aduster.widget

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedrawsTest {
    /**
     * The widget's updates come from an exported receiver: any app can send a burst. They are
     * drawn on one thread, with at most one waiting behind the one being drawn (it reads the
     * newest state, so more would draw the same); every update's own finish still runs.
     */
    @Test
    fun aBurstOfUpdatesDrawsOnOneThreadWithOneWaiting() {
        val redraws = Redraws()
        val drawing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val draws = AtomicInteger()
        val threads = Collections.synchronizedSet(HashSet<String>())
        val finished = AtomicInteger()
        val allFinished = CountDownLatch(101)
        val finish = {
            finished.incrementAndGet()
            allFinished.countDown()
        }
        val first = CountDownLatch(1)
        redraws.request(finish) {
            threads += Thread.currentThread().name
            draws.incrementAndGet()
            drawing.countDown()
            release.await(5, TimeUnit.SECONDS)
            first.countDown()
        }
        assertTrue(drawing.await(5, TimeUnit.SECONDS))
        repeat(100) {
            redraws.request(finish) {
                threads += Thread.currentThread().name
                draws.incrementAndGet()
            }
        }
        release.countDown()
        assertTrue(first.await(5, TimeUnit.SECONDS))
        // Each draw runs before its own finish, so once all 101 finished every draw is counted.
        assertTrue("every update's finish ran", allFinished.await(5, TimeUnit.SECONDS))
        assertEquals("every update's finish ran", 101, finished.get())
        assertEquals("the one being drawn and one waiting", 2, draws.get())
        assertEquals(1, threads.size)
    }

    /**
     * A draw that throws (a counters file in another shape) ends that draw only: thrown on the
     * widget's thread it reached the default handler, which on Android ends the whole process
     * (and the protection with it when the widget draws in it).
     */
    @Test
    fun aFailingDrawEndsOnlyThatDraw() {
        val uncaught = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            val redraws = Redraws()
            val finished = CountDownLatch(2)
            val first = CountDownLatch(1)
            redraws.request({ finished.countDown() }) {
                first.countDown()
                throw IllegalArgumentException("not a number")
            }
            // Asked while the first was still waiting, the second would be folded into it.
            assertTrue(first.await(5, TimeUnit.SECONDS))
            assertTrue(CountDownLatch(1).let { gate -> redraws.request({ finished.countDown() }) { gate.countDown() }; gate.await(5, TimeUnit.SECONDS) })
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals(null, uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old)
        }
    }

    /** The day's count from the saved counters: anything in another shape counts as none. */
    @Test
    fun savedCountersInAnotherShapeCountAsNone() {
        assertEquals(42L, StatsWidget.savedBlockedToday("{\"day\":20000,\"blocked\":42}", 20000))
        assertEquals("another day", 0L, StatsWidget.savedBlockedToday("{\"day\":19999,\"blocked\":42}", 20000))
        assertEquals(0L, StatsWidget.savedBlockedToday("{\"day\":[1],\"blocked\":42}", 20000))
        assertEquals(0L, StatsWidget.savedBlockedToday("{\"day\":20000,\"blocked\":\"many\"}", 20000))
        assertEquals(0L, StatsWidget.savedBlockedToday("{\"day\":20000,\"blocked\":{}}", 20000))
        assertEquals(0L, StatsWidget.savedBlockedToday("[]", 20000))
    }
}
