// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core.downloaders.web.http

import xdm.core.CoreConfig
import xdm.core.downloaders.*
import xdm.core.downloaders.web.ProgressTracker
import xdm.core.downloaders.web.SpeedLimiter
import xdm.core.downloaders.web.loadState
import xdm.core.network.http.HttpResponse
import xdm.core.network.http.PoolingHttpClient
import xdm.core.network.http.impl.HttpClientImpl
import xdm.core.storage.prepareForWriting
import xdm.core.util.DownloadClock
import xdm.core.util.Logger
import xdm.core.util.CoreUtils
import xdm.core.util.httpDateMillis
import java.net.Proxy
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

interface ChunkController : DownloaderTask {
    fun onChunkConnected(id: Long, data: ChunkConfirmedData?)
    fun updateBytesDownloaded(id: Long, downloaded: Long)
    fun onChunkFailed(id: Long, error: DownloadError)

    /** The link refused chunk [id] after part of the file was downloaded; see [Refusal]. */
    fun onLinkRefused(id: Long): Refusal

    /** When the download last received data, shared by its chunks. */
    val clock: DownloadClock

    /** Chunk [id] starts waiting until [until] (wall clock), or stops waiting (0). */
    fun onChunkWait(id: Long, until: Long)
    fun onChunkFinished(id: Long)
    fun takeOverChunk(chunkId: Long, maxByteRange: Long): Boolean
}

/**
 * Loads a saved download or starts a new one. The part file is always `<targetFolder>/<partFileName>`:
 * both are derived from the task, never read from the saved state, so the task info is the only record
 * of where the file is. A part file that is gone or damaged is not checked here: opening it fails as a
 * disk error ([HttpChunkRetriever]), and the download never starts over by itself because of it.
 */
fun makeContext(
    task: HttpDownloadTaskInfo,
    host: DownloadHost,
    configDir: String,
    httpClient: PoolingHttpClient,
): Pair<HttpTaskContext, Boolean> {
    val folder = task.targetFolder
    val name = partFileName(task.id)
    loadState(
        id = task.id,
        configDir = configDir,
        http = httpClient,
        host = host,
        tempFolder = folder,
        tempFileName = name,
    ).onSuccess {
        it.httpClient = httpClient
        normalizeRestoredChunks(it)
        if (!mustStartOver(it)) return Pair(it, false)
        Logger.info("XDM", "Download ${task.id} cannot resume from its saved state, starting over")
        it.partFile.delete()
    }.onFailure {
        Logger.info("Unable to load saved download state, starting new download: ${task.id}")
    }
    return Pair(
        HttpTaskContext(
            id = task.id,
            chunks = ConcurrentHashMap<Long, Chunk>(),
            init = AtomicBoolean(false),
            totalSize = null,
            downloaded = AtomicLong(0),
            url = task.url,
            contentType = null,
            headers = task.headers,
            cookie = task.cookie,
            stopFlag = AtomicBoolean(false),
            completed = AtomicBoolean(false),
            tempFileCreated = AtomicBoolean(false),
            tempFileName = name,
            diskError = AtomicBoolean(false),
            downloadHost = host,
            tempFolder = folder,
        ).apply { this.httpClient = httpClient }, true
    )
}

/**
 * A pause or crash between a chunk's last byte and its Finished status update persists a complete
 * chunk as Downloading. Mark such chunks Finished on restore so resume never starts a thread for
 * them (HttpChunkRetriever.isAlreadyDone also handles this case, under the write lock).
 */
private fun normalizeRestoredChunks(ctx: HttpTaskContext) {
    if (!ctx.init.get()) return
    ctx.chunks.values.forEach { c ->
        val len = c.length.get()
        if (c.status.get() != ChunkStatus.Finished && len > 0 && c.downloaded.get() >= len) {
            Logger.info("XDM", "Restored chunk ${c.id} is complete; marking Finished")
            c.status.set(ChunkStatus.Finished)
        }
    }
}

/**
 * Whether a saved download has to start over because of a server limitation (a disk problem never
 * starts it over; it fails as a disk error):
 * - Its first response had no Content-Length, so it can only ever request `bytes=0-` and the bytes
 *   already on disk cannot be continued. Starting over also lets a server that now sends a length run
 *   it as a normal sized download.
 * - The server does not do ranges ([HttpTaskContext.noRangeSupport]), so nothing can be continued
 *   either. (For both, a completed download only failed to publish, and resuming publishes it.)
 */
private fun mustStartOver(ctx: HttpTaskContext): Boolean {
    if (!ctx.init.get()) return false
    return !ctx.completed.get() && (ctx.totalSize == null || ctx.noRangeSupport)
}

/**
 * Whether the segments really make up the file: with a known size they must cover 0 until that size
 * exactly, each fully downloaded, and the temp file must be exactly that big. A file of unknown size
 * came from one stream read to its end, so there is nothing to compare it with.
 */
private fun HttpTaskContext.piecesMakeUpFile(): Boolean {
    val size = totalSize ?: return true
    if (partFile.length() != size) return false
    var next = 0L
    for (chunk in chunks.values.sortedBy { it.offset }) {
        if (chunk.offset != next || chunk.downloaded.get() < chunk.length.get()) return false
        next += chunk.length.get()
    }
    return next == size
}

