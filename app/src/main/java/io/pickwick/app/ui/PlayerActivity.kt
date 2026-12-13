package io.pickwick.app.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import io.pickwick.app.data.AiScreener
import io.pickwick.app.data.NowPlaying
import io.pickwick.app.data.RemotePlayerControl
import io.pickwick.app.data.SessionGuard
import io.pickwick.app.data.WatchHistoryStore
import io.pickwick.app.data.YouTubeRepository
import io.pickwick.app.data.listenDrainPercent
import io.pickwick.app.data.networkCatalogFor
import io.pickwick.app.data.podcastFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_VIDEO_URL = "video_url"
        /** Optional: ordered page-URLs to auto-advance through (playlist sources). */
        const val EXTRA_QUEUE = "queue"
        const val EXTRA_INDEX = "index"
        /**
         * Optional, parallel to EXTRA_QUEUE: channel name and drain percent per
         * item. A hand-built queue crosses channels, so one launch-wide value
         * would credit every minute to the first channel and bill it at the
         * first channel's rate. Absent (playlist/single launches) → the single
         * EXTRA_CHANNEL / EXTRA_TIME_PERCENT applies to every item, as before.
         */
        const val EXTRA_QUEUE_CHANNELS = "queue_channels"
        const val EXTRA_QUEUE_PERCENTS = "queue_percents"
        /** True when EXTRA_QUEUE came from the kid's QueueStore: items that
         *  truly finish are removed there, so the queue self-clears. */
        const val EXTRA_FROM_QUEUE = "from_queue"
        const val EXTRA_CHANNEL = "channel"
        const val EXTRA_SOURCE_URL = "source_url"
        /** Screen-time drain rate for this launch, percent (100 normal, 0 FREE). */
        const val EXTRA_TIME_PERCENT = "time_percent"
        /**
         * Store suffix of the kid this playback belongs to, resolved by the
         * launching screen. The launcher is the only place with the full
         * resolution rules (device assignment beats a remembered pick) — the
         * player re-deriving it from device-local state is how a dedicated TV
         * once enforced a stale kid's rules and wrote history into their stores.
         */
        const val EXTRA_PROFILE_SUFFIX = "profile_suffix"
        /**
         * The kid's profile id, resolved by the launcher alongside the suffix.
         * The pre-play deep check needs the *id* (per-kid verdicts and allow
         * overrides key on it); the suffix is a storage namespace and can't be
         * mapped back. Absent → fail-closed on the strictest per-kid verdict.
         */
        const val EXTRA_PROFILE_ID = "profile_id"
    }

    private var player: ExoPlayer? = null
    private lateinit var history: WatchHistoryStore
    private lateinit var sessionGuard: SessionGuard
    private lateinit var channelUsage: io.pickwick.app.data.ChannelUsage
    private lateinit var repo: YouTubeRepository
    private lateinit var downloads: io.pickwick.app.data.DownloadStore
    private lateinit var localLibrary: io.pickwick.app.data.LocalLibrary
    private var queue: List<String> = emptyList()
    private var queueChannels: List<String> = emptyList()
    private var queuePercents: IntArray? = null
    /** Non-null only for EXTRA_FROM_QUEUE launches. */
    private var queueStore: io.pickwick.app.data.QueueStore? = null
    private var timePercent = 100
    private var currentPageUrl: String? = null
    private var currentTitle: String = ""
    private var currentChannel: String = ""
    private var currentPlayback: YouTubeRepository.Playback? = null
    private var isTv = false
    /** Non-null once a screen-time rule fires mid-playback. */
    private val timeUpMessage = mutableStateOf<String?>(null)
    /** True while ExoPlayer waits for data (initial buffer, seek, stall). */
    private val buffering = mutableStateOf(false)
    /** The TV controls: what they show, driven by the remote in [onKeyDown]. */
    private val tv = TvControlsState()
    private val scrubAccelerator = ScrubAccelerator()
    private var scrubCommit: kotlinx.coroutines.Job? = null
    /** Queue position whose up-next card the kid waved away with Back. */
    private var upNextDismissedAt = -1
    private val playerControlsVisible = mutableStateOf(false)
    /** Transient top-of-screen pill: time-left warnings, subtitles toggled, … */
    private val notice = mutableStateOf<Notice?>(null)
    /** Which time-left warnings (5, 1 min) already fired; cleared when time is granted back. */
    private val warnedMinutes = mutableSetOf<Int>()
    /** Kid's sticky captions choice (survives across videos and app runs). */
    private var captionsOn = false
    private var currentSubtitles: List<YouTubeRepository.Subtitle> = emptyList()
    private var embeddedAudio = emptyList<EmbeddedTrack>()
    private var embeddedText = emptyList<EmbeddedTrack>()
    private val trackPanel = mutableStateOf(TvTrackPanel.Hidden)
    private val trackCursor = mutableIntStateOf(0)
    private val selectedAudioTrack = mutableIntStateOf(0)
    private val selectedSubtitleTrack = mutableIntStateOf(-1)
    /**
     * Sticky quality choice: 0 = Auto (the connection/device target), else a
     * video height. Applied when a video resolves; the picker changes it live.
     */
    private val qualityPref = mutableIntStateOf(0)
    /** Community-marked promo stretches for the current video (see SponsorBlock). */
    private val sponsorSegments =
        mutableStateOf<List<io.pickwick.app.data.SponsorBlock.Segment>>(emptyList())
    /**
     * Categories the parent wants skipped (empty = switched off), read
     * off-main on first use; null = not read yet.
     */
    private var sponsorChoice: Set<String>? = null

    /** Time of the latest auto-skip; drives the corner hint, null once it has faded. */
    private val skipHint = mutableStateOf<Long?>(null)

    // Queue position, resolved streams, and terminal error, hoisted out of the
    // composition. Deliberate: recomposition needs display frames, which stop
    // dead when the screen is off — a LaunchedEffect-driven advance would
    // stall a listen-mode playlist at the end of its first video until the
    // screen came back. Activity-level functions + lifecycleScope (a plain
    // main-looper dispatcher) keep working in the dark; composition just
    // renders whatever these say when frames exist.
    private val indexState = mutableIntStateOf(0)
    private val playbackState = mutableStateOf<YouTubeRepository.Playback?>(null)
    private val errorState = mutableStateOf<String?>(null)
    /** Kid the deep check judges for — see [EXTRA_PROFILE_ID]. */
    private var gateProfileId: String? = null
    /** Family config for the gate (AI settings, overrides, kids), loaded off-main once. */
    private var familyConfig: io.pickwick.app.data.Whitelist? = null
    private var contentGroups = emptyList<io.pickwick.app.data.ContentGroup>()
    private var contentPlayingSince: Long? = null
    private val contentRemaining = mutableStateOf<Pair<io.pickwick.app.data.ContentGroup, Long>?>(null)
    private val contentBlocked = mutableStateOf<String?>(null)
    private val contentWarnings = mutableSetOf<String>()
    /** Channel name → parent's channel note, resolved once alongside the config. */
    private var channelNotes: Map<String, String>? = null
    private val screeningStore by lazy { io.pickwick.app.data.ScreeningStore(this) }
    /** True while the pre-play deep check is talking to the AI ("Checking this one…"). */
    private val deepChecking = mutableStateOf(false)
    /** Non-null once the deep check said no: the gentle screen before going back. */
    private val blockedGently = mutableStateOf<String?>(null)
    /** Latches on the first resolved video (see the PlayerView comment below). */
    private val everPlayed = mutableStateOf(false)
    private var resolveJob: kotlinx.coroutines.Job? = null

    private val quizStore by lazy { io.pickwick.app.data.QuizStore(this) }
    /** Separate from [resolveJob]: its isActive means "mid-advance" to the listen swaps. */
    private var quizJob: kotlinx.coroutines.Job? = null
    /** The current video's quiz, once one exists and the player has promised it. */
    private var quizQuestions: List<io.pickwick.app.data.QuizQuestion>? = null
    /** The deep check already tried this video's quiz, so don't pay to try again this play. */
    private var quizAttemptedFor: String? = null
    /** Actual playback, for the watched-enough rule; a seek to the end adds nothing. */
    private var playedMs = 0L
    private val quizHint = mutableStateOf<String?>(null)
    /** Phones have no title bar to carry the hint, so it shows alone for a moment. */
    private val quizHintPeek = mutableStateOf(false)
    private val quizSession = mutableStateOf<QuizSession?>(null)

    /**
     * Up next can mix podcast episodes in with videos. Those play here, in
     * this one player, rather than handing off to [PodcastPlayerActivity]:
     * with the screen off Android refuses a background activity launch, so a
     * handoff would strand a listening queue at the first change of kind.
     * While one is current, every screen-time rule stands aside — no start
     * gate, no budget drain, no content-group cap — and it plays on with the
     * screen off whether or not the family listening rate is set.
     */
    private fun isPodcastItem() = currentPageUrl?.let(io.pickwick.app.data.PodcastPaths::isPodcast) == true

    /** Cover art for a podcast item: PlayerView shows it while no video track exists. */
    private val podcastArtwork = mutableStateOf<android.graphics.drawable.Drawable?>(null)

    /**
     * Family screen-off listening rate; null = feature off (default), which
     * keeps the old behavior: locking the phone pauses. Loaded off-main once,
     * phones only.
     */
    private var listenPercent: Int? = null
    /**
     * True while playback is sound-only: the screen went dark, the kid switched
     * apps, or a "Allow listening" window is on ([listenOnlyWindow]). Drives the
     * audio-only stream swap and the listening drain rate.
     */
    private var listenActive = false
    /**
     * True while a window marked "Allow listening" is blocking watching. Unlike
     * the screen-off kind, coming back to the player must NOT restore the
     * picture — bedtime is still on — so this pins listening on until the
     * window ends.
     */
    private var listenOnlyWindow = false
    /** Kid-facing line while a window has playback down to sound only. */
    private val listenOnlyMessage = mutableStateOf<String?>(null)

    /** A paused video keeps its controls up for longer: that's when they get read. */
    private fun pokeControls() {
        val forMs = if (player?.playWhenReady == false) 30_000 else 4_000
        tv.visibleUntil.longValue = System.currentTimeMillis() + forMs
    }

    /**
     * True when the overlay can really be on screen. The block, time-up and error
     * screens replace it, and Back there must leave rather than dismiss nothing.
     */
    private fun tvControlsPossible() =
        quizSession.value == null && playbackState.value != null && timeUpMessage.value == null &&
            blockedGently.value == null && contentBlocked.value == null && errorState.value == null

    private fun tvControlsShown() = tvControlsPossible() && (
        System.currentTimeMillis() < tv.visibleUntil.longValue || tv.scrubTargetMs.value != null)

    private fun tvButtonsNow(): List<TvButton> {
        val pb = playbackState.value
        return tvButtons(
            queueSize = queue.size,
            audioTracks = pb?.audioTracks?.size ?: 0,
            subtitles = pb?.subtitles?.size ?: 0,
            hasQualityPicker = pb?.hasQualityPicker() == true
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        isTv = (getSystemService(UI_MODE_SERVICE) as android.app.UiModeManager)
            .currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

        // Progress, screen time and channel minutes all belong to the kid the
        // launching screen resolved — delivered in the intent, never re-derived
        // here. Fallback (extra absent should be impossible; the activity isn't
        // exported): the mirrored active pick, which MainActivity keeps current.
        val profileSuffix = intent.getStringExtra(EXTRA_PROFILE_SUFFIX) ?: run {
            val config = io.pickwick.app.data.ConfigStore(this).load()
            // Membership-checked: a remembered pick can name a since-deleted kid,
            // and suffixFor would silently mint an orphan namespace for it.
            val active = io.pickwick.app.data.ActiveProfileStore(this).activeId()
                ?.takeIf { config.profile(it) != null }
            io.pickwick.app.data.ProfileNamespace(this).suffixFor(active)
        }
        gateProfileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        channelUsage = io.pickwick.app.data.ChannelUsage(this, profileSuffix)
        currentChannel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
        queue = intent.getStringArrayListExtra(EXTRA_QUEUE)
            ?: listOfNotNull(intent.getStringExtra(EXTRA_VIDEO_URL))
        if (queue.isEmpty()) {
            finish(); return
        }
        val startIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, queue.lastIndex)
        queueChannels = intent.getStringArrayListExtra(EXTRA_QUEUE_CHANNELS).orEmpty()
        queuePercents = intent.getIntArrayExtra(EXTRA_QUEUE_PERCENTS)
        if (intent.getBooleanExtra(EXTRA_FROM_QUEUE, false)) {
            queueStore = io.pickwick.app.data.QueueStore(this, profileSuffix)
        }

        history = WatchHistoryStore(this, profileSuffix)
        sessionGuard = SessionGuard(this, profileSuffix)
        repo = YouTubeRepository()
        downloads = io.pickwick.app.data.DownloadStore(this)
        localLibrary = io.pickwick.app.data.LocalLibrary(this)
        // Per-item when the parallel array is present; the gate below judges
        // the *starting* item's rate (matching single launches — later items
        // are enforced by the 5-second tick, same as any mid-playback change).
        timePercent = (queuePercents?.getOrNull(startIndex)
            ?: intent.getIntExtra(EXTRA_TIME_PERCENT, 100)).coerceIn(0, 400)

        // Screen-time rules: blocked before we even build the player. A queue
        // that starts on a podcast episode isn't gated; the videos after it
        // are held to the rules by the 5-second tick, as any later item is.
        val startsOnPodcast = io.pickwick.app.data.PodcastPaths.isPodcast(queue[startIndex])
        (if (startsOnPodcast) null else sessionGuard.checkStart(timePercent))?.let { reason ->
            // A window marked "Allow listening" refuses the picture, not the
            // story — start sound-only instead of showing the block screen.
            // Only when listening clears *every* rule: an exhausted budget or a
            // break lock still stops the story. TVs are out (no playing with
            // the panel off) and so is an unset family rate, which means the
            // feature doesn't exist for this family. The config read is on the
            // main thread here, but only on this path, and its answer decides
            // what to show next — same read the profile fallback above does.
            val listenThrough = !isTv &&
                sessionGuard.checkStart(timePercent, listening = true) == null &&
                io.pickwick.app.data.ConfigStore(this).load().listenPercent
                    ?.also { listenPercent = it } != null
            if (!listenThrough) {
                showBlockedScreen(reason)
                return
            }
            // Flags now, service once the player exists (see below): the whole
            // startup path from here on reads listenActive to stay audio-only.
            listenActive = true
            listenOnlyWindow = true
            listenOnlyMessage.value = reason
        }

        captionsOn = getSharedPreferences("player", MODE_PRIVATE).getBoolean("captions", false)
        qualityPref.intValue = getSharedPreferences("player", MODE_PRIVATE).getInt("quality", 0)

        if (!isTv && listenPercent == null) {
            // Listen mode is a phone feature; off-main because ConfigStore is a
            // file read + JSON parse. Racing the first power-button press is
            // theoretical (this finishes in ms), and losing the race just means
            // that one lock pauses like the feature was off. Skipped when the
            // gate above already read it.
            lifecycleScope.launch(Dispatchers.IO) {
                listenPercent = io.pickwick.app.data.ConfigStore(this@PlayerActivity)
                    .load().listenPercent
            }
        }

        // Read further ahead than the 50s default: with the chunked data source
        // the network can outrun playback, so minutes of buffer absorb Wi-Fi
        // dips instead of stalling. Back-buffer keeps 30s behind the playhead
        // so the kid's favourite "watch that again" ±10s hops don't refetch.
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                50_000, 300_000,
                androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                androidx.media3.exoplayer.DefaultLoadControl
                    .DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setBackBuffer(30_000, false)
            // Hard byte ceiling, and not optional: the time-based window above
            // is only a request, and media3's default video target is 128 MB.
            // A Chromecast gives us a 256 MB heap that the browse screen's
            // thumbnails have already eaten ~120 MB of, so an unbounded
            // 5-minute window on a high-bitrate stream would OOM. 48 MB is
            // several minutes at the bitrates these streams actually run at.
            .setTargetBufferBytes(48 * 1024 * 1024)
            .build()
        player = ExoPlayer.Builder(this).setLoadControl(loadControl)
            .apply {
                if (!isTv) {
                    // Phone niceties, and listen mode's life support: the wake
                    // mode holds CPU + Wi-Fi while playing with the screen off
                    // (without it, doze starves the stream mid-song). Focus
                    // handling and becoming-noisy make it behave like a music
                    // app around calls and unplugged headphones. TVs keep the
                    // exact pre-listen behavior — nothing here helps a TV.
                    setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
                    setAudioAttributes(
                        androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        /* handleAudioFocus = */ true
                    )
                    setHandleAudioBecomingNoisy(true)
                }
            }
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        flushContentUsage()
                        contentPlayingSince = if (isPlaying) android.os.SystemClock.elapsedRealtime() else null
                        if (isPlaying && contentBlocked.value != null) pause()
                    }
                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        updateEmbeddedTracks(tracks)
                    }

                    override fun onTrackSelectionParametersChanged(parameters: androidx.media3.common.TrackSelectionParameters) {
                        if (embeddedText.isNotEmpty()) {
                            captionsOn = androidx.media3.common.C.TRACK_TYPE_TEXT !in parameters.disabledTrackTypes
                            val enabled = captionsOn
                            lifecycleScope.launch(Dispatchers.IO) {
                                getSharedPreferences("player", MODE_PRIVATE).edit().putBoolean("captions", enabled).apply()
                            }
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        buffering.value = playbackState == Player.STATE_BUFFERING
                        if (playbackState == Player.STATE_ENDED) {
                            // Mark fully watched, then move on (playlist) or stay (single).
                            // The store commits (fsync, deliberate) — off-main.
                            currentPageUrl?.let { url ->
                                val dur = duration
                                lifecycleScope.launch(Dispatchers.IO) {
                                    history.save(url, dur, dur)
                                    // Queue launches self-clear: only a video that
                                    // truly finished leaves the lineup. Written here
                                    // (not by the home screen) because with the
                                    // screen off in listen mode, this is the only
                                    // code still running.
                                    queueStore?.remove(url)
                                }
                            }
                            onVideoEnded()
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        // Never leave a frozen screen: skip ahead (playlist) or say why.
                        onPlaybackFailed(error.message ?: error.errorCodeName)
                    }
                })
            }

        // Launched into an "Allow listening" window: the player exists now, so
        // the notification and the screen-off handover can be armed.
        if (listenOnlyWindow) armListenOnly()

        // Parent's phone can pause/resume via the LAN server ("come to dinner").
        RemotePlayerControl.handler = handler@{ cmd ->
            if (player == null || timeUpMessage.value != null) return@handler false
            runOnUiThread {
                val exo = player ?: return@runOnUiThread
                when (cmd) {
                    "pause" -> exo.pause()
                    "play" -> exo.play()
                }
                // Publish right away so the phone's next stats poll sees the change.
                if (exo.duration > 0) {
                    NowPlaying.update(
                        currentTitle, currentChannel,
                        exo.currentPosition, exo.duration, exo.isPlaying
                    )
                }
                if (isTv) pokeControls()
            }
            true
        }

        // Auto-skip the promo stretches SponsorBlock knows about. The jump is
        // the feature; the only acknowledgement is a faint corner hint after
        // the fact (see SkipHint), so a sudden seek doesn't read as a glitch.
        // Polled at 500ms:
        // at most half a second of a sponsor read plays before the seek, and a
        // position read this light is free next to the 5s stats tick below.
        lifecycleScope.launch {
            while (isActive) {
                delay(500)
                val exo = player ?: continue
                if (isTv) updateUpNext(exo)
                if (!exo.isPlaying) continue
                val pos = exo.currentPosition
                // 300ms tail guard: landing exactly on endMs must not re-match
                // on the next tick while the seek is still settling.
                sponsorSegments.value
                    .firstOrNull { pos >= it.startMs && pos < it.endMs - 300 }
                    ?.let {
                        exo.seekTo(it.endMs)
                        skipHint.value = System.currentTimeMillis()
                    }
            }
        }

        // A parent's grant or rules edit landing mid-video. Worth interrupting
        // for: extra minutes arriving silently look like the countdown warning
        // was wrong, and a rules change here is what stops the film.
        lifecycleScope.launch {
            io.pickwick.app.data.KidNotices.messages.collect {
                notice.value = Notice(it.text)
            }
        }

        // Persist progress and enforce screen-time rules every 5s while playing.
        lifecycleScope.launch {
            while (isActive) {
                delay(5_000)
                saveProgress()
                val exo = player ?: continue
                if (exo.isPlaying) playedMs += 5_000
                // Publish now-playing for the parent's stats screen.
                currentPageUrl?.takeIf(io.pickwick.app.data.SmbPaths::isNetwork)?.let { url ->
                    val config = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                    }
                    val pid = intent.getStringExtra(EXTRA_PROFILE_ID)
                    val id = io.pickwick.app.data.SmbPaths.parse(url).first
                    val catalog = config.networkCatalogFor(id, pid)
                    sessionGuard.saveLimits(config.limitsFor(pid))
                    if (catalog == null) {
                        exo.pause()
                        timeUpMessage.value = "This catalog is no longer available for this profile"
                    } else timePercent = catalog.timePercent
                }
                if (exo.duration > 0) {
                    io.pickwick.app.data.NowPlaying.update(
                        currentTitle, currentChannel,
                        exo.currentPosition, exo.duration, exo.isPlaying
                    )
                }
                // A window can open or close mid-story: bedtime arriving drops
                // the picture instead of stopping the video, and morning gives
                // it back. Checked whether or not playback is running, so a
                // paused story is in the right mode when it resumes.
                // Not under a podcast: it has no picture to take away.
                if (!isPodcastItem()) syncListenOnlyWindow()
                if (currentPageUrl?.let(io.pickwick.app.data.SmbPaths::isNetwork) == true && timeUpMessage.value == null) {
                    sessionGuard.checkStart(timePercent, listenActive)?.let { reason ->
                        exo.pause()
                        timeUpMessage.value = reason
                    }
                }
                if (exo.isPlaying && timeUpMessage.value == null && !isPodcastItem()) {
                    // Stats record real watch time; the budget drains at the
                    // source's multiplier (exact integer ms — 25% of 5s = 1250ms),
                    // further scaled by the family listening rate while the
                    // screen is off.
                    val drain =
                        if (listenActive) listenDrainPercent(timePercent, listenPercent)
                        else timePercent
                    channelUsage.addSeconds(currentChannel, 5)
                    sessionGuard.tick(5_000L * drain / 100, listenActive, drain)?.let { reason ->
                        exo.pause()
                        timeUpMessage.value = reason
                        delay(6_000)
                        finish()
                    }
                    // Soften the cutoff: warn at 5 and 1 wall-clock minutes before
                    // the budget runs out at the current drain rate (on FREE
                    // sources only an approaching bedtime counts down). A parent
                    // grant that lifts the countdown re-arms the warnings.
                    if (timeUpMessage.value == null)
                        sessionGuard.remainingMs(drain, listenActive).also { tv.timeLeftMs.value = it }?.let { left ->
                        val threshold = when {
                            left <= 60_000L -> 1
                            left <= 5 * 60_000L -> 5
                            else -> null
                        }
                        if (threshold == null) warnedMinutes.clear()
                        else if (warnedMinutes.add(threshold)) {
                            notice.value = Notice(
                                if (threshold == 1) "1 minute left! ⏳"
                                else "$threshold minutes left! ⏳"
                            )
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            var refresh = 0
            while (isActive) {
                delay(1000)
                flushContentUsage()?.join()
                val url = currentPageUrl ?: continue
                val pb = currentPlayback ?: continue
                try {
                    val result = kotlinx.coroutines.withContext(io.pickwick.app.data.ContentUsageIo.dispatcher) {
                        val groups = if (refresh++ % 5 == 0) {
                            val config = io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                            sessionGuard.saveLimits(config.limitsFor(gateProfileId))
                            io.pickwick.app.data.matchingContentGroups(this@PlayerActivity, config, url,
                                intent.getStringExtra(EXTRA_SOURCE_URL), pb.uploaderUrl)
                        } else contentGroups
                        groups to sessionGuard.contentRemaining(groups, gateProfileId)
                    }
                    if (currentPageUrl != url || currentPlayback !== pb) continue
                    contentGroups = result.first
                    showContentRemaining(result.second)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    player?.pause()
                    contentBlocked.value = "Could not check content time. Please try again."
                }
            }
        }

        setContent {
            PickwickTheme(PickwickDarkColors) {
                val playback by playbackState
                val error by errorState
                val played by everPlayed
                val timeUp by timeUpMessage
                val blocked by blockedGently
                val checking by deepChecking
                val listenOnly by listenOnlyMessage
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        contentBlocked.value != null -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(contentBlocked.value!!, color = Color.White, style = MaterialTheme.typography.headlineSmall)
                            androidx.compose.material3.Button(onClick = { finish() }) { Text("Choose something else") }
                        }
                        timeUp != null -> Text(
                            timeUp!!,
                            color = Color.White,
                            style = MaterialTheme.typography.headlineMedium
                        )
                        // Deliberately reason-free: the AI's explanation goes to
                        // the parent's phone, not a TV the child is watching.
                        blocked != null -> Text(
                            blocked!!,
                            color = Color.White,
                            style = MaterialTheme.typography.headlineMedium
                        )
                        error != null -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Could not play video: $error", color = Color.White)
                            if (currentPageUrl?.let(io.pickwick.app.data.SmbPaths::isNetwork) == true) {
                                androidx.compose.material3.Button(onClick = { playIndex(indexState.intValue) }) { Text("Retry") }
                            }
                        }
                        // Sound only, by the parent's window: no video view at
                        // all, and the screen is no longer held awake, so this
                        // is what the kid sees for the few seconds before it
                        // goes dark — and again if they wake the phone.
                        listenOnly != null -> Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Text(
                                listenOnly!!,
                                color = Color.White,
                                style = MaterialTheme.typography.headlineSmall
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                playback?.title.orEmpty(),
                                color = Color.White.copy(alpha = 0.7f),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                        // Before the first resolved video there is no frame to
                        // hold, so a bare spinner is honest. The label appears
                        // only while the deep check runs — stream resolution is
                        // fast enough not to need explaining.
                        !played -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            if (checking) {
                                Spacer(Modifier.height(12.dp))
                                Text("Checking this one…", color = Color.White)
                            }
                        }
                        // Composed from the first video onwards and never swapped
                        // out again — resolving the *next* one used to replace this
                        // view with a spinner, which destroys the SurfaceView and
                        // takes the last frame with it. Keeping it mounted holds
                        // that frame under the spinner instead of cutting to black.
                        else -> AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { context ->
                                PlayerView(context).apply {
                                    this.player = this@PlayerActivity.player
                                    // TV: no on-screen controller — the remote drives
                                    // playback directly (OK, ◀ ▶, play/pause keys).
                                    useController = !isTv
                                    if (!isTv) setControllerVisibilityListener(
                                        PlayerView.ControllerVisibilityListener { visibility ->
                                            playerControlsVisible.value = visibility == android.view.View.VISIBLE
                                        }
                                    )
                                    setShowSubtitleButton(true)
                                    // Without this the view drops its shutter (opaque
                                    // black) the moment the player is re-prepared with
                                    // the next video — the other half of the cut to black.
                                    setKeepContentOnPlayerReset(true)
                                }
                            },
                            update = { it.defaultArtwork = podcastArtwork.value }
                        )
                    }
                    // Spinner over the held frame: resolving the next video's
                    // streams, initial buffer, seek, or a mid-video stall.
                    if (contentBlocked.value == null && timeUp == null && error == null && blocked == null &&
                        listenOnly == null && played &&
                        (playback == null || buffering.value)
                    ) {
                        CircularProgressIndicator()
                    }
                    if (isTv && playback != null && timeUp == null && blocked == null &&
                        contentBlocked.value == null && error == null && quizSession.value == null
                    ) {
                        TvControlsOverlay(
                            state = tv,
                            playback = playback!!,
                            channel = currentChannel,
                            queuePosition = (indexState.intValue + 1 to queue.size).takeIf { queue.size > 1 },
                            buttons = tvButtonsNow(),
                            sponsorSegments = sponsorSegments.value,
                            contentCap = contentRemaining.value?.let { (group, left) ->
                                "${group.name}: ${formatClock((left + 999) / 1000)} this session"
                            },
                            quizHint = quizHint.value,
                            panel = trackPanel.value,
                            cursor = trackCursor.intValue,
                            selectedAudio = selectedAudioTrack.intValue,
                            selectedSubtitle = selectedSubtitleTrack.intValue,
                            captionsOn = captionsOn,
                            qualityPref = qualityPref.intValue,
                            onVisibilityChanged = { playerControlsVisible.value = it }
                        ) { player }
                        if (!playerControlsVisible.value) TvUpNextCard(tv.upNext.value)
                        TvFlashOverlay(tv.flash)
                    }
                    if (!isTv && playerControlsVisible.value && timeUp == null && contentBlocked.value == null &&
                        error == null && playback?.hasQualityPicker() == true
                    ) {
                        PhoneQualityButton(playback!!, qualityPref.intValue) { selectQuality(it) }
                    }
                    // Below the TV controls' title bar rather than on top of it.
                    val tvBarUp = isTv && playerControlsVisible.value
                    if (timeUp == null) SkipHint(skipHint, if (tvBarUp) 96.dp else 20.dp)
                    if (timeUp == null) NoticeOverlay(notice, if (tvBarUp) 96.dp else if (contentRemaining.value != null && playerControlsVisible.value) 72.dp else 28.dp)
                    // On a TV this is a chip in the controls' title bar.
                    if (!isTv && playerControlsVisible.value && contentBlocked.value == null && timeUp == null) contentRemaining.value?.let { (group, left) ->
                        Text("${group.name}: ${formatClock((left + 999) / 1000)} this session",
                            color = Color.White, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, end = 12.dp, top = 8.dp)
                                .background(Color(0xCC000000)).padding(8.dp))
                    }
                    // On a TV this is a chip in the controls' title bar.
                    if (!isTv && timeUp == null && contentBlocked.value == null && error == null &&
                        listenOnly == null && (quizHintPeek.value || playerControlsVisible.value)
                    ) quizHint.value?.let { hint ->
                        QuizHintChip(
                            hint,
                            Modifier.align(Alignment.TopCenter).padding(
                                start = 16.dp, end = 16.dp,
                                // Clear of the content-time line and the quality button.
                                top = 52.dp
                            )
                        )
                    }
                    // Last, so it covers everything the finished video left behind.
                    quizSession.value?.let { session ->
                        key(session) {
                            QuizOverlay(
                                session,
                                onAnswered = { correct -> recordQuizAnswer(correct) },
                                onDone = { finishQuiz() }
                            )
                        }
                    }
                }
            }
        }

        playIndex(startIndex)
    }

    private fun advanceQueue() {
        if (indexState.intValue < queue.lastIndex) playIndex(indexState.intValue + 1)
        else finish()
    }

    /**
     * Whether the deep check's call should also write this video's quiz: the
     * channel has quizzes on, this kid isn't opted out, and there's no answer yet
     * for their age. Null otherwise. Reads files, so call off-main.
     */
    private fun quizRequestFor(
        cfg: io.pickwick.app.data.Whitelist,
        videoId: String,
        pb: YouTubeRepository.Playback
    ): io.pickwick.app.data.QuizRequest? {
        val ai = cfg.ai
        if (!ai.enabled || ai.model.isBlank() || pb.live) return null
        if (pb.durationSeconds < io.pickwick.app.data.Quiz.MIN_VIDEO_SECONDS) return null
        if (!quizApplies(cfg, videoId, pb) || sessionGuard.quizTaken(videoId)) return null
        val age = cfg.profile(gateProfileId)?.age ?: ai.childAge
        if (quizStore.get(videoId, age) != null) return null
        return io.pickwick.app.data.QuizRequest(cfg.quizBonus.maxQuestions, age, gateProfileId)
    }

    private fun quizApplies(
        cfg: io.pickwick.app.data.Whitelist,
        videoId: String,
        pb: YouTubeRepository.Playback
    ): Boolean = cfg.quizAllowedFor(gateProfileId) && io.pickwick.app.data.Quiz.enabledFor(
        cfg.sources,
        io.pickwick.app.data.SourceCache(this).load(),
        videoId, currentChannel, pb.uploaderUrl, intent.getStringExtra(EXTRA_SOURCE_URL)
    )

    /**
     * Beside playback: finds this video's quiz and, if the player can honestly
     * promise it, shows the hint. Only a video the deep check skipped ever pays for
     * a call here. Downloads and local files carry no duration, so they get no quiz.
     */
    private fun prepareQuiz(pageUrl: String, pb: YouTubeRepository.Playback) {
        val videoId = io.pickwick.app.data.SponsorBlock.videoIdOf(pageUrl) ?: return
        if (pb.durationSeconds <= 0 || isPodcastItem()) return
        quizJob = lifecycleScope.launch {
            val hint = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val cfg = io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                    .also { familyConfig = it }
                if (!quizApplies(cfg, videoId, pb) || sessionGuard.quizTaken(videoId)) return@withContext null
                if (!io.pickwick.app.data.Quiz.canPromise(
                        pb.durationSeconds, System.currentTimeMillis(), sessionGuard.lastQuizAt()
                    )
                ) return@withContext null
                if (quizAttemptedFor != videoId) quizRequestFor(cfg, videoId, pb)?.let { request ->
                    val note = io.pickwick.app.data.DeepCheck.customNotesByVideoId(cfg.sources)[videoId]
                        ?: io.pickwick.app.data.DeepCheck.notesByChannelName(
                            cfg.sources, io.pickwick.app.data.SourceCache(this@PlayerActivity).load()
                        )[currentChannel]
                    io.pickwick.app.data.DeepCheck.writeQuizOnly(
                        cfg.ai, cfg.profiles, quizStore, videoId, pb.title, currentChannel,
                        pb, note, request, timeoutMs = 60_000
                    )
                }
                val age = cfg.profile(gateProfileId)?.age ?: cfg.ai.childAge
                val questions = quizStore.get(videoId, age)?.questions.orEmpty()
                    .take(cfg.quizBonus.maxQuestions)
                if (questions.isEmpty()) return@withContext null
                quizQuestions = questions
                if (sessionGuard.canEarnQuizBonus(cfg.quizBonus)) {
                    "Watch closely! Quiz after this video for bonus time"
                } else "Watch closely! Quiz after this video"
            } ?: return@launch
            quizHint.value = hint
            if (isTv) pokeControls()
            else {
                quizHintPeek.value = true
                delay(6_000)
                quizHintPeek.value = false
            }
        }
    }

    /**
     * Quiz or next video, decided at the moment a video finishes. Never gets in the
     * way: anything off about the moment just moves on as if no quiz existed.
     */
    private fun onVideoEnded() {
        val questions = quizQuestions
        val exo = player
        val videoId = currentPageUrl?.let(io.pickwick.app.data.SponsorBlock::videoIdOf)
        // Sound-only or backgrounded means nobody is looking at a question.
        if (questions.isNullOrEmpty() || exo == null || videoId == null || listenActive ||
            timeUpMessage.value != null || contentBlocked.value != null ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        ) {
            advanceQueue()
            return
        }
        val durationMs = exo.duration
        val played = playedMs
        lifecycleScope.launch {
            val canEarn = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val show = sessionGuard.quizAllowedNow() && !sessionGuard.quizTaken(videoId) &&
                    io.pickwick.app.data.Quiz.shouldShow(durationMs, played, now, sessionGuard.lastQuizAt())
                if (!show) return@withContext null
                sessionGuard.markQuizShown(now)
                familyConfig?.quizBonus?.let(sessionGuard::canEarnQuizBonus) == true
            }
            if (canEarn == null) advanceQueue()
            else quizSession.value = QuizSession(io.pickwick.app.data.Quiz.shuffled(questions), canEarn)
        }
    }

    /**
     * The first answer uses the video's quiz up: answers are revealed as you go, so
     * skipping out and retaking could otherwise replay them for time. Pays as it
     * goes, so skipping partway keeps what was already earned.
     */
    private suspend fun recordQuizAnswer(correct: Boolean): Int {
        val videoId = currentPageUrl?.let(io.pickwick.app.data.SponsorBlock::videoIdOf)
        val bonus = familyConfig?.quizBonus
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            videoId?.let(sessionGuard::markQuizTaken)
            if (correct && bonus != null) sessionGuard.awardQuizBonus(bonus) else 0
        }
    }

    private fun finishQuiz() {
        quizSession.value = null
        advanceQueue()
    }

    /**
     * A hand-picked video that won't play (gone, no longer embeddable, the live
     * stream ended) is recorded so its tile shows Offline, then the lineup moves
     * on or returns to the grid — never an error screen.
     */
    private fun onPlaybackFailed(message: String) {
        val id = currentPageUrl?.let(io.pickwick.app.data.SponsorBlock::videoIdOf)
        if (id == null) { showPlaybackFailure(message); return }
        lifecycleScope.launch {
            val picked = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val cfg = familyConfig
                    ?: io.pickwick.app.data.ConfigStore(this@PlayerActivity).load().also { familyConfig = it }
                cfg.sources.any { e ->
                    e.kind == io.pickwick.app.data.SourceKind.CUSTOM && e.customVideos.any { it.id == id }
                }
            }
            if (!picked) { showPlaybackFailure(message); return@launch }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                io.pickwick.app.data.VideoStatusCache(this@PlayerActivity).markFailed(id)
            }
            if (indexState.intValue < queue.lastIndex) playIndex(indexState.intValue + 1)
            else {
                android.widget.Toast.makeText(
                    this@PlayerActivity, "That video isn't available right now.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun showPlaybackFailure(message: String) {
        if (currentPageUrl?.let(io.pickwick.app.data.SmbPaths::isNetwork) == true) {
            saveProgress()
            player?.pause()
            errorState.value = "Network playback stopped. Check the connection and try again."
        } else if (indexState.intValue < queue.lastIndex) playIndex(indexState.intValue + 1)
        else errorState.value = message
    }

    /**
     * Resolves streams for queue position [i] and hands them to the player.
     * A downloaded video plays from disk — instant start, and no network
     * needed at all (car trips). Otherwise target height follows connection +
     * device (1080p TV on fast Wi-Fi, down to muxed).
     */
    private fun playIndex(i: Int) {
        flushContentUsage()
        contentPlayingSince = null
        player?.pause()
        contentGroups = emptyList()
        contentRemaining.value = null
        contentBlocked.value = null
        contentWarnings.clear()
        quizJob?.cancel()
        quizQuestions = null
        quizHint.value = null
        quizHintPeek.value = false
        quizSession.value = null
        indexState.intValue = i
        selectedAudioTrack.intValue = 0
        selectedSubtitleTrack.intValue = -1
        trackPanel.value = TvTrackPanel.Hidden
        cancelScrub()
        tv.upNext.value = null
        tv.timeLeftMs.value = null
        resolveJob?.cancel()
        resolveJob = lifecycleScope.launch {
            playbackState.value = null
            currentPlayback = null
            embeddedAudio = emptyList()
            embeddedText = emptyList()
            currentSubtitles = emptyList()
            errorState.value = null
            currentPageUrl = queue[i]
            player?.let { exo ->
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_AUDIO)
                    .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_TEXT)
                    // A live stream's quality pick is a size cap on the HLS
                    // variants (see selectQuality); it must not shrink the next video.
                    .clearVideoSizeConstraints().build()
            }
            // Per-item stats/drain: the 5-second tick reads these fields, so a
            // cross-channel queue charges and credits each video correctly.
            queueChannels.getOrNull(i)?.let { currentChannel = it }
            queuePercents?.getOrNull(i)?.let { timePercent = it.coerceIn(0, 400) }
            sponsorSegments.value = emptyList()
            // Segment lookup rides alongside stream resolution, never on
            // its critical path — a slow or down SponsorBlock server
            // costs nothing but unskipped sponsors. Child of this
            // job, so advancing the queue cancels a stale fetch.
            io.pickwick.app.data.SponsorBlock.videoIdOf(queue[i])?.let { vid ->
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    val choice = sponsorChoice
                        ?: io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                            .let { (if (it.sponsorSkip) it.sponsorCategories else emptySet()) }
                            .also { sponsorChoice = it }
                    if (choice.isEmpty()) return@launch
                    val segments = io.pickwick.app.data.SponsorBlock.segmentsFor(vid, choice)
                    // The blocking fetch outlives cancellation — isActive
                    // keeps a late answer from tagging the *next* video.
                    if (segments.isNotEmpty() && isActive) sponsorSegments.value = segments
                }
            }
            val pb = runCatching {
                val local = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    io.pickwick.app.data.PodcastPaths.parse(queue[i])?.let { (feedId, key) ->
                        val config = io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                        val feed = config.podcastFor(feedId, intent.getStringExtra(EXTRA_PROFILE_ID))
                            ?: error("This podcast is no longer available")
                        val library = io.pickwick.app.data.PodcastLibrary(this@PlayerActivity)
                        // Cached feed first; one refresh covers an episode queued
                        // on another device before this one ever fetched the feed.
                        val episode = library.episode(feedId, key)
                            ?: library.refresh(feed).episodes.firstOrNull { it.key == key }
                            ?: error("This episode is no longer in the podcast")
                        timePercent = 0
                        currentChannel = feed.name
                        podcastArtwork.value = episode.imageUrl?.let { url ->
                            runCatching {
                                coil.Coil.imageLoader(this@PlayerActivity).execute(
                                    coil.request.ImageRequest.Builder(this@PlayerActivity).data(url).build()
                                ).drawable
                            }.getOrNull()
                        }
                        // The audio is the whole item, so it rides as videoUrl:
                        // no separate track to merge or swap in listen mode.
                        return@withContext YouTubeRepository.Playback(episode.title, episode.audioUrl, null)
                    }
                    podcastArtwork.value = null
                    if (io.pickwick.app.data.SmbPaths.isNetwork(queue[i])) {
                        val (id, path) = io.pickwick.app.data.SmbPaths.parse(queue[i])
                        val config = io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                        val pid = intent.getStringExtra(EXTRA_PROFILE_ID)
                        val catalog = config.networkCatalogFor(id, pid)
                            ?: error("This catalog is no longer available for this profile")
                        timePercent = catalog.timePercent
                        currentChannel = catalog.name
                        sessionGuard.saveLimits(config.limitsFor(pid))
                        sessionGuard.checkStart(timePercent, listenActive)?.let { error(it) }
                        val minimum = (config.limitsFor(pid).minVideoMinutes ?: 0) * 60L
                        if (minimum > 0) {
                            val library = io.pickwick.app.data.SmbLibrary(this@PlayerActivity)
                            val item = library.list(catalog, path.substringBeforeLast('/', "")).firstOrNull { it.path == path }
                                ?: error("This video is no longer available")
                            check(library.metadata(catalog, item).duration >= minimum) { "This video is shorter than your allowed minimum" }
                        }
                        return@withContext YouTubeRepository.Playback(path.substringAfterLast('/').substringBeforeLast('.'), queue[i], null, emptyList())
                    }
                    // Sideloaded file (content:// via SAF) or a finished
                    // download — both play from disk with no network.
                    localLibrary.playback(queue[i])
                        ?: downloads.localPlayback(queue[i])
                }
                val resolved = local ?: repo.resolvePlayback(
                    queue[i],
                    qualityPref.intValue.takeIf { it > 0 }
                        ?: io.pickwick.app.data.QualityTargets.playbackMaxHeight
                )
                // First play of a streamed video: the once-per-video deep check
                // (description + tags + transcript), riding the StreamInfo we
                // just paid for. Local files skip it — offline playback can't
                // reach the AI, and downloads were screened before they landed.
                if (local == null && deepCheckBlocks(queue[i], resolved)) null else resolved
            }.getOrElse { e ->
                // A superseded resolve (queue advanced again) must not be
                // mistaken for a broken video and trigger its own advance.
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Mid-playlist failure: skip to the next video instead of dying.
                if (i < queue.lastIndex && !io.pickwick.app.data.SmbPaths.isNetwork(queue[i])) playIndex(i + 1)
                else errorState.value = e.message
                return@launch
            }
            if (pb == null) {
                onDeepBlocked(i)
                return@launch
            }
            currentTitle = pb.title
            try {
                val policy = kotlinx.coroutines.withContext(io.pickwick.app.data.ContentUsageIo.dispatcher) {
                    val config = io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                    sessionGuard.saveLimits(config.limitsFor(gateProfileId))
                    val groups = io.pickwick.app.data.matchingContentGroups(this@PlayerActivity, config, queue[i],
                        intent.getStringExtra(EXTRA_SOURCE_URL), pb.uploaderUrl)
                    groups to sessionGuard.contentRemaining(groups, gateProfileId)
                }
                contentGroups = policy.first
                showContentRemaining(policy.second)
                if (contentBlocked.value != null) return@launch
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                contentBlocked.value = "Could not check content time. Please try again."
                return@launch
            }
            currentPlayback = pb
            ListenService.title = pb.title
            ListenService.channelName = currentChannel
            playbackState.value = pb
            everPlayed.value = true
            attachSources(
                pb,
                audioOnly = listenActive && pb.audioUrl != null,
                resumeMs = null
            )
            // A podcast carried the queue into the background with listening
            // off for this family; the video after it must not play on unseen.
            if (listenActive && listenPercent == null && !isPodcastItem()) player?.pause()
            prepareQuiz(queue[i], pb)
        }
    }

    /**
     * Whether the pre-play deep check refuses this video for the launching kid.
     * One AI call per video per rules version, cached in [screeningStore] like
     * a batch verdict (with the deep flag, so the cheap title pass never
     * overwrites it) — after that, this answers from disk. Incomplete checks
     * follow the parent's setting: allow this attempt without caching a failure,
     * or persist REVIEW and hold playback until the parent decides.
     */
    private suspend fun deepCheckBlocks(
        pageUrl: String,
        pb: YouTubeRepository.Playback
    ): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val id = io.pickwick.app.data.SponsorBlock.videoIdOf(pageUrl)
            ?: return@withContext false
        val cfg = familyConfig
            ?: io.pickwick.app.data.ConfigStore(this@PlayerActivity).load()
                .also { familyConfig = it }
        val ai = cfg.ai
        if (!ai.enabled || ai.model.isBlank()) return@withContext false
        // A parent's explicit allow beats every AI verdict, deep ones included.
        if (id in cfg.allowedIdsFor(gateProfileId)) return@withContext false
        // The parent switched AI checking off for this channel.
        if (currentChannel in io.pickwick.app.data.DeepCheck.aiOffChannelNames(
                cfg.sources, io.pickwick.app.data.SourceCache(this@PlayerActivity).load()
            )
        ) return@withContext false

        val note = io.pickwick.app.data.DeepCheck.customNotesByVideoId(cfg.sources)[id]
            ?: (channelNotes ?: io.pickwick.app.data.DeepCheck.notesByChannelName(
            cfg.sources, io.pickwick.app.data.SourceCache(this@PlayerActivity).load()
        ).also { channelNotes = it })[currentChannel]

        io.pickwick.app.data.DeepCheck.cached(
            screeningStore, id, ai.rulesVersion, AiScreener.noteHash(note)
        )?.let {
            android.util.Log.i(
                "Pickwick",
                "Deep check $id: cached ${it.verdictFor(gateProfileId)} (\"${it.reason}\")"
            )
            return@withContext it.verdictFor(gateProfileId) != AiScreener.Verdict.ALLOW
        }

        // Rides the check's own AI call, so this video still costs one.
        val quiz = quizRequestFor(cfg, id, pb)
        if (quiz != null) quizAttemptedFor = id
        deepChecking.value = true
        val entry = try {
            // Bounded overall: past ~20s the kid is staring at a spinner and an
            // answer that slow follows the parent's incomplete-check setting. A
            // little longer with a quiz, since the model has more to write.
            io.pickwick.app.data.DeepCheck.runAndStore(
                ai, cfg.profiles, screeningStore, id, pb.title, currentChannel,
                pb, timeoutMs = if (quiz != null) 30_000 else 20_000, channelNote = note,
                quiz = quiz, quizStore = quizStore
            )
        } finally {
            deepChecking.value = false
        }
        // Null = allow-on-failure policy. The review policy returns a stored REVIEW.
        entry != null && entry.verdictFor(gateProfileId) != AiScreener.Verdict.ALLOW
    }

    /**
     * Deep check said no. Mid-queue the lineup just moves on, same as a broken
     * video. For the video the kid actually pressed, a gentle reason-free line
     * — the AI's explanation is for the parent's phone, not a TV with a child
     * in front of it — then back to the shelf they came from, where the
     * verdict now hides this video.
     */
    private fun onDeepBlocked(i: Int) {
        if (i < queue.lastIndex) {
            playIndex(i + 1)
            return
        }
        blockedGently.value = "This one isn't available."
        lifecycleScope.launch {
            delay(4_000)
            finish()
        }
    }

    /**
     * Hands the resolved streams to the (single, reused) player. [audioOnly]
     * is the listen-mode swap: just the audio track — the video stream would
     * only be downloaded to feed a decoder nobody is watching. [resumeMs]
     * null means a fresh video (resume from saved history); a value is an
     * in-place stream swap that must not lose the playhead or override the
     * kid's pause.
     */
    private fun attachSources(
        pb: YouTubeRepository.Playback,
        audioOnly: Boolean,
        resumeMs: Long?
    ) {
        val exo = player ?: return
        currentSubtitles = pb.subtitles
        // Android 13+ builds the lock-screen/QS media controls from the
        // session's metadata and ignores the notification adapter's strings,
        // so the title must ride on the MediaItem itself — a bare-URI item
        // leaves the lock screen showing whatever the system scrapes instead.
        val mediaMetadata = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(pb.title)
            .setArtist(currentChannel.ifBlank { null })
            .build()
        val audioUrl = pb.audioTracks.getOrNull(selectedAudioTrack.intValue)?.url ?: pb.audioUrl
        // DefaultDataSource: http for streams, file for offline
        // downloads, content for sideloaded SAF files. Wrapped so
        // googlevideo streams fetch in range-parameter chunks.
        // Measured on a Chromecast, same video: unwrapped, the
        // buffer starved (stalled at 0s ahead, then crept up at
        // ~1.5x playback); chunked, the whole video was resident
        // 19s in. See ChunkedStreamDataSource for why.
        // Cross-protocol redirects on: podcast audio goes through tracking
        // redirects that hop https -> http, which the default refuses.
        val factory = io.pickwick.app.data.SmbDataSource.Factory(this, intent.getStringExtra(EXTRA_PROFILE_ID), io.pickwick.app.data.ChunkedStreamDataSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(this,
                androidx.media3.datasource.DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true))
        ))
        fun progressive(url: String) =
            androidx.media3.exoplayer.source.ProgressiveMediaSource
                .Factory(factory).createMediaSource(
                    MediaItem.Builder().setUri(url)
                        .setMediaMetadata(mediaMetadata).build()
                )
        val wasPlaying = if (resumeMs != null) exo.playWhenReady else true
        if (pb.live) {
            // A live HLS playlist: no range chunking, no audio merge, nothing to seek to.
            exo.setMediaSource(
                androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                    androidx.media3.datasource.DefaultDataSource.Factory(this,
                        androidx.media3.datasource.DefaultHttpDataSource.Factory()
                            .setAllowCrossProtocolRedirects(true))
                ).createMediaSource(
                    MediaItem.Builder().setUri(pb.videoUrl).setMediaMetadata(mediaMetadata).build()
                )
            )
            exo.prepare()
            exo.playWhenReady = true
            if (isTv) {
                tv.liveSince.longValue = android.os.SystemClock.elapsedRealtime()
                refreshTimeLeft()
                pokeControls()
            }
            return
        }
        if (audioOnly && audioUrl != null) {
            exo.setMediaSource(progressive(audioUrl))
        } else {
            // Subtitles ride along as side-loaded tracks on the video item;
            // DefaultMediaSourceFactory parses them during extraction (the
            // modern pipeline — SingleSampleMediaSource is the legacy path
            // that media3 1.4+ refuses at play time). Whether one is shown
            // is the kid's sticky captions choice.
            val subConfigs = pb.subtitles.map { sub ->
                MediaItem.SubtitleConfiguration
                    .Builder(android.net.Uri.parse(sub.url))
                    .setMimeType(sub.mimeType)
                    .setLanguage(sub.languageTag.ifBlank { null })
                    .setLabel(sub.name.ifBlank { null })
                    .build()
            }
            val video = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory)
                .createMediaSource(
                    MediaItem.Builder()
                        .setUri(pb.videoUrl)
                        .setMediaMetadata(mediaMetadata)
                        .setSubtitleConfigurations(subConfigs)
                        .build()
                )
            // HD: separate video+audio merged in the player (NewPipe-style).
            exo.setMediaSource(
                if (audioUrl != null) {
                    androidx.media3.exoplayer.source.MergingMediaSource(
                        video, progressive(audioUrl)
                    )
                } else video
            )
        }
        applyCaptionsPreference()
        exo.prepare()
        if (resumeMs != null) {
            exo.seekTo(resumeMs)
        } else {
            // A resumed video counts what came before, or finishing yesterday's
            // video today could never earn the quiz the hint just promised.
            playedMs = 0
            currentPageUrl?.let { page ->
                history.progress(page)?.takeIf { !it.isFinished }
                    ?.let {
                        exo.seekTo(it.positionMs)
                        playedMs = it.positionMs
                    }
            }
        }
        exo.playWhenReady = wasPlaying
        if (isTv) {
            refreshTimeLeft()
            pokeControls() // brief title and position peek at start
        }
    }

    /**
     * Leaving the player while playing (phones, listening rate set) — power
     * button or switching to another app: keep the sound going instead of
     * pausing. Entered from [onStop] whenever the activity isn't finishing.
     */
    private fun enterListenMode() {
        if (isTv || listenActive) return
        // Unset = feature off: onStop pauses as always — except under a podcast,
        // which is audio-only and outside screen-time rules.
        if (listenPercent == null && !isPodcastItem()) return
        if (timeUpMessage.value != null) return
        val exo = player ?: return
        // Mid-advance (between videos) counts as playing: the resolve finishes
        // in the dark and attachSources starts the next one audio-only.
        if (!exo.isPlaying && resolveJob?.isActive != true) return
        listenActive = true
        // Drop to the bare audio stream where one exists (HD sources): the
        // video track is most of the bandwidth and all of the decode work,
        // and nobody is watching. Muxed and local files just keep playing.
        // NOT mid-advance, though: currentPlayback is still the *previous*
        // video there, and re-attaching it seeked to exo's end-of-old-video
        // position fires an instant ENDED that marks the next queued video
        // watched and drops it. The in-flight resolve honors listenActive on
        // its own when it attaches.
        if (resolveJob?.isActive != true) {
            currentPlayback?.let { pb ->
                if (pb.audioUrl != null) {
                    attachSources(pb, audioOnly = true, resumeMs = exo.currentPosition)
                }
            }
        }
        ListenService.title = currentTitle
        ListenService.channelName = currentChannel
        ListenService.player = exo
        ListenService.start(this)
    }

    /**
     * Follows a "Allow listening" window opening or closing under a story
     * that is already playing. Bedtime arriving must not cut the story off
     * mid-sentence — that is the whole reason the checkbox exists — so the
     * picture goes and the sound stays; when the window ends, the picture is
     * available again.
     */
    private fun syncListenOnlyWindow() {
        if (isTv || listenPercent == null) return
        val blocking = sessionGuard.listenOnlyWindow() != null
        if (blocking == listenOnlyWindow) return
        if (blocking) {
            listenOnlyWindow = true
            // The reason line, phrased by the guard exactly as the kid would
            // otherwise have been stopped with.
            listenOnlyMessage.value = sessionGuard.checkStart(timePercent)
            armListenOnly()
        } else {
            listenOnlyWindow = false
            listenOnlyMessage.value = null
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Only the pin is gone. Backgrounded or screen-off, this is
            // ordinary listen mode and stays exactly as it is; in front of the
            // kid, the picture comes back.
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                exitListenMode()
            }
        }
    }

    /**
     * Sound-only because a window says so: the audio swap and the notification
     * that ordinary listen mode gets from [enterListenMode], plus dropping the
     * keep-awake so the screen goes dark by itself. Nothing here turns the
     * screen off — the system's own timeout does, once we stop holding it on.
     */
    private fun armListenOnly() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        listenActive = true
        val exo = player ?: return
        // Same mid-advance guard as enterListenMode: the in-flight resolve
        // attaches audio-only on its own (it reads listenActive).
        if (resolveJob?.isActive != true) {
            currentPlayback?.let { pb ->
                if (pb.audioUrl != null) {
                    attachSources(pb, audioOnly = true, resumeMs = exo.currentPosition)
                }
            }
        }
        ListenService.title = currentTitle
        ListenService.channelName = currentChannel
        ListenService.player = exo
        ListenService.start(this)
    }

    /** Back in front (unlock, or lock screen never engaged): video + normal rate. */
    private fun exitListenMode() {
        if (!listenActive) return
        // A window still has watching blocked — being back in front of the
        // player doesn't lift bedtime, it just means the kid is looking at the
        // "listening only" card.
        if (listenOnlyWindow) return
        listenActive = false
        ListenService.stop(this)
        val exo = player ?: return
        // Same mid-advance guard as enterListenMode: a stale playback must not
        // be re-attached over an in-flight resolve.
        if (resolveJob?.isActive != true) {
            currentPlayback?.let { pb ->
                if (pb.audioUrl != null) {
                    attachSources(pb, audioOnly = false, resumeMs = exo.currentPosition)
                }
            }
        }
    }

    /** Friendly full-screen block (bedtime / session limits) instead of the player. */
    private fun showBlockedScreen(reason: String) {
        setContent {
            PickwickTheme(PickwickDarkColors) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        reason,
                        color = Color.White,
                        style = MaterialTheme.typography.headlineMedium
                    )
                }
                LaunchedEffect(Unit) {
                    delay(5_000)
                    finish()
                }
            }
        }
    }

    /**
     * The first screen-time chip, without waiting for the 5-second tick. Not under
     * a podcast: every screen-time rule stands aside for those.
     */
    private fun refreshTimeLeft() {
        tv.timeLeftMs.value = if (isPodcastItem()) null else sessionGuard.remainingMs(timePercent)
    }

    private fun updateUpNext(exo: ExoPlayer) {
        val i = indexState.intValue
        val pb = playbackState.value
        val seconds = upNextSeconds(
            hasNext = i < queue.lastIndex && i != upNextDismissedAt && pb != null && !pb.live,
            playing = exo.playWhenReady && tv.scrubTargetMs.value == null,
            remainingMs = if (exo.duration > 0) exo.duration - exo.currentPosition else 0
        )
        tv.upNext.value = seconds?.let {
            val url = queue[i + 1]
            val known = PlayerQueueInfo.byUrl[url]
            TvUpNext(
                seconds = it,
                title = known?.title
                    ?: url.takeIf(io.pickwick.app.data.SmbPaths::isNetwork)
                        ?.let { u -> io.pickwick.app.data.SmbPaths.parse(u).second.substringAfterLast('/').substringBeforeLast('.') }
                    ?: "Next video",
                thumbnailUrl = known?.thumbnailUrl
                    ?: io.pickwick.app.data.SponsorBlock.videoIdOf(url)?.let { id -> "https://i.ytimg.com/vi/$id/mqdefault.jpg" }
            )
        }
    }

    private fun scrub(direction: Int, event: android.view.KeyEvent?) {
        val exo = player ?: return
        val duration = exo.duration
        tv.zone.value = TvZone.Timeline
        // Nothing to seek in a live stream; the press still wakes the controls.
        if (duration <= 0 || playbackState.value?.live == true) return
        // Every key event pushes back the commit, even one the rate limit drops.
        scrubCommit?.cancel()
        scrubCommit = lifecycleScope.launch {
            delay(900)
            commitScrub()
        }
        val step = scrubAccelerator.next(
            android.os.SystemClock.uptimeMillis(), (event?.repeatCount ?: 0) > 0, duration
        ) ?: return
        val from = tv.scrubTargetMs.value ?: exo.currentPosition
        tv.scrubTargetMs.value = scrubTarget(from, direction, step, duration)
    }

    /** One seek at the end of a scrub: seeking on every press rebuffers on every press. */
    private fun commitScrub() {
        scrubCommit?.cancel()
        val target = tv.scrubTargetMs.value ?: return
        tv.scrubTargetMs.value = null
        player?.seekTo(target)
        pokeControls()
    }

    private fun cancelScrub() {
        scrubCommit?.cancel()
        tv.scrubTargetMs.value = null
    }

    private fun togglePlayPause(exo: ExoPlayer) {
        // playWhenReady, not isPlaying: mid-buffer isPlaying is false, and a press
        // meant as "pause" would otherwise do nothing the kid can see.
        if (exo.playWhenReady) exo.pause() else exo.play()
        tv.flash.value = TvFlash(if (exo.playWhenReady) TvGlyph.Play else TvGlyph.Pause)
    }

    private fun playNext() {
        if (indexState.intValue >= queue.lastIndex) return
        saveProgress()
        tv.flash.value = TvFlash(TvGlyph.Next)
        playIndex(indexState.intValue + 1)
    }

    private fun playPrevious(exo: ExoPlayer) {
        tv.flash.value = TvFlash(TvGlyph.Previous)
        if (previousGoesBack(indexState.intValue, exo.currentPosition)) {
            saveProgress()
            playIndex(indexState.intValue - 1)
        } else exo.seekTo(0)
    }

    private fun openTrackPanel(panel: TvTrackPanel) {
        trackCursor.intValue = when (panel) {
            TvTrackPanel.Audio -> selectedAudioTrack.intValue
            TvTrackPanel.Subtitles -> if (captionsOn) selectedSubtitleTrack.intValue + 1 else 0
            // Row 0 is Auto, then the offered heights tallest-first.
            TvTrackPanel.Quality -> playbackState.value?.videoOptions.orEmpty()
                .indexOfFirst { it.height == qualityPref.intValue }
                .let { if (qualityPref.intValue == 0 || it < 0) 0 else it + 1 }
            TvTrackPanel.Hidden -> 0
        }
        trackPanel.value = panel
    }

    private fun activateFocusedButton(exo: ExoPlayer) {
        when (tv.focused.value) {
            TvButton.Previous -> playPrevious(exo)
            TvButton.PlayPause -> togglePlayPause(exo)
            TvButton.Next -> playNext()
            TvButton.Audio -> openTrackPanel(TvTrackPanel.Audio)
            TvButton.Subtitles -> openTrackPanel(TvTrackPanel.Subtitles)
            TvButton.Quality -> openTrackPanel(TvTrackPanel.Quality)
        }
    }

    /**
     * The TV remote. Controls hidden: ◀ ▶ scrub, OK pauses, ▲ ▼ wake them. Up:
     * the timeline and button row are two zones, ▼ into the buttons and ▲ back,
     * and Back steps out one level at a time before it leaves the video.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (!isTv) return super.onKeyDown(keyCode, event)
        // The quiz holds real focus; what it leaves over (Back) goes to its BackHandler.
        if (quizSession.value != null) return super.onKeyDown(keyCode, event)
        val exo = player ?: return super.onKeyDown(keyCode, event)
        if (trackPanel.value != TvTrackPanel.Hidden && handleTrackPanelKey(keyCode)) {
            pokeControls()
            return true
        }
        val shown = tvControlsShown()
        val inButtons = shown && tv.zone.value == TvZone.Buttons
        // With the controls out of the way, OK and Back answer the up-next card.
        if (!shown && tv.upNext.value != null) when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> {
                playNext()
                return true
            }
            android.view.KeyEvent.KEYCODE_BACK -> {
                upNextDismissedAt = indexState.intValue
                tv.upNext.value = null
                return true
            }
        }
        val handled = when (keyCode) {
            android.view.KeyEvent.KEYCODE_BACK -> when {
                tv.scrubTargetMs.value != null -> { cancelScrub(); true }
                shown -> {
                    tv.visibleUntil.longValue = 0
                    tv.zone.value = TvZone.Timeline
                    // Already out of sight: no poke below may bring it back.
                    return true
                }
                else -> false
            }
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> {
                when {
                    tv.scrubTargetMs.value != null -> commitScrub()
                    inButtons -> activateFocusedButton(exo)
                    else -> togglePlayPause(exo)
                }
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(exo); true }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> {
                exo.play()
                tv.flash.value = TvFlash(TvGlyph.Play)
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                exo.pause()
                tv.flash.value = TvFlash(TvGlyph.Pause)
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { playNext(); true }
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { playPrevious(exo); true }
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (inButtons) tv.focused.value = tvButtonsNow().moved(tv.focused.value, 1)
                else scrub(1, event)
                true
            }
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (inButtons) tv.focused.value = tvButtonsNow().moved(tv.focused.value, -1)
                else scrub(-1, event)
                true
            }
            android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { scrub(1, event); true }
            android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { scrub(-1, event); true }
            android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                when {
                    !shown -> tv.zone.value = TvZone.Timeline
                    inButtons -> tv.zone.value = TvZone.Timeline
                    else -> {
                        tv.visibleUntil.longValue = 0
                        return true
                    }
                }
                true
            }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!inButtons) {
                    if (tv.scrubTargetMs.value != null) commitScrub()
                    tv.zone.value = TvZone.Buttons
                    tv.focused.value = TvButton.PlayPause
                }
                true
            }
            android.view.KeyEvent.KEYCODE_CAPTIONS -> {
                tv.zone.value = TvZone.Buttons
                tv.focused.value = TvButton.Subtitles
                openTrackPanel(TvTrackPanel.Subtitles)
                true
            }
            else -> false
        }
        if (handled) {
            pokeControls()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleTrackPanelKey(keyCode: Int): Boolean {
        val pb = playbackState.value ?: return false
        return when (trackPanel.value) {
            TvTrackPanel.Hidden -> false
            TvTrackPanel.Audio -> handleOptionKey(
                keyCode, pb.audioTracks.size.coerceAtLeast(1)
            ) {
                val chosen = if (pb.audioTracks.isEmpty()) 0
                    else trackCursor.intValue.coerceIn(0, pb.audioTracks.lastIndex)
                if (pb.audioTracks.isNotEmpty() && chosen != selectedAudioTrack.intValue) {
                    selectedAudioTrack.intValue = chosen
                    val embedded = embeddedAudio.getOrNull(chosen)
                    if (embedded != null) {
                        player?.let { exo ->
                            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                .setOverrideForType(embedded.override).build()
                        }
                    } else attachSources(pb, audioOnly = false, resumeMs = player?.currentPosition)
                }
                notice.value = Notice(
                    "Audio: " + (pb.audioTracks.getOrNull(chosen)?.name ?: "Original")
                )
            }
            TvTrackPanel.Quality -> handleOptionKey(
                keyCode, (1 + pb.videoOptions.size).coerceAtLeast(1)
            ) {
                if (pb.videoOptions.isNotEmpty()) {
                    val chosen = trackCursor.intValue.coerceIn(0, pb.videoOptions.size)
                    selectQuality(if (chosen == 0) 0 else pb.videoOptions[chosen - 1].height)
                }
            }
            TvTrackPanel.Subtitles -> handleOptionKey(
                keyCode, pb.subtitles.size + 1
            ) {
                val chosen = trackCursor.intValue - 1
                selectedSubtitleTrack.intValue = chosen
                captionsOn = chosen >= 0
                getSharedPreferences("player", MODE_PRIVATE)
                    .edit().putBoolean("captions", captionsOn).apply()
                applyCaptionsPreference()
                notice.value = Notice(
                    if (chosen < 0) "Subtitles off"
                    else "Subtitles: ${pb.subtitles[chosen].label}"
                )
            }
        }
    }

    /** Up and down choose, OK picks, and anything that leaves goes back to the buttons. */
    private fun handleOptionKey(
        keyCode: Int,
        optionCount: Int,
        select: () -> Unit
    ): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_UP -> {
            trackCursor.intValue = (trackCursor.intValue - 1).coerceAtLeast(0); true
        }
        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
            trackCursor.intValue = (trackCursor.intValue + 1).coerceAtMost(optionCount - 1); true
        }
        android.view.KeyEvent.KEYCODE_DPAD_CENTER,
        android.view.KeyEvent.KEYCODE_ENTER -> {
            select()
            trackPanel.value = TvTrackPanel.Hidden
            tv.zone.value = TvZone.Buttons
            true
        }
        android.view.KeyEvent.KEYCODE_DPAD_LEFT,
        android.view.KeyEvent.KEYCODE_BACK -> {
            trackPanel.value = TvTrackPanel.Hidden
            tv.zone.value = TvZone.Buttons
            true
        }
        // Swallowed: it mustn't fall through and scrub behind the open panel.
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> true
        else -> false
    }

    /**
     * Applies the sticky captions choice to the player: text track enabled or
     * not, preferring the device language, then whatever this video offers.
     */
    private fun applyCaptionsPreference() {
        val exo = player ?: return
        val builder = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, !captionsOn)
        if (currentPageUrl?.let(io.pickwick.app.data.SmbPaths::isNetwork) == true || currentPlayback?.live == true) {
            builder.clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_TEXT)
            if (captionsOn) embeddedText.getOrNull(selectedSubtitleTrack.intValue)?.let {
                builder.setOverrideForType(it.override)
            }
        }
        if (captionsOn) {
            val selected = currentSubtitles.getOrNull(selectedSubtitleTrack.intValue)
            val languages =
                (listOfNotNull(selected?.languageTag) +
                    java.util.Locale.getDefault().language +
                    currentSubtitles.map { it.languageTag })
                    .filter { it.isNotBlank() }.distinct()
            builder.setPreferredTextLanguages(*languages.toTypedArray())
        }
        exo.trackSelectionParameters = builder.build()
    }

    private fun updateEmbeddedTracks(tracks: androidx.media3.common.Tracks) {
        val exo = player ?: return
        val pb = currentPlayback ?: return
        if (exo.currentMediaItem?.localConfiguration?.uri.toString() != pb.videoUrl) return
        if (pb.live) {
            updateLiveTracks(tracks, pb)
            return
        }
        if (!io.pickwick.app.data.SmbPaths.isNetwork(pb.videoUrl) || pb.videoUrl != currentPageUrl) return
        embeddedAudio = embeddedTracks(tracks, androidx.media3.common.C.TRACK_TYPE_AUDIO)
        embeddedText = embeddedTracks(tracks, androidx.media3.common.C.TRACK_TYPE_TEXT)
        selectedAudioTrack.intValue = embeddedAudio.indexOfFirst { it.selected }.coerceAtLeast(0)
        selectedSubtitleTrack.intValue = embeddedText.indexOfFirst { it.selected }
        captionsOn = androidx.media3.common.C.TRACK_TYPE_TEXT !in exo.trackSelectionParameters.disabledTrackTypes
        currentSubtitles = embeddedText.map {
            YouTubeRepository.Subtitle("", it.mimeType, it.language, it.name, false)
        }
        // UI descriptors only: embedded tracks stay in the original media source.
        playbackState.value = pb.copy(
            audioTracks = embeddedAudio.map { YouTubeRepository.AudioTrack("", it.language, it.name, false) },
            subtitles = currentSubtitles
        )
    }

    /**
     * A live stream arrives as one HLS master playlist, so its heights and any
     * caption tracks are only known once ExoPlayer has read it — the extractor
     * gives us neither. The variants become the quality picker (every option
     * points at the same playlist; selectQuality caps the size instead of
     * swapping URLs) and in-stream captions become the subtitle list.
     */
    private fun updateLiveTracks(tracks: androidx.media3.common.Tracks, pb: YouTubeRepository.Playback) {
        val exo = player ?: return
        val video = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
        val heights = video.flatMap { g ->
            (0 until g.length).filter { g.isTrackSupported(it) }.map { g.getTrackFormat(it).height }
        }.filter { it > 0 }.distinct().sortedDescending()
        val playing = video.firstNotNullOfOrNull { g ->
            (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).height }
        }?.takeIf { it > 0 } ?: pb.videoHeight
        embeddedText = embeddedTracks(tracks, androidx.media3.common.C.TRACK_TYPE_TEXT)
        selectedSubtitleTrack.intValue = embeddedText.indexOfFirst { it.selected }
        currentSubtitles = embeddedText.map {
            YouTubeRepository.Subtitle("", it.mimeType, it.language, it.name, false)
        }
        val next = pb.copy(
            // A single variant leaves nothing to choose; the picker shows just its height.
            videoOptions = if (heights.size > 1) heights.map { YouTubeRepository.VideoOption(it, pb.videoUrl) } else emptyList(),
            videoHeight = playing,
            subtitles = currentSubtitles
        )
        if (next == pb) return
        currentPlayback = next
        playbackState.value = next
        // The kid's sticky choice, applied once the variants are known.
        if (pb.videoOptions.isEmpty() && next.videoOptions.isNotEmpty()) applyLiveQualityCap(exo)
    }

    private fun applyLiveQualityCap(exo: ExoPlayer) {
        val cap = qualityPref.intValue.takeIf { it > 0 } ?: io.pickwick.app.data.QualityTargets.playbackMaxHeight
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().apply {
            if (cap != null) setMaxVideoSize(Int.MAX_VALUE, cap) else clearVideoSizeConstraints()
        }.build()
    }

    /**
     * Switches the playing video to [pref] (0 = Auto, else a height) and
     * remembers it. No re-resolve: every height was offered in the original
     * StreamInfo, so only the video source swaps and playback resumes in place.
     */
    private fun selectQuality(pref: Int) {
        val pb = currentPlayback ?: return
        qualityPref.intValue = pref
        getSharedPreferences("player", MODE_PRIVATE).edit().putInt("quality", pref).apply()
        val cap = pref.takeIf { it > 0 } ?: io.pickwick.app.data.QualityTargets.playbackMaxHeight
        // Options are tallest-first, so the first one under the cap is the best fit.
        val pick = (if (cap != null) pb.videoOptions.firstOrNull { it.height <= cap } else null)
            ?: pb.videoOptions.lastOrNull()
        val label = pick?.height ?: pb.videoHeight
        notice.value = Notice(if (pref == 0) "Quality: Auto (${label}p)" else "Quality: ${label}p")
        if (pb.live) {
            // One playlist, many variants: cap the size and let HLS switch in place.
            player?.let(::applyLiveQualityCap)
            return
        }
        if (pick == null || pick.url == pb.videoUrl) return
        val next = pb.copy(videoUrl = pick.url, videoHeight = pick.height)
        currentPlayback = next
        playbackState.value = next
        attachSources(next, audioOnly = false, resumeMs = player?.currentPosition)
    }

    private fun toggleCaptions() {
        if (currentSubtitles.isEmpty()) {
            notice.value = Notice("No subtitles for this video")
            return
        }
        captionsOn = !captionsOn
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putBoolean("captions", captionsOn).apply()
        applyCaptionsPreference()
        notice.value = Notice(if (captionsOn) "Subtitles on 💬" else "Subtitles off")
    }

    /**
     * Position is read here (ExoPlayer is main-thread only) but written on IO:
     * history.save uses commit() on purpose (crash-safety), and its fsync would
     * otherwise stall the UI thread mid-playback on every 5s tick.
     */
    private fun saveProgress() {
        val exo = player ?: return
        val url = currentPageUrl ?: return
        val pos = exo.currentPosition
        val dur = exo.duration
        if (dur <= 0) return
        lifecycleScope.launch(Dispatchers.IO) { history.save(url, pos, dur) }
    }

    override fun onResume() {
        super.onResume()
        // The single exit from listen mode: "resumed" is the one state that
        // means the kid is actually looking at the player again, on every
        // unlock path (keyguard, swipe, no lock at all).
        exitListenMode()
    }

    override fun onStop() {
        super.onStop()
        // Screen off and switching to another app are the same "listening,
        // not watching" state (family listening rate set): keep the sound
        // going either way. Only actually leaving the player — back/close,
        // which finishes the activity — stops playback.
        // The foreground-service start from onStop rides the "leaving a
        // user-visible state" exemption; if an OEM's timing disagrees, losing
        // the race must mean "this leave pauses", not a crash.
        if (!isFinishing) runCatching { enterListenMode() }
        // Inline, not dispatched: lifecycleScope dies with the activity, and the
        // exit position is the one write that must not be dropped. Nothing is
        // animating by now, so the blocking commit is harmless.
        val exo = player
        val url = currentPageUrl
        if (exo != null && url != null && exo.duration > 0) {
            history.save(url, exo.currentPosition, exo.duration)
        }
        // Watching counts as presence — the who's-watching screen must not
        // re-ask right after a long video just because home sat idle.
        io.pickwick.app.data.ActiveProfileStore(this).touch()
        // Listen mode is the whole point of not pausing here; leaving with
        // the feature off, the player paused, or the activity finishing
        // still pauses as always.
        if (!listenActive) player?.pause()
    }

    override fun onDestroy() {
        flushContentUsage()
        contentPlayingSince = null
        super.onDestroy()
        resolveJob = null
        RemotePlayerControl.handler = null
        io.pickwick.app.data.NowPlaying.clear()
        ListenService.stop(this)
        if (ListenService.player === player) ListenService.player = null
        player?.release()
        player = null
    }

    private fun flushContentUsage(): kotlinx.coroutines.Job? {
        val since = contentPlayingSince ?: return null
        val now = android.os.SystemClock.elapsedRealtime()
        contentPlayingSince = now
        val delta = (now - since).coerceAtLeast(0)
        val groups = contentGroups
        val guard = sessionGuard
        return io.pickwick.app.data.ContentUsageIo.scope.launch {
            try { guard.recordContent(groups, delta) }
            catch (e: Exception) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    player?.pause()
                    contentBlocked.value = "Could not save content time. Please try again."
                }
            }
        }
    }

    private fun showContentRemaining(remaining: Pair<io.pickwick.app.data.ContentGroup, Long>?) {
        contentRemaining.value = remaining
        if (remaining == null) return
        val (group, left) = remaining
        if (left <= 0) {
            player?.pause()
            contentBlocked.value = "You've used your ${group.name} time for this session. You can choose something else."
        } else if (left <= 60_000 && contentWarnings.add(group.id)) {
            notice.value = Notice("1 minute of ${group.name} left this session")
        }
    }
}

