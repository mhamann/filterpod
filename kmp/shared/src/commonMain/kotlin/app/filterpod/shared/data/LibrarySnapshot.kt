package app.filterpod.shared.data

/**
 * Builds the library backup that Android's Auto Backup and device transfer carry.
 *
 * The output is the same version-1 document [BackupImporter] reads, so the restore
 * side needs nothing new: a fresh install with this file restored into its files dir
 * imports it on first launch exactly as the Capacitor cutover did.
 *
 * Only irreplaceable state goes in. Episodes, downloads, filter maps and chapters are
 * rebuilt by refreshing feeds and filtering again, and episode ids are deterministic
 * (see Ids.kt), so restored progress and queue rows reattach to the rebuilt episodes.
 */
class LibrarySnapshotter(private val repo: Repo) {

    suspend fun snapshot(now: Long): LibraryBackup {
        val subscriptions = repo.listSubscriptions()
        val subscribed = subscriptions.mapTo(HashSet()) { it.podcastId }
        return LibraryBackup(
            version = 1,
            savedAt = now,
            // Only shows that are subscribed: an unsubscribed show's row is never
            // refreshed or displayed, so restoring it would only be dead weight.
            podcasts = repo.listPodcasts().filter { it.id in subscribed },
            subscriptions = subscriptions,
            progress = repo.listAllProgress(),
            queue = repo.listQueue(),
            settings = listOf(LibraryBackup.SettingsRow.from(repo.getSettings())),
            // Built-in profiles that still match what this build ships are left out.
            // The importer overwrites profiles wholesale, so carrying them would pin
            // a restored phone to whatever tuning the backed-up build had, even after
            // an update changes it. A built-in the user edited still differs, and
            // still travels.
            filterProfiles = repo.listFilterProfiles().filter { it !in DEFAULT_PROFILES },
            wordOverrides = repo.listWordOverrides(),
        )
    }

    fun encode(backup: LibraryBackup): String =
        repo.json.encodeToString(LibraryBackup.serializer(), backup)
}