class HttpDownloaderTask : ChunkController {
    private val context: HttpTaskContext
    private val configDir: String
    private val prgInfo: DownloadStatusInfo.ProgressInfo
    private val throttle: SpeedLimiter
    private val stopRequested = AtomicBoolean(false)
    private val startRequested = AtomicBoolean(false)
    private val config: CoreConfig
    private val maxChunk: Int
    private val newDownload: Boolean

    /** [HttpDownloadTaskInfo.downloadInOrder]; may change while the download runs. */
    @Volatile
    var inOrder: Boolean

    constructor(
        task: HttpDownloadTaskInfo,
        host: DownloadHost,
        httpClient: PoolingHttpClient,
        configDir: String,
        config: CoreConfig
    ) {
        val (ctx, nd) = makeContext(task, host, configDir, httpClient)
        this.context = ctx
        this.newDownload = nd
        this.configDir = configDir
        this.prgInfo = DownloadStatusInfo.ProgressInfo(id = context.id)
        this.throttle = SpeedLimiter(config)
        this.config = config
        // The new-download dialog can override the configured segment count per download.
        this.maxChunk = task.maxPiece.takeIf { it > 0 } ?: config.maxSegments
        this.inOrder = task.downloadInOrder
    }

//    constructor(
//        id: Long,
//        configDir: String,
//        httpClient: PoolingHttpClient,
//        host: DownloadHost,
//        config: CoreConfig
//    ) {
//        this.context = loadState(id = id, configDir = configDir, http = httpClient, host = host).getOrThrow()
//        this.configDir = configDir
//        this.prgInfo = DownloadStatusInfo.ProgressInfo(id = context.id)
//        this.throttle = SpeedLimiter(config)
//        this.config = config
//        this.maxChunk = config.maxSegments
//    }

    /** Bytes written since the temp file was last forced to disk, when that was, and whether one is running. */
    private val unsyncedBytes = AtomicLong(0)
    private val lastSync = AtomicLong(System.currentTimeMillis())
    private val syncing = AtomicBoolean(false)

    /** When [updateBytesDownloaded] last looked for a free slot to split into. */
    private val lastSplitCheck = AtomicLong(0)
    private val progressTracker = ProgressTracker(singleFile = true)
    private val time = System.currentTimeMillis()

    /** The error of the most recent failed chunk, reported if the download ends up failing. */
    private val lastChunkError = AtomicReference<DownloadError?>(null)

    override val clock = DownloadClock()

    /** Chunks waiting to ask again, with the wall-clock time their wait ends. */
    private val waits = ConcurrentHashMap<Long, Long>()

    /** The error each failed chunk gave up with, until it is restarted or finished. */
    private val chunkErrors = ConcurrentHashMap<Long, DownloadError>()

    /** Set once the failure has been reported, so chunks failing together report it once. */
    private val failureReported = AtomicBoolean(false)

    /** Running tail racers by the chunk they race, and every chunk raced this session (each at most once). */
    private val racers = ConcurrentHashMap<Long, TailRacer>()
    private val racedChunks: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Bytes counted as downloaded in this session's context; for tests. */
    internal val downloadedBytes: Long get() = context.downloaded.get()

    override fun preview(): PreviewStatus {
        if (!context.init.get() || isEnded()) return PreviewStatus.NotReady
        val size = context.totalSize ?: return PreviewStatus.Unsupported
        val path = context.partFile.localPath ?: return PreviewStatus.Unsupported
        return PreviewStatus.Ready(object : FilePreview {
            override val path = path
            override val size = size
            override val ended: Boolean get() = isEnded()
            override fun readyBytes() = readyFromStart(context.chunks.values).coerceAtMost(size)
        })
    }

    /** [HttpTaskContext.completed] is set before the file is published. */
    private fun isEnded() = context.stopFlag.get() || context.completed.get() || failureReported.get()

    override fun start() {
        if (!newDownload) {
            resume()
            return
        }
        if (startRequested.get()) {
            return
        }
        startRequested.set(true)
        clock.startRun()
        Thread {
            context.downloadHost.onDownloadActivated(context.id)
            // The part file is written straight into the target folder: make sure that works before
            // connecting, so a refused folder fails at once and not as a disk error on the first write.
            if (!targetWritable()) return@Thread
            context.fillsGaps = context.partFile.folder.fillsGaps()
            val id = CoreUtils.uniqueId()
            val chunk1 = Chunk(
                id = id,
                offset = 0,
                length = AtomicLong(0),
                downloaded = AtomicLong(0),
                status = AtomicReference(ChunkStatus.Ready),
                fileHandle = AtomicReference(null),
                lastTakeOver = AtomicLong(0)
            )
            context.chunks[id] = chunk1
            saveState()
            startChunk(id)
        }.start()
    }

    override fun resume() {
        if (newDownload) {
            start()
            return
        }
        if (startRequested.get()) {
            return
        }
        startRequested.set(true)
        clock.startRun()
        Thread {
            context.downloadHost.onDownloadActivated(context.id)
            progressTracker.totalDownloadedBytes = context.downloaded.get()
            if (context.completed.get() || context.chunks.values.all { it.status.get() == ChunkStatus.Finished }) {
                finishDownload()
            } else {
                // The folder may have been refused since the pause (permission taken back, card removed).
                if (!targetWritable()) return@Thread
                context.fillsGaps = context.partFile.folder.fillsGaps()
                val size = context.totalSize
                // Paused while the part file was being filled: go on filling from where it got to.
                val filling = size != null && needsAllocation(size) &&
                    context.partFile.length().let { it < size }
                if (filling) context.allocation.begin()
                startChunks()
                if (filling) startAllocation()
            }
        }.start()
    }

