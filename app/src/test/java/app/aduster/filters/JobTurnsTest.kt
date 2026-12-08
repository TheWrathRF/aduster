package app.aduster.filters

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobTurnsTest {
    /**
     * A run the system stopped goes on in native code until its download or compile ends; the
     * run started after it for the same job is the current one. The stopped run's end leaves that
     * run marked as running and its progress shown (it cleared both, so a new request stopped the
     * running job and the Filters screen lost its progress).
     */
    @Test
    fun aStoppedRunsEndLeavesTheNextRunAlone() {
        val turns = JobTurns()
        val a = turns.begin(3)
        val b = turns.begin(3)
        assertFalse(turns.current(3, a))
        assertTrue(turns.current(3, b))
        assertFalse(turns.end(3, a))
        assertTrue(3 in turns)
        assertTrue(turns.current(3, b))
        assertTrue(turns.end(3, b))
        assertFalse(3 in turns)
        // Other job ids are their own.
        val c = turns.begin(4)
        assertTrue(4 in turns)
        assertFalse(3 in turns)
        assertTrue(turns.end(4, c))
    }
}
