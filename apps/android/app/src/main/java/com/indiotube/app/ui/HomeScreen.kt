package com.indiotube.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indiotube.app.Container
import com.indiotube.app.data.ContinueWatchingItem
import com.indiotube.app.data.HomeConnection
import com.indiotube.app.data.HomeFeed
import com.indiotube.app.data.HomeSnapshot
import com.indiotube.app.data.SearchEntry
import com.indiotube.app.data.SearchFilter
import com.indiotube.app.data.VideoItem
import com.indiotube.app.data.continueWatching
import com.indiotube.app.data.homeConnection
import com.indiotube.app.data.recommendableVideos
import com.indiotube.app.data.shouldRefreshFeed
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(container: Container, ui: UiRefs) {
    val scope = rememberCoroutineScope()
    // Phones get one column; a tablet gets two or three 16:9 cards across.
    val layout = rememberWindowLayout()
    val columns = layout.feedColumns
    val listState = rememberLazyGridState()
    val account by container.accounts.active.collectAsState()
    val hiddenIds by container.library.notInterestedIds.collectAsState()
    val blockedChannels by container.library.blockedChannelIds.collectAsState()
    val history by container.library.history.collectAsState()
    val online by container.net.online.collectAsState()

    // Paint the last successful Home render immediately on app start / tab
    // return instead of showing a skeleton while the first request is in
    // flight. The cached copy is account-scoped so switching accounts cannot
    // flash another account's recommendations.
    val accountId = account?.id
    val cachedHome = remember(accountId) {
        container.homeSnapshot?.takeIf { it.accountId == accountId }
    }
    var feed by remember(accountId) { mutableStateOf<HomeFeed?>(cachedHome?.feed) }
    var selectedChip by remember(accountId) { mutableIntStateOf(0) }
    var localChip by remember(accountId) { mutableIntStateOf(0) }
    var loading by remember(accountId) { mutableStateOf(cachedHome == null) }
    var refreshing by remember(accountId) { mutableStateOf(false) }
    var loadingMore by remember(accountId) { mutableStateOf(false) }
    var chipLoading by remember(accountId) { mutableStateOf(false) }
    var error by remember(accountId) { mutableStateOf<String?>(null) }
    var localVideos by remember(accountId) {
        mutableStateOf(cachedHome?.local.orEmpty())
    }
    var localLoading by remember(accountId) { mutableStateOf(false) }
    val localFeeds = remember(accountId) { mutableStateMapOf<String, LocalCategoryFeed>() }

    suspend fun load(force: Boolean = false, params: String? = null, token: String? = null) {
        // Offline: never touch the network. Keep the feed that is already on
        // screen and only seed from the local library when there is nothing to
        // keep, so a first visit while offline isn't a blank page.
        if (!shouldRefreshFeed(container.net.online.value)) {
            if (feed == null && localVideos.isEmpty()) {
                val seed = withContext(Dispatchers.Default) { container.localSeedRecommendations() }
                if (seed.isNotEmpty()) localVideos = seed
            }
            localLoading = false
            loading = false
            error = null
            return
        }

        // Returning to an old feed shouldn't show yesterday's picks — rebuild
        // against fresh channel data when the last build is stale.
        val stale = container.lastHomeRefreshAt > 0 &&
            System.currentTimeMillis() - container.lastHomeRefreshAt > 30 * 60_000L
        val refresh = force || stale
        val homeRequest = token == null && params == null
        val previousFeed = feed
        val previousLocal = localVideos

        // A recent successful render is already on screen: don't spend a
        // round-trip rediscovering that the signed-out Home is empty.
        val currentSnapshot = container.homeSnapshot
        if (homeRequest && !force && !stale && currentSnapshot != null &&
            currentSnapshot.accountId == accountId &&
            System.currentTimeMillis() - currentSnapshot.at < 30 * 60_000L
        ) {
            error = null
            feed = currentSnapshot.feed
            localVideos = currentSnapshot.local
            return
        }

        // Seed the list with the user's own saved/history videos so the first
        // frame after a cold start has real content rather than skeletons.
        if (homeRequest && previousFeed == null && previousLocal.isEmpty()) {
            val seed = withContext(Dispatchers.Default) { container.localSeedRecommendations() }
            if (seed.isNotEmpty()) {
                feed = HomeFeed(emptyList(), emptyList(), null)
                localVideos = seed
                localLoading = true
            }
        }

        var pendingLocal: Deferred<List<VideoItem>>? = null
        try {
            val result = if (token != null) {
                container.innerTube.homeContinuation(token)
            } else {
                // The signed-out browse answers empty, so the local gather
                // used to start only after that round trip finished. Start
                // it beside the browse instead — in the composable scope,
                // so a browse that wins never waits on it — and collect it
                // only in the empty branch below.
                pendingLocal = if (homeRequest) scope.async(Dispatchers.Default) {
                    runCatching { container.localRecommendations(refresh) }.getOrElse { emptyList() }
                } else null
                container.innerTube.home(params, refresh)
            }
            error = null
            if (token != null) {
                feed = result
                if (result.videos.isNotEmpty()) localVideos = emptyList()
            } else if (result.videos.isNotEmpty()) {
                feed = result
                localVideos = emptyList()
                localLoading = false
            } else {
                // YouTube served no recommendations to signed-out sessions,
                // so fall back to a feed built from this device's data:
                // subscriptions, watch history and related videos.
                localLoading = true
                val freshLocal = if (pendingLocal != null) {
                    pendingLocal.await().orEmpty()
                } else try {
                    withContext(Dispatchers.Default) { container.localRecommendations(refresh) }
                } catch (_: Exception) {
                    emptyList()
                }
                localLoading = false
                if (freshLocal.isNotEmpty()) {
                    feed = result
                    localVideos = freshLocal
                } else if (retainPreviousHomeFeed(params, previousFeed?.videos.orEmpty(), previousLocal)) {
                    // A failed/empty refresh must not erase a feed that was
                    // already showing, which is what made tapping Home look
                    // like an empty account.
                    feed = previousFeed
                    localVideos = previousLocal
                } else {
                    feed = result
                    localVideos = emptyList()
                }
            }
            if (homeRequest && (feed?.videos.orEmpty().isNotEmpty() || localVideos.isNotEmpty())) {
                container.homeSnapshot = HomeSnapshot(
                    accountId = accountId,
                    at = System.currentTimeMillis(),
                    feed = feed ?: result,
                    local = localVideos,
                )
                container.lastHomeRefreshAt = System.currentTimeMillis()
            }
        } catch (e: Exception) {
            localLoading = false
            if (feed == null) error = e.message ?: "Couldn't load your feed"
        }
    }

    // Local-mode filter tab: pull one page of search results for the category
    // and cache it, so returning to a tab doesn't refetch.
    suspend fun loadLocalCategory(label: String, force: Boolean = false) {
        if (!shouldRefreshFeed(container.net.online.value)) {
            localFeeds[label] = LocalCategoryFeed(error = true)
            return
        }
        val existing = localFeeds[label]
        if (!force && existing != null && (existing.loading || existing.videos.isNotEmpty())) return
        localFeeds[label] = LocalCategoryFeed(loading = true)
        try {
            val r = container.innerTube.search(label.lowercase(), SearchFilter.VIDEOS)
            localFeeds[label] = LocalCategoryFeed(
                videos = r.entries.filterIsInstance<SearchEntry.Video>().map { it.video }
                    .recommendableVideos(),
                continuation = r.continuation,
            )
        } catch (_: Exception) {
            localFeeds[label] = LocalCategoryFeed(error = true)
        }
    }

    LaunchedEffect(account?.id) {
        loading = true
        load()
        loading = false
        // Have the top cards' stream ladders ready before the first tap;
        // extraction is the slow part of starting a video on this app.
        container.warmLadders(feed?.videos.orEmpty().ifEmpty { localVideos })
    }

    // Tapping the Home tab again (or the IndioTube wordmark) reloads the feed
    // and jumps back to the top. The initial tick is marked as already handled
    // so returning to this screen doesn't fetch twice.
    val refreshTick = ui.homeRefreshTick
    var handledRefreshTick by remember { mutableIntStateOf(refreshTick) }
    LaunchedEffect(refreshTick) {
        if (refreshTick == handledRefreshTick) return@LaunchedEffect
        handledRefreshTick = refreshTick
        if (!shouldRefreshFeed(container.net.online.value)) return@LaunchedEffect
        loading = true
        localChip = 0
        localFeeds.clear()
        load(force = true)
        loading = false
        container.warmLadders(feed?.videos.orEmpty().ifEmpty { localVideos })
        listState.scrollToItem(0)
    }

    LaunchedEffect(listState, feed, localChip, localVideos) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .collect { last ->
                if (!shouldRefreshFeed(container.net.online.value)) return@collect
                if (last < 0 || loadingMore) return@collect
                val f = feed
                val usingLocalNow = f != null && f.videos.isEmpty() && localVideos.isNotEmpty()
                if (usingLocalNow && localChip > 0) {
                    val label = LOCAL_FEED_CHIPS.getOrNull(localChip) ?: return@collect
                    val catFeed = localFeeds[label] ?: return@collect
                    val token = catFeed.continuation ?: return@collect
                    if (catFeed.videos.isEmpty() || last < catFeed.videos.size - 3) return@collect
                    loadingMore = true
                    try {
                        val r = container.innerTube.searchContinuation(token)
                        localFeeds[label]?.let { cur ->
                            localFeeds[label] = cur.copy(
                                videos = (cur.videos + r.entries.filterIsInstance<SearchEntry.Video>()
                                    .map { it.video }
                                    .recommendableVideos()).distinctBy { it.videoId },
                                continuation = r.continuation,
                            )
                        }
                    } catch (_: Exception) { /* keep what we have */ }
                    loadingMore = false
                    return@collect
                }
                val token = f?.continuation ?: return@collect
                if (last >= f.videos.size - 3) {
                    loadingMore = true
                    try {
                        val more = container.innerTube.homeContinuation(token)
                        val latest = feed ?: f
                        feed = HomeFeed(latest.chips, latest.videos + more.videos, more.continuation)
                    } catch (_: Exception) { /* keep what we have */ }
                    loadingMore = false
                }
            }
    }

    Column(Modifier.fillMaxSize()) {
        // top bar: wordmark + search + account avatar
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { ui.refreshHome() }
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(width = 26.dp, height = 18.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(YtRed),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Spacer(Modifier.width(7.dp))
                Text(
                    "IndioTube",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.6).sp,
                    ),
                    color = YtText,
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { ui.open(Screen.Search) }) {
                Icon(Icons.Outlined.Search, "Search", tint = YtText, modifier = Modifier.size(25.dp))
            }
            ChannelAvatar(
                name = account?.name,
                url = null,
                size = 30.dp,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .clickable { ui.openAccounts() },
            )
        }

        if (loading && feed != null && !refreshing) {
            LinearProgressIndicator(
                color = YtRed,
                trackColor = Color.Transparent,
                modifier = Modifier.fillMaxWidth().height(2.dp),
            )
        }

        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                if (!shouldRefreshFeed(container.net.online.value)) {
                    ui.toast("You're offline")
                } else {
                    scope.launch {
                        refreshing = true
                        localChip = 0
                        localFeeds.clear()
                        load(force = true)
                        refreshing = false
                        // a refreshed feed is a new mix — start it from the top
                        listState.animateScrollToItem(0)
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            val hasContent = feed?.videos.orEmpty().isNotEmpty() || localVideos.isNotEmpty()
            val connection = homeConnection(online, hasContent)
            when {
                connection == HomeConnection.OFFLINE_EMPTY && !loading -> EmptyState(
                    title = "You're offline",
                    subtitle = "Your downloads are ready to watch without a connection.",
                    icon = {
                        Icon(
                            Icons.Outlined.CloudOff,
                            null,
                            tint = YtMuted,
                            modifier = Modifier.size(42.dp),
                        )
                    },
                    actionLabel = "Open downloads",
                    onAction = { ui.open(Screen.Downloads) },
                    modifier = Modifier.fillMaxSize(),
                )
                loading && feed == null -> SkeletonFeed(Modifier.fillMaxSize(), showChips = true, scrollable = true)
                error != null && feed == null -> ErrorState(error!!, onRetry = {
                    scope.launch {
                        loading = true
                        load(force = true)
                        loading = false
                    }
                }, modifier = Modifier.fillMaxSize())
                else -> {
                    val f = feed
                    val videos = f?.videos.orEmpty()
                    val usingLocal = videos.isEmpty() && localVideos.isNotEmpty()
                    val localLabel = LOCAL_FEED_CHIPS.getOrNull(localChip)
                    val categoryMode = usingLocal && localChip > 0
                    val categoryFeed = if (categoryMode) localFeeds[localLabel] else null
                    val continueItems = remember(history) { continueWatching(history) }
                    val shown = when {
                        categoryMode -> categoryFeed?.videos.orEmpty()
                        usingLocal -> localVideos
                        else -> videos
                    }.recommendableVideos().filter { v ->
                        v.videoId !in hiddenIds &&
                            (v.channelId == null || v.channelId !in blockedChannels)
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        val chips = f?.chips.orEmpty()
                        if (connection == HomeConnection.OFFLINE_WITH_CONTENT) {
                            item(key = "offline-banner", span = { GridItemSpan(maxLineSpan) }) {
                                OfflineBanner(onOpenDownloads = { ui.open(Screen.Downloads) })
                            }
                        }
                        if (online && usingLocal) {
                            // Local feed: YouTube-style category tabs, filled
                            // from search since a signed-out home has no chips.
                            item(key = "local-chips", span = { GridItemSpan(maxLineSpan) }) {
                                LazyRow(
                                    Modifier.padding(vertical = 2.dp),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                                ) {
                                    itemsIndexed(LOCAL_FEED_CHIPS) { i, title ->
                                        FeedChip(
                                            title = title,
                                            selected = i == localChip,
                                            onClick = {
                                                localChip = i
                                                if (i > 0) scope.launch { loadLocalCategory(title) }
                                            },
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                }
                            }
                        } else if (online && chips.isNotEmpty()) {
                            item(key = "chips", span = { GridItemSpan(maxLineSpan) }) {
                                LazyRow(
                                    Modifier.padding(vertical = 2.dp),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                                ) {
                                    itemsIndexed(chips) { i, chip ->
                                        FeedChip(
                                            title = chip.title,
                                            selected = i == selectedChip,
                                            onClick = {
                                                selectedChip = i
                                                scope.launch {
                                                    chipLoading = true
                                                    load(params = chip.params, token = if (chip.params == null) chip.token else null)
                                                    chipLoading = false
                                                }
                                            },
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                }
                            }
                        }
                        if (!categoryMode && continueItems.isNotEmpty()) {
                            item(key = "continue-watching", span = { GridItemSpan(maxLineSpan) }) {
                                ContinueWatchingRail(
                                    items = continueItems,
                                    onClick = { item ->
                                        ui.openWatch(item.video, continueItems.map { it.video })
                                    },
                                    onRemove = { item ->
                                        ui.removeFromContinueWatching(item.video)
                                    },
                                )
                            }
                        }
                        // A tag/feed switch is in flight: keep the chip row
                        // visible, replace the old list with skeletons.
                        val categoryLoading = categoryMode && categoryFeed == null
                        when {
                            chipLoading -> item(key = "chip-loading", span = { GridItemSpan(maxLineSpan) }) {
                                SkeletonFeed(rows = 3)
                            }
                            categoryLoading -> item(key = "category-loading", span = { GridItemSpan(maxLineSpan) }) {
                                SkeletonFeed(rows = 3)
                            }
                            else -> {
                                if (usingLocal) {
                                    item(key = "recommended", span = { GridItemSpan(maxLineSpan) }) {
                                        SectionHeader(if (categoryMode) localLabel.orEmpty() else "Recommended for you")
                                    }
                                }
                                gridItems(shown, key = { it.videoId }) { video ->
                                    VideoCard(
                                        video,
                                        onClick = { ui.openWatch(video, shown) },
                                        onChannelClick = { ui.openChannelOf(video) },
                                        onFeedback = { ui.feedback(video, it) },
                                        onDownload = { ui.download(video) },
                                        onPlayNext = { ui.playNext(video) },
                                        onAddToQueue = { ui.addToQueue(video) },
                                        onToggleWatched = { ui.toggleWatched(video) },
                                        horizontalInset = layout.videoCardInset,
                                        bottomPadding = layout.videoCardGap,
                                    )
                                }
                                if (categoryMode && categoryFeed?.error == true && shown.isEmpty()) {
                                    item(key = "category-error", span = { GridItemSpan(maxLineSpan) }) {
                                        ErrorState(
                                            "Couldn't load ${localLabel.orEmpty()} right now",
                                            onRetry = {
                                                scope.launch { loadLocalCategory(localLabel.orEmpty(), force = true) }
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                if (localLoading && shown.isEmpty() && !categoryMode) {
                                    item(key = "local-loading", span = { GridItemSpan(maxLineSpan) }) {
                                        SkeletonFeed(rows = 3)
                                    }
                                }
                                // Only show the signed-out prompt when neither YouTube
                                // nor the local fallback feed had anything to offer.
                                if (f != null && shown.isEmpty() && !loadingMore && !localLoading &&
                                    !categoryMode && !loading && !refreshing
                                ) {
                                    item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                                        EmptyState(
                                            title = "Try searching to get started",
                                            subtitle = "Start watching videos to help us build a feed of videos you'll love.",
                                            icon = {
                                                Icon(
                                                    Icons.Outlined.Search,
                                                    null,
                                                    tint = YtMuted,
                                                    modifier = Modifier.size(42.dp),
                                                )
                                            },
                                            actionLabel = "Search",
                                            onAction = { ui.open(Screen.Search) },
                                        )
                                    }
                                }
                            }
                        }
                        if (loadingMore) {
                            item(span = { GridItemSpan(maxLineSpan) }) { LoadingBox(Modifier.height(80.dp)) }
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(8.dp)) }
                    }
                }
            }
        }
    }
}

// Compact "you're offline" strip above a cached feed, with a shortcut to the
// downloads that still work without a connection.
@Composable
private fun OfflineBanner(onOpenDownloads: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(YtSurfaceHi)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.CloudOff,
            null,
            tint = YtMuted,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            "You're offline \u2014 feeds won't refresh.",
            color = YtMuted,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            "Downloads",
            color = YtBlue,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .clickable(onClick = onOpenDownloads)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

@Composable
internal fun ContinueWatchingRail(
    items: List<ContinueWatchingItem>,
    onClick: (ContinueWatchingItem) -> Unit,
    onRemove: (ContinueWatchingItem) -> Unit,
) {
    // A tablet has room for a bigger card than the phone's fixed 226dp, and a
    // fixed card just leaves the rest of the row empty.
    val layout = rememberWindowLayout()
    Column {
        SectionHeader("Continue watching")
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
        ) {
            items(items, key = { it.video.videoId }) { item ->
                Column(
                    Modifier
                        .width(layout.continueCardWidth)
                        .clickable { onClick(item) }
                        .padding(end = 10.dp, bottom = 8.dp),
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        Thumb(
                            model = item.video.thumbnail,
                            badge = item.remainingText,
                            live = item.video.isLive,
                            membersOnly = item.video.membersOnly,
                            progress = item.fraction,
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                        )
                        // Remove this card without opening it or deleting the
                        // matching Watch history row.
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(5.dp)
                                .size(26.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xB3000000))
                                .clickable { onRemove(item) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.Close,
                                "Remove ${item.video.title} from Continue watching",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(7.dp))
                    Text(
                        item.video.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = YtText,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        listOfNotNull(
                            item.video.channelName?.takeIf { it.isNotBlank() },
                            item.remainingText,
                        ).joinToString(" \u00b7 "),
                        style = MaterialTheme.typography.bodySmall,
                        color = YtMuted,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// Filter tabs for the locally computed feed (a signed-out YouTube home has no
// chips of its own). "All" is the ranked recommendation mix; every other tab
// is filled from search, like YouTube's topic chips.
private val LOCAL_FEED_CHIPS = listOf(
    "All", "Music", "Gaming", "News", "Sports", "Movies", "Podcasts", "Live", "Learning",
)

private data class LocalCategoryFeed(
    val videos: List<VideoItem> = emptyList(),
    val continuation: String? = null,
    val loading: Boolean = false,
    val error: Boolean = false,
)

// A Home-tab refresh has no params. If it comes back empty (offline, or the
// signed-out API returning nothing) keep the feed that is already on screen
// instead of replacing it with the empty-account prompt.
internal fun retainPreviousHomeFeed(
    params: String?,
    previousVideos: List<VideoItem>,
    previousLocal: List<VideoItem>,
): Boolean = params == null && (previousVideos.isNotEmpty() || previousLocal.isNotEmpty())

@Composable
fun FeedChip(title: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) YtChipSelected else YtChip)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color(0xFF0F0F0F) else YtText,
            maxLines = 1,
        )
    }
}

// shared by subscriptions/channel screens: full-width list of feed cards,
// laid out in the same adaptive columns as Home
@Composable
fun VideoFeedList(
    videos: List<VideoItem>,
    ui: UiRefs,
    footer: (@Composable () -> Unit)? = null,
) {
    val layout = rememberWindowLayout()
    LazyVerticalGrid(
        columns = GridCells.Fixed(layout.feedColumns),
        modifier = Modifier.fillMaxSize(),
    ) {
        gridItems(videos, key = { it.videoId + it.title.hashCode() }) { video ->
            VideoCard(
                video,
                onClick = { ui.openWatch(video, videos) },
                onChannelClick = { ui.openChannelOf(video) },
                onDownload = { ui.download(video) },
                onPlayNext = { ui.playNext(video) },
                onAddToQueue = { ui.addToQueue(video) },
                onToggleWatched = { ui.toggleWatched(video) },
                horizontalInset = layout.videoCardInset,
                bottomPadding = layout.videoCardGap,
            )
        }
        if (footer != null) {
            item(span = { GridItemSpan(maxLineSpan) }) { footer() }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(8.dp)) }
    }
}
