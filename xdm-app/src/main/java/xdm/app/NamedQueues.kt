package xdm.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import xdm.core.util.AtomicIO
import xdm.core.util.Logger
import xdm.manager.QueueGate
import xdm.manager.RecordStatus
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A queue the user named, whose downloads only run while it is started. */
@Serializable
data class NamedQueue(
    val id: String,
    val name: String,
    /** How many of its downloads run at once; the limit in Settings still applies to all queues together. */
    val maxActive: Int = 1,
    /** Minutes after midnight; null when the queue is only started by hand. */
    val startAt: Int? = null,
    /** Minutes after midnight; at or before [startAt] means the next day. Null runs until the queue is done. */
    val stopAt: Int? = null,
    /** The days [startAt] applies to, as [java.time.DayOfWeek.getValue]. */
    val days: Set<Int> = (1..7).toSet(),
) {
    /**
     * When the scheduled run that [now] falls in began, or null outside one. Judged as a span rather than
     * by the exact minute, so a computer that was asleep at [startAt] still starts the queue. Without a
     * stop time the span is an hour: long after that, starting would surprise rather than help.
     */
    fun windowStart(now: LocalDateTime): LocalDateTime? {
        val from = startAt ?: return null
        for (daysAgo in 0L..1L) {
            val start = now.toLocalDate().minusDays(daysAgo).atStartOfDay().plusMinutes(from.toLong())
            if (start.dayOfWeek.value !in days) continue
            val end = when {
                stopAt == null -> start.plusHours(1)
                stopAt > from -> start.plusMinutes((stopAt - from).toLong())
                else -> start.plusMinutes((stopAt - from + 24 * 60).toLong())
            }
            if (!now.isBefore(start) && now.isBefore(end)) return start
        }
        return null
    }
}

/**
 * The named queues, which of them are running, and their schedules. The downloads carry their
 * queue's id ([xdm.manager.DbRecord.queueId]); those without one, or of a queue that is gone, are in the main
 * queue and start as they always did. No queue is running after a start of XDM until its schedule or the user
 * starts it.
 */
object NamedQueues {
    private const val FILE = "named-queues.json"
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    var all: List<NamedQueue> = emptyList()
        private set
    private val running: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The scheduled run each queue was last started for, so stopping it by hand is not undone a minute later. */
    private val startedFor = HashMap<String, LocalDateTime>()

    /** Running queues with nothing to do at the last tick. Ended at the next: a link may be being refreshed. */
    private val idle = HashSet<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun init() {
        if (AtomicIO.exists(FILE, AppContext.configDir)) {
            AtomicIO.readTransacted(FILE, AppContext.configDir) { all = json.decodeFromString(it.readBytes().decodeToString()) }
                .onFailure { Logger.error("Unable to load the queues", it) }
        }
        AppContext.downloader.queueGate = QueueGate { id, active ->
            val queue = byId(id)
            queue == null || id in running && active < queue.maxActive
        }
        // The main window may have been built already.
        changed()
    }

    fun byId(id: String?): NamedQueue? = id?.let { all.firstOrNull { q -> q.id == id } }

    fun isRunning(id: String): Boolean = id in running

    /** Called on any thread after the queues, or which of them run, changed. */
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    @Synchronized
    fun start(id: String) {
        running += id
        Logger.info("Queue started: $id")
        AppContext.downloader.startQueue(id)
        changed()
    }

    @Synchronized
    fun stop(id: String) {
        running -= id
        Logger.info("Queue stopped: $id")
        AppContext.downloader.stopQueue(id)
        changed()
    }

    /** Adds [queue], or replaces the one with its id. */
    @Synchronized
    fun save(queue: NamedQueue) {
        val known = all.any { it.id == queue.id }
        store(if (known) all.map { if (it.id == queue.id) queue else it } else all + queue)
        // A higher limit may let more of its downloads start now.
        AppContext.downloader.pumpIfWaiting()
    }

    /** Deletes the queue. Its downloads stay in the list, paused, in the main queue. */
    @Synchronized
    fun delete(id: String) {
        stop(id)
        val dm = AppContext.downloader
        val records = AppContext.db.findAll { it.queueId == id }
        records.filter { it.status == RecordStatus.READY }.forEach { dm.stopDownload(it.id) }
        dm.setQueue(records.map { it.id }, null)
        store(all.filterNot { it.id == id })
    }

    /** Starts and stops queues by their schedules, and ends the ones with nothing left to do. Once a minute. */
    @Synchronized
    fun tick(now: LocalDateTime = LocalDateTime.now()) {
        for (queue in all) {
            val window = queue.windowStart(now)
            val before = startedFor[queue.id]
            if (window != null && window != before) {
                startedFor[queue.id] = window
                // Already started by hand: leave alone what the user paused in it since.
                if (!isRunning(queue.id)) start(queue.id)
            } else if (window == null && before != null) {
                startedFor.remove(queue.id)
                if (queue.stopAt != null && isRunning(queue.id)) stop(queue.id)
            }
            // One with a stop time stays open until then for downloads added meanwhile.
            val openUntilStop = window != null && queue.stopAt != null
            val done = isRunning(queue.id) && !openUntilStop && !AppContext.downloader.isQueueBusy(queue.id)
            if (!done) {
                idle -= queue.id
            } else if (!idle.add(queue.id)) {
                idle -= queue.id
                Logger.info("Queue finished: ${queue.id}")
                running -= queue.id
                changed()
            }
        }
    }

    private fun store(queues: List<NamedQueue>) {
        all = queues
        AtomicIO.writeTransacted(FILE, AppContext.configDir) { it.write(json.encodeToString(queues).encodeToByteArray()) }
            .onFailure { Logger.error("Unable to save the queues", it) }
        changed()
    }

    private fun changed() = listeners.forEach { it() }
}
