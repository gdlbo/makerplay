package io.github.gdlbo.makerplay.feature.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.translator.TRANSLATOR_LANGUAGES
import io.github.gdlbo.makerplay.translator.TRANSLATOR_PRESETS
import io.github.gdlbo.makerplay.translator.TranslatorConfig
import io.github.gdlbo.makerplay.translator.formatGlossary
import io.github.gdlbo.makerplay.translator.parseGlossary
import kotlinx.coroutines.launch

/**
 * Global translator settings: provider preset, endpoint, key, model,
 * languages, glossary. Per-game on/off lives in the runtime settings;
 * mod generation lives on the game settings screen.
 */
@Composable
internal fun ColumnScope.TranslatorSettingsSection(
    config: TranslatorConfig,
    onConfigChange: (TranslatorConfig) -> Unit,
    onTestConnection: suspend (TranslatorConfig) -> List<String>,
) {
    val scope = rememberCoroutineScope()
    var testState by remember { mutableStateOf<TranslatorTestState>(TranslatorTestState.Idle) }

    SettingsSection(stringResource(R.string.translator_section))
    Text(
        stringResource(R.string.translator_description),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SettingsCard {
        ChoiceSetting(
            title = stringResource(R.string.translator_preset),
            values = TRANSLATOR_PRESETS,
            selected = TRANSLATOR_PRESETS.firstOrNull { it.baseUrl == config.baseUrl }
                ?: TRANSLATOR_PRESETS.last(),
            label = { it.displayName },
            onSelected = { preset ->
                onConfigChange(
                    config.copy(
                        baseUrl = preset.baseUrl.ifBlank { config.baseUrl },
                        model = preset.defaultModel.ifBlank { config.model },
                        contextLimitTokens = preset.contextLimitTokens,
                        maxOutputTokens = preset.maxOutputTokens,
                    ),
                )
            },
        )
        TextSetting(
            title = stringResource(R.string.translator_base_url),
            value = config.baseUrl,
            onValueChange = { onConfigChange(config.copy(baseUrl = it)) },
        )
        TextSetting(
            title = stringResource(R.string.translator_api_key),
            value = config.apiKey,
            description = stringResource(R.string.translator_api_key_hint),
            password = true,
            onValueChange = { onConfigChange(config.copy(apiKey = it)) },
        )
        TextSetting(
            title = stringResource(R.string.translator_model),
            value = config.model,
            onValueChange = { onConfigChange(config.copy(model = it)) },
        )
        TextSetting(
            title = stringResource(R.string.translator_context_limit),
            value = config.contextLimitTokens.toString(),
            description = stringResource(R.string.translator_context_limit_hint),
            onValueChange = { value ->
                value.filter { it.isDigit() }.toIntOrNull()
                    ?.coerceIn(2_048, 4_000_000)
                    ?.let { onConfigChange(config.copy(contextLimitTokens = it)) }
            },
        )
        TextSetting(
            title = stringResource(R.string.translator_output_limit),
            value = config.maxOutputTokens.toString(),
            description = stringResource(R.string.translator_output_limit_hint),
            onValueChange = { value ->
                value.filter { it.isDigit() }.toIntOrNull()
                    ?.coerceIn(256, 1_000_000)
                    ?.let { onConfigChange(config.copy(maxOutputTokens = it)) }
            },
        )
        ChoiceSetting(
            title = stringResource(R.string.translator_reasoning),
            values = TranslatorConfig.REASONING_EFFORTS,
            selected = config.reasoningEffort,
            label = { effort ->
                stringResource(
                    when (effort) {
                        "default" -> R.string.translator_reasoning_default
                        "none" -> R.string.translator_reasoning_none
                        "minimal" -> R.string.translator_reasoning_minimal
                        "low" -> R.string.translator_reasoning_low
                        "medium" -> R.string.translator_reasoning_medium
                        "high" -> R.string.translator_reasoning_high
                        "xhigh" -> R.string.translator_reasoning_xhigh
                        else -> R.string.translator_reasoning_max
                    },
                )
            },
            onSelected = { onConfigChange(config.copy(reasoningEffort = it)) },
        )
        ChoiceSetting(
            title = stringResource(R.string.translator_source_language),
            values = listOf(TranslatorConfig.SOURCE_AUTO) +
                TRANSLATOR_LANGUAGES.map { it.code },
            selected = config.sourceLanguage,
            label = { code ->
                if (code == TranslatorConfig.SOURCE_AUTO) {
                    stringResource(R.string.translator_language_auto)
                } else {
                    TRANSLATOR_LANGUAGES.firstOrNull { it.code == code }?.displayName ?: code
                }
            },
            onSelected = { onConfigChange(config.copy(sourceLanguage = it)) },
        )
        ChoiceSetting(
            title = stringResource(R.string.translator_target_language),
            values = TRANSLATOR_LANGUAGES.map { it.code },
            selected = config.targetLanguage,
            label = { code ->
                TRANSLATOR_LANGUAGES.firstOrNull { it.code == code }?.displayName ?: code
            },
            onSelected = { onConfigChange(config.copy(targetLanguage = it)) },
        )
        TextSetting(
            title = stringResource(R.string.translator_glossary),
            value = formatGlossary(config.glossary),
            description = stringResource(R.string.translator_glossary_hint),
            multiline = true,
            onValueChange = { onConfigChange(config.copy(glossary = parseGlossary(it))) },
        )
        TextSetting(
            title = stringResource(R.string.translator_custom_prompt),
            value = config.customPrompt,
            description = stringResource(R.string.translator_custom_prompt_hint),
            multiline = true,
            onValueChange = { onConfigChange(config.copy(customPrompt = it)) },
        )
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = testState != TranslatorTestState.Testing) {
                    testState = TranslatorTestState.Testing
                    scope.launch {
                        testState = runCatching { onTestConnection(config) }
                            .fold(
                                onSuccess = { models -> TranslatorTestState.Ok(models) },
                                onFailure = { failure ->
                                    TranslatorTestState.Failed(
                                        failure.message ?: failure.javaClass.simpleName,
                                    )
                                },
                            )
                    }
                },
            headlineContent = {
                Text(
                    stringResource(
                        if (testState == TranslatorTestState.Testing) {
                            R.string.translator_testing
                        } else {
                            R.string.translator_test
                        },
                    ),
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            supportingContent = {
                when (val state = testState) {
                    is TranslatorTestState.Ok -> Text(
                        if (state.models.isEmpty()) {
                            stringResource(R.string.translator_test_ok_no_models)
                        } else {
                            stringResource(
                                R.string.translator_test_ok,
                                state.models.size,
                            ) + "\n" + state.models.take(5).joinToString(", ")
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    is TranslatorTestState.Failed -> Text(
                        stringResource(R.string.translator_test_failed, state.message),
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
            },
        )
    }
}

private sealed interface TranslatorTestState {
    data object Idle : TranslatorTestState
    data object Testing : TranslatorTestState
    data class Ok(val models: List<String>) : TranslatorTestState
    data class Failed(val message: String) : TranslatorTestState
}

/** State of one game's translation mod, shown on the game settings screen. */
data class GameTranslationState(
    val configured: Boolean = false,
    val modTranslatedCount: Int? = null,
    val modStringCount: Int? = null,
    val modTargetLanguage: String? = null,
    val cacheSize: Int = 0,
    /** 0..1 while generating, null when idle. */
    val progress: Float? = null,
    val progressCompleted: Int = 0,
    val progressTotal: Int = 0,
    val error: String? = null,
)

@Composable
internal fun ColumnScope.GameTranslationSection(
    state: GameTranslationState,
    onGenerate: () -> Unit,
    onCancelGenerate: () -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.translator_game_section))
    SettingsCard {
        if (!state.configured) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = {
                    Text(
                        stringResource(R.string.translator_not_configured),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
        }
        if (state.modTranslatedCount != null && state.modStringCount != null) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = {
                    Text(
                        stringResource(
                            R.string.translator_mod_ready,
                            state.modTranslatedCount,
                            state.modStringCount,
                            state.modTargetLanguage.orEmpty(),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                supportingContent = {
                    Text(
                        stringResource(R.string.translator_cache_size, state.cacheSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
        }
        val progress = state.progress
        if (progress != null) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    stringResource(
                        R.string.translator_generating,
                        state.progressCompleted,
                        state.progressTotal,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                )
            }
            TextButton(onClick = onCancelGenerate, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.translator_cancel))
            }
        } else {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = state.configured, onClick = onGenerate),
                headlineContent = {
                    Text(
                        stringResource(
                            if (state.modTranslatedCount != null) {
                                R.string.translator_regenerate
                            } else {
                                R.string.translator_generate
                            },
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                supportingContent = {
                    Text(
                        stringResource(R.string.translator_generate_description),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            if (state.modTranslatedCount != null) {
                TextButton(onClick = onExport, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.translator_export))
                }
                TextButton(
                    onClick = { confirmClear = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.translator_clear))
                }
            }
        }
        state.error?.let { error ->
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = {
                    Text(
                        stringResource(R.string.translator_failed, error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                },
            )
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.translator_clear_title)) },
            text = { Text(stringResource(R.string.translator_clear_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        onClear()
                    },
                ) {
                    Text(stringResource(R.string.translator_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun TextSetting(
    title: String,
    value: String,
    description: String? = null,
    password: Boolean = false,
    multiline: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = true },
        headlineContent = { Text(title, style = MaterialTheme.typography.titleMedium) },
        supportingContent = {
            Column {
                Text(
                    when {
                        value.isBlank() -> description.orEmpty()
                        password -> "••••••••"
                        else -> value
                    },
                    maxLines = if (multiline) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (value.isNotBlank() && description != null) {
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
    if (expanded) {
        var draft by remember(value) { mutableStateOf(value) }
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text(title) },
            text = {
                Column {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = !multiline,
                        minLines = if (multiline) 4 else 1,
                        visualTransformation = if (password) {
                            PasswordVisualTransformation()
                        } else {
                            androidx.compose.ui.text.input.VisualTransformation.None
                        },
                    )
                    if (description != null) {
                        Text(
                            description,
                            modifier = Modifier.padding(top = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onValueChange(draft.trim())
                        expanded = false
                    },
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { expanded = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
