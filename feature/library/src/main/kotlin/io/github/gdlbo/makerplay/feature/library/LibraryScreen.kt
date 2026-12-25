package io.github.gdlbo.makerplay.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.gdlbo.makerplay.feature.importer.ImportUiState
import io.github.gdlbo.makerplay.feature.library.components.EmptyLibrary
import io.github.gdlbo.makerplay.feature.library.components.GameCard
import io.github.gdlbo.makerplay.feature.library.components.ImportStatus
import io.github.gdlbo.makerplay.feature.library.components.LibraryTopBar
import io.github.gdlbo.makerplay.model.GameSummary
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    games: List<GameSummary>,
    importState: ImportUiState,
    onImport: () -> Unit,
    onCancelImport: () -> Unit,
    onDismissImportStatus: () -> Unit = {},
    onPlay: (GameSummary) -> Unit,
    onGameSettings: (GameSummary) -> Unit,
    onDelete: (GameSummary) -> Unit,
    onClearWebData: (GameSummary) -> Unit,
    canExport: (GameSummary) -> Boolean = { false },
    onExport: (GameSummary) -> Unit = {},
    onExportDecrypted: (GameSummary) -> Unit = {},
    canShowFolder: (GameSummary) -> Boolean = { false },
    onShowInFileManager: (GameSummary) -> Unit = {},
    onOpenInExternalFileManager: (GameSummary) -> Unit = {},
    onReorderGames: (List<String>) -> Unit,
    onRunSmokeTest: () -> Unit,
    onSettings: () -> Unit,
    artworkFile: (GameSummary) -> File?,
    showRuntimeSmokeTest: Boolean,
) {
    val gridState = rememberLazyGridState()
    val hapticFeedback = LocalHapticFeedback.current
    var orderedGames by remember { mutableStateOf(games) }
    var draggedGameId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(games, draggedGameId) {
        if (draggedGameId == null) orderedGames = games
    }

    fun finishReorder() {
        if (draggedGameId != null) onReorderGames(orderedGames.map(GameSummary::id))
        draggedGameId = null
        dragOffset = Offset.Zero
    }

    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val isLandscape =
        configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            LibraryTopBar(
                games = games,
                onSettings = onSettings,
                showImportButton = isLandscape,
                importState = importState,
                onImport = onImport,
                showRuntimeSmokeTest = showRuntimeSmokeTest,
                onRunSmokeTest = onRunSmokeTest,
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            if (games.isNotEmpty() && !isLandscape) {
                ExtendedFloatingActionButton(
                    onClick = { if (importState !is ImportUiState.Running) onImport() },
                    modifier = Modifier.navigationBarsPadding(),
                    shape = androidx.compose.material3.MaterialTheme.shapes.extraLarge,
                    expanded = !gridState.canScrollBackward,
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.import_another_game)) },
                )
            }
        },
    ) { contentPadding ->
        if (games.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .padding(horizontal = 16.dp),
            ) {
                ImportStatus(importState, onCancelImport, onDismissImportStatus)
                EmptyLibrary(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    importEnabled = importState !is ImportUiState.Running,
                    onImport = onImport,
                )
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
            ) {
                val minCardSize = when {
                    isLandscape -> 200.dp
                    maxWidth < 600.dp -> 156.dp
                    else -> 196.dp
                }
                val contentPaddingValues = when {
                    isLandscape -> PaddingValues(
                        start = 24.dp,
                        end = 24.dp,
                        top = 8.dp,
                        bottom = 96.dp
                    )

                    maxWidth < 600.dp -> PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp)
                    else -> PaddingValues(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 96.dp)
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = minCardSize),
                    state = gridState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPaddingValues,
                    horizontalArrangement = Arrangement.spacedBy(if (maxWidth < 600.dp && !isLandscape) 12.dp else 16.dp),
                    verticalArrangement = Arrangement.spacedBy(if (maxWidth < 600.dp && !isLandscape) 12.dp else 16.dp),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        ImportStatus(importState, onCancelImport, onDismissImportStatus)
                    }
                    itemsIndexed(orderedGames, key = { _, game -> game.id }) { index, game ->
                        val isDragged = draggedGameId == game.id
                        var entered by remember(game.id) { mutableStateOf(false) }
                        LaunchedEffect(game.id) {
                            kotlinx.coroutines.delay((index.coerceAtMost(8) * 45).toLong())
                            entered = true
                        }
                        val entrance by animateFloatAsState(
                            targetValue = if (entered) 1f else 0f,
                            animationSpec = spring(dampingRatio = 0.8f, stiffness = 380f),
                            label = "cardEntrance",
                        )
                        GameCard(
                            game = game,
                            artwork = artworkFile(game),
                            modifier = Modifier
                                .animateItem()
                                .zIndex(if (isDragged) 1f else 0f)
                                .graphicsLayer {
                                    alpha = entrance
                                    translationY += (1f - entrance) * 24.dp.toPx()
                                    val entranceScale = 0.96f + 0.04f * entrance
                                    scaleX = entranceScale
                                    scaleY = entranceScale
                                    if (isDragged) {
                                        translationX = dragOffset.x
                                        translationY = dragOffset.y
                                        shadowElevation = 12.dp.toPx()
                                        scaleX = 1.02f
                                        scaleY = 1.02f
                                    }
                                }
                                .pointerInput(game.id) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            draggedGameId = game.id
                                            dragOffset = Offset.Zero
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDragCancel = ::finishReorder,
                                        onDragEnd = ::finishReorder,
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragOffset += amount
                                            var draggedInfo = gridState.layoutInfo.visibleItemsInfo
                                                .firstOrNull { it.key == game.id }
                                                ?: return@detectDragGesturesAfterLongPress
                                            var draggedCenter = Offset(
                                                x = draggedInfo.offset.x + dragOffset.x + draggedInfo.size.width / 2f,
                                                y = draggedInfo.offset.y + dragOffset.y + draggedInfo.size.height / 2f,
                                            )
                                            val layoutInfo = gridState.layoutInfo
                                            val edgeScroll = when {
                                                draggedCenter.y < layoutInfo.viewportStartOffset + 48.dp.toPx() -> {
                                                    (draggedCenter.y - layoutInfo.viewportStartOffset - 48.dp.toPx())
                                                        .coerceAtLeast(-32.dp.toPx())
                                                }

                                                draggedCenter.y > layoutInfo.viewportEndOffset - 48.dp.toPx() -> {
                                                    (draggedCenter.y - layoutInfo.viewportEndOffset + 48.dp.toPx())
                                                        .coerceAtMost(32.dp.toPx())
                                                }

                                                else -> 0f
                                            }
                                            if (edgeScroll != 0f) {
                                                val consumedScroll =
                                                    gridState.dispatchRawDelta(edgeScroll)
                                                dragOffset += Offset(0f, consumedScroll)
                                                draggedInfo = gridState.layoutInfo.visibleItemsInfo
                                                    .firstOrNull { it.key == game.id }
                                                    ?: return@detectDragGesturesAfterLongPress
                                                draggedCenter = Offset(
                                                    x = draggedInfo.offset.x + dragOffset.x + draggedInfo.size.width / 2f,
                                                    y = draggedInfo.offset.y + dragOffset.y + draggedInfo.size.height / 2f,
                                                )
                                            }
                                            val targetInfo =
                                                gridState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                                                    item.key != game.id &&
                                                            draggedCenter.x >= item.offset.x &&
                                                            draggedCenter.x <= item.offset.x + item.size.width &&
                                                            draggedCenter.y >= item.offset.y &&
                                                            draggedCenter.y <= item.offset.y + item.size.height
                                                } ?: return@detectDragGesturesAfterLongPress
                                            val fromIndex =
                                                orderedGames.indexOfFirst { it.id == game.id }
                                            val toIndex =
                                                orderedGames.indexOfFirst { it.id == targetInfo.key }
                                            if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) {
                                                return@detectDragGesturesAfterLongPress
                                            }
                                            dragOffset += Offset(
                                                x = draggedInfo.offset.x - targetInfo.offset.x.toFloat(),
                                                y = draggedInfo.offset.y - targetInfo.offset.y.toFloat(),
                                            )
                                            orderedGames = orderedGames.toMutableList().apply {
                                                add(toIndex, removeAt(fromIndex))
                                            }
                                        },
                                    )
                                },
                            onPlay = { onPlay(game) },
                            onSettings = { onGameSettings(game) },
                            onDelete = { onDelete(game) },
                            onClearWebData = { onClearWebData(game) },
                            canExport = canExport(game),
                            onExport = { onExport(game) },
                            onExportDecrypted = { onExportDecrypted(game) },
                            canShowFolder = canShowFolder(game),
                            onShowInFileManager = { onShowInFileManager(game) },
                            onOpenInExternalFileManager = { onOpenInExternalFileManager(game) },
                        )
                    }
                }
            }
        }
    }
}