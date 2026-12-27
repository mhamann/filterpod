package app.filterpod.ui

import app.filterpod.FilterPodApp
import kotlinx.coroutines.CancellationException

/**
 * The screens' way into feed refresh, turning failures into text to show.
 *
 * Both paths go through SubscriptionService rather than the refresher underneath it, so
 * episodes first seen by a pull-to-refresh are queued and downloaded by the show's rules
 * just like ones found at startup.
 */
object FeedRefresh {

    /** Refreshes one show. Returns an error message, or null on success. */
    suspend fun refresh(feedUrl: String): String? = try {
        FilterPodApp.instance.subscriptions.refreshFeed(feedUrl)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        t.message ?: "Refresh failed"
    }

    /** Refreshes every subscribed show; used by the Library pull. Errors stay quiet. */
    suspend fun refreshAll() {
        FilterPodApp.instance.subscriptions.refreshAndAutoDownload()
    }
}
