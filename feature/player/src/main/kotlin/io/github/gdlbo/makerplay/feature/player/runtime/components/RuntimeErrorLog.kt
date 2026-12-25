package io.github.gdlbo.makerplay.feature.player.runtime.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.feature.player.R

internal data class RuntimeJsErrorUi(
    val message: String,
    val source: String,
    val line: Int,
    val count: Int = 1,
) {
    val signature: String get() = "${normalizeMessage(message)}\n$source:$line"
    val headline: String get() = message.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
}

private val repeatSuffix = Regex("""\s*\(x(\d+)\)""")

internal fun normalizeMessage(message: String): String =
    message.replace(repeatSuffix, "").trim()

internal fun reportedRepeatCount(message: String): Int =
    repeatSuffix.find(message)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1

/**
 * Folds a console error into the recent-errors list. Identical errors only
 * bump the counter: anti-crash plugins re-report the same failure every
 * frame, sometimes already aggregated as a `(x1056)` suffix.
 */
internal fun recordJavaScriptError(
    errors: List<RuntimeJsErrorUi>,
    message: String,
    source: String,
    line: Int,
    maxErrors: Int = 20,
): List<RuntimeJsErrorUi> {
    val text = message.trim()
    if (text.isEmpty()) return errors
    val incoming = RuntimeJsErrorUi(text, source.trim(), line)
    val reported = reportedRepeatCount(text)
    val existing = errors.firstOrNull { it.signature == incoming.signature }
    val merged = if (existing == null) {
        incoming.copy(count = reported)
    } else {
        existing.copy(
            message = text,
            count = maxOf(existing.count + 1, reported),
        )
    }
    return (errors.filterNot { it.signature == incoming.signature } + merged)
        .takeLast(maxErrors)
}

internal fun totalJavaScriptErrors(errors: List<RuntimeJsErrorUi>): Int =
    errors.sumOf { it.count }

/**
 * The in-game banner is for errors that plausibly stopped the game: anything
 * while it is still loading, a hard JS exception, or the same failure
 * repeating. A single benign console error only gets the toolbar badge.
 */
internal fun shouldShowRuntimeErrorChip(
    errors: List<RuntimeJsErrorUi>,
    gameReady: Boolean,
    dismissedSignature: String?,
): Boolean {
    val latest = errors.lastOrNull() ?: return false
    if (latest.signature == dismissedSignature) return false
    if (!gameReady) return true
    if (latest.count >= 10) return true
    return listOf("TypeError", "ReferenceError", "SyntaxError", "Uncaught")
        .any { latest.message.contains(it, ignoreCase = true) }
}

@Composable
internal fun RuntimeErrorChip(
    error: RuntimeJsErrorUi,
    totalCount: Int,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.widthIn(max = 420.dp),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Default.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    stringResource(R.string.runtime_error_chip, totalCount),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    error.headline,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.close),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun RuntimeErrorLogDialog(
    errors: List<RuntimeJsErrorUi>,
    logText: String?,
    logLoading: Boolean,
    logsCopied: Boolean,
    onCopyLogs: () -> Unit,
    onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.ErrorOutline, contentDescription = null) },
        title = { Text(stringResource(R.string.error_log_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.error_log_description),
                    style = MaterialTheme.typography.bodyMedium,
                )
                errors.asReversed().forEach { error ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (error.count > 1) {
                                Text(
                                    stringResource(R.string.error_repeated, error.count),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            SelectionContainer {
                                Text(
                                    error.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            val location = listOfNotNull(
                                error.source.takeIf { it.isNotBlank() },
                                error.line.takeIf { it > 0 }?.toString(),
                            ).joinToString(":")
                            if (location.isNotBlank()) {
                                Text(
                                    location,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
                Text(
                    stringResource(R.string.runtime_logs),
                    style = MaterialTheme.typography.labelLarge,
                )
                when {
                    logLoading -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 3.dp)
                        Text(stringResource(R.string.preparing_crash_report))
                    }

                    logText.isNullOrBlank() -> Text(
                        stringResource(R.string.logs_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                    )

                    else -> Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        SelectionContainer {
                            Text(
                                logText,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onCopyLogs) {
                Icon(Icons.Default.ContentCopy, contentDescription = null)
                Text(
                    stringResource(if (logsCopied) R.string.logs_copied else R.string.copy_logs),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onRestart) {
                    Text(stringResource(R.string.restart_game))
                }
                FilledTonalButton(onClick = onDismiss) {
                    Text(stringResource(R.string.continue_playing))
                }
            }
        },
    )
}
