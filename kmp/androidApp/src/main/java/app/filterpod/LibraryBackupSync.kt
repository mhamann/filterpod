package app.filterpod

import android.content.Context
import android.util.Log
import app.filterpod.shared.data.BackupImporter
import app.filterpod.shared.data.LibrarySnapshotter
import app.filterpod.shared.data.Repo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Keeps files/filterpod/backup/library.json current, so Android's Auto Backup and
 * device transfer — whose rules include that one file and nothing else — carry the
 * library to a new phone. The fresh install's first launch imports it.
 *
 * Must start only after the first-launch import has run. On a freshly restored
 * install the file on disk *is* the restore; snapshotting the still-empty database
 * before importing would overwrite it with nothing.
 */
class LibraryBackupSync(
    private val context: Context,
    private val repo: Repo,
) {
    private val snapshotter = LibrarySnapshotter(repo)
    private val file = File(context.filesDir, BackupImporter.BACKUP_RELATIVE_PATH)

    fun start(scope: CoroutineScope) {
        scope.launch {
            /*
             * Write first, then wait: the leading write makes a launch alone enough to
             * refresh the file (the point when preparing a phone for transfer), and
             * conflate keeps one pending change through the wait so the last edit in
             * a burst is never dropped. Playback saves progress every few seconds;
             * this caps that at one snapshot per interval instead of one per save.
             */
            repo.observeBackupInputs().conflate().collect {
                runCatching { write() }
                    .onFailure { Log.w(TAG, "library backup snapshot failed", it) }
                delay(MIN_INTERVAL_MS)
            }
        }
    }

    private suspend fun write() {
        val contents = snapshotter.encode(snapshotter.snapshot(System.currentTimeMillis()))
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            // Written beside the target and renamed over it, so a backup taken
            // mid-write sees the previous whole file, never a truncated one. The temp
            // name is outside the backup rules' include, so it is never carried.
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(contents)
            if (!temp.renameTo(file)) {
                temp.delete()
                error("could not replace ${file.path}")
            }
        }
        // No BackupManager.dataChanged() here: it only feeds key/value backup agents.
        // For Auto Backup it is a no-op that logs "dataChanged but no participant"
        // on every write. Auto Backup picks the file up on its own schedule.
    }

    private companion object {
        const val TAG = "FilterPod"
        const val MIN_INTERVAL_MS = 30_000L
    }
}
