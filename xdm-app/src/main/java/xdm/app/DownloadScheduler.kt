package xdm.app

import xdm.core.util.AtomicIO
import xdm.core.util.Logger
import xdm.manager.RecordStatus
import java.util.Calendar
import java.util.Collections

enum class ScheduleType { ONE_TIME, WEEKLY }

data class ScheduleEntry(
    val downloadId: Long,
    val scheduleType: ScheduleType,
    val hour: Int,
    val minute: Int,
    val daysOfWeek: Set<Int>, // Calendar constants (MONDAY–SUNDAY) for WEEKLY; empty for ONE_TIME
    val epochMillis: Long,    // target epoch millis for ONE_TIME; -1 for WEEKLY
    val hasStopTime: Boolean = false,  // when set, the download is paused again at the stop time
    val stopHour: Int = 0,             // WEEKLY stop time; unused for ONE_TIME
    val stopMinute: Int = 0,           // WEEKLY stop time; unused for ONE_TIME
    val stopEpochMillis: Long = -1L,   // ONE_TIME stop instant; -1 for WEEKLY
)

/**
 * The schedule last confirmed in the scheduler window, kept in the config. A download that has no
 * schedule yet opens the window with these values, so a user who always picks the same time sets it
 * only once. The times apply to both the one-time and the weekly card; [weekly] picks the card shown.
 */