    /** False after reporting [DownloadError.OutputWriteError] when the target folder refuses writes. */
    private fun targetWritable(): Boolean {
        if (context.partFile.folder.prepareForWriting()) return true
        context.httpClient.close()
        context.downloadHost.onDownloadFailed(context.id, DownloadError.OutputWriteError)
        return false
    }

    override fun deleteTemp() {
        context.closeOutput()
        val tmpFile = context.partFile
        Logger.info("XDM", "Deleting temp file $tmpFile")
        val ret = tmpFile.delete()
        Logger.info("XDM", "Deleted temp file $ret")
    }

    override fun stop() {
        if (stopRequested.get()) {
            return
        }
        stopRequested.set(true)
        Thread {
            context.write {
                context.stopFlag.set(true)
                cancelRacers()
                context.chunks.values.forEach {
                    try {
                        it.fileHandle.get()?.close()
                    } catch (error: IOException) {
                        Logger.error("XDM", "Unable to close file", error)
                    }
                }
                syncAll()
                saveState()
                // After the state is saved: it records only what the forced handle holds.
                context.closeOutput()
                throttle.disable()
                // Closing the client also cancels in-flight calls, unblocking chunk threads stuck in a read.
                context.httpClient.close()
                context.downloadHost.onDownloadPaused(context.id, PauseEvent.PausedByUser)
            }
        }.start()
    }

    override fun onChunkFinished(id: Long) {
        // Whoever finished it, a racer still fetching it is no longer needed.
        racers[id]?.cancel()
        chunkErrors.remove(id)
        if (!context.completed.get()) {
            context.write {
                if (context.chunks.values.any { it.status.get() != ChunkStatus.Finished }) {
                    // Hand the freed connection to a failed chunk first, else to the largest range still
                    // downloading.
                    splitChuck(context.chunks)
                    // Nothing could be restarted or split, and some chunks had failed: the download is stuck.
                    lastChunkError.get()?.let { if (isAllError()) reportFailure(it) }
                    return
                }
                if (!context.piecesMakeUpFile()) {
                    Logger.error("XDM", "Segments do not make up the file, not publishing it")
                    reportFailure(DownloadError.InternalError)
                    return
                }
                // Saved as completed only once the whole file is on disk. The writes go through a write
                // cache, so a disk error can surface only here: then nothing is published, and the saved
                // state keeps what was synced before.
                if (!syncAll()) {
                    reportFailure(DownloadError.DiskSpaceError)
                    return
                }
                reportFinished()
                context.completed.set(true)
                // Closed before the publish: Windows cannot rename a file that is open, and the scan the
                // close triggers is the one scan of the whole file.
                context.closeOutput()
                try {
                    Logger.info("XDM", "All chunks downloaded")
                    saveState()
                    val tmpFile = context.partFile
                    val totalFileSize = context.totalSize ?: tmpFile.length()
                    val res = context.downloadHost.commitOutputFile(context.id, tmpFile, DownloadType.Http)
                    Logger.info("XDM", "Move file success: - $res")
                    val now = System.currentTimeMillis()
                    when (res) {
                        is CommitResult.Failed -> {
                            // A cancelled publish means a stop is on its way (waiting for this lock),
                            // and it reports the pause; this is not a disk error.
                            if (context.stopFlag.get() || res.error == DownloadError.Cancelled) return
                            context.diskError.set(true)
                            onChunkFailed(id, res.error)
                        }

                        is CommitResult.Success -> {
                            applyServerTime(res)
                            Logger.info("Time taken ${(now - time) / 1000.0f} sec")
                            context.downloadHost.onDownloadSuccess(
                                DownloadStatusInfo.FinalInfo(
                                    context.id,
                                    totalFileSize,
                                    res.fileName,
                                    res.outputDir
                                )
                            )
                        }
                    }
                } finally {
                    cancelRacers()
                    context.httpClient.close()
                    throttle.disable()
                }
            }
        }
        return
    }

    override fun onChunkFailed(id: Long, error: DownloadError) {
        chunkErrors[id] = error
        lastChunkError.set(error)
        if (error == DownloadError.DiskSpaceError) {
            // A disk error is not retried: the whole download fails with it, and the other chunks stop.
            context.diskError.set(true)
            reportFailure(error)
            context.stopFlag.set(true)
            return
        }
        if (isAllError()) reportFailure(error)
    }

    /**
     * A refusal while the download is still receiving data (another chunk is reading right now, or bytes came in
     * within the stall window, counted from the start of this run) is the server turning away one connection too
     * many (some CDNs answer that with 403, not 429), not an expired link: the chunk waits and asks again. Once
     * nothing has come in for the stall window, the link expired.
     */
    override fun onLinkRefused(id: Long): Refusal {
        var reading = false
        context.read { reading = context.chunks.values.any { it.id != id && it.response.get() != null } }
        if (reading || !clock.stalled()) {
            Logger.info("XDM", "Chunk $id refused while the download is receiving data: server limit, waiting")
            return Refusal.Wait
        }
        return Refusal.Expired
    }

