package app.aduster.filters

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    /**
     * A run that was stopped (or followed by a newer run) leaves what was asked for while it ran
     * to the current run: it took those requests and its own run then ended, so the follow-up
     * never ran.
     */
    @Test
    fun aStoppedRunLeavesTheRequestsToTheCurrentRun() {
        val turns = JobTurns()
        val a = turns.begin(4)
        assertTrue(FilterJobs.takesRequests(turns, 4, a, active = true))
        assertFalse("stopped by the system, still in native code", FilterJobs.takesRequests(turns, 4, a, active = false))
        val b = turns.begin(4)
        assertFalse("a newer run began", FilterJobs.takesRequests(turns, 4, a, active = true))
        assertTrue(FilterJobs.takesRequests(turns, 4, b, active = true))
    }

    /**
     * The other process leaves its request before it asks whether the job runs, and the run looks
     * for requests only once the scheduler no longer reports it as running: whichever comes last
     * sees the other's step (a request left between the run's last look and its end was lost).
     */
    @Test
    fun aRequestFromTheOtherProcessIsNeverLost() = withDir { dir ->
        // The other side: the request is on disk when it asks.
        var seen = false
        assertTrue(FilterJobs.leftForTheRun(dir, 4, force = false) { seen = dir.listFiles()!!.isNotEmpty(); true })
        assertTrue("left before the question", seen)
        // Not running there: the caller schedules the job itself, and no request stays behind.
        FilterJobs.takeRequests(dir, 4)
        assertFalse(FilterJobs.leftForTheRun(dir, 4, force = true) { false })
        assertNull(FilterJobs.takeRequests(dir, 4))

        // This side: the scheduler still says "executing" for a moment after jobFinished, and the
        // other process leaves a request in that moment.
        var looks = 0
        val got = runBlocking {
            FilterJobs.requestsAfterFinish(
                executingThere = { (++looks == 1).also { if (it) FilterJobs.leaveRequest(dir, 4, force = true) } },
                take = { FilterJobs.takeRequests(dir, 4) },
                pauseMs = 1,
            )
        }
        assertEquals(true, got)
        // A run that keeps executing is a new one: it takes the requests when it ends.
        FilterJobs.leaveRequest(dir, 4, false)
        assertNull(runBlocking { FilterJobs.requestsAfterFinish({ true }, { FilterJobs.takeRequests(dir, 4) }, looks = 3, pauseMs = 1) })
        assertEquals(false, FilterJobs.takeRequests(dir, 4))
    }

    /**
     * A request is whole as soon as it can be seen: taken between its file's creation and its
     * write, a forced one read as unforced (an empty file), and the rebuild it asked for, once
     * per app version, never came.
     */
    @Test
    fun aRequestTakenAsItIsWrittenKeepsItsForce() = withDir { dir ->
        val f = FilterJobs.leaveRequest(dir, 4, force = true)!!
        f.writeText("") // what a reader in the other process sees before the write
        assertEquals(true, FilterJobs.takeRequests(dir, 4))
        // The single file an earlier version left is still read by its text.
        File(dir, "job-again-3").writeText("1")
        assertEquals(true, FilterJobs.takeRequests(dir, 3))
    }

    /** Requests are files of their own: two are both taken (one forced makes it forced), each once. */
    @Test
    fun requestsAreTakenWholeAndOnce() = withDir { dir ->
        assertNull(FilterJobs.takeRequests(dir, 3))
        FilterJobs.leaveRequest(dir, 3, force = false)
        FilterJobs.leaveRequest(dir, 3, force = true)
        FilterJobs.leaveRequest(dir, 4, force = false)
        assertEquals(true, FilterJobs.takeRequests(dir, 3))
        assertNull(FilterJobs.takeRequests(dir, 3))
        assertEquals("another job's request stays", false, FilterJobs.takeRequests(dir, 4))
        assertEquals(0, dir.listFiles()!!.size)
    }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("aduster-jobs").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
