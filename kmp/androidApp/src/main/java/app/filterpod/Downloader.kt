package app.filterpod

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.filterpod.shared.data.Repo
import app.filterpod.shared.model.Download
import app.filterpod.shared.model.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * Episode downloads — the DownloaderPlugin's logic, minus the bridge; progress
 * lands in the repo (which the UI observes) instead of crossing to a WebView.
 *
 * Streams straight to app-private storage rather than buffering, since episodes run
 * to tens of megabytes. Partial files resume with a Range request where the server
 * supports it, so a dropped connection does not cost the whole download. Completion
 * is only recorded once the final rename lands — a record claiming "downloaded"
 * pointing at a .part file was an ExoPlayer "Source error" in a previous life.
 */
class Downloader(
    private val context: Context,
    private val repo: Repo,
    /** Fired once bytes are durably on disk — the prefilter's cue to build the map. */
    private val onDownloaded: (episodeId: String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    fun fileKeyFor(episodeId: String): String = "audio/$episodeId"

    private fun targetFile(fileKey: String): File =
        File(context.filesDir, "filterpod/$fileKey").also { it.parentFile?.mkdirs() }

    /**
     * Starts (or joins) a download; `auto` marks rule-driven fetches, which wait for an
     * unmetered network when the user's settings say so. A tapped download never waits.
     */
    fun start(episodeId: String, url: String, auto: Boolean = false) {
        val fileKey = fileKeyFor(episodeId)
        // Lazy, so the job is in the map before it can finish and try to leave it.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (auto && repo.getSettings().autoDownloadOnWifiOnly && onMeteredNetwork()) {
                    // Parked, not dropped: this episode will never be "new" again, so
                    // nothing else would come back for it. See resumePending.
                    record(episodeId, fileKey, 0, 0, DownloadState.QUEUED, auto = true)
                    return@launch
                }
                record(episodeId, fileKey, 0, 0, DownloadState.DOWNLOADING, auto = auto)
                download(episodeId, fileKey, url, targetFile(fileKey), auto)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // Throwable so an Error never escapes the coroutine and kills the process.
                android.util.Log.w("FilterPod", "download of $episodeId failed: ${error.message}")
                record(episodeId, fileKey, 0, 0, DownloadState.FAILED, error.message, auto)
            }
        }
        if (jobs.putIfAbsent(episodeId, job) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { jobs.remove(episodeId, job) }
        job.start()
    }

    /**
     * Picks up downloads that are waiting for wifi, or that the process died in the
     * middle of — those rows still say DOWNLOADING, with nothing downloading them and
     * no button on screen to start again.
     */
    suspend fun resumePending() {
        val pending = repo.listDownloads(DownloadState.QUEUED) +
            repo.listDownloads(DownloadState.DOWNLOADING)
        for (download in pending) {
            if (jobs.containsKey(download.episodeId)) continue
            val url = repo.getEpisode(download.episodeId)?.audioUrl ?: continue
            start(download.episodeId, url, download.auto)
        }
    }

    /** Resumes parked downloads whenever an unmetered network turns up. */
    fun watchForUnmeteredNetwork() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            .build()
        connectivity.registerNetworkCallback(
            request,
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch { resumePending() }
                }
            },
        )
    }

    private val connectivity
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun onMeteredNetwork(): Boolean = connectivity.isActiveNetworkMetered

    /** Stops a download and removes what it left, finished or not. */
    suspend fun delete(episodeId: String) = withContext(Dispatchers.IO) {
        // Joined, so the file cannot be written back after it is deleted.
        jobs[episodeId]?.cancelAndJoin()
        val target = targetFile(fileKeyFor(episodeId))
        target.delete()
        partialFile(target).delete()
        validatorFile(target).delete()
        repo.patchDownload(episodeId) { it.copy(state = DownloadState.CANCELLED, fileKey = null) }
    }

    private fun partialFile(target: File) = File(target.path + ".part")

    /** Which copy of the episode the partial file is the beginning of. */
    private fun validatorFile(target: File) = File(target.path + ".part.id")

    private suspend fun download(
        episodeId: String,
        fileKey: String,
        url: String,
        target: File,
        auto: Boolean,
    ) {
        val partial = partialFile(target)
        val validator = validatorFile(target)
        val existingBytes = if (partial.exists() && validator.exists()) partial.length() else 0L

        var connection = open(url, existingBytes)
        try {
            /*
             * An ad-supported enclosure is assembled per request, so the rest of *a* copy
             * is not necessarily the rest of *this* one. Appending it anyway produces a
             * file that plays, with a splice in it that existed on no server. Resume only
             * when the server is demonstrably offering the same bytes. Anything else —
             * including 416, a partial that is already as long as the file — starts over.
             */
            var resuming = existingBytes > 0 &&
                connection.responseCode == HttpURLConnection.HTTP_PARTIAL &&
                identityOf(connection) == validator.readText()
            if (existingBytes > 0 && !resuming && connection.responseCode != HttpURLConnection.HTTP_OK) {
                connection.disconnect()
                connection = open(url, 0)
                resuming = false
            }
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode}")
            }

            val alreadyHave = if (resuming) existingBytes else 0L
            val total = connection.contentLengthLong.let { if (it > 0) it + alreadyHave else 0L }
            if (!resuming) validator.writeText(identityOf(connection))

            var written = alreadyHave
            connection.inputStream.use { input ->
                FileOutputStream(partial, resuming).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var lastRecorded = 0L

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        written += read

                        // Throttled: the repo write is cheap but not per-64KB cheap.
                        if (written - lastRecorded > 512 * 1024) {
                            lastRecorded = written
                            record(episodeId, fileKey, written, total, DownloadState.DOWNLOADING, auto = auto)
                        }
                    }
                }
            }
            if (total > 0 && written != total) {
                throw IllegalStateException("connection closed at $written of $total bytes")
            }
        } finally {
            connection.disconnect()
        }

        currentCoroutineContext().ensureActive()
        if (!partial.renameTo(target)) throw IllegalStateException("could not store the download")
        validator.delete()
        val size = target.length()
        record(episodeId, fileKey, size, size, DownloadState.DOWNLOADED, auto = auto)
        onDownloaded(episodeId)
    }

    private fun open(url: String, fromByte: Long): HttpURLConnection = openFollowingRedirects(url) {
        connectTimeout = 20_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "FilterPod/1.0")
        if (fromByte > 0) setRequestProperty("Range", "bytes=$fromByte-")
    }

    /** Total length plus ETag: enough to tell one assembled copy from another. */
    private fun identityOf(connection: HttpURLConnection): String {
        val total = connection.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
            ?: connection.contentLengthLong
        return "$total ${connection.getHeaderField("ETag").orEmpty()}"
    }

    private suspend fun record(
        episodeId: String,
        fileKey: String,
        bytesDownloaded: Long,
        bytesTotal: Long,
        state: DownloadState,
        error: String? = null,
        auto: Boolean,
    ) {
        val existing = repo.getDownload(episodeId)
        repo.putDownload(
            Download(
                episodeId = episodeId,
                state = state,
                fileKey = fileKey,
                bytesDownloaded = bytesDownloaded,
                bytesTotal = bytesTotal,
                error = error,
                startedAt = existing?.startedAt ?: System.currentTimeMillis(),
                completedAt = if (state == DownloadState.DOWNLOADED) System.currentTimeMillis() else existing?.completedAt,
                auto = auto || (existing?.auto ?: false),
            ),
        )
    }
}