    override fun onChunkWait(id: Long, until: Long) {
        if (until > 0) waits[id] = until else waits.remove(id)
        val at = if (clock.stalled()) waits.values.minOrNull() ?: 0L else 0L
        if (at != prgInfo.retryAt && (at != 0L || until > 0)) {
            prgInfo.retryAt = at
            context.downloadHost.onDownloadProgress(prgInfo)
        }
    }

    private fun reportFailure(error: DownloadError) {
        if (!failureReported.compareAndSet(false, true)) return
        // All failed chunks gave up the same way: that is the reason; otherwise the one that failed last.
        var errors: List<DownloadError> = emptyList()
        context.read {
            errors = context.chunks.values.filter { it.status.get() == ChunkStatus.Failed }.mapNotNull { chunkErrors[it.id] }.distinct()
        }
        var finalError = errors.singleOrNull() ?: error
        // A refusal is only an expiry if the link worked before; otherwise it never did.
        if (finalError == DownloadError.LinkExpired && context.downloaded.get() == 0L) finalError = DownloadError.InvalidResponse
        Logger.error("XDM", "No chunk left downloading, stopping download - error: $finalError")
        // Saved before it is reported, like a pause: a resume started right away must load this state.
        context.write {
            syncAll()
            saveState()
            context.closeOutput()
        }
        cancelRacers()
        context.downloadHost.onDownloadFailed(context.id, finalError)
        context.httpClient.close()
    }

    override fun onChunkConnected(id: Long, data: ChunkConfirmedData?) {
        if (!context.init.get() && data != null) {
            context.write {
                context.totalSize = data.contentLength
                data.contentLength?.let {
                    context.chunks[id]?.length?.set(it)
                }
                context.validator = data.validator
                context.contentType = data.contentType
                context.init.set(true)
                // Before the split below, which waits for it, and before this chunk opens the part file.
                val size = data.contentLength
                val filling = size != null && data.resumeSupport && needsAllocation(size)
                if (filling) context.allocation.begin()
                context.downloadHost.onDownloadInit(
                    DownloadStatusInfo.InitInfo(
                        id = context.id,
                        url = data.finalUrl ?: context.url,
                        isRedirect = data.isRedirect,
                        fileSize = data.contentLength,
                        contentDisposition = data.contentDisposition,
                        contentType = data.contentType
                    ),
                    DownloadType.Http
                )
                splitChuck(context.chunks)
                saveState()
                if (filling) startAllocation()
            }
        } else {
            context.write {
                splitChuck(context.chunks)
            }
        }
    }

    private fun retryFailedChunk(len: Int): Int {
        var count = 0
        val failedChunks = context.chunks.values.filter { it.status.get() == ChunkStatus.Failed }.map { it.id }
        for (chunk in failedChunks) {
            if (count >= len) {
                break
            }
            context.chunks[chunk]?.let {
                // Ready until its connection is up, when the retriever makes it Downloading.
                it.status.set(ChunkStatus.Ready)
                chunkErrors.remove(chunk)
                startChunk(chunk)
                count += 1
            }
        }
        return count
    }

    private fun startChunks() {
        // Under the lock: a chunk thread started here could otherwise reach splitChuck before the loop
        // ends, restart chunks still marked Failed, and the loop would then start them a second time.
        context.write {
            val unfinished = context.chunks.values.filter { it.status.get() != ChunkStatus.Finished }.sortedBy { it.offset }
            // At most the download's segment count at once, as when it started; the rest wait as Failed,
            // which splitChuck restarts as slots free up. While the part file is being filled, all of them do:
            // the fill restarts them when it is done (they'd only hold a connection open with nothing to do).
            val waitsForFill = context.allocation.active
            var started = 0
            unfinished.forEach { chunk ->
                if (started < maxChunk && !waitsForFill) {
                    // Ready until its connection is up, when the retriever makes it Downloading.
                    chunk.status.set(ChunkStatus.Ready)
                    startChunk(chunk.id)
                    started++
                } else {
                    chunk.status.set(ChunkStatus.Failed)
                }
            }
        }
    }

    private fun findMaxChunk(): Long? {
        var max = -1L
        var maxId = -1L
        for (chunk in context.chunks.values) {
            val rem = chunk.length.get() - chunk.downloaded.get()
            val time = chunk.lastTakeOver.get()
            var valid = false
            if (time <= 0) {
                valid = true
            } else if (System.currentTimeMillis() - time > TAKEOVER_COOLDOWN_MS) {
                valid = true
            }
            if (chunk.status.get() != ChunkStatus.Finished && rem > max && valid) {
                max = rem
                maxId = chunk.id
            }
        }
        if (max > MIN_SPLIT_BYTES && maxId != -1L) {
            Logger.info("XDM", "Max chunk found: $maxId with length $max")
            return maxId
        }
        return null
    }

