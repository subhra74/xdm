package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.app.AppConfig
import xdm.app.ScheduleDefaults
import java.io.File
import java.nio.file.Files
import java.util.Calendar

/** The schedule the scheduler window offers next: saved in the config, and the dates it picks. */
class ScheduleDefaultsTest {
    private lateinit var dir: File

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-config").toFile()
    }

    @AfterEach
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun load() = AppConfig(dir.absolutePath).apply { load() }

    private fun defaults(hour: Int, minute: Int, stopHour: Int = 0, stopMinute: Int = 0) =
        ScheduleDefaults(false, hour, minute, true, stopHour, stopMinute, emptySet())

    private fun cal(day: Int, hour: Int, minute: Int, second: Int = 0): Calendar = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.MARCH, day, hour, minute, second)
    }

    @Test
    fun default_isNull() {
        AppConfig(dir.absolutePath).save()
        assertNull(load().scheduleDefaults)
    }

    @Test
    fun values_areSavedAndLoaded() {
        val saved = ScheduleDefaults(
            weekly = true, hour = 2, minute = 0, hasStopTime = true, stopHour = 6, stopMinute = 30,
            daysOfWeek = setOf(Calendar.MONDAY, Calendar.SATURDAY, Calendar.SUNDAY),
        )
        AppConfig(dir.absolutePath).apply { scheduleDefaults = saved }.save()
        assertEquals(saved, load().scheduleDefaults)
    }

    @Test
    fun nextStart_laterToday_isToday() {
        assertEquals(cal(10, 23, 0).timeInMillis, defaults(23, 0).nextStart(cal(10, 21, 15, 40)).timeInMillis)
    }

    @Test
    fun nextStart_thisMinute_isToday() {
        assertEquals(cal(10, 21, 15).timeInMillis, defaults(21, 15).nextStart(cal(10, 21, 15, 40)).timeInMillis)
    }

    @Test
    fun nextStart_alreadyPassed_isTomorrow() {
        assertEquals(cal(11, 2, 0).timeInMillis, defaults(2, 0).nextStart(cal(10, 21, 15)).timeInMillis)
    }

    @Test
    fun stopAfter_sameDay() {
        val d = defaults(2, 0, stopHour = 6, stopMinute = 30)
        assertEquals(cal(11, 6, 30).timeInMillis, d.stopAfter(cal(11, 2, 0)).timeInMillis)
    }

    @Test
    fun stopAfter_pastMidnight_isNextDay() {
        val d = defaults(23, 0, stopHour = 2, stopMinute = 0)
        assertEquals(cal(11, 2, 0).timeInMillis, d.stopAfter(cal(10, 23, 0)).timeInMillis)
    }

    @Test
    fun stopAfter_sameTimeAsStart_isNextDay() {
        val d = defaults(5, 0, stopHour = 5, stopMinute = 0)
        assertEquals(cal(11, 5, 0).timeInMillis, d.stopAfter(cal(10, 5, 0)).timeInMillis)
    }
}
