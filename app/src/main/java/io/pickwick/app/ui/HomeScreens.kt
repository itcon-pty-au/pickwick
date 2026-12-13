package io.pickwick.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import io.pickwick.app.data.*

internal val ChannelGridMinWidth = 160.dp

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun KeepWatchingRow(
    items: List<VideoItem>,
    onPlay: (VideoItem) -> Unit,
    onDismiss: (VideoItem) -> Unit
) {
    androidx.compose.foundation.lazy.LazyRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        // Room for the focus glow so it isn't clipped by the row bounds.
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        // Held ◀/▶ paces itself so leftward steps (nothing pre-composed behind
        // the pivot) stop sticking mid-scroll.
        modifier = Modifier.dpadHeldScrollThrottle(keys = DPAD_HORIZONTAL)
    ) {
        items(items.size, key = { items[it].video.url }) { index ->
            val item = items[index]
            var focused by remember { mutableStateOf(false) }
            Card(
                shape = androidx.compose.ui.graphics.RectangleShape,
                colors = tvTileColors(focused),
                modifier = Modifier
                    .onTileFocus { focused = it }
                    // Touch long-press and remote hold-OK both dismiss the tile.
                    .dpadLongPress { onDismiss(item) }
                    .combinedClickable(
                        onClick = { onPlay(item) },
                        onLongClick = { onDismiss(item) }
                    )
                    .tvFocusLift(focused)
                    .width(150.dp)
            ) {
                Column {
                    Box {
                        AsyncImage(
                            model = item.video.thumbnailUrl,
                            contentDescription = item.video.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                        )
                        item.progress?.let { fraction -> WatchedProgressBar(fraction) }
                    }
                    Box(Modifier.padding(8.dp)) {
                        MarqueeTitle(item.video.title, focused,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/**
 * Streams on air now. They leave their channels for this, on every device.
 * Holding one goes straight to Report: a live tile has nothing else to offer
 * (no saving, no download, no progress), and before this the row had no menu
 * at all, so a stream a parent didn't want had no way into the review queue.
 */
@Composable
private fun LiveRow(
    videos: List<VideoItem>,
    onPlay: (VideoItem) -> Unit,
    onReport: ((VideoItem) -> Unit)?
) {
    // Asked twice on purpose, as in the grid: a report hides the stream until a parent rules on it.
    var reportFor by remember { mutableStateOf<VideoItem?>(null) }
    reportFor?.let { item ->
        AlertDialog(
            onDismissRequest = { reportFor = null },
            shape = androidx.compose.ui.graphics.RectangleShape,
            title = { Text("Report this video?") },
            text = {
                Text(
                    "It will be hidden until a grown-up decides whether it's okay.",
                    modifier = Modifier.ignoreSelectUntilRelease()
                )
            },
            confirmButton = {
                TextButton(onClick = { onReport?.invoke(item); reportFor = null }) { Text("Report") }
            },
            dismissButton = {
                TextButton(onClick = { reportFor = null }) { Text("Cancel") }
            }
        )
    }
    androidx.compose.foundation.lazy.LazyRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        modifier = Modifier.dpadHeldScrollThrottle(keys = DPAD_HORIZONTAL)
    ) {
        items(videos.size, key = { videos[it].video.url }) { i ->
            Box(Modifier.width(240.dp)) {
                VideoTile(
                    videos[i], null, onPlay,
                    onOpenMenu = if (onReport != null && videos[i].video.videoId?.length == 11) {
                        { reportFor = it }
                    } else null,
                    downloadPending = emptySet(), downloaded = emptySet(),
                    showDownloadStatus = false
                )
            }
        }
    }
}

@Composable
internal fun ChannelGrid(
    channels: List<Source>,
    newBadges: Set<String> = emptySet(),
    keepWatching: List<VideoItem> = emptyList(),
    liveVideos: List<VideoItem> = emptyList(),
    onReportLive: ((VideoItem) -> Unit)? = null,
    onPlay: (VideoItem) -> Unit = {},
    onDismissKeepWatching: (VideoItem) -> Unit = {},
    onOpen: (Source) -> Unit,
    onSurprise: () -> Unit,
    onOpenWatchlist: () -> Unit,
    hasNetworkCatalogs: Boolean = false,
    onOpenNetworkCatalogs: () -> Unit = {},
    podcasts: List<PodcastFeed> = emptyList(),
    podcastCovers: Map<String, String?> = emptyMap(),
    onOpenPodcast: (PodcastFeed) -> Unit = {},
    hasWatchLater: Boolean = false,
    onOpenWatchLater: () -> Unit = {},
    hasQueue: Boolean = false,
    onOpenQueue: () -> Unit = {},
    hasDownloads: Boolean = false,
    onOpenDownloads: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    activeProfile: io.pickwick.app.data.Profile? = null,
    onSwitchProfile: (() -> Unit)? = null,
    onSearch: (String) -> Unit = {}
) {
    if (channels.isEmpty() && !hasNetworkCatalogs && podcasts.isEmpty() && liveVideos.isEmpty()) {
        EmptyHome(onOpenSettings)
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = ChannelGridMinWidth),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        // Room for the focus glow on edge tiles.
        contentPadding = PaddingValues(8.dp)
    ) {
        // Branding + settings scroll away like everything else — content is king.
        item(key = "app-header", span = { GridItemSpan(maxLineSpan) }) {
            HomeHeader(onOpenSettings, activeProfile, onSwitchProfile, onSearch)
        }
        // Keep-watching scrolls away with the rest — not sticky.
        if (keepWatching.isNotEmpty()) {
            item(key = "kw-title", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Keep watching",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                )
            }
            item(key = "kw-row", span = { GridItemSpan(maxLineSpan) }) {
                KeepWatchingRow(keepWatching, onPlay = onPlay, onDismiss = onDismissKeepWatching)
            }
        }
        if (liveVideos.isNotEmpty()) {
            item(key = "live-title", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Live",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                    )
                )
            }
            item(key = "live-row", span = { GridItemSpan(maxLineSpan) }) {
                LiveRow(liveVideos, onPlay, onReportLive)
            }
        }
        // First tile: Surprise — same size and shape as a channel tile.
        item(key = "surprise-tile") {
            SurpriseTile(onClick = onSurprise)
        }
        // The lined-up videos, only while there are any — an empty queue tile
        // would just be a dead end for the kid.
        if (hasQueue) {
            item(key = "queue-tile") {
                QueueTile(onClick = onOpenQueue)
            }
        }
        // Second tile: the kid's hearted videos.
        item(key = "watchlist-tile") {
            WatchlistTile(onClick = onOpenWatchlist)
        }
        if (hasNetworkCatalogs) {
            item(key = "network-catalogs-tile") {
                NetworkCatalogsTile(onClick = onOpenNetworkCatalogs)
            }
        }
        // Watch later earns its tile only once something is in it — an empty
        // shelf is a dead end for the kid, same reasoning as the queue tile.
        if (hasWatchLater) {
            item(key = "watch-later-tile") {
                WatchLaterTile(onClick = onOpenWatchLater)
            }
        }
        // The offline shelf appears once the first download lands.
        if (hasDownloads) {
            item(key = "downloads-tile") {
                SpecialTile(
                    emoji = "⬇️",
                    label = "Downloads",
                    circleColor = DownloadsTileTeal,
                    onClick = onOpenDownloads
                )
            }
        }
        items(channels, key = { it.id }) { channel ->
            ChannelTile(channel, isNew = channel.id in newBadges, onOpen = onOpen)
        }
        items(podcasts, key = { "podcast-" + it.id }) { feed ->
            PodcastTile(feed, podcastCovers[feed.id], onClick = { onOpenPodcast(feed) })
        }
    }
}

@Composable
private fun ChannelTile(
    channel: Source,
    isNew: Boolean,
    onOpen: (Source) -> Unit,
    modifier: Modifier = Modifier
) {
    ArtworkTile(
        title = channel.name + if (channel.kind == SourceKind.PLAYLIST) "  ·  playlist" else "",
        thumbnail = channel.avatarUrl,
        timePercent = channel.timeMultiplierPercent,
        isNew = isNew,
        source = SourceBadge.YOUTUBE,
        modifier = modifier,
        onClick = { onOpen(channel) }
    )
}

@Composable
internal fun ArtworkTile(
    title: String,
    thumbnail: String?,
    timePercent: Int = 100,
    isNew: Boolean = false,
    modifier: Modifier = Modifier,
    fallback: String? = null,
    source: SourceBadge? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Card(
        shape = androidx.compose.ui.graphics.RectangleShape,
        colors = tvTileColors(focused),
        modifier = modifier
            .onTileFocus { focused = it }
            .clickable { onClick() }
            .tvFocusLift(focused)
    ) {
        Column {
            // Full-bleed cover, video-tile style (1:1 — avatars are square).
            Box {
                if (thumbnail == null && fallback != null) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(DownloadsTileTeal), contentAlignment = Alignment.Center) {
                        Text(fallback, fontSize = androidx.compose.ui.unit.TextUnit(56f, androidx.compose.ui.unit.TextUnitType.Sp))
                    }
                } else AsyncImage(
                    model = thumbnail,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f)
                )
                if (isNew) {
                    Text(
                        "NEW",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(Color(0xFF4DB6AC))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Row(
                    Modifier.align(Alignment.TopStart).padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    source?.let { SourceBadgeIcon(it) }
                    // The screen-time "price tag" — shown only when it differs from
                    // normal, so kids can pick cheap/free channels knowingly.
                    timeMultiplierColor(timePercent)?.let { color ->
                        Text(
                            timeMultiplierLabel(timePercent),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier
                                .background(color)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Box(Modifier.padding(8.dp)) {
                MarqueeTitle(
                    text = title,
                    focused = focused
                )
            }
        }
    }
}

/**
 * First-run screen: without it a fresh install is a dead end — the settings
 * entry lives in the home header, which only renders once channels exist.
 * The button auto-focuses so a TV remote can open settings with one press.
 */
@Composable
private fun EmptyHome(onOpenSettings: () -> Unit) {
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        modifier = Modifier.fillMaxSize()
    ) {
        Text(
            "No channels yet",
            style = MaterialTheme.typography.headlineSmall
        )
        Text("Add channels in parent settings to fill this screen.")
        Button(
            onClick = onOpenSettings,
            modifier = Modifier
                .focusRequester(focus)
        ) {
            Text("Parent settings")
        }
    }
}

@Composable
private fun HomeHeader(
    onOpenSettings: () -> Unit,
    activeProfile: io.pickwick.app.data.Profile? = null,
    onSwitchProfile: (() -> Unit)? = null,
    onSearch: (String) -> Unit = {}
) {
    // Collapsed by default: the field costs a full row of home space, so it
    // appears only when the search icon is tapped. State lives here so both
    // home layouts share the behavior.
    var searchOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            // Mini logo mark: dark teal square, white play triangle — the
            // launcher tile at header scale.
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
                    .background(Color(0xFF00695C))
            ) {
                // Drawn, not the "▶" glyph: font side bearings and line-height
                // padding left that mark visibly off-centre in the tile. These
                // fractions are ic_launcher.xml's triangle scaled to the tile,
                // so the centroid — not the bounding box — lands on the centre,
                // which is what the eye reads as centred.
                Canvas(Modifier.size(30.dp)) {
                    val w = size.width
                    val h = size.height
                    val play = androidx.compose.ui.graphics.Path().apply {
                        moveTo(w * 0.38f, h * 0.28f)
                        lineTo(w * 0.76f, h * 0.50f)
                        lineTo(w * 0.38f, h * 0.72f)
                        close()
                    }
                    drawPath(play, Color.White)
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                "Pickwick",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                    letterSpacing = androidx.compose.ui.unit.TextUnit(0.5f, androidx.compose.ui.unit.TextUnitType.Sp)
                )
            )
        }
        // Whose home this is — always visible so a wrong pick gets noticed.
        // On shared devices it's also the way back to the who's-watching screen.
        activeProfile?.let { profile ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .let { m ->
                        if (onSwitchProfile != null) {
                            m.tvFocusHighlight()
                                .clipOnPhone(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                                .clickable { onSwitchProfile() }
                        } else m
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                ProfileAvatar(profile, size = 32)
                Spacer(Modifier.width(6.dp))
                Text(profile.name, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(6.dp))
        }
        IconButton(
            modifier = Modifier.size(48.dp),
            onClick = { searchOpen = !searchOpen }
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = if (searchOpen) "Close search" else "Search",
                modifier = Modifier.size(28.dp)
            )
        }
        IconButton(
            modifier = Modifier.size(48.dp),
            onClick = onOpenSettings
        ) {
            val updatePending by UpdateEvents.pending.collectAsState()
            Box {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = "Settings",
                    modifier = Modifier.size(32.dp)
                )
                // Quiet "a newer build exists" nudge for the parent; settings
                // itself stays behind the PIN, so kids tapping it learn nothing.
                if (updatePending != null) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(8.dp)
                            .background(UpdateDot, androidx.compose.foundation.shape.CircleShape)
                    )
                }
            }
        }
    }
    if (searchOpen) SearchField(onSearch)
    }
}

