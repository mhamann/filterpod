package app.filterpod

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures

/**
 * Playback, running as a foreground service.
 *
 * This exists because of one constraint: the filter action is "skip", so something has
 * to compare the playhead against the filter map continuously and seek past flagged
 * spans. In a WebView that work stops the moment the screen turns off — rAF is
 * suspended and timers are throttled — which is exactly when someone is listening to a
 * podcast. Here the check runs on a native Handler at [TICK_MS], independent of the
 * WebView's lifecycle.
 *
 * Holding the MediaSession here also gets lock-screen, notification and Bluetooth
 * controls without extra work.
 */
class PlaybackService : MediaSessionService() {

    /**
     * How often the playhead is checked against the filter map.
     *
     * 20ms is far tighter than needed for accuracy — spans are padded by 200ms+ to
     * absorb ASR timing error — but it is cheap, and it keeps the seek from landing
     * audibly late into a flagged word.
     */
    private val tickMs = TICK_MS

    private var player: ExoPlayer? = null
    private var session: MediaSession? = null

    private val handler = Handler(Looper.getMainLooper())
    private var spans: List<FilterSpan> = emptyList()
    private var skippedMs: Long = 0

    private val engineScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
    )

    /**
     * The native filter driver. Lives here — same process, same foreground standing,
     * same doze exemptions as playback — which is the entire point of its existence;
     * see LiveFilterEngine. Sessions are started and stopped by the web layer over the
     * plugin, but once running the engine needs nothing from it.
     */
    val engine: LiveFilterEngine by lazy {
        LiveFilterEngine(
            applicationContext,
            engineScope,
            object : LiveFilterEngine.Listener {
                override fun onUpdate(session: LiveFilterEngine.Snapshot) = onMain {
                    // Posted from the engine's thread, so it can land after the episode it
                    // describes has been replaced.
                    if (session.episodeId != currentEpisodeId) return@onMain
                    // Straight into the skip loop — no bridge, no WebView, no waiting.
                    spans = session.spans
                        .filter { it.endSec > it.startSec }
                        .map {
                            FilterSpan(
                                startMs = (it.startSec * 1000).toLong(),
                                endMs = (it.endSec * 1000).toLong(),
                                severity = it.severity,
                                category = it.category,
                            )
                        }
                        .sortedBy { it.startMs }
                    analyzed = session.ranges.map {
                        (it.startSec * 1000).toLong()..(it.endSec * 1000).toLong()
                    }
                    player?.let { maybeReleaseFrontierHold(it) }
                    listener?.onFilterUpdate(session)
                }

                // Main thread, like onUpdate: the controller's state is read-modify-write
                // and everything else that touches it is there.
                override fun onModelProgress(fraction: Double) = onMain {
                    listener?.onFilterModelProgress(fraction)
                }

                override fun onError(message: String) = onMain {
                    listener?.onFilterError(message)
                }
            },
        )
    }

    /**
     * Analyzed coverage, for the native frontier backstop.
     *
     * The real frontier guard lives in the web layer, which also knows how to catch up
     * and resume. But the OS reclaims the WebView independently of this service, and a
     * dead guard must not mean unfiltered audio: with the ranges mirrored here, the
     * ticker pauses at the edge of coverage even with no web layer alive. The margin is
     * deliberately smaller than the web guard's, so when both are alive the web one —
     * the one that can resume — always fires first.
     */
    private var analyzed: List<LongRange> = emptyList()

    /** Which copy of which audio [spans] and [analyzed] describe; see [load]. */
    private var loadedAudio: String? = null

    /** Which episode is loaded, so position can be journaled against it. */
    var currentEpisodeId: String? = null
        private set

    /**
     * When playback last stopped being audible, for the resume rewind.
     *
     * Recorded only when playWhenReady is false — a buffering stall is not a pause, and
     * rewinding after one would punish a bad connection twice.
     */
    private var pausedAtMs: Long = 0

    /** Wall-clock time of the last position journal write. */
    private var lastJournalAt = 0L

    /**
     * Skip increments for the notification and lock-screen buttons.
     *
     * Live values, not constructor arguments: they come from a user setting that can
     * change mid-episode, and ExoPlayer's own increments are fixed at build time. See
     * [SkipPlayer].
     */
    private var skipBackMs: Long = pendingSkipBackMs
    private var skipForwardMs: Long = pendingSkipForwardMs

    /** Set by the plugin so skip and status events reach the web layer. */
    var listener: PlaybackListener? = null

    interface PlaybackListener {
        fun onSkip(span: FilterSpan)
        fun onStatus(
            state: String,
            positionMs: Long,
            durationMs: Long,
            skippedMs: Long,
            bufferedMs: Long,
            frontierHeld: Boolean,
        )
        fun onFilterUpdate(session: LiveFilterEngine.Snapshot)
        fun onFilterModelProgress(fraction: Double)
        fun onFilterError(message: String)
    }

    private var lastStatusAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            val active = player
            if (active != null) {
                // Skips are checked every tick — that precision is the whole point.
                applySkips(active)
                holdAtFrontier(active)

                // Status is not. Emitting at 20ms meant ~50 bridge crossings a second
                // for a UI that shows whole seconds; 5/s is plenty and far cheaper.
                val now = System.currentTimeMillis()
                if (now - lastStatusAt >= STATUS_INTERVAL_MS) {
                    lastStatusAt = now
                    emitStatus(active)
                    // The engine paces itself off the playhead, same as the TS driver
                    // did off status events — but in-process, unfreezable.
                    if (engine.isActive()) {
                        engine.updatePosition(active.currentPosition / 1000.0)
                        if (active.duration > 0) engine.updateDuration(active.duration / 1000.0)
                    }
                }

                // The WebView's own progress saves freeze the moment it is backgrounded,
                // which used to mean a resume after a background pause landed wherever the
                // app was last on screen. The service journals position itself so the web
                // layer has something true to reconcile against.
                if (active.isPlaying && now - lastJournalAt >= JOURNAL_INTERVAL_MS) {
                    lastJournalAt = now
                    journalPosition(active)
                }
            }
            handler.postDelayed(this, tickMs)
        }
    }

    /** Persists (episode, position) so it survives both the WebView and this service. */
    private fun journalPosition(exo: ExoPlayer) {
        val episodeId = currentEpisodeId ?: return
        getSharedPreferences(JOURNAL_PREFS, MODE_PRIVATE).edit()
            .putString("episodeId", episodeId)
            .putLong("positionMs", exo.currentPosition)
            .putLong("updatedAt", System.currentTimeMillis())
            .apply()
    }

    /*
     * No notification is posted here on purpose.
     *
     * An earlier version put up a placeholder to satisfy the five-second
     * startForeground deadline. That deadline only existed because the service was
     * being started from play(), before anything was loaded — fixed since. The
     * placeholder then became the problem: it held the foreground notification slot, so
     * Media3's media-style notification never replaced it and there were no transport
     * controls, and it could not simply be cancelled because a foreground service's own
     * notification is not removable while it is in the foreground.
     *
     * MediaSessionService already manages notification and foreground state for a
     * loaded session. Letting it do that is both simpler and the only way to get real
     * controls.
     */

    @UnstableApi
    override fun onCreate() {
        super.onCreate()
        instance = this

        // Branding for the status bar: the default Media3 small icon is a generic
        // music note; this is the asterisk, the same mark as everywhere else.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_stat_filterpod)
            },
        )

        // Streamed audio is read through the shared cache, so the bytes ExoPlayer pulls
        // off the network are the same ones the transcriber later decodes rather than a
        // second copy of them. Downloaded episodes are routed straight to the file — see
        // MediaCache.playbackFactory.
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                    MediaCache.playbackFactory(this),
                ),
            )
            // Audio focus: when another app starts playing, this one pauses instead of
            // talking over it, and short interruptions (navigation prompts) duck.
            // Without this ExoPlayer ignores focus entirely and both sources play.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            // Unplugging headphones pauses rather than blaring from the speaker.
            .setHandleAudioBecomingNoisy(true)
            // Partial wake + wifi lock while playing: streamed audio and the
            // transcription racing ahead of it both need the CPU and radio up with the
            // screen off.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { player = it }

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) = emitStatus(exo)
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying && !exo.playWhenReady) {
                    // A genuine pause, whatever pressed it — earbud, notification, UI.
                    pausedAtMs = System.currentTimeMillis()
                    journalPosition(exo)
                }
                emitStatus(exo)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Every pause names its cause in the log. "It just stopped" reports are
                // undiagnosable without this; with it they are one logcat away.
                val cause = when (reason) {
                    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "user-request"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio-focus-loss"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "becoming-noisy"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end-of-item"
                    else -> "reason-$reason"
                }
                android.util.Log.i("FilterPod", "playWhenReady=$playWhenReady ($cause)")

                // A becoming-noisy pause (headset gone, car off) stays a pause. There
                // used to be an auto-resume here that fired when any headset-type
                // device appeared within ten minutes — but Bluetooth teardown is
                // bouncy: car head units and earbud cases re-announce the dying route
                // for a beat, and the "return" it saw was the disconnect itself, so
                // audio resumed on the speaker seconds after the car turned off. A
                // genuine reconnect needs no help from us anyway — headsets send their
                // own AVRCP play, which arrives as a remote command.
            }

            override fun onPlaybackSuppressionReasonChanged(reason: Int) {
                android.util.Log.i("FilterPod", "suppression=$reason")
            }
        })

        session = MediaSession.Builder(this, SkipPlayer(exo))
            .setCallback(SkipCallback())
            .setMediaButtonPreferences(skipButtons())
            // Tapping the notification (or the system media card) opens the app. Without
            // a session activity the tap simply does nothing.
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
                    setSessionActivity(
                        PendingIntent.getActivity(
                            this@PlaybackService,
                            0,
                            launch,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                        ),
                    )
                }
            }
            .build().also {
            // Registering the session is what hands Media3 responsibility for the media
            // notification and for promoting the service to the foreground. Building a
            // session and only returning it from onGetSession is not enough: that path
            // serves incoming controller connections, so without this the service stayed
            // started-but-background and no transport controls were ever posted.
            addSession(it)
        }
        handler.post(ticker)

        // Service creation is asynchronous, so commands issued between
        // startForegroundService() and onCreate() have nowhere to land. Rather than
        // block the caller or drop them, they are parked and applied here. The
        // listener is parked the same way: without this, a controller that started
        // the service attached its listener to null, nothing re-attached when the
        // service came up, and no status ever flowed — a frozen seek bar and a play
        // button that never changed state.
        pendingListener?.let { parked ->
            pendingListener = null
            listener = parked
        }
        pendingLoad?.let { request ->
            pendingLoad = null
            load(request.url, request.title, request.artist, request.artworkUrl, request.startAtMs, request.episodeId, request.cacheKey)
        }
        if (pendingPlay) {
            pendingPlay = false
            exo.play()
        }
    }

    /** Seeks past a flagged span the playhead is about to enter. */
    private fun applySkips(exo: ExoPlayer) {
        if (spans.isEmpty() || !exo.isPlaying) return
        val position = exo.currentPosition
        // Decided against the playhead a moment in the future, not where it is now.
        // Seeking flushes ExoPlayer's own buffers, but audio already handed to the output
        // — and, over Bluetooth, already sitting in the headset — cannot be recalled, so
        // a skip decided the instant the span is entered is heard anyway. This was the
        // difference between cutting a word and cutting the tail of one.
        val lookahead = skipLookaheadMs()
        val span = spans.spanToSkip(position, lookahead) ?: return

        skippedMs += span.endMs - position
        exo.seekTo(span.endMs)
        android.util.Log.i(
            "FilterPod",
            "skip ${span.startMs}-${span.endMs}ms (${span.severity}) " +
                "decided at ${position}ms, ${span.startMs - position}ms early " +
                "(lookahead ${lookahead}ms)",
        )
        listener?.onSkip(span)
    }

    /**
     * The lookahead for the current output route.
     *
     * Recomputed at most once a second rather than on every 20ms tick: it queries the
     * audio service, and the answer only changes when someone connects or disconnects a
     * headset. A Bluetooth output that is merely connected counts as the route, which
     * overestimates while playing to the speaker with a headset idle nearby — the cost
     * of being wrong that way is a slightly earlier cut, and of being wrong the other
     * way is the word.
     */
    private var lookaheadCache: Pair<Long, Long>? = null

    private fun skipLookaheadMs(): Long {
        val now = android.os.SystemClock.elapsedRealtime()
        lookaheadCache?.let { (at, value) -> if (now - at < 1_000) return value }
        val bluetooth = runCatching {
            val audio = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
            }
        }.getOrDefault(false)
        val value = if (bluetooth) SKIP_LOOKAHEAD_BLUETOOTH_MS else SKIP_LOOKAHEAD_MS
        lookaheadCache = now to value
        return value
    }

    /** Set while playback is paused by [holdAtFrontier]; cleared by any human action. */
    private var frontierHeld = false

    /** The native backstop: never play past the end of analyzed coverage. */
    private fun holdAtFrontier(exo: ExoPlayer) {
        if (!exo.isPlaying) return
        // No coverage yet is the frontier, at wherever the playhead sits — whether or not
        // an engine session exists. Filtering switched off is not this case: it arrives
        // as coverage of the whole timeline.
        val position = exo.currentPosition
        val frontierMs = analyzed.firstOrNull { position in it }?.last
            ?: position // outside all coverage: the frontier is here, pause now

        val duration = exo.duration
        val atEnd = duration > 0 && frontierMs >= duration - FRONTIER_MARGIN_MS
        if (!atEnd && position >= frontierMs - FRONTIER_MARGIN_MS) {
            android.util.Log.i(
                "FilterPod",
                "frontier hold at ${position}ms (coverage ends ${frontierMs}ms)",
            )
            frontierHeld = true
            /*
             * Do this before pausing. Waiting for the status event to cross into the
             * WebView and come back through setCatchupHold() creates a deadlock when the
             * display is off: Android can freeze that renderer in the hand-off gap, so
             * the code responsible for acquiring these locks never runs. The native
             * safety guard owns the pause, therefore it must own its liveness too.
             */
            updateCatchupProtection(true)
            exo.pause()
        }
    }

    /**
     * Ends a native frontier hold once coverage has real runway again.
     *
     * The web guard normally pauses first and resumes itself, but when the native hold
     * wins the race — a playhead landing inside the one-second gap between the two
     * margins — nothing used to resume it: the web layer's catch-up state was never
     * set, so its coverage-update resume never fired, and the pause read as "the app
     * just stopped". Now the same span delivery that extends coverage ends the hold.
     */
    private fun maybeReleaseFrontierHold(exo: ExoPlayer) {
        if (!frontierHeld) return
        val position = exo.currentPosition
        val frontierMs = analyzed.firstOrNull { position in it }?.last ?: return
        val duration = exo.duration
        val atEnd = duration > 0 && frontierMs >= duration - FRONTIER_MARGIN_MS
        if (atEnd || frontierMs - position >= NATIVE_RESUME_RUNWAY_MS) {
            android.util.Log.i("FilterPod", "frontier hold released; resuming")
            frontierHeld = false
            play()
            // play() runs synchronously here on the main looper. Release only after it
            // has restored playWhenReady, so there is no paused, unprotected hand-off.
            updateCatchupProtection(false)
        }
    }

    private fun emitStatus(exo: ExoPlayer) {
        val state = when {
            exo.playerError != null -> "error"
            exo.playbackState == Player.STATE_BUFFERING -> "loading"
            exo.playbackState == Player.STATE_ENDED -> "ended"
            exo.isPlaying -> "playing"
            exo.playbackState == Player.STATE_READY -> "paused"
            else -> "idle"
        }
        listener?.onStatus(
            state,
            exo.currentPosition,
            if (exo.duration > 0) exo.duration else 0,
            skippedMs,
            exo.bufferedPosition,
            // The web layer must know a pause is a native frontier hold, or its
            // catch-up machinery — the wakelocks, the auto-resume — never engages.
            frontierHeld,
        )
    }

    /**
     * Runs [block] on the main thread.
     *
     * ExoPlayer may only be touched from the thread it was built on, and every one of
     * these commands arrives from Capacitor's `CapacitorPlugins` worker — which threw
     * `IllegalStateException: Player is accessed on the wrong thread` and killed the
     * app. Marshalling here rather than at each call site means no future caller has to
     * remember.
     */
    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post { block() }
    }

    fun load(url: String, title: String, artist: String, artworkUrl: String?, startAtMs: Long, episodeId: String? = null, cacheKey: String? = null) = onMain {
        val exo = player ?: return@onMain
        skippedMs = 0
        pausedAtMs = 0
        // A different episode invalidates the running filter session; the web layer
        // starts a fresh one after load. Same-episode reloads keep it — tearing down
        // costs the chunk in flight.
        if (episodeId != currentEpisodeId) engine.stop()
        currentEpisodeId = episodeId

        /*
         * Spans and coverage belong to the audio they were timed against. Left in place
         * they would let the new audio play on the strength of the old one's analysis,
         * and cut it wherever the old one had something to cut.
         *
         * If something was playing, setMediaItem below would carry straight on into the
         * new audio, so it is held here rather than on the first tick, by which time a
         * fragment has been heard. Coverage arriving releases it, or play() does.
         */
        val audio = cacheKey ?: url
        if (audio != loadedAudio) {
            loadedAudio = audio
            engine.stop()
            spans = emptyList()
            analyzed = emptyList()
            // Already held counts as playing: the wait, and the locks that go with it,
            // carry over to the new audio.
            if (exo.playWhenReady || frontierHeld) {
                frontierHeld = true
                updateCatchupProtection(true)
                exo.pause()
            }
        }

        // The URI and whether it actually resolves. "Source error" from ExoPlayer says
        // nothing about which of those two failed.
        val localPath = url.removePrefix("file://")
        android.util.Log.i(
            "FilterPod",
            "load: $url (exists=${java.io.File(localPath).exists()}, " +
                "size=${java.io.File(localPath).length()}) @${startAtMs}ms",
        )

        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .apply { artworkUrl?.let { setArtworkUri(android.net.Uri.parse(it)) } }
            .build()

        exo.setMediaItem(
            MediaItem.Builder().setUri(url).setMediaMetadata(metadata)
                // Cache entries are keyed by which assembled copy this is, so a later
                // copy's bytes can never be spliced into this one's.
                .setCustomCacheKey(cacheKey)
                .build()
        )
        exo.prepare()
        if (startAtMs > 0) exo.seekTo(startAtMs)
    }

    /** Also main-thread: the ticker reads this list, so writing it elsewhere races. */
    fun setSpans(next: List<FilterSpan>, analyzedRanges: List<LongRange>? = null) = onMain {
        // While the native engine drives, it is the sole writer of spans and coverage;
        // a web-layer push here would be stale state from a mirror overwriting the
        // source of truth.
        if (engine.isActive()) {
            android.util.Log.i("FilterPod", "setSpans ignored: engine session active")
            return@onMain
        }
        // Logged because "the UI counted cuts but nothing was skipped" is otherwise
        // indistinguishable from "the spans never arrived", and they have different fixes.
        android.util.Log.i("FilterPod", "setSpans: ${next.size} span(s), ${analyzedRanges?.size ?: 0} analyzed range(s)")
        spans = next
        analyzedRanges?.let { analyzed = it }
        player?.let { maybeReleaseFrontierHold(it) }
    }

    /**
     * Whether playback failed because the server refused the URL, as opposed to not being
     * reachable. Main thread.
     */
    fun failedOnHttpStatus(): Boolean =
        player?.playerError?.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

    fun play() = onMain {
        val exo = player ?: return@onMain
        applyResumeRewind(exo)
        exo.play()
        // Playing on covered ground is no longer a hold, however play() came to be called.
        val position = exo.currentPosition
        val frontierMs = analyzed.firstOrNull { position in it }?.last ?: position
        if (frontierHeld && frontierMs - position > FRONTIER_MARGIN_MS) {
            frontierHeld = false
            updateCatchupProtection(false)
        }
    }

    fun pause() = onMain {
        // A human pause outranks the pending auto-resume; staying paused is the ask.
        frontierHeld = false
        updateCatchupProtection(false)
        player?.pause()
    }

    /**
     * Held while playback is paused waiting for analysis to catch up.
     *
     * ExoPlayer's wake mode releases its lock the moment playback pauses, and the
     * per-transcription lock only exists while a chunk is in flight. In the gap — paused
     * at the frontier, next chunk not yet requested — a still, cool phone suspends the
     * CPU, the service ticker and the WebView both stop, and the pause becomes permanent
     * until the screen wakes. This lock bridges exactly that gap, driven by the web
     * layer's catchingUp state and time-capped in case that state is never cleared.
     */
    private var catchupLock: android.os.PowerManager.WakeLock? = null
    private var catchupWifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var catchupProtectionRequested = false

    fun setCatchupHold(active: Boolean) = onMain {
        updateCatchupProtection(active)
    }

    /** Main-thread implementation shared by the WebView request and native frontier. */
    @UnstableApi
    private fun updateCatchupProtection(active: Boolean) {
        val wasRequested = catchupProtectionRequested
        if (!active && !wasRequested && catchupLock == null && catchupWifiLock == null) return
        if (
            active && wasRequested &&
            catchupLock?.isHeld == true && catchupWifiLock?.isHeld == true
        ) return

        catchupProtectionRequested = active
        if (active) {
            if (catchupLock?.isHeld != true) {
                val powerManager = getSystemService(android.content.Context.POWER_SERVICE)
                    as android.os.PowerManager
                val lock = catchupLock ?: powerManager.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "filterpod:catchup",
                ).apply {
                    setReferenceCounted(false)
                }
                lock.acquire(CATCHUP_HOLD_TIMEOUT_MS)
                catchupLock = lock
            }
            if (catchupWifiLock?.isHeld != true) {
                // CPU and radio both: catch-up is usually reading a streamed chunk, and
                // ExoPlayer's own wifi lock leaves with the pause.
                val wifiManager = applicationContext
                    .getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                val lock = catchupWifiLock ?: wifiManager.createWifiLock(
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "filterpod:catchup-net",
                ).apply {
                    setReferenceCounted(false)
                }
                lock.acquire()
                catchupWifiLock = lock
            }
            android.util.Log.i("FilterPod", "catch-up protection acquired")
        } else {
            catchupLock?.takeIf { it.isHeld }?.release()
            catchupLock = null
            catchupWifiLock?.takeIf { it.isHeld }?.release()
            catchupWifiLock = null
            android.util.Log.i("FilterPod", "catch-up protection released")
        }

        /*
         * Do not eagerly call Media3's notification updater when protection starts.
         * Playback is already foreground at that point, and trying to startForeground
         * again from a locked/background app is rejected on current Android. Media3's
         * own delayed demotion reaches the override below, which is the safe place to
         * keep foreground standing. When protection ends while still paused, however,
         * it is safe and necessary to let Media3 step down without waiting for another
         * player event.
         */
        if (!active) {
            val playbackNeedsForeground = player?.let {
                it.playWhenReady &&
                    (it.playbackState == Player.STATE_READY || it.playbackState == Player.STATE_BUFFERING)
            } == true
            val mediaSession = session
            if (!playbackNeedsForeground && mediaSession != null) {
                super.onUpdateNotification(mediaSession, false)
            }
        }
    }

    /**
     * Media3 normally leaves the foreground ten minutes after a pause. A frontier pause
     * is not an idle player: filtering is active and is the only thing that can make the
     * player audible again. Force Media3's own notification to remain the foreground
     * notification until that work has handed back to playback.
     */
    @UnstableApi
    override fun onUpdateNotification(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ) {
        val requiredForCatchup = catchupProtectionRequested || frontierHeld
        if (requiredForCatchup && !startInForegroundRequired) {
            android.util.Log.i("FilterPod", "keeping media service foreground for catch-up")
        }
        super.onUpdateNotification(session, startInForegroundRequired || requiredForCatchup)
    }

    /**
     * Rewinds a little on resume after a real break, so the listener gets a running
     * start back into the sentence instead of a cold mid-word entry. Ten seconds after
     * a couple of minutes away, fifteen after half an hour — and never more, because a
     * resume point that drifts backwards stops being trustworthy.
     *
     * The rewound stretch was already analyzed (it was just played), so this cannot
     * carry the playhead into unfiltered audio.
     */
    private fun applyResumeRewind(exo: ExoPlayer) {
        if (pausedAtMs == 0L || exo.isPlaying) return
        val away = System.currentTimeMillis() - pausedAtMs
        pausedAtMs = 0
        val rewind = when {
            away >= LONG_BREAK_MS -> 15_000L
            away >= SHORT_BREAK_MS -> 10_000L
            else -> return
        }
        exo.seekTo((exo.currentPosition - rewind).coerceAtLeast(0))
    }

    fun seekTo(positionMs: Long) = onMain {
        val exo = player ?: return@onMain
        // An explicit seek is the user choosing a position; resuming later must not
        // second-guess it with a rewind, nor may a stale frontier hold auto-resume it.
        pausedAtMs = 0
        frontierHeld = false
        exo.seekTo(positionMs)
        // A scrub can land inside a flagged span; resolve it now rather than waiting
        // for the next tick, which would play a fragment of it.
        spans.spanAt(positionMs)?.let { exo.seekTo(it.endMs) }
        // Point the pipeline at the new spot, cancelling work for the old one.
        if (engine.isActive()) engine.retarget(positionMs / 1000.0)
    }

    fun setRate(rate: Float) = onMain {
        player?.setPlaybackSpeed(rate)
    }

    /** Seeks by [deltaMs], clamped to the episode, and resolves any span it lands in. */
    private fun seekRelative(deltaMs: Long) = onMain {
        val exo = player ?: return@onMain
        val duration = exo.duration
        var target = exo.currentPosition + deltaMs
        if (target < 0) target = 0
        if (duration > 0 && target > duration) target = duration
        seekTo(target)
    }

    /**
     * Applies new skip increments, taking effect on the next button press.
     *
     * The buttons are rebuilt too, because the icons carry the number — Media3 ships
     * distinct "back 15" and "back 30" glyphs, and a button that says 15 while seeking 30
     * is worse than no number at all.
     */
    fun setSkipIncrements(backMs: Long, forwardMs: Long) = onMain {
        if (backMs == skipBackMs && forwardMs == skipForwardMs) return@onMain
        skipBackMs = backMs
        skipForwardMs = forwardMs
        session?.setMediaButtonPreferences(skipButtons())
    }

    /**
     * The two buttons that replace Media3's defaults in the notification.
     *
     * Bound to CUSTOM session commands, not to COMMAND_SEEK_BACK/FORWARD, and that
     * distinction is the whole bug it fixes: on Android 13+ the notification is drawn
     * by System UI from the platform MediaSession, which renders play/pause plus
     * *custom actions* and simply ignores the standard rewind/fast-forward actions a
     * player command maps to. (Verified against Pocket Casts on a Pixel: its notification
     * skip buttons are custom actions named "Skip back"/"Skip forward".) The slots still
     * matter pre-13, where Media3's own notification provider fills them directly.
     *
     * Bluetooth and headset skips never see these buttons — they arrive as media-key
     * seek commands and are handled by [SkipPlayer].
     */
    private fun skipButtons(): ImmutableList<CommandButton> = ImmutableList.of(
        CommandButton.Builder(backIcon(skipBackMs))
            .setSessionCommand(SessionCommand(COMMAND_SKIP_BACK, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_BACK)
            .setDisplayName("Skip back ${skipBackMs / 1000} seconds")
            .build(),
        CommandButton.Builder(forwardIcon(skipForwardMs))
            .setSessionCommand(SessionCommand(COMMAND_SKIP_FORWARD, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD)
            .setDisplayName("Skip forward ${skipForwardMs / 1000} seconds")
            .build(),
    )

    /** Accepts the custom skip commands and dispatches them through the filtered seek. */
    private inner class SkipCallback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(COMMAND_SKIP_BACK, Bundle.EMPTY))
                        .add(SessionCommand(COMMAND_SKIP_FORWARD, Bundle.EMPTY))
                        .build(),
                )
                .build()

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ) = when (customCommand.customAction) {
            COMMAND_SKIP_BACK -> {
                seekRelative(-skipBackMs)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            COMMAND_SKIP_FORWARD -> {
                seekRelative(skipForwardMs)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
        }
    }

    /**
     * Presents the configured increments to everything outside this service.
     *
     * ExoPlayer takes its seek increments as builder arguments and offers no setter, but
     * the increments here are a user setting. Forwarding lets them change at any time,
     * and routing the seeks through [seekRelative] means a skip from the notification is
     * filtered exactly like one from the in-app buttons — otherwise skipping forward could
     * drop the playhead into the middle of a flagged word and play it.
     */
    private inner class SkipPlayer(inner: Player) : ForwardingPlayer(inner) {
        override fun getSeekBackIncrement(): Long = skipBackMs
        override fun getSeekForwardIncrement(): Long = skipForwardMs
        override fun seekBack() { seekRelative(-skipBackMs) }
        override fun seekForward() { seekRelative(skipForwardMs) }

        /*
         * Bluetooth next/previous — steering-wheel buttons, earbud taps — arrive as
         * these commands. There is no playlist in this player (episodes advance from
         * the web layer's queue), so by default "next" was a dead button and
         * "previous" restarted the episode from zero: the worst possible mapping for
         * a podcast, where the listener means "jump a little". They map to the same
         * configured increments as every other skip surface, through the filtered
         * seek. The commands must also be force-advertised: with a single media item
         * ExoPlayer drops them from availableCommands, and the session ignores media
         * keys whose command is unavailable.
         */
        override fun seekToNext() { seekRelative(skipForwardMs) }
        override fun seekToPrevious() { seekRelative(-skipBackMs) }
        override fun seekToNextMediaItem() { seekRelative(skipForwardMs) }
        override fun seekToPreviousMediaItem() { seekRelative(-skipBackMs) }
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .build()
        override fun isCommandAvailable(command: Int): Boolean =
            command == Player.COMMAND_SEEK_TO_NEXT ||
                command == Player.COMMAND_SEEK_TO_PREVIOUS ||
                super.isCommandAvailable(command)
        // Resumes from the notification, lock screen and Bluetooth route through the
        // same rewind-on-resume as the in-app button.
        override fun play() { this@PlaybackService.play() }
        // And a pause from those surfaces cancels a pending frontier auto-resume.
        override fun pause() {
            frontierHeld = false
            updateCatchupProtection(false)
            super.pause()
        }
    }

    /** What [snapshot] answers with. Null episodeId cases resolve to a null snapshot. */
    data class Snapshot(
        val episodeId: String,
        val state: String,
        val positionMs: Long,
        val durationMs: Long,
        val skippedMs: Long,
    )

    /**
     * Current playback identity and position, for the web layer to reattach against.
     * Asynchronous because ExoPlayer may only be read on its own thread; always calls
     * back exactly once, with null when nothing is loaded.
     */
    fun snapshot(onResult: (Snapshot?) -> Unit) {
        onMain {
            val exo = player
            val episodeId = currentEpisodeId
            if (exo == null || episodeId == null) {
                onResult(null)
                return@onMain
            }
            val state = when {
                exo.playerError != null -> "error"
                exo.playbackState == Player.STATE_BUFFERING -> "loading"
                exo.playbackState == Player.STATE_ENDED -> "ended"
                exo.isPlaying -> "playing"
                exo.playbackState == Player.STATE_READY -> "paused"
                else -> "idle"
            }
            onResult(
                Snapshot(episodeId, state, exo.currentPosition, if (exo.duration > 0) exo.duration else 0, skippedMs),
            )
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away should not kill audio mid-episode; only stop if paused.
        val exo = player
        if (exo == null || !exo.playWhenReady) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        // The last position must outlive the service, or a kill while paused loses it.
        player?.let { journalPosition(it) }
        engine.stop()
        engineScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        setCatchupHold(false)
        handler.removeCallbacks(ticker)
        session?.release()
        player?.release()
        session = null
        player = null
        instance = null
        super.onDestroy()
    }

    companion object {
        const val TICK_MS = 20L

        /**
         * How far in front of the playhead a skip is decided, playing to a local output.
         *
         * Covers the audio already past the point of recall when `seekTo` runs: the
         * platform mixer and HAL buffers hold sound that has been handed over and cannot
         * be taken back. 250ms was not enough — the first consonant of a flagged word was
         * audible before the cut landed — and the cost of the extra is only that the cut
         * begins a little earlier in the gap ahead of the word.
         */
        private const val SKIP_LOOKAHEAD_MS = 400L

        /**
         * The same, with a Bluetooth headset connected.
         *
         * A2DP adds the receiver's own jitter buffer to everything the phone already
         * holds, and nothing on this side can flush it — those samples are in the
         * headset. It runs to a couple of hundred milliseconds beyond a wired route, and
         * is why a cut that is clean on the speaker can leak in the car.
         */
        private const val SKIP_LOOKAHEAD_BLUETOOTH_MS = 700L

        /** Status updates to the WebView. The UI shows whole seconds. */
        private const val STATUS_INTERVAL_MS = 200L

        /** Where the native position journal lives. Read by [FilterPlayerPlugin]. */
        const val JOURNAL_PREFS = "filterpod_playback"

        /** Position journal cadence. Matches the web layer's own save interval. */
        private const val JOURNAL_INTERVAL_MS = 5_000L

        /** Away this long, resume rewinds 10s; less and it resumes exactly in place. */
        private const val SHORT_BREAK_MS = 2 * 60_000L

        /** Away this long, resume rewinds the full 15s. */
        private const val LONG_BREAK_MS = 30 * 60_000L

        /** Custom session commands for the notification skip buttons. */
        const val COMMAND_SKIP_BACK = "app.filterpod.SKIP_BACK"
        const val COMMAND_SKIP_FORWARD = "app.filterpod.SKIP_FORWARD"

        /**
         * Native frontier margin. Half the web guard's two seconds, so the web layer —
         * which can catch up and auto-resume — always pauses first when it is alive.
         */
        private const val FRONTIER_MARGIN_MS = 1_000L

        /** Cap on the catch-up hold, in case the web layer dies without clearing it. */
        private const val CATCHUP_HOLD_TIMEOUT_MS = 15 * 60_000L

        /** Runway required before a native frontier hold resumes; mirrors the web guard. */
        private const val NATIVE_RESUME_RUNWAY_MS = 30_000L

        /** A load requested before the service finished starting. */
        data class LoadRequest(
            val url: String,
            val title: String,
            val artist: String,
            val artworkUrl: String?,
            val startAtMs: Long,
            val episodeId: String? = null,
            val cacheKey: String? = null,
        )

        @Volatile
        var pendingLoad: LoadRequest? = null

        @Volatile
        var pendingPlay: Boolean = false

        /** Listener parked by a controller that starts the service; applied in onCreate. */
        @Volatile
        var pendingListener: PlaybackListener? = null

        /*
         * Increments to build the session with, for when they are set before the service
         * exists — which is the normal case, since the web layer pushes them from its
         * startup sequence. Defaults match DEFAULT_SETTINGS in src/data/defaults.ts.
         */
        @Volatile
        var pendingSkipBackMs: Long = 15_000

        @Volatile
        var pendingSkipForwardMs: Long = 30_000

        /** Media3 ships numbered glyphs for the common increments; the rest get a plain arrow. */
        private fun backIcon(ms: Long) = when (ms) {
            5_000L -> CommandButton.ICON_SKIP_BACK_5
            10_000L -> CommandButton.ICON_SKIP_BACK_10
            15_000L -> CommandButton.ICON_SKIP_BACK_15
            30_000L -> CommandButton.ICON_SKIP_BACK_30
            else -> CommandButton.ICON_SKIP_BACK
        }

        private fun forwardIcon(ms: Long) = when (ms) {
            5_000L -> CommandButton.ICON_SKIP_FORWARD_5
            10_000L -> CommandButton.ICON_SKIP_FORWARD_10
            15_000L -> CommandButton.ICON_SKIP_FORWARD_15
            30_000L -> CommandButton.ICON_SKIP_FORWARD_30
            else -> CommandButton.ICON_SKIP_FORWARD
        }


        /**
         * The running service, so the plugin can reach it without binding.
         * Set in onCreate and cleared in onDestroy, so it is null exactly when there
         * is no service to talk to.
         */
        @Volatile
        var instance: PlaybackService? = null
    }
}