    private fun splitChuck(chunks: MutableMap<Long, Chunk>) {
        // A chunk connecting or finishing after Pause must not add chunks to the state Pause just saved.
        if (context.stopFlag.get()) return
        // Once the failure is reported nothing may start again behind the user's back. Without range
        // support every restart or split is a range request the server refuses; the first connection's
        // stream takes over the rest instead.
        if (failureReported.get() || context.noRangeSupport) return
        // No Content-Length on the first response: the size is unknown and the one stream runs to EOF.
        if (context.totalSize == null) return
        // A new chunk would start far into a part file that is still being filled; the fill splits when done.
        if (context.allocation.active) return
        val activeChunks = getActiveCount(chunks)
        if (activeChunks >= maxChunk) return
        var rc = maxChunk - activeChunks
        if (rc < 1) return
        rc -= retryFailedChunk(rc)
        if (rc < 1) return
        nextInOrderSplit()?.let { (c, len) ->
            addSplit(c, len)
            return
        }
        val max = findMaxChunk()
        if (max == null) {
            // Nothing left big enough to split: race the tails that are left instead.
            startTailRacers()
            return
        }
        run {
            chunks[max]?.let { c ->
                if (c.length.get() < MIN_SPLIT_BYTES) {
                    Logger.info("XDM", "Chunk ${c.id} is to small to split")
                    return
                }
                val rem = c.length.get() - c.downloaded.get()
                if (rem < MIN_SPLIT_BYTES) {
                    Logger.info("XDM", "Chunk ${c.id} is to small to split")
                    return
                }
                addSplit(c, rem / 2)
            }
        }
    }

    /** Gives the last [len] bytes of [c] to a new chunk and starts it. Under the lock. */
    private fun addSplit(c: Chunk, len: Long) {
        val offset = c.offset + c.length.get() - len
        Logger.info("XDM", "Splitting chunk ${c.id} into $offset and $len")
        c.length.addAndGet(-len)
        val id = CoreUtils.uniqueId()
        context.chunks[id] = Chunk(
            id = id,
            offset = offset,
            length = AtomicLong(len),
            downloaded = AtomicLong(0),
            status = AtomicReference(ChunkStatus.Ready),
            fileHandle = AtomicReference(null),
            lastTakeOver = AtomicLong(0)
        )
        saveState()
        startChunk(id)
    }

    /**
     * With [inOrder], the chunk to split and how much of it a new one gets: the earliest chunk with more than two
     * windows left keeps one window, and the next free connection does the same to the rest. The connections
     * so fill consecutive windows at the front, and one chunk holds the tail. Null when no chunk is that big
     * any more: the end is split by halves as usual.
     */
    private fun nextInOrderSplit(): Pair<Chunk, Long>? {
        if (!inOrder) return null
        val window = inOrderWindow(progressTracker.downloadSpeed, getActiveCount(context.chunks))
        val now = System.currentTimeMillis()
        val chunk = context.chunks.values
            .filter { it.status.get() != ChunkStatus.Finished && now - it.lastTakeOver.get() > TAKEOVER_COOLDOWN_MS }
            .filter { it.length.get() - it.downloaded.get() > 2 * window }
            .minByOrNull { it.offset } ?: return null
        return chunk to chunk.length.get() - chunk.downloaded.get() - window
    }

    override fun takeOverChunk(chunkId: Long, maxByteRange: Long): Boolean {
        var nextChunkId: Long = -1L
        context.write {
            if (context.stopFlag.get()) {
                Logger.info("XDM", "Download stopped")
                return false
            }
            val chunk = context.chunks[chunkId] ?: return false
            // Finished by a tail racer: its thread is on its way out and must not grow it again.
            if (chunk.status.get() == ChunkStatus.Finished) return false
            val position = chunk.offset + chunk.length.get()

            for (nextChunk in context.chunks.values) {
                if (nextChunk.downloaded.get() == 0L
                    && nextChunk.offset == position
                    && nextChunk.length.get() + nextChunk.offset <= maxByteRange
                ) {
                    nextChunkId = nextChunk.id
                    Logger.info("XDM", "Chunk found for takeover: $nextChunkId")
                    break
                }
            }
            var len = -1L
            if (nextChunkId != -1L) {
                Logger.info("XDM", "Takeover chunk $nextChunkId with $chunk")
                context.chunks[nextChunkId]?.let { nc ->
                    racers[nextChunkId]?.cancel()
                    nc.status.set(ChunkStatus.Cancelled)
                    closeFileHandle(nc)
                    len = nc.length.get()
                    context.chunks.remove(nextChunkId)
                    Logger.info("XDM", "Chunk $nextChunkId removed with len $len")
                }
                context.chunks[chunkId]?.let { c ->
                    c.lastTakeOver.set(System.currentTimeMillis())
                    c.length.addAndGet(len)
                    splitChuck(context.chunks)
                    saveState()
                    return true
                }
            }
            Logger.info("XDM", "No Chunk found for takeover")
        }
        return false
    }

    /**
     * Starts a [TailRacer] for each chunk still downloading whose rest is too small to split, at most one per
     * chunk per session, in the slots no chunk uses. Racers never hold a slot a split or a retry needs: those
     * do not count them, so a racer may briefly add a connection over the segment count. Under the lock.
     * Not with a speed limit: racing spends extra bandwidth to finish sooner, which the limit is there to stop.
     */
    private fun startTailRacers() {
        if (config.speedLimiterEnabled && config.speedLimit > 0) return
        val free = maxChunk - getActiveCount(context.chunks) - racers.size
        if (free < 1) return
        context.chunks.values
            .filter { c ->
                c.status.get().let { it == ChunkStatus.Ready || it == ChunkStatus.Downloading }
                    && c.id !in racedChunks
                    && (c.length.get() - c.downloaded.get()) in 1..RACE_MAX_BYTES
            }
            .sortedByDescending { it.length.get() - it.downloaded.get() }
            .take(free)
            .forEach { c ->
                racedChunks.add(c.id)
                val racer = TailRacer(c.id, context, raceGraceMs, { start, end, data -> commitRace(c.id, start, end, data) }) {
                    racers.remove(it.chunkId, it)
                }
                racers[c.id] = racer
                Logger.info("XDM", "Starting a tail racer for chunk ${c.id}")
                racer.start()
            }
    }