/**
 * The ten-foot home: a vertical stack of horizontal rows — Keep watching,
 * parent-made rows, Channels (most-watched first), Explore — with the focused tile pinned near
 * the left edge of its row. The row structure plus the pivot scroll specs is
 * what gives streaming apps their steady, predictable D-pad motion. Phones and
 * tablets get it too when a parent picks rows, minus the D-pad handling.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun HomeRows(
    channels: List<Source>,
    homeRows: List<io.pickwick.app.data.HomeRow> = emptyList(),
    newBadges: Set<String>,
    keepWatching: List<VideoItem>,
    onPlay: (VideoItem) -> Unit,
    onDismissKeepWatching: (VideoItem) -> Unit,
    onOpen: (Source) -> Unit,
    onSurprise: () -> Unit,
    onOpenWatchlist: () -> Unit,
    hasNetworkCatalogs: Boolean = false,
    onOpenNetworkCatalogs: () -> Unit = {},
    podcasts: List<PodcastFeed> = emptyList(),
    podcastCovers: Map<String, String?> = emptyMap(),
    onOpenPodcast: (PodcastFeed) -> Unit = {},
    liveVideos: List<VideoItem> = emptyList(),
    onReportLive: ((VideoItem) -> Unit)? = null,
    onPlayLive: (VideoItem) -> Unit = {},
    hasWatchLater: Boolean = false,
    onOpenWatchLater: () -> Unit = {},
    hasQueue: Boolean = false,
    onOpenQueue: () -> Unit = {},
    hasDownloads: Boolean = false,
    onOpenDownloads: () -> Unit = {},
    onOpenSettings: () -> Unit,
    activeProfile: io.pickwick.app.data.Profile? = null,
    onSwitchProfile: (() -> Unit)? = null,
    onSearch: (String) -> Unit = {}
) {
    if (channels.isEmpty() && !hasNetworkCatalogs && podcasts.isEmpty() && liveVideos.isEmpty()) {
        EmptyHome(onOpenSettings)
        return
    }
    val firstTileFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    // Remote only: on a touch screen nothing needs focus, and landing it on the
    // first row would scroll the header away.
    val grabFocus = isTvDevice()
    LaunchedEffect(Unit) { if (grabFocus) runCatching { firstTileFocus.requestFocus() } }
    val layout = remember(channels, homeRows) { io.pickwick.app.data.arrangeHome(channels, homeRows) }

    androidx.compose.foundation.lazy.LazyColumn(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        item(key = "header") {
            HomeHeader(onOpenSettings, activeProfile, onSwitchProfile, onSearch)
        }

        if (keepWatching.isNotEmpty()) {
            item(key = "kw") {
                Column {
                    TvRowTitle("Keep watching")
                    CompositionLocalProvider(
                        androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides homeRowPivot()
                    ) {
                        KeepWatchingRow(keepWatching, onPlay = onPlay, onDismiss = onDismissKeepWatching)
                    }
                }
            }
        }

        layout.rows.forEachIndexed { index, (row, rowChannels) ->
            item(key = "home-row-" + row.id) {
                TvChannelRow(row.name, rowChannels, newBadges, onOpen, firstTileFocus.takeIf { index == 0 })
            }
        }

        if (layout.rest.isNotEmpty()) item(key = "channels") {
            TvChannelRow(
                if (layout.rows.isEmpty()) "Channels" else "More channels",
                layout.rest, newBadges, onOpen, firstTileFocus.takeIf { layout.rows.isEmpty() }
            )
        }

        if (podcasts.isNotEmpty()) item(key = "podcasts") {
            Column {
                TvRowTitle("Podcasts")
                CompositionLocalProvider(
                    androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides homeRowPivot()
                ) {
                    androidx.compose.foundation.lazy.LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.dpadHeldScrollThrottle(keys = DPAD_HORIZONTAL)
                    ) {
                        items(podcasts.size, key = { podcasts[it].id }) { i ->
                            PodcastTile(
                                podcasts[i], podcastCovers[podcasts[i].id],
                                modifier = (if (i == 0 && channels.isEmpty()) Modifier.focusRequester(firstTileFocus)
                                    else Modifier).width(150.dp),
                                onClick = { onOpenPodcast(podcasts[i]) }
                            )
                        }
                    }
                }
            }
        }

        if (liveVideos.isNotEmpty()) item(key = "live") {
            Column {
                TvRowTitle("Live")
                CompositionLocalProvider(
                    androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides homeRowPivot()
                ) {
                    LiveRow(liveVideos, onPlayLive, onReportLive)
                }
            }
        }

        item(key = "explore") {
            Column {
                TvRowTitle("Explore")
                CompositionLocalProvider(
                    androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides homeRowPivot()
                ) {
                    androidx.compose.foundation.lazy.LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        // Lined-up videos lead the row while any exist.
                        if (hasQueue) {
                            item(key = "queue") {
                                QueueTile(Modifier.width(150.dp), onOpenQueue)
                            }
                        }
                        item(key = "surprise") {
                            SurpriseTile(
                                (if (channels.isEmpty() && podcasts.isEmpty()) Modifier.focusRequester(firstTileFocus) else Modifier).width(150.dp),
                                onSurprise
                            )
                        }
                        item(key = "watchlist") {
                            WatchlistTile(Modifier.width(150.dp), onOpenWatchlist)
                        }
                        if (hasNetworkCatalogs) {
                            item(key = "network-catalogs") {
                                NetworkCatalogsTile(Modifier.width(150.dp), onOpenNetworkCatalogs)
                            }
                        }
                        if (hasWatchLater) {
                            item(key = "watch-later") {
                                WatchLaterTile(Modifier.width(150.dp), onOpenWatchLater)
                            }
                        }
                        if (hasDownloads) {
                            item(key = "downloads") {
                                SpecialTile(
                                    emoji = "⬇️",
                                    label = "Downloads",
                                    circleColor = DownloadsTileTeal,
                                    modifier = Modifier.width(150.dp),
                                    onClick = onOpenDownloads
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The D-pad's pinned tile, on TV; a keyboard on a tablet keeps the normal scroll. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun homeRowPivot() =
    if (isTvDevice()) TvRowPivot
    else androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current

// One spelling per special tile: the phone grid and the TV row draw the same
// ones, and a repaint of one layout must not drift from the other.
@Composable
private fun SurpriseTile(modifier: Modifier = Modifier, onClick: () -> Unit) =
    SpecialTile("🎲", "Surprise me!", SurpriseTileCyan, modifier = modifier, onClick = onClick)

@Composable
private fun QueueTile(modifier: Modifier = Modifier, onClick: () -> Unit) =
    SpecialTile("📚", "Up next", QueueTilePurple, modifier = modifier, onClick = onClick)

@Composable
private fun WatchlistTile(modifier: Modifier = Modifier, onClick: () -> Unit) =
    SpecialTile("❤️", "Favorites", WatchlistTileTeal, modifier = modifier, onClick = onClick)

@Composable
private fun NetworkCatalogsTile(modifier: Modifier = Modifier, onClick: () -> Unit) =
    SpecialTile("📁", "Network shares", DownloadsTileTeal, modifier = modifier, source = SourceBadge.FOLDER, onClick = onClick)

@Composable
private fun WatchLaterTile(modifier: Modifier = Modifier, onClick: () -> Unit) =
    SpecialTile("🕒", "Watch later", WatchLaterTileTeal, modifier = modifier, onClick = onClick)

@Composable
internal fun PodcastTile(feed: PodcastFeed, cover: String?, modifier: Modifier = Modifier, onClick: () -> Unit) =
    ArtworkTile(title = feed.name, thumbnail = cover, fallback = "🎙️", source = SourceBadge.PODCAST,
        modifier = modifier, onClick = onClick)

/**
 * The channels and podcasts whose names match a search, as the same tiles the
 * home screen uses, so a kid recognises them and the NEW and screen-time badges
 * carry over.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun SearchHitsRow(
    channels: List<Source>,
    podcasts: List<PodcastFeed>,
    podcastCovers: Map<String, String?>,
    newBadges: Set<String>,
    isTv: Boolean,
    firstFocus: androidx.compose.ui.focus.FocusRequester,
    onOpenChannel: (Source) -> Unit,
    onOpenPodcast: (PodcastFeed) -> Unit
) {
    CompositionLocalProvider(
        androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides
            if (isTv) TvRowPivot
            else androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    ) {
        androidx.compose.foundation.lazy.LazyRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            // Room for the focus lift, which the row would otherwise clip.
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            modifier = Modifier
                // Out over the grid's own 8dp padding: that cancels the padding
                // above, so the first card lines up with the videos below.
                .layout { measurable, constraints ->
                    val bleed = 8.dp.roundToPx()
                    val width = constraints.maxWidth + bleed * 2
                    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                    layout(constraints.maxWidth, placeable.height) { placeable.place(-bleed, 0) }
                }
                .dpadHeldScrollThrottle(keys = DPAD_HORIZONTAL)
        ) {
            items(channels.size, key = { "channel-" + channels[it].id }) { i ->
                ChannelTile(
                    channels[i],
                    isNew = channels[i].id in newBadges,
                    onOpen = onOpenChannel,
                    modifier = (if (i == 0) Modifier.focusRequester(firstFocus)
                        else Modifier).width(150.dp)
                )
            }
            items(podcasts.size, key = { "podcast-" + podcasts[it].id }) { i ->
                PodcastTile(
                    podcasts[i], podcastCovers[podcasts[i].id],
                    modifier = (if (i == 0 && channels.isEmpty()) Modifier.focusRequester(firstFocus)
                        else Modifier).width(150.dp),
                    onClick = { onOpenPodcast(podcasts[i]) }
                )
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TvChannelRow(
    title: String,
    channels: List<Source>,
    newBadges: Set<String>,
    onOpen: (Source) -> Unit,
    /** Given to the row that holds the home's first tile. */
    firstTileFocus: androidx.compose.ui.focus.FocusRequester?
) {
    Column {
        TvRowTitle(title)
        CompositionLocalProvider(
            androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides homeRowPivot()
        ) {
            androidx.compose.foundation.lazy.LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                modifier = Modifier.dpadHeldScrollThrottle(keys = DPAD_HORIZONTAL)
            ) {
                items(channels.size, key = { channels[it].id }) { i ->
                    ChannelTile(
                        channels[i],
                        isNew = channels[i].id in newBadges,
                        onOpen = onOpen,
                        modifier = (if (i == 0 && firstTileFocus != null) Modifier.focusRequester(firstTileFocus)
                            else Modifier).width(150.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TvRowTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
        ),
        modifier = Modifier.padding(start = 8.dp, top = 12.dp)
    )
}