/** A transient kid-facing message; `at` gives repeats a fresh identity. */
private data class Notice(val text: String, val at: Long = System.currentTimeMillis())

/** Top-center pill that shows a notice for a few seconds, then fades away. */
@Composable
private fun BoxScope.NoticeOverlay(state: MutableState<Notice?>, topPadding: androidx.compose.ui.unit.Dp = 28.dp) {
    val n = state.value ?: return
    Text(
        n.text,
        color = Color.White,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = topPadding)
            .background(Color(0xCC000000), shape = RoundedCornerShape(24.dp))
            .padding(horizontal = 20.dp, vertical = 10.dp)
    )
    LaunchedEffect(n) {
        delay(4_000)
        if (state.value == n) state.value = null
    }
}

/**
 * Small, translucent top-right hint after a sponsor skip. Generic wording on
 * purpose: the segments carry no category, and "ahead" is true for intros and
 * outros too. Smaller and shorter-lived than [NoticeOverlay] — it confirms a
 * jump, it shouldn't ask for attention.
 */
@Composable
private fun BoxScope.SkipHint(state: MutableState<Long?>, topPadding: androidx.compose.ui.unit.Dp = 20.dp) {
    val at = state.value
    androidx.compose.animation.AnimatedVisibility(
        visible = at != null,
        modifier = Modifier.align(Alignment.TopEnd).padding(top = topPadding, end = 24.dp),
        enter = androidx.compose.animation.fadeIn(),
        exit = androidx.compose.animation.fadeOut()
    ) {
        Text(
            "Skipped ahead",
            color = Color.White.copy(alpha = 0.8f),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier
                .background(Color(0x66000000), shape = RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
    LaunchedEffect(at) {
        if (at == null) return@LaunchedEffect
        delay(2_000)
        if (state.value == at) state.value = null
    }
}

/** Phone: a small "720p" pill in the controller's top-right corner that opens the quality list. */
@Composable
private fun BoxScope.PhoneQualityButton(
    playback: YouTubeRepository.Playback,
    pref: Int,
    onPick: (Int) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 12.dp)) {
        Text(
            "${playback.videoHeight}p",
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .background(Color(0xCC000000), RoundedCornerShape(16.dp))
                .clickable { open = true }
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (playback.videoOptions.isEmpty()) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("${playback.videoHeight}p") },
                    leadingIcon = { Icon(Icons.Filled.Check, contentDescription = null) },
                    onClick = { open = false }
                )
            } else {
                val rows = listOf(0 to "Auto") + playback.videoOptions.map { it.height to "${it.height}p" }
                rows.forEach { (value, label) ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(label + if (value == 0) "  ·  ${playback.videoHeight}p" else "") },
                        leadingIcon = {
                            if (pref == value) Icon(Icons.Filled.Check, contentDescription = null)
                        },
                        onClick = { open = false; onPick(value) }
                    )
                }
            }
        }
    }
}