data class ScheduleDefaults(
    val weekly: Boolean,
    val hour: Int,
    val minute: Int,
    val hasStopTime: Boolean,
    val stopHour: Int,
    val stopMinute: Int,
    val daysOfWeek: Set<Int>, // Calendar constants (MONDAY–SUNDAY); kept from the last weekly schedule
) {
    /** The next start at [hour]:[minute]: today if that minute has not passed yet, otherwise tomorrow. */
    fun nextStart(now: Calendar): Calendar {
        val start = at(now, hour, minute)
        val thisMinute = (now.clone() as Calendar).apply { set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        if (start.before(thisMinute)) start.add(Calendar.DAY_OF_MONTH, 1)
        return start
    }

    /** The first [stopHour]:[stopMinute] after [start]; the next day when the window runs past midnight. */
    fun stopAfter(start: Calendar): Calendar {
        val stop = at(start, stopHour, stopMinute)
        if (!stop.after(start)) stop.add(Calendar.DAY_OF_MONTH, 1)
        return stop
    }

    private fun at(day: Calendar, hour: Int, minute: Int): Calendar = (day.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
}

class DownloadScheduler(private val appDB: AppDB, private val configDir: String) {

    private val scheduleFileName = "schedule.dat"
    private val entries = Collections.synchronizedSet(mutableSetOf<ScheduleEntry>())

    @Volatile
    private var running = false
    private var thread: Thread? = null

    init {
        loadEntries()
    }

    fun start() {
        Logger.info("Starting scheduler")
        running = true
        thread = Thread {
            while (running) {
                val now = System.currentTimeMillis()
                val msUntilNextMinute = 60_000 - (now % 60_000)
                try {
                    Thread.sleep(msUntilNextMinute)
                } catch (e: InterruptedException) {
                    break
                }
                if (running) tick()
            }
        }.also {
            it.isDaemon = true
            it.name = "DownloadScheduler"
            it.start()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
    }

    @Synchronized
    fun contains(id: Long): Boolean {
        return entries.any { it.downloadId == id }
    }

    @Synchronized
    fun addEntry(entry: ScheduleEntry) {
        entries.add(entry)
        saveEntries()
    }

    @Synchronized
    fun removeEntry(downloadId: Long) {
        entries.removeIf { it.downloadId == downloadId }
        saveEntries()
    }

    fun getEntryFor(downloadId: Long): ScheduleEntry? =
        entries.find { it.downloadId == downloadId }

    internal fun tick(nowMillis: Long = System.currentTimeMillis()) {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val nowHour = cal.get(Calendar.HOUR_OF_DAY)
        val nowMinute = cal.get(Calendar.MINUTE)
        val nowDay = cal.get(Calendar.DAY_OF_WEEK)
        val nowMinuteBucket = nowMillis / 60_000

        val toRemove = mutableListOf<ScheduleEntry>()

        synchronized(entries) {
            for (entry in entries) {
                val startMatches = when (entry.scheduleType) {
                    ScheduleType.ONE_TIME -> entry.epochMillis / 60_000 == nowMinuteBucket
                    ScheduleType.WEEKLY -> nowHour == entry.hour && nowMinute == entry.minute && nowDay in entry.daysOfWeek
                }

                val stopMatches = entry.hasStopTime && when (entry.scheduleType) {
                    ScheduleType.ONE_TIME -> entry.stopEpochMillis / 60_000 == nowMinuteBucket
                    ScheduleType.WEEKLY ->
                        nowHour == entry.stopHour && nowMinute == entry.stopMinute && stopDayMatches(entry, nowDay)
                }

                // A stop applies to a download that is still working, so it runs before (and
                // independently of) the "already running, skip" guard below.
                if (stopMatches) stopScheduledDownload(entry.downloadId)

                if (startMatches) {
                    val record = appDB.getById(entry.downloadId)
                    if (record != null &&
                        (record.status == RecordStatus.DOWNLOADING
                                || record.status == RecordStatus.ASSEMBLING
                                || record.status == RecordStatus.MOVING
                                || record.status == RecordStatus.READY)
                    ) {
                        Logger.info("Scheduler: download ${entry.downloadId} already running, skipping")
                    } else {
                        triggerScheduledDownload(entry)
                    }
                }

                // A one-time entry lives until its stop time has been handled, so a start does not
                // take the pending stop down with it.
                if (entry.scheduleType == ScheduleType.ONE_TIME) {
                    val stopPending = entry.hasStopTime && !stopMatches && nowMillis <= entry.stopEpochMillis
                    if ((startMatches || stopMatches) && !stopPending) toRemove.add(entry)
                }
            }
            entries.removeAll(toRemove)
        }

        if (toRemove.isNotEmpty()) saveEntries()
    }

    /**
     * Whether today's tick is the one that should stop a weekly entry. A stop time at or before the
     * start time means the window runs past midnight, so the stop belongs to the day after the
     * scheduled one.
     */
    private fun stopDayMatches(entry: ScheduleEntry, nowDay: Int): Boolean {
        val wrapsMidnight = entry.stopHour * 60 + entry.stopMinute <= entry.hour * 60 + entry.minute
        if (!wrapsMidnight) return nowDay in entry.daysOfWeek
        val previousDay = if (nowDay == Calendar.SUNDAY) Calendar.SATURDAY else nowDay - 1
        return previousDay in entry.daysOfWeek
    }

    private fun triggerScheduledDownload(entry: ScheduleEntry) {
        val id = entry.downloadId
        // Both calls below queue the download and pump the queue; they guard against a download that
        // is already active or already queued, so a duplicated tick is harmless.
        Logger.info("Scheduler: starting download id=$id")
        // A weekly schedule repeats: a file it already downloaded is fetched again, not resumed.
        if (entry.scheduleType == ScheduleType.WEEKLY) AppContext.downloader.downloadAgain(id)
        else AppContext.downloader.resumeDownload(id)
    }

    private fun stopScheduledDownload(id: Long) {
        Logger.info("Scheduler: stopping download id=$id")
        AppContext.downloader.stopDownload(id)
    }

    private fun saveEntries() {
        AtomicIO.writeTransacted(scheduleFileName, configDir) { out ->
            synchronized(entries) {
                out.writeInt(entries.size)
                for (e in entries) {
                    out.writeLong(e.downloadId)
                    out.writeUTF(e.scheduleType.name)
                    out.writeInt(e.hour)
                    out.writeInt(e.minute)
                    out.writeInt(e.daysOfWeek.size)
                    for (day in e.daysOfWeek) out.writeInt(day)
                    out.writeLong(e.epochMillis)
                    out.writeBoolean(e.hasStopTime)
                    out.writeInt(e.stopHour)
                    out.writeInt(e.stopMinute)
                    out.writeLong(e.stopEpochMillis)
                }
            }
        }
    }

    private fun loadEntries() {
        if (!AtomicIO.exists(scheduleFileName, configDir)) return
        AtomicIO.readTransacted(scheduleFileName, configDir) { inp ->
            val count = inp.readInt()
            repeat(count) {
                val downloadId = inp.readLong()
                val scheduleType = ScheduleType.valueOf(inp.readUTF())
                val hour = inp.readInt()
                val minute = inp.readInt()
                val dayCount = inp.readInt()
                val daysOfWeek = (0 until dayCount).map { inp.readInt() }.toSet()
                val epochMillis = inp.readLong()
                val hasStopTime = inp.readBoolean()
                val stopHour = inp.readInt()
                val stopMinute = inp.readInt()
                val stopEpochMillis = inp.readLong()
                entries.add(
                    ScheduleEntry(
                        downloadId = downloadId,
                        scheduleType = scheduleType,
                        hour = hour,
                        minute = minute,
                        daysOfWeek = daysOfWeek,
                        epochMillis = epochMillis,
                        hasStopTime = hasStopTime,
                        stopHour = stopHour,
                        stopMinute = stopMinute,
                        stopEpochMillis = stopEpochMillis,
                    )
                )
            }
        }.onFailure { Logger.error("Unable to load schedule entries", it) }
    }
}