    private fun cancelRacers() {
        racers.values.forEach { it.cancel() }
    }

    /**
     * Writes a racer's bytes `[start, end)` of chunk [chunkId] and finishes the chunk, if it still needs them:
     * the download is running, the chunk is not finished, still ends at [end], and has not got past them.
     * Only the part the chunk's own thread has not counted yet is written; that thread may still write some
     * of it too, which is the same bytes. Its blocked read is aborted, and it sees the chunk Finished and stops.
     */
    private fun commitRace(chunkId: Long, start: Long, end: Long, data: ByteArray): Boolean {
        var written = 0L
        var stale: HttpResponse? = null
        context.write {
            if (context.stopFlag.get() || context.completed.get() || failureReported.get()) return false
            val c = context.chunks[chunkId] ?: return false
            if (c.status.get().let { it == ChunkStatus.Finished || it == ChunkStatus.Cancelled }) return false
            if (c.offset + c.length.get() != end) return false
            val from = c.offset + c.downloaded.get()
            if (from < start || from >= end) return false
            try {
                val output = context.output { context.openPartFile() } ?: return false
                output.write(from, data, (from - start).toInt(), (end - from).toInt())
            } catch (e: IOException) {
                // Left to the chunk's own thread, which reports a disk error if there is one.
                Logger.error("XDM", "Tail racer for chunk $chunkId could not write", e)
                return false
            }
            written = end - from
            c.downloaded.set(c.length.get())
            c.status.set(ChunkStatus.Finished)
            stale = c.response.getAndSet(null)
        }
        stale?.cancel()
        updateBytesDownloaded(chunkId, written)
        onChunkFinished(chunkId)
        return true
    }

    /**
     * True once the download cannot make progress: no chunk is still downloading (or about to) and at
     * least one failed. Connecting and finishing chunks restart failed ones through [splitChuck], so
     * once nothing is left running, a mix of Finished and Failed is as final as all Failed.
     */
    private fun isAllError(): Boolean {
        if (context.stopFlag.get()) return false
        if (context.diskError.get()) return true
        // Chunks waiting for the fill are marked Failed; it restarts them when it is done.
        if (context.allocation.active) return false
        context.read {
            val statuses = context.chunks.values.map { it.status.get() }
            if (statuses.any { it != ChunkStatus.Finished && it != ChunkStatus.Failed }) return false
            return statuses.any { it == ChunkStatus.Failed }
        }
        return false
    }

    /**
     * Whether a part file of [size] bytes is filled up front ([PartAllocation]): on a disk without holes, when
     * the download may split. One stream writes front to back and never leaves a gap, and a small file's
     * gap fill is short.
     */
    private fun needsAllocation(size: Long): Boolean =
        context.fillsGaps && !context.noRangeSupport && maxChunk > 1 && size >= PartAllocation.MIN_BYTES

    private fun startAllocation() {
        try {
            Thread({ allocate() }, "part-file-fill-${context.id}").start()
        } catch (e: Throwable) {
            Logger.error("XDM", "Unable to start filling the part file of ${context.id}", e)
            context.allocation.fail(IOException(e))
            onChunkFailed(-1, DownloadError.InternalError)
        }
    }

    /**
     * Fills the part file front to back in [PartAllocation.STEP] steps by writing the last byte of each (the
     * file system zero-fills the rest), then lets the held writes go and splits (or, on resume, restarts the
     * chunks that waited). Stops between steps when the download stops; a write that
     * fails (disk full, card removed) fails the download as a disk error.
     */
    private fun allocate() {
        val size = context.totalSize ?: return
        val allocation = context.allocation
        val host = context.downloadHost
        try {
            val out = context.output { context.openPartFile() } ?: return
            val raw = (out as? PartAllocation.Guarded)?.inner ?: out
            var filled = raw.length()
            Logger.info("XDM", "Filling the part file of ${context.id} from $filled to $size")
            var percent = (filled * 100 / size).toInt()
            host.onAllocateProgress(context.id, percent)
            val oneByte = ByteArray(1)
            while (filled < size) {
                if (context.stopFlag.get()) return
                val next = minOf(filled + PartAllocation.STEP, size)
                raw.write(next - 1, oneByte, 0, 1)
                // The zeros land in the write cache within seconds and the card takes minutes to write them;
                // flushing as it goes keeps the progress at the card's real speed, keeps Pause quick (it
                // flushes what is cached), and leaves no backlog for the data to queue behind.
                if (next % PartAllocation.FLUSH_EVERY == 0L || next == size) raw.force()
                filled = next
                val now = (filled * 100 / size).toInt()
                if (now != percent) {
                    percent = now
                    host.onAllocateProgress(context.id, percent)
                }
            }
            allocation.finish()
            Logger.info("XDM", "Part file of ${context.id} filled")
            host.onAllocateProgress(context.id, -1)
            context.write { splitChuck(context.chunks) }
        } catch (e: IOException) {
            allocation.fail(e)
            // Pause or a failure elsewhere closed the file under it.
            if (context.stopFlag.get()) return
            Logger.error("XDM", "Unable to fill the part file of ${context.id}", e)
            onChunkFailed(-1, DownloadError.DiskSpaceError)
        }
    }

