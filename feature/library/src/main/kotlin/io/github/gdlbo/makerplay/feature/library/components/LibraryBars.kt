package io.github.gdlbo.makerplay.feature.library.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.feature.importer.ImportUiState
import io.github.gdlbo.makerplay.feature.library.R
import io.github.gdlbo.makerplay.model.GameSummary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryTopBar(
    games: List<GameSummary>,
    onSettings: () -> Unit,
    showImportButton: Boolean = false,
    importState: ImportUiState = ImportUiState.Idle,
    onImport: () -> Unit = {},
    showRuntimeSmokeTest: Boolean = false,
    onRunSmokeTest: () -> Unit = {},
    scrollBehavior: TopAppBarScrollBehavior? = null,
) {
    TopAppBar(
        scrollBehavior = scrollBehavior,
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.library_title),
                    style = MaterialTheme.typography.headlineMedium,
                )
                if (games.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            pluralStringResource(R.plurals.game_count, games.size, games.size),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        },
        actions = {
            if (showRuntimeSmokeTest) {
                IconButton(onClick = onRunSmokeTest) {
                    Icon(
                        Icons.Default.Science,
                        contentDescription = stringResource(R.string.run_runtime_smoke_test),
                    )
                }
            }
            if (showImportButton && games.isNotEmpty()) {
                FilledTonalButton(
                    onClick = onImport,
                    enabled = importState !is ImportUiState.Running,
                    modifier = Modifier.padding(end = 4.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text(
                        stringResource(R.string.import_another_game),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            FilledTonalIconButton(onClick = onSettings) {
                Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings))
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    )
}