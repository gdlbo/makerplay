package io.github.gdlbo.makerplay.feature.library.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.feature.importer.ImportPhase
import io.github.gdlbo.makerplay.feature.importer.ImportUiState
import io.github.gdlbo.makerplay.feature.library.R
import kotlinx.coroutines.delay

@Composable
internal fun ImportStatus(
    state: ImportUiState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit = {},
) {
    AnimatedVisibility(
        visible = state !is ImportUiState.Idle,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        when (state) {
            ImportUiState.Idle -> Unit
            is ImportUiState.Running -> RunningStatus(state, onCancel)
            is ImportUiState.Succeeded -> FinishedStatus(
                title = stringResource(R.string.import_completed),
                message = null,
                log = state.log,
                isError = false,
                onDismiss = onDismiss,
            )

            is ImportUiState.Failed -> FinishedStatus(
                title = stringResource(R.string.import_not_completed),
                message = state.userMessage,
                log = state.log.ifBlank { state.userMessage },
                isError = true,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
private fun RunningStatus(state: ImportUiState.Running, onCancel: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val progress = state.progress
            val fraction = when (progress.phase) {
                ImportPhase.COPYING if progress.totalBytes > 0 ->
                    (progress.copiedBytes.toFloat() / progress.totalBytes).coerceIn(0f, 1f)

                ImportPhase.COPYING if progress.totalFiles > 0 ->
                    (progress.copiedFiles.toFloat() / progress.totalFiles).coerceIn(0f, 1f)

                else -> null
            }
            Text(
                when (progress.phase) {
                    ImportPhase.SCANNING -> stringResource(
                        R.string.scanning_game_files,
                        progress.copiedFiles,
                    )

                    ImportPhase.COPYING -> stringResource(
                        R.string.importing_files,
                        ((fraction ?: 0f) * 100).toInt(),
                        progress.copiedFiles,
                        progress.totalFiles,
                    )

                    ImportPhase.FINALIZING -> stringResource(R.string.finalizing_game_import)
                },
                style = MaterialTheme.typography.titleSmall,
            )
            if (fraction == null) {
                LinearProgressIndicator(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(50)),
                )
            } else {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(50)),
                )
            }
            TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.cancel_import))
            }
        }
    }
}

@Composable
private fun FinishedStatus(
    title: String,
    message: String?,
    log: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(log) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2000)
            copied = false
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        contentColor = if (isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(12.dp),
                color = Color.White.copy(alpha = 0.18f),
                contentColor = if (isError) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (isError) Icons.Default.ErrorOutline else Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (!message.isNullOrBlank()) {
                    Text(message, style = MaterialTheme.typography.bodySmall)
                }
                if (log.isNotBlank()) {
                    FilledTonalButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(log))
                            copied = true
                        },
                        modifier = Modifier.padding(top = 6.dp),
                    ) {
                        Icon(
                            if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            stringResource(
                                if (copied) R.string.import_log_copied else R.string.copy_import_log,
                            ),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.Top)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.dismiss_import_status),
                )
            }
        }
    }
}