    private fun closeFileHandle(chunk: Chunk) {
        try {
            chunk.fileHandle.get()?.close()
        } catch (e: IOException) {/* do nothing*/
        }
    }

    private fun getActiveCount(chunks: Map<Long, Chunk>): Int =
        chunks.values.count { it.status.get() != ChunkStatus.Finished && it.status.get() != ChunkStatus.Failed }

    private fun startChunk(id: Long) {
        try {
            Thread {
                val retriever = HttpChunkRetriever(id, context, this, config)
                retriever.retrieveChunk()
            }.start()
        } catch (e: Throwable) {
            // E.g. no memory for another thread. A chunk left Ready or Downloading with no thread would hold
            // the download forever; as Failed it is retried later, or the download reports the failure.
            Logger.error("XDM", "Unable to start a thread for chunk $id", e)
            context.write { context.chunks[id]?.status?.set(ChunkStatus.Failed) }
            onChunkFailed(id, DownloadError.InternalError)
        }
    }

    override fun updateBytesDownloaded(id: Long, downloaded: Long) {
        var update = false
        context.read {
            update = progressTracker.update(
                downloadedBytes = downloaded,
                totalSize = context.totalSize,
                chunks = context.chunks,
            )
            prgInfo.apply {
                this.progress = progressTracker.progress
                this.downloaded = progressTracker.totalDownloadedBytes
                this.eta = progressTracker.eta
                this.speed = progressTracker.downloadSpeed
                this.segments = progressTracker.segmentData
                this.slots = progressTracker.slotData
            }
        }
        context.downloaded.addAndGet(downloaded)
        if (downloaded > 0) {
            clock.onData()
            // Data came in: the download is not waiting on the server any more.
            if (prgInfo.retryAt != 0L) {
                prgInfo.retryAt = 0
                update = true
            }
        }
        if (update) {
            context.downloadHost.onDownloadProgress(prgInfo)
        }
        // Splits otherwise only happen when a chunk connects, finishes or takes over: about once a second,
        // use a free slot, e.g. once a chunk's takeover cooldown is over or after a chunk failed.
        val now = System.currentTimeMillis()
        val lastCheck = lastSplitCheck.get()
        if (now - lastCheck >= SPLIT_CHECK_MS && lastSplitCheck.compareAndSet(lastCheck, now)
            && getActiveCount(context.chunks) < maxChunk
        ) {
            context.write { splitChuck(context.chunks) }
        }
        // Only synced progress is saved, so how often the data is forced to disk is how far a resume
        // after a power cut can fall behind: about [syncIntervalMs]. On time only, not every so many bytes:
        // each flush holds the chunk that runs it, and every 64 MB that was more than once a second on an HDD.
        // FAT32/exFAT disks are the exception ([flushBacklog]).
        val unsynced = unsyncedBytes.addAndGet(downloaded)
        if (!context.stopFlag.get()
            && unsynced > 0 && now - lastSync.get() >= syncIntervalMs
            && syncing.compareAndSet(false, true)
        ) {
            try {
                syncData()
            } finally {
                syncing.set(false)
            }
        }
        if (context.fillsGaps && unsynced >= PartAllocation.FLUSH_EVERY) flushBacklog()
        if (!context.stopFlag.get()) {
            throttle.throttleIfNeeded(context.downloaded.get())
        }
    }

    /**
     * On a FAT32/exFAT disk (SD cards, USB sticks: slow writers), keeps the write cache from running ahead of
     * the disk. The network fills the cache far faster than such a card writes (5 MB/s measured), so progress
     * would reach 9x% and then sit for a minute while the final flush caught up, and a Pause would wait for all
     * of it. Here every chunk that finds [PartAllocation.FLUSH_EVERY] bytes unflushed waits its turn: the first
     * flushes, the others find the count reset and go on, so all writers move at the disk's speed.
     */
    private fun flushBacklog() {
        synchronized(flushLock) {
            if (context.stopFlag.get() || unsyncedBytes.get() < PartAllocation.FLUSH_EVERY) return
            if (!syncing.compareAndSet(false, true)) return
            try {
                syncData()
            } finally {
                syncing.set(false)
            }
        }
    }

    private val flushLock = Any()

    /**
     * All chunks are on disk: sends their final state at once (the once-a-second updates may have missed the
     * last ones), so the window's table shows every slot finished while the file is published.
     */
    private fun reportFinished() {
        context.read {
            progressTracker.finish(context.chunks)
            prgInfo.apply {
                this.progress = 100
                this.downloaded = progressTracker.totalDownloadedBytes
                this.speed = 0f
                this.eta = 0
                this.segments = progressTracker.segmentData
                this.slots = progressTracker.slotData
            }
        }
        context.downloadHost.onDownloadProgress(prgInfo)
    }

    /**
     * With [CoreConfig.getServerTime], gives the published file the server's Last-Modified time (saved with
     * the state, so also after a resume). Best effort: a file that keeps its own time is still a success.
     */
    private fun applyServerTime(published: CommitResult.Success) {
        if (!config.getServerTime) return
        val modified = httpDateMillis(context.validator) ?: return
        val folder = context.downloadHost.storage.folder(published.outputDir)
        if (!folder.setLastModified(published.fileName, modified)) {
            Logger.info("XDM", "Couldn't set the server's time on ${published.fileName}")
        }
    }

