package io.pickwick.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.pickwick.app.data.*

/**
 * TV D-pad scrolling: the default bring-into-view spec scrolls only when the
 * focused item reaches the container's edge, so the grid sits still and then
 * lurches a whole row at once. This pivot spec instead keeps the focused item
 * anchored ~30% from the leading edge and animates every step — steady, smooth
 * motion (the same approach as Compose's TV libraries).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal class TvPivotBringIntoView(
    /** Where the focused item's leading edge settles, as a fraction of the container. */
    private val pivot: Float
) : androidx.compose.foundation.gestures.BringIntoViewSpec {

    // Spring, not tween: holding the D-pad interrupts the animation on every
    // step, and a tween restarts from zero velocity each time (a pulsing,
    // stop-start feel). A no-bounce spring carries its velocity into the new
    // target, so held-key scrolling glides at a steady rate — the Netflix feel.
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> =
        androidx.compose.animation.core.spring(
            dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
            stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow
        )

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val target = pivot * containerSize
        val leadingEdge = if (size <= containerSize && containerSize - target < size) {
            containerSize - size // near the end: don't overscroll past the content
        } else target
        return offset - leadingEdge
    }
}

/** Vertical browsing: the focused row settles a quarter down the screen. */
internal val TvColumnPivot = TvPivotBringIntoView(0.25f)

/**
 * Inside a row: the focused tile stays pinned left-of-center. Not tighter than
 * this: with the pivot hugging the left edge there are no composed tiles to the
 * left of focus, so a held LEFT press must compose each tile inside the ~50ms
 * key-repeat window — which the TV can't do, making left-hold stutter while
 * right-hold (90% of the row pre-composed) glides. 25% keeps a runway on both sides.
 */
