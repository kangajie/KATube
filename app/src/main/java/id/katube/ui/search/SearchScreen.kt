package id.katube.ui.search

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.NorthWest
import androidx.compose.material.icons.outlined.Search
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import id.katube.R
import id.katube.data.model.ChannelItem
import id.katube.ui.components.ErrorView
import id.katube.ui.components.VideoCard
import id.katube.ui.components.VideoCardSkeleton

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.platform.LocalConfiguration
import id.katube.ui.theme.Gold

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    onNavigateBack: () -> Unit,
    onVideoClick: (String) -> Unit,
    onChannelClick: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: SearchViewModel = hiltViewModel(),
    mainViewModel: id.katube.MainViewModel = hiltViewModel(),
) {
    val query by viewModel.query.collectAsState()
    val suggestions by viewModel.suggestions.collectAsState()
    val resultState by viewModel.resultState.collectAsState()
    val isLoadingMore by viewModel.isLoadingMore.collectAsState()
    val selectedTab by viewModel.selectedTab.collectAsState()
    val searchHistory by viewModel.searchHistory.collectAsState()
    val searchHistoryEnabled by viewModel.searchHistoryEnabled.collectAsState()

    val context = androidx.compose.ui.platform.LocalContext.current
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    val configuration = LocalConfiguration.current
    val screenWidthDp = configuration.screenWidthDp
    val gridColumns = when {
        screenWidthDp >= 1200 -> 4
        screenWidthDp >= 900 -> 3
        screenWidthDp >= 600 -> 2
        else -> 1
    }

    val searchGridState = rememberLazyGridState()

    // Infinite scroll trigger untuk pencarian video terbaru
    val shouldLoadMore by remember(searchGridState, gridColumns) {
        derivedStateOf {
            val totalItems = searchGridState.layoutInfo.totalItemsCount
            val lastVisibleItem = searchGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            totalItems > 0 && lastVisibleItem >= totalItems - (gridColumns * 2)
        }
    }

    LaunchedEffect(shouldLoadMore, selectedTab) {
        if (shouldLoadMore && selectedTab != SearchFilterTab.CHANNELS && selectedTab != SearchFilterTab.LIVE) {
            viewModel.loadMore()
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Search Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.action_close),
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }

            TextField(
                value = query,
                onValueChange = { viewModel.onQueryChange(it) },
                placeholder = {
                    Text(
                        text = stringResource(R.string.search_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        keyboardController?.hide()
                        viewModel.search(query)
                    }
                ),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    focusedTextColor = MaterialTheme.colorScheme.onBackground,
                    unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
            )

            if (query.isNotEmpty()) {
                IconButton(onClick = { viewModel.clearQuery() }) {
                    Icon(
                        imageVector = Icons.Default.Clear,
                        contentDescription = "Hapus",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Konten: Saran Autocomplete ATAU Hasil Pencarian
        Box(modifier = Modifier.fillMaxSize()) {
            if (suggestions.isNotEmpty() && resultState is SearchResultState.Idle) {
                // Tampilkan Daftar Saran Autocomplete YouTube
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(suggestions) { suggestion ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    keyboardController?.hide()
                                    viewModel.search(suggestion)
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Text(
                                text = suggestion,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { viewModel.onQueryChange(suggestion) },
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.NorthWest,
                                    contentDescription = "Gunakan kata kunci",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            } else {
                when (val state = resultState) {
                    is SearchResultState.Idle -> {
                        // Layar awal: Tampilkan Riwayat Pencarian jika diaktifkan di Pengaturan
                        if (!searchHistoryEnabled) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Riwayat penelusuran dijeda",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else if (searchHistory.isNotEmpty()) {
                            LazyColumn(modifier = Modifier.fillMaxSize()) {
                                item {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "Riwayat penelusuran",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = "Hapus semua",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Gold,
                                            modifier = Modifier
                                                .clickable { viewModel.clearAllHistory() }
                                                .padding(4.dp),
                                        )
                                    }
                                }

                                items(
                                    items = searchHistory,
                                    key = { it }
                                ) { historyItem ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                keyboardController?.hide()
                                                viewModel.search(historyItem)
                                            }
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.History,
                                            contentDescription = "Riwayat",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Spacer(modifier = Modifier.width(16.dp))
                                        Text(
                                            text = historyItem,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onBackground,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(
                                            onClick = { viewModel.onQueryChange(historyItem) },
                                            modifier = Modifier.size(28.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.NorthWest,
                                                contentDescription = "Gunakan kata kunci",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(4.dp))
                                        IconButton(
                                            onClick = { viewModel.deleteHistoryItem(historyItem) },
                                            modifier = Modifier.size(28.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Close,
                                                contentDescription = "Hapus",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                    modifier = Modifier.padding(32.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Search,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                        modifier = Modifier.size(56.dp),
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = "Telusuri video di KATube",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    is SearchResultState.Loading -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridColumns),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            items(gridColumns * 4) {
                                VideoCardSkeleton()
                            }
                        }
                    }

                    is SearchResultState.Error -> {
                        ErrorView(
                            message = state.message,
                            onRetry = { viewModel.search(query) },
                        )
                    }

                    is SearchResultState.Success -> {
                        val headerMatchedChannels = remember(state.channels, query) {
                            SearchResultRanker.filterExactMatchedHeaderChannels(state.channels, query)
                        }
                        val displayedChannels = when (selectedTab) {
                            SearchFilterTab.CHANNELS -> state.channels
                            SearchFilterTab.VIDEOS, SearchFilterTab.LIVE -> emptyList()
                            SearchFilterTab.ALL -> if (state.videos.isEmpty()) state.channels.take(5) else headerMatchedChannels
                        }
                        val displayedVideos = when (selectedTab) {
                            SearchFilterTab.CHANNELS -> emptyList()
                            SearchFilterTab.LIVE -> state.liveVideos
                            SearchFilterTab.VIDEOS, SearchFilterTab.ALL -> state.videos
                        }

                        Column(modifier = Modifier.fillMaxSize()) {
                            // Chip Filter Tab (Semua / Video / Live / Channel)
                            val visibleTabs = remember(state.liveVideos.size) {
                                if (state.liveVideos.isNotEmpty()) {
                                    SearchFilterTab.entries
                                } else {
                                    listOf(SearchFilterTab.ALL, SearchFilterTab.VIDEOS, SearchFilterTab.CHANNELS)
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                visibleTabs.forEach { tab ->
                                    val isSelected = selectedTab == tab
                                    val chipLabel = when (tab) {
                                        SearchFilterTab.CHANNELS -> if (state.channels.isNotEmpty()) "Channel (${state.channels.size})" else tab.label
                                        SearchFilterTab.VIDEOS -> if (state.videos.isNotEmpty()) "Video (${state.videos.size})" else tab.label
                                        SearchFilterTab.LIVE -> if (state.liveVideos.isNotEmpty()) "Live (${state.liveVideos.size})" else tab.label
                                        SearchFilterTab.ALL -> tab.label
                                    }
                                    Surface(
                                        onClick = { viewModel.setFilterTab(tab) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (isSelected) Gold else MaterialTheme.colorScheme.surfaceVariant,
                                        border = if (isSelected) null else BorderStroke(
                                            width = 1.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                        ),
                                    ) {
                                        Text(
                                            text = chipLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) Color.Black else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }

                            LazyVerticalGrid(
                                columns = GridCells.Fixed(gridColumns),
                                state = searchGridState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentPadding = PaddingValues(bottom = 24.dp),
                            ) {
                                if (displayedChannels.isNotEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = if (selectedTab == SearchFilterTab.CHANNELS) {
                                                    "Hasil Channel (${state.channels.size})"
                                                } else {
                                                    "Channel Cocok"
                                                },
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onBackground,
                                            )
                                            if (selectedTab == SearchFilterTab.ALL && state.channels.size > displayedChannels.size) {
                                                Text(
                                                    text = "Lihat semua (${state.channels.size})",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Gold,
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .clickable { viewModel.setFilterTab(SearchFilterTab.CHANNELS) }
                                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                                )
                                            }
                                        }
                                    }

                                    items(
                                        items = displayedChannels,
                                        key = { ch -> "ch_${ch.id}_${ch.url}" },
                                        span = { GridItemSpan(maxLineSpan) },
                                    ) { channel ->
                                        SearchChannelCard(
                                            channel = channel,
                                            onClick = { onChannelClick(channel.url.ifEmpty { channel.id }) },
                                        )
                                    }

                                    if (displayedVideos.isNotEmpty()) {
                                        item(span = { GridItemSpan(maxLineSpan) }) {
                                            HorizontalDivider(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                                            )
                                        }
                                    }
                                }

                                if (displayedVideos.isNotEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = when (selectedTab) {
                                                    SearchFilterTab.LIVE -> "Siaran Langsung (${state.liveVideos.size})"
                                                    else -> if (state.liveVideos.isNotEmpty()) {
                                                        "Live & Video Terbaru"
                                                    } else {
                                                        "Video Terbaru"
                                                    }
                                                },
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onBackground,
                                            )
                                            Text(
                                                text = "Urut Terbaru",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = Gold,
                                            )
                                        }
                                    }

                                    items(
                                        items = displayedVideos,
                                        key = { it.id.ifEmpty { it.url } }
                                    ) { video ->
                                        VideoCard(
                                            video = video,
                                            onClick = {
                                                mainViewModel.playerController.pendingPreviewItem = video
                                                if (video.isMix && (!video.playlistId.isNullOrEmpty() || video.id.startsWith("RD"))) {
                                                    mainViewModel.playMix(video) { targetId ->
                                                        onVideoClick(targetId)
                                                    }
                                                } else {
                                                    onVideoClick(video.id)
                                                }
                                            },
                                            onChannelClick = onChannelClick,
                                            onPlayNext = {
                                                mainViewModel.playerController.addToQueueNext(video)
                                                android.widget.Toast.makeText(context, "Akan diputar berikutnya", android.widget.Toast.LENGTH_SHORT).show()
                                            },
                                            onAddToQueue = {
                                                mainViewModel.playerController.addToQueue(video)
                                                android.widget.Toast.makeText(context, "Ditambahkan ke antrean", android.widget.Toast.LENGTH_SHORT).show()
                                            },
                                            onPlayInBackground = {
                                                mainViewModel.playerController.playInBackground(video.id, preview = video)
                                            },
                                            onPlayInPopup = {
                                                mainViewModel.playerController.pendingPreviewItem = video
                                                onVideoClick(video.id)
                                                (context as? id.katube.MainActivity)?.enterPipMode()
                                            },
                                            onAddToPlaylist = {
                                                mainViewModel.openAddToPlaylist(video)
                                            },
                                            onAddToWatchLater = {
                                                mainViewModel.addToWatchLater(video) { _, msg ->
                                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            onNotInterested = {
                                                viewModel.removeVideo(video.id)
                                            },
                                        )
                                    }
                                }

                                if (displayedChannels.isEmpty() && displayedVideos.isEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = when (selectedTab) {
                                                    SearchFilterTab.CHANNELS -> "Tidak ada channel ditemukan untuk \"$query\""
                                                    SearchFilterTab.LIVE -> "Tidak ada siaran langsung ditemukan untuk \"$query\""
                                                    else -> "Tidak ada hasil ditemukan untuk \"$query\""
                                                },
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                if (isLoadingMore && selectedTab != SearchFilterTab.CHANNELS && selectedTab != SearchFilterTab.LIVE) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(24.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            CircularProgressIndicator(
                                                color = Gold,
                                                modifier = Modifier.size(28.dp),
                                                strokeWidth = 3.dp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchChannelCard(
    channel: ChannelItem,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!channel.avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = channel.avatarUrl,
                contentDescription = channel.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(58.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .clip(CircleShape)
                    .background(Gold.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = channel.name.firstOrNull()?.uppercase() ?: "C",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Gold,
                )
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = channel.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (channel.isVerified) {
                    Spacer(modifier = Modifier.width(5.dp))
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Terverifikasi",
                        tint = Gold,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            val metaParts = listOfNotNull(
                channel.formattedSubscribers.takeIf { it.isNotBlank() },
                if (channel.streamCount > 0) "${channel.streamCount} video" else null,
            )
            Text(
                text = metaParts.joinToString(" • ").ifEmpty { "Channel YouTube" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (!channel.description.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = channel.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = "Buka Channel",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}
