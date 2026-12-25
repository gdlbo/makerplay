package io.github.gdlbo.makerplay.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.model.GamePlugin
import io.github.gdlbo.makerplay.model.PluginListError
import io.github.gdlbo.makerplay.model.PluginListResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginEditorScreen(
    gameTitle: String,
    loadPlugins: suspend () -> PluginListResult,
    onPluginEnabledChange: suspend (index: Int, enabled: Boolean) -> PluginListResult,
    onRestoreBackup: suspend () -> PluginListResult,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<PluginListResult?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        result = withContext(Dispatchers.IO) { loadPlugins() }
    }

    fun apply(action: suspend () -> PluginListResult) {
        if (busy) return
        busy = true
        scope.launch {
            val updated = withContext(Dispatchers.IO) { action() }
            // A failed edit keeps the list on screen; only the error is new.
            result = if (updated is PluginListResult.Failed &&
                result is PluginListResult.Loaded
            ) {
                result
            } else {
                updated
            }
            busy = false
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.plugins_title, gameTitle),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.navigate_back),
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            when (val current = result) {
                null -> CircularProgressIndicator(
                    modifier = Modifier.padding(top = 48.dp),
                )
                is PluginListResult.Failed -> Text(
                    stringResource(
                        when (current.error) {
                            PluginListError.NOT_FOUND -> R.string.plugins_not_found
                            PluginListError.UNPARSEABLE -> R.string.plugins_unparseable
                            PluginListError.IO -> R.string.plugins_io_error
                        },
                    ),
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .padding(24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                is PluginListResult.Loaded -> {
                    val state = current.state
                    val visible = state.plugins.filter { plugin ->
                        query.isBlank() ||
                            plugin.name.contains(query, ignoreCase = true) ||
                            plugin.description.contains(query, ignoreCase = true)
                    }
                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = 680.dp)
                            .fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 12.dp,
                            bottom = 32.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Surface(
                                            modifier = Modifier.size(40.dp),
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.Extension,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(22.dp),
                                                )
                                            }
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                stringResource(
                                                    R.string.plugins_summary,
                                                    state.plugins.count { it.enabled },
                                                    state.plugins.size,
                                                    state.manifestPath,
                                                ),
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                            Text(
                                                stringResource(
                                                    if (state.editsOriginalFolder) {
                                                        R.string.plugins_direct_warning
                                                    } else {
                                                        R.string.plugins_copy_note
                                                    },
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                if (state.plugins.isNotEmpty()) {
                                    TextField(
                                        value = query,
                                        onValueChange = { query = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        shape = RoundedCornerShape(50),
                                        colors = TextFieldDefaults.colors(
                                            focusedIndicatorColor = Color.Transparent,
                                            unfocusedIndicatorColor = Color.Transparent,
                                            disabledIndicatorColor = Color.Transparent,
                                        ),
                                        placeholder = {
                                            Text(stringResource(R.string.plugins_search))
                                        },
                                        leadingIcon = {
                                            Icon(Icons.Default.Search, contentDescription = null)
                                        },
                                        trailingIcon = if (query.isNotEmpty()) {
                                            {
                                                IconButton(onClick = { query = "" }) {
                                                    Icon(
                                                        Icons.Default.Clear,
                                                        contentDescription = stringResource(
                                                            R.string.plugins_search_clear,
                                                        ),
                                                    )
                                                }
                                            }
                                        } else {
                                            null
                                        },
                                    )
                                }
                                if (state.hasBackup) {
                                    FilledTonalButton(
                                        onClick = { confirmRestore = true },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(
                                            Icons.Default.RestartAlt,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            stringResource(R.string.plugins_restore),
                                            modifier = Modifier.padding(start = 8.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (state.plugins.isEmpty()) {
                            item {
                                Text(
                                    stringResource(R.string.plugins_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else if (visible.isEmpty()) {
                            item {
                                Text(
                                    stringResource(R.string.plugins_no_matches),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(visible, key = GamePlugin::index) { plugin ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateItem(),
                                shape = MaterialTheme.shapes.large,
                                color = if (plugin.enabled) {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLowest
                                },
                            ) {
                                ListItem(
                                    colors = ListItemDefaults.colors(
                                        containerColor = Color.Transparent,
                                    ),
                                    leadingContent = {
                                        Surface(
                                            modifier = Modifier.size(40.dp),
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (plugin.enabled) {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHighest
                                            },
                                            contentColor = if (plugin.enabled) {
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.Extension,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        }
                                    },
                                    headlineContent = {
                                        Text(
                                            plugin.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = if (plugin.enabled) {
                                                MaterialTheme.colorScheme.onSurface
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    },
                                    supportingContent = if (plugin.description.isNotBlank()) {
                                        {
                                            Text(
                                                plugin.description,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    trailingContent = {
                                        Switch(
                                            checked = plugin.enabled,
                                            enabled = !busy,
                                            onCheckedChange = { enabled ->
                                                apply {
                                                    onPluginEnabledChange(plugin.index, enabled)
                                                }
                                            },
                                            thumbContent = {
                                                Icon(
                                                    if (plugin.enabled) {
                                                        Icons.Default.Check
                                                    } else {
                                                        Icons.Default.Close
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text(stringResource(R.string.plugins_restore_title)) },
            text = { Text(stringResource(R.string.plugins_restore_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestore = false
                        apply(onRestoreBackup)
                    },
                ) {
                    Text(stringResource(R.string.plugins_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestore = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