    private fun finishDownload() {
        if (!context.piecesMakeUpFile()) {
            // Saved as finished, but the part file is gone or does not match: a disk error, never published.
            Logger.error("XDM", "Resume: the part file does not match the saved pieces")
            context.httpClient.close()
            context.downloadHost.onDownloadFailed(context.id, DownloadError.DiskSpaceError)
            return
        }
        context.completed.set(true)
        Logger.info("XDM", "Resume: All chunks downloaded")
        try {
            val tmpFile = context.partFile
            val totalFileSize = context.totalSize ?: tmpFile.length()
            val res = context.downloadHost.commitOutputFile(context.id, tmpFile, DownloadType.Http)
            Logger.info("XDM", "Move file success: - $res")
            when (res) {
                is CommitResult.Failed -> {
                    if (context.stopFlag.get() || res.error == DownloadError.Cancelled) return
                    context.diskError.set(true)
                    saveState()
                    context.downloadHost.onDownloadFailed(context.id, res.error)
                }

                is CommitResult.Success -> {
                    applyServerTime(res)
                    saveState()
                    context.downloadHost.onDownloadSuccess(
                        DownloadStatusInfo.FinalInfo(
                            context.id,
                            totalFileSize,
                            res.fileName,
                            res.outputDir
                        )
                    )
                }
            }
        } finally {
            context.httpClient.close()
        }
    }

    @Synchronized
    private fun saveState() {
        xdm.core.downloaders.web.saveState(context, configDir)
    }

    /**
     * Forces the temp file's data to disk, then records the progress it covers as synced and saves the
     * state. Runs on the chunk thread whose progress update found it due; the flush runs outside the lock
     * and through a handle no chunk writes to, so the other chunks keep downloading meanwhile.
     */
    private fun syncData() {
        unsyncedBytes.set(0)
        lastSync.set(System.currentTimeMillis())
        val progress = HashMap<Long, Long>()
        // A counter only goes up after its write returned, so every byte counted here is already written.
        context.read { context.chunks.values.forEach { progress[it.id] = it.downloaded.get() } }
        if (!forceTempFile()) return
        context.write {
            // Pause, completion and a reported failure save a fully synced state of their own.
            if (context.stopFlag.get() || context.completed.get() || failureReported.get()) return
            progress.forEach { (id, n) -> context.chunks[id]?.synced?.updateAndGet { maxOf(it, n) } }
            saveState()
        }
    }

    /**
     * For pause, failure and completion, when no chunk is writing: forces the data to disk and marks all
     * of it synced, so the state saved next records exactly what was downloaded. False, marking nothing,
     * if the force failed.
     */
    private fun syncAll(): Boolean {
        if (!forceTempFile()) return false
        context.chunks.values.forEach { it.synced.set(it.downloaded.get()) }
        return true
    }

    /**
     * Forces the temp file's data to disk through its output: false (logged) if that failed. True if the
     * output is not open: nothing was written in this session, and what earlier ones wrote was forced when
     * they ended (progress that was not is not in the saved state).
     */
    private fun forceTempFile(): Boolean {
        val output = context.currentOutput() ?: return true
        return try {
            output.force()
            true
        } catch (e: IOException) {
            Logger.error("XDM", "Unable to flush ${context.partFile}", e)
            false
        }
    }

    internal companion object {
        /** How often a running download forces its data to disk and saves its progress. Tests lower it. */
        @Volatile
        internal var syncIntervalMs = 30_000L

        /** How often a running download looks for a free slot to split into. */
        const val SPLIT_CHECK_MS = 1000L

        /** How long a chunk that took over its neighbour is left whole. */
        const val TAKEOVER_COOLDOWN_MS = 5000L

        /**
         * How many bytes each connection takes at a time when downloading in order: about four seconds of its
         * share of [speed] (bytes/s), so a fast link does not spend its time connecting.
         */
        internal fun inOrderWindow(speed: Float, connections: Int): Long =
            (speed / connections.coerceAtLeast(1) * 4).toLong().coerceIn(MIN_WINDOW_BYTES, MAX_WINDOW_BYTES)

        const val MIN_WINDOW_BYTES = 2L * 1024 * 1024
        const val MAX_WINDOW_BYTES = 16L * 1024 * 1024

        /**
         * The end of the run of written bytes from the start of the file. Needs no lock: a chunk's count goes up
         * only after its bytes are written, so whatever mix of old and new values this sees, each stands for
         * bytes that are there.
         */
        internal fun readyFromStart(chunks: Collection<Chunk>): Long {
            var end = 0L
            for (chunk in chunks.sortedBy { it.offset }) {
                if (chunk.offset > end) break
                end = maxOf(end, chunk.offset + chunk.downloaded.get())
            }
            return end
        }

        /** A chunk with no more than this left is not split. */
        const val MIN_SPLIT_BYTES = 256L * 1024

        /** The most a tail racer fetches: exactly what cannot be split, so every lingering tail can be raced. */
        const val RACE_MAX_BYTES = MIN_SPLIT_BYTES

        /** How long a tail racer gives the chunk to finish on its own before connecting. Tests lower it. */
        @Volatile
        internal var raceGraceMs = 2000L
    }
}