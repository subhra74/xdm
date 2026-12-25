package xdm

import org.junit.jupiter.api.Test
import xdm.app.NamedQueue
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which scheduled run of a queue a moment falls in ([NamedQueue.windowStart]). */
class NamedQueueScheduleTest {
    private val monday = 21
    private val tuesday = 22

    /** A moment in the week of Monday 21 December 2026. */
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 12, day, hour, minute)

    private fun queue(startAt: Int?, stopAt: Int?, days: Set<Int> = (1..7).toSet()) =
        NamedQueue(id = "q", name = "Night", startAt = startAt, stopAt = stopAt, days = days)

    @Test
    fun `a run spans from its start up to its stop`() {
        val queue = queue(startAt = 2 * 60, stopAt = 8 * 60)

        assertNull(queue.windowStart(at(monday, 1, 59)), "a minute early")
        assertEquals(at(monday, 2), queue.windowStart(at(monday, 2)), "at the start")
        assertEquals(at(monday, 2), queue.windowStart(at(monday, 7, 59)), "inside, however late the computer woke")
        assertNull(queue.windowStart(at(monday, 8)), "the stop minute is outside")
    }

    @Test
    fun `a run past midnight belongs to the day it started`() {
        val queue = queue(startAt = 23 * 60, stopAt = 7 * 60, days = setOf(1))

        assertEquals(at(monday, 23), queue.windowStart(at(monday, 23, 30)), "Monday evening")
        assertEquals(at(monday, 23), queue.windowStart(at(tuesday, 3)), "Tuesday morning, though only Monday is picked")
        assertNull(queue.windowStart(at(tuesday, 7)), "stopped on Tuesday morning")
        assertNull(queue.windowStart(at(tuesday, 23, 30)), "Tuesday evening is not picked")
        assertNull(queue.windowStart(at(monday, 3)), "Sunday evening was not picked")
    }

    @Test
    fun `only the picked days start a run`() {
        val queue = queue(startAt = 2 * 60, stopAt = 8 * 60, days = setOf(2))

        assertNull(queue.windowStart(at(monday, 3)), "Monday is not picked")
        assertEquals(at(tuesday, 2), queue.windowStart(at(tuesday, 3)), "Tuesday is")
    }

    @Test
    fun `without a stop time a run can start for an hour`() {
        val queue = queue(startAt = 23 * 60 + 30, stopAt = null)

        assertEquals(at(monday, 23, 30), queue.windowStart(at(tuesday, 0, 29)), "within the hour, past midnight")
        assertNull(queue.windowStart(at(tuesday, 0, 30)), "an hour later is too late")
    }

    @Test
    fun `without a start time there is no run`() {
        assertNull(queue(startAt = null, stopAt = null).windowStart(at(monday, 3)), "started by hand only")
        assertNull(queue(startAt = null, stopAt = 8 * 60).windowStart(at(monday, 3)), "a stop time alone means nothing")
    }
}
