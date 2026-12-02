package app.filterpod.shared.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.filterpod.shared.db.FilterPodDb
import app.filterpod.shared.model.Category
import app.filterpod.shared.model.FilterProfile
import app.filterpod.shared.model.Podcast
import app.filterpod.shared.model.Progress
import app.filterpod.shared.model.Severity
import app.filterpod.shared.model.Subscription
import app.filterpod.shared.model.WordOverride
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The snapshot is only worth anything if a fresh install's first launch turns it back
 * into the same library, so these tests go through the real path: snapshot a used
 * phone's database, encode it, and import the text into an empty one.
 */
class LibrarySnapshotTest {

    private fun repo(): Repo {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        FilterPodDb.Schema.create(driver)
        return Repo(FilterPodDb(driver), Dispatchers.Unconfined)
    }

    private val customProfile = FilterProfile(
        id = "custom-1", name = "Mine",
        severities = listOf(Severity.STRONG), categories = listOf(Category.PROFANITY),
        padBeforeSec = 0.1, padAfterSec = 0.1, mergeGapSec = 0.5,
    )

    /** A phone that has been used: every kind of state a restore must carry. */
    private suspend fun usedPhone(): Repo = repo().apply {
        initialize()
        upsertPodcast(Podcast(id = "p_kept", feedUrl = "https://a.example/feed", title = "Kept"))
        upsertPodcast(Podcast(id = "p_gone", feedUrl = "https://b.example/feed", title = "Gone"))
        putSubscription(
            Subscription(
                podcastId = "p_kept", subscribedAt = 10, sortOrder = 0,
                playbackRate = 1.5, skipIntroSec = 42, filterProfileId = "off",
            ),
        )
        putProgress(Progress("e_p_kept_1", 321.5, 3600.0, false, null, lastPlayedAt = 2000))
        putProgress(Progress("e_p_kept_0", 3600.0, 3600.0, true, 1500, lastPlayedAt = 1500))
        enqueueEpisode("e_p_kept_1", now = 100)
        enqueueEpisode("e_p_kept_2", now = 200)
        updateSettings { it.copy(playbackRate = 1.25, skipForwardSec = 45, theme = "light") }
        putFilterProfile(customProfile)
        putWordOverride(WordOverride("frak", WordOverride.ACTION_BLOCK, createdAt = 5))
    }

    private suspend fun restore(from: Repo): Repo {
        val snapshotter = LibrarySnapshotter(from)
        val text = snapshotter.encode(snapshotter.snapshot(now = 9_999))
        return repo().apply {
            initialize()
            assertNotNull(BackupImporter(this).importAtFirstLaunch(text, now = 1))
        }
    }

    @Test
    fun aFreshInstallRestoresTheLibrary() = runTest {
        val old = usedPhone()
        val new = restore(old)

        assertEquals(old.listSubscriptions(), new.listSubscriptions())
        assertEquals(old.listAllProgress().toSet(), new.listAllProgress().toSet())
        assertEquals(old.listQueue(), new.listQueue())
        assertEquals(old.getSettings(), new.getSettings())
        assertEquals(customProfile, new.getFilterProfile("custom-1"))
        assertEquals(old.listWordOverrides(), new.listWordOverrides())
        assertEquals("Kept", new.getPodcast("p_kept")?.title)
    }

    @Test
    fun unsubscribedShowsAreLeftBehind() = runTest {
        val new = restore(usedPhone())
        assertNull(new.getPodcast("p_gone"))
    }

    @Test
    fun builtInProfilesTravelOnlyWhenEdited() = runTest {
        val old = usedPhone()
        val family = DEFAULT_PROFILES.first { it.id == "family" }
        old.putFilterProfile(family.copy(padAfterSec = 0.5))

        val profiles = LibrarySnapshotter(old).snapshot(now = 1).filterProfiles
        assertEquals(setOf("custom-1", "family"), profiles.mapTo(HashSet()) { it.id })
        assertEquals(0.5, restore(old).getFilterProfile("family")!!.padAfterSec)
    }

    /**
     * The settings default for the active profile differs between the model and the
     * legacy backup row ("family" vs "standard"). The snapshot must write the value,
     * not lean on a default, or a restore would quietly change the filter strength.
     */
    @Test
    fun theActiveProfileIsWrittenOutExplicitly() = runTest {
        val old = repo().apply {
            initialize()
            putSubscription(Subscription(podcastId = "p", subscribedAt = 1))
        }
        assertEquals(old.getSettings().activeFilterProfileId,
            restore(old).getSettings().activeFilterProfileId)
    }

    @Test
    fun backupInputsAnnounceThemselvesOnCollection() = runTest {
        // The Android sync relies on this initial emission to write on every launch.
        repo().apply { initialize() }.observeBackupInputs().first()
    }
}