internal val TvRowPivot = TvPivotBringIntoView(0.25f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickwickScreen(
    vm: MainViewModel,
    onOpenSettings: () -> Unit,
    /** Who this home screen belongs to; null before profiles exist. */
    activeProfile: io.pickwick.app.data.Profile? = null,
    /** Non-null on shared devices with 2+ kids: header avatar re-opens the picker. */
    onSwitchProfile: (() -> Unit)? = null,
    /** Starts the Up next queue from this position in the visible lineup. */
    onPlayQueue: (Int) -> Unit = {},
    onPlay: (VideoItem) -> Unit
) {
    val state by vm.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var networkOpen by remember(activeProfile?.id) { mutableStateOf(false) }
    if (networkOpen) {
        NetworkLibraryScreen(activeProfile?.id, vm) { networkOpen = false }
        return
    }
    var podcastOpen by remember(activeProfile?.id) { mutableStateOf<String?>(null) }
    podcastOpen?.let { feedId ->
        PodcastScreen(feedId, activeProfile?.id, vm) { podcastOpen = null }
        return
    }
    val isTv = remember {
        (context.getSystemService(android.content.Context.UI_MODE_SERVICE) as android.app.UiModeManager)
            .currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    }

    // The Watched shelf is the app's only second level: back there means back
    // to the channel it belongs to, not all the way out to home.
    BackHandler(enabled = state.screen != Screen.Home) {
        if (state.screen is Screen.WatchedVideos) vm.backToChannel() else vm.goHome()
    }

    // Coming back from the player: re-read progress so bars/filters update.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    vm.refreshProgress()
                    // Fresh progress after watching — share it with paired devices.
                    vm.syncWatchState()
                    // The player's pre-play deep check may have blocked the very
                    // video the kid just pressed — it must not still be on the
                    // shelf they land back on.
                    vm.reapplyScreening()
                }
                // App returned to foreground: pick up any whitelist edits.
                Lifecycle.Event.ON_START -> vm.refreshIfIdle()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        CompositionLocalProvider(
            androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides
                if (isTv) TvColumnPivot
                else androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current,
            // No touch on TV → the overscroll stretch shader is pure render cost
            // at every list edge. Off.
            androidx.compose.foundation.LocalOverscrollConfiguration provides
                if (isTv) null
                else androidx.compose.foundation.LocalOverscrollConfiguration.current
        ) {
        Box(Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Something went wrong — tell a parent!\n\n${state.error}")
                }
                state.screen is Screen.Home -> {
                    // TV gets the ten-foot layout: horizontal rows under a pinned
                    // focus, like every streaming app's browse screen. No touch, so
                    // no pull-to-refresh either (auto + poll refresh cover it).
                    // Phones and tablets show the same rows if a parent chose them.
                    val homeRows: @Composable () -> Unit = {
                        HomeRows(
                            channels = state.channels,
                            homeRows = state.homeRows,
                            newBadges = state.newBadges,
                            keepWatching = state.keepWatching,
                            onPlay = onPlay,
                            onDismissKeepWatching = vm::dismissKeepWatching,
                            onOpen = vm::openChannel,
                            onSurprise = vm::surpriseMe,
                            onOpenWatchlist = vm::openWatchlist,
                            hasNetworkCatalogs = state.hasNetworkCatalogs,
                            onOpenNetworkCatalogs = { networkOpen = true },
                            podcasts = state.podcasts,
                            podcastCovers = state.podcastCovers,
                            onOpenPodcast = { podcastOpen = it.id },
                            liveVideos = state.liveVideos,
                            onReportLive = vm::reportVideo,
                            onPlayLive = onPlay,
                            hasWatchLater = state.watchLater.isNotEmpty(),
                            onOpenWatchLater = vm::openWatchLater,
                            hasQueue = state.queued.isNotEmpty(),
                            onOpenQueue = vm::openQueue,
                            // Downloads are phone-only: the TV stays on home Wi-Fi.
                            hasDownloads = !isTv && state.downloaded.isNotEmpty(),
                            onOpenDownloads = vm::openDownloads,
                            onOpenSettings = onOpenSettings,
                            activeProfile = activeProfile,
                            onSwitchProfile = onSwitchProfile,
                            onSearch = vm::search
                        )
                    }
                    if (isTv) {
                        homeRows()
                    } else {
                        PullToRefreshBox(
                            isRefreshing = state.refreshing,
                            onRefresh = { vm.refresh(userInitiated = true) },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            if (state.phoneHomeRows) homeRows() else ChannelGrid(
                                state.channels,
                                newBadges = state.newBadges,
                                keepWatching = state.keepWatching,
                                liveVideos = state.liveVideos,
                            onReportLive = vm::reportVideo,
                                onPlay = onPlay,
                                onDismissKeepWatching = vm::dismissKeepWatching,
                                onOpen = vm::openChannel,
                                onSurprise = vm::surpriseMe,
                                onOpenWatchlist = vm::openWatchlist,
                                hasNetworkCatalogs = state.hasNetworkCatalogs,
                                onOpenNetworkCatalogs = { networkOpen = true },
                                podcasts = state.podcasts,
                                podcastCovers = state.podcastCovers,
                                onOpenPodcast = { podcastOpen = it.id },
                                hasWatchLater = state.watchLater.isNotEmpty(),
                                onOpenWatchLater = vm::openWatchLater,
                                hasQueue = state.queued.isNotEmpty(),
                                onOpenQueue = vm::openQueue,
                                hasDownloads = state.downloaded.isNotEmpty(),
                                onOpenDownloads = vm::openDownloads,
                                onOpenSettings = onOpenSettings,
                                activeProfile = activeProfile,
                                onSwitchProfile = onSwitchProfile,
                                onSearch = vm::search
                            )
                        }
                    }
                }
                else -> Column(Modifier.fillMaxSize()) {
                    val title = when (val s = state.screen) {
                        is Screen.ChannelVideos -> s.source.name
                        is Screen.WatchedVideos -> "✔ Watched · ${s.source.name}"
                        is Screen.Surprise -> "🎲 Surprise!"
                        is Screen.Watchlist -> "❤️ Favorites"
                        is Screen.WatchLater -> "🕒 Watch later"
                        is Screen.Downloads -> "⬇️ Downloads"
                        is Screen.Queue -> "📚 Up next"
                        is Screen.SearchResults -> "🔍 “${s.query}”"
                        else -> ""
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        val screen = state.screen
                        if (screen is Screen.ChannelVideos &&
                            screen.source.kind == SourceKind.PLAYLIST &&
                            state.videos.isNotEmpty()
                        ) {
                            FilterChip(
                                selected = false,
                                onClick = {
                                    // Resume mid-video if one is in progress, else the next
                                    // unwatched — never a finished one (they're visible now).
                                    val next = state.videos.firstOrNull {
                                        it.progress != null && it.progress < 0.98f
                                    }
                                        ?: state.videos.firstOrNull { it.progress == null }
                                        ?: state.videos.first()
                                    onPlay(next)
                                },
                                label = { Text("▶ Continue") },
                            )
                        }
                        if (screen is Screen.Queue && state.videos.isNotEmpty()) {
                            FilterChip(
                                selected = false,
                                onClick = { onPlayQueue(0) },
                                label = { Text("▶ Play") },
                            )
                        }
                    }
                    // Search hits from the crawled index are screened live, in
                    // windows — an honest bar (we know the window's size), with
                    // results appended below as verdicts land.
                    val sp = state.searchScreening
                    if (state.screen is Screen.SearchResults && sp != null) {
                        LinearProgressIndicator(
                            progress = {
                                if (sp.total == 0) 0f else sp.done.toFloat() / sp.total
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                        )
                        Text(
                            "Showing ${state.videos.size} · " +
                                "${sp.total - sp.done} awaiting screening…" +
                                if (sp.beyondWindow > 0) " (${sp.beyondWindow} more matches)" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    // One search, both answers: the channels and podcasts whose
                    // names match sit above the matching videos. Same lists the
                    // home shelves draw from, so a kid's scope and the parent's
                    // blocks already apply.
                    val searchHitsFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                    val searchHits: (@Composable () -> Unit)? = (state.screen as? Screen.SearchResults)?.let { s ->
                        val words = remember(s.query) {
                            s.query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
                        }
                        fun matches(name: String) = name.lowercase().let { n -> words.all { it in n } }
                        val channelHits = remember(words, state.channels) {
                            state.channels.filter { matches(it.name) }
                        }
                        val podcastHits = remember(words, state.podcasts) {
                            state.podcasts.filter { matches(it.name) }
                        }
                        // Out here rather than in the row: the row is a grid item,
                        // disposed once scrolled away, and would re-grab focus
                        // every time it came back.
                        if (channelHits.isNotEmpty() || podcastHits.isNotEmpty()) {
                            if (isTv) LaunchedEffect(s.query) {
                                runCatching { searchHitsFocus.requestFocus() }
                            }
                            val row: @Composable () -> Unit = {
                                SearchHitsRow(
                                    channels = channelHits,
                                    podcasts = podcastHits,
                                    podcastCovers = state.podcastCovers,
                                    newBadges = state.newBadges,
                                    isTv = isTv,
                                    firstFocus = searchHitsFocus,
                                    onOpenChannel = vm::openChannel,
                                    onOpenPodcast = { podcastOpen = it.id }
                                )
                            }
                            row
                        } else null
                    }
                    if (state.screen is Screen.Queue) {
                        QueueList(
                            state.videos,
                            onPlayFrom = onPlayQueue,
                            onMove = vm::moveQueue,
                            onRemove = vm::removeFromQueue,
                            grabFocus = isTv
                        )
                    } else {
                    VideoGrid(
                        state.videos,
                        onPlay = onPlay,
                        // An all-held source must say so — a silently empty grid
                        // reads as broken to the kid and the parent alike.
                        emptyText = when {
                            // Mid-screening emptiness isn't "held" — results are coming.
                            sp != null -> "Checking these videos for you…"
                            state.held > 0 ->
                                "${state.held} video(s) here are waiting for a parent's OK.\n" +
                                    "A parent can allow them from the app on their phone\n" +
                                    "(the kid device's page, under \"AI screening\")."
                            state.screen is Screen.WatchedVideos ->
                                "Nothing watched here yet."
                            else -> "Nothing here yet."
                        },
                        loadingMore = state.loadingMore,
                        watchlisted = state.watchlisted,
                        onToggleWatchlist = vm::toggleWatchlist,
                        watchLater = state.watchLater,
                        onToggleWatchLater = vm::toggleWatchLater,
                        downloadPending = state.downloadPending,
                        downloaded = state.downloaded,
                        // Downloads are phone-only: the TV stays on home Wi-Fi.
                        onToggleDownload = if (isTv) null else vm::toggleDownload,
                        queued = state.queued,
                        onToggleQueue = vm::toggleQueue,
                        onToggleWatched = vm::toggleWatched,
                        onReport = vm::reportVideo,
                        // Name matches lead the page, so they get first focus.
                        grabFocus = isTv && searchHits == null,
                        header = searchHits,
                        onNearEnd = when (state.screen) {
                            is Screen.ChannelVideos -> vm::loadMoreUploads
                            // Scrolling deep extends the screening window — the
                            // AI bill follows what's actually being looked at.
                            is Screen.SearchResults -> vm::screenMoreSearch
                            else -> null
                        },
                        // Only on the channel itself, and only once there is
                        // something behind it — an empty shelf is a dead end.
                        extraTileAt = state.watchedTileAt
                            ?.takeIf {
                                state.screen is Screen.ChannelVideos &&
                                    state.channelWatched.isNotEmpty()
                            },
                        extraTile = if (state.screen is Screen.ChannelVideos &&
                            state.channelWatched.isNotEmpty() && state.watchedTileAt != null
                        ) {
                            { focus ->
                                WatchedShelfTile(
                                    count = state.channelWatched.size,
                                    focusRequester = focus,
                                    onOpen = vm::openChannelWatched
                                )
                            }
                        } else null,
                        scrollTo = state.scrollTo,
                        onScrolled = vm::scrollHandled
                    )
                    }
                }
            }
        }
        // Transient top-center pill, same look as the player's notices — today
        // it says a save-offline request was refused by the check.
        state.notice?.let { n ->
            Text(
                n,
                color = androidx.compose.ui.graphics.Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 28.dp)
                    .background(
                        androidx.compose.ui.graphics.Color(0xCC000000),
                        shape = RoundedCornerShape(24.dp)
                    )
                    .padding(horizontal = 20.dp, vertical = 10.dp)
            )
        }
        }
        }
    }
}
