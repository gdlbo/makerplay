package io.github.gdlbo.makerplay.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gdlbo.makerplay.runtime.api.RuntimeEngineMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeOrientation
import io.github.gdlbo.makerplay.runtime.api.RuntimeScaleMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.runtime.api.SUPPORTED_FPS_LIMITS
import io.github.gdlbo.makerplay.translator.TranslatorConfig

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    themeAccent: ThemeAccent = ThemeAccent.SYSTEM,
    onThemeAccentChange: (ThemeAccent) -> Unit = {},
    defaultGameFolder: String,
    onDefaultGameFolderChange: (String) -> Unit,
    onChooseDefaultGameFolder: () -> Unit,
    defaultInstallDirect: Boolean,
    onDefaultInstallDirectChange: (Boolean) -> Unit,
    runtimeSettings: RuntimeSettings,
    onRuntimeSettingsChange: (RuntimeSettings) -> Unit,
    hasCustomDefaultControllerLayout: Boolean = false,
    onEditDefaultControllerLayout: () -> Unit = {},
    onResetDefaultControllerLayout: () -> Unit = {},
    translatorConfig: TranslatorConfig = TranslatorConfig(),
    onTranslatorConfigChange: (TranslatorConfig) -> Unit = {},
    onTestTranslator: suspend (TranslatorConfig) -> List<String> = { emptyList() },
    onBack: () -> Unit,
) {
    var confirmResetDefaultController by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)

    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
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
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingsSection(stringResource(R.string.appearance_section))
                SettingsCard {
                    ChoiceSetting(
                        title = stringResource(R.string.app_theme),
                        values = ThemeMode.entries,
                        selected = themeMode,
                        label = { mode ->
                            stringResource(
                                when (mode) {
                                    ThemeMode.SYSTEM -> R.string.theme_system
                                    ThemeMode.LIGHT -> R.string.theme_light
                                    ThemeMode.DARK -> R.string.theme_dark
                                },
                            )
                        },
                        onSelected = onThemeModeChange,
                    )
                    ChoiceSetting(
                        title = stringResource(R.string.app_theme_accent),
                        values = ThemeAccent.entries,
                        selected = themeAccent,
                        label = { accent ->
                            stringResource(
                                when (accent) {
                                    ThemeAccent.SYSTEM -> R.string.theme_accent_system
                                    ThemeAccent.VIOLET -> R.string.theme_accent_violet
                                    ThemeAccent.TEAL -> R.string.theme_accent_teal
                                    ThemeAccent.AMBER -> R.string.theme_accent_amber
                                    ThemeAccent.ROSE -> R.string.theme_accent_rose
                                    ThemeAccent.AMOLED -> R.string.theme_accent_amoled
                                },
                            )
                        },
                        onSelected = onThemeAccentChange,
                    )
                }

                SettingsSection(stringResource(R.string.library_section))
                SettingsCard {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onChooseDefaultGameFolder),
                        leadingContent = {
                            SettingsIconTile { Icon(Icons.Default.FolderOpen, contentDescription = null) }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.default_game_folder))
                        },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    defaultGameFolder.ifBlank {
                                        stringResource(R.string.default_game_folder_example)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.MiddleEllipsis,
                                )
                                Text(
                                    stringResource(R.string.default_game_folder_description),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (defaultGameFolder.isNotEmpty()) {
                                    IconButton(
                                        onClick = { onDefaultGameFolderChange("") },
                                    ) {
                                        Icon(
                                            Icons.Default.Clear,
                                            contentDescription = stringResource(R.string.clear_default_game_folder),
                                        )
                                    }
                                }
                                SettingsChevron()
                            }
                        },
                    )
                    ChoiceSetting(
                        title = stringResource(R.string.default_import_mode),
                        values = listOf(false, true),
                        selected = defaultInstallDirect,
                        label = { mode ->
                            stringResource(
                                if (mode) R.string.default_direct_mode else R.string.default_copy_mode,
                            )
                        },
                        onSelected = onDefaultInstallDirectChange,
                    )
                }

                SettingsSection(stringResource(R.string.default_controller_section))
                Text(
                    stringResource(R.string.default_controller_description),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingsCard {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onEditDefaultControllerLayout),
                        leadingContent = {
                            SettingsIconTile { Icon(Icons.Default.SportsEsports, contentDescription = null) }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.default_controller_layout))
                        },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (hasCustomDefaultControllerLayout) {
                                        R.string.default_controller_layout_custom
                                    } else {
                                        R.string.default_controller_layout_builtin
                                    },
                                ),
                            )
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (hasCustomDefaultControllerLayout) {
                                    IconButton(
                                        onClick = { confirmResetDefaultController = true },
                                    ) {
                                        Icon(
                                            Icons.Default.RestartAlt,
                                            contentDescription = stringResource(
                                                R.string.reset_default_controller_layout,
                                            ),
                                        )
                                    }
                                }
                                SettingsChevron()
                            }
                        },
                    )
                }

                SettingsSection(stringResource(R.string.default_game_settings_section))
                Text(
                    stringResource(R.string.default_game_settings_description),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                RuntimeSettingsOptions(runtimeSettings, onRuntimeSettingsChange)
                TranslatorSettingsSection(
                    config = translatorConfig,
                    onConfigChange = onTranslatorConfigChange,
                    onTestConnection = onTestTranslator,
                )
            }
        }
    }
    if (confirmResetDefaultController) {
        AlertDialog(
            onDismissRequest = { confirmResetDefaultController = false },
            title = { Text(stringResource(R.string.reset_default_controller_title)) },
            text = { Text(stringResource(R.string.reset_default_controller_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetDefaultController = false
                        onResetDefaultControllerLayout()
                    },
                ) {
                    Text(stringResource(R.string.reset_default_controller_layout))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetDefaultController = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameSettingsScreen(
    gameTitle: String,
    isWolfGame: Boolean = false,
    useCommonSettings: Boolean,
    commonSettings: RuntimeSettings,
    customSettings: RuntimeSettings,
    gameFolderPath: String? = null,
    onUseCommonSettingsChange: (Boolean) -> Unit,
    onCustomSettingsChange: (RuntimeSettings) -> Unit,
    onSaveAsAppDefault: (RuntimeSettings) -> Unit = {},
    onShowInFileManager: () -> Unit = {},
    onOpenInExternalFileManager: () -> Unit = {},
    onOpenPlugins: () -> Unit = {},
    translationState: GameTranslationState? = null,
    onGenerateTranslation: () -> Unit = {},
    onCancelTranslation: () -> Unit = {},
    onExportTranslation: () -> Unit = {},
    onClearTranslation: () -> Unit = {},
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.game_settings_title, gameTitle),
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
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!gameFolderPath.isNullOrBlank()) {
                    SettingsCard {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(stringResource(R.string.game_folder)) },
                            supportingContent = {
                                Text(
                                    gameFolderPath,
                                    maxLines = 3,
                                    overflow = TextOverflow.MiddleEllipsis,
                                )
                            },
                        )
                        TextButton(
                            onClick = onShowInFileManager,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null)
                            Text(
                                stringResource(R.string.show_in_file_manager),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        TextButton(
                            onClick = onOpenInExternalFileManager,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                            Text(
                                stringResource(R.string.open_in_file_manager),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
                if (!isWolfGame) {
                    SettingsCard {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenPlugins),
                            leadingContent = {
                                Icon(Icons.Default.Extension, contentDescription = null)
                            },
                            headlineContent = {
                                Text(stringResource(R.string.plugins_entry))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.plugins_entry_description))
                            },
                            trailingContent = { SettingsChevron() },
                        )
                    }
                }
                if (!isWolfGame && translationState != null) {
                    GameTranslationSection(
                        state = translationState,
                        onGenerate = onGenerateTranslation,
                        onCancelGenerate = onCancelTranslation,
                        onExport = onExportTranslation,
                        onClear = onClearTranslation,
                    )
                }
                SettingsCard {
                    ToggleSetting(
                        title = stringResource(R.string.use_common_settings),
                        description = stringResource(R.string.use_common_settings_description),
                        checked = useCommonSettings,
                        onCheckedChange = onUseCommonSettingsChange,
                    )
                }
                if (!useCommonSettings) {
                    TextButton(
                        onClick = { onSaveAsAppDefault(customSettings) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.save_as_app_default))
                    }
                    RuntimeSettingsOptions(
                        customSettings,
                        onCustomSettingsChange,
                        isWolfGame = isWolfGame
                    )
                } else {
                    Text(
                        stringResource(
                            R.string.common_settings_summary,
                            commonSettings.fpsLimit?.let { stringResource(R.string.fps_value, it) }
                                ?: stringResource(R.string.fps_auto),
                        ),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.RuntimeSettingsOptions(
    runtimeSettings: RuntimeSettings,
    onRuntimeSettingsChange: (RuntimeSettings) -> Unit,
    isWolfGame: Boolean = false,
) {
    // WOLF games run on the native backend: Chromium WebView options do not
    // apply and are hidden entirely.

    SettingsSection(stringResource(R.string.display_section))
    SettingsCard {
        ChoiceSetting(
            title = stringResource(R.string.orientation),
            values = RuntimeOrientation.entries,
            selected = runtimeSettings.orientation,
            label = { orientation ->
                stringResource(
                    when (orientation) {
                        RuntimeOrientation.AUTO -> R.string.orientation_auto
                        RuntimeOrientation.PORTRAIT -> R.string.orientation_portrait
                        RuntimeOrientation.LANDSCAPE -> R.string.orientation_landscape
                    },
                )
            },
            onSelected = { onRuntimeSettingsChange(runtimeSettings.copy(orientation = it)) },
        )
        ChoiceSetting(
            title = stringResource(R.string.scale_mode),
            values = RuntimeScaleMode.entries,
            selected = runtimeSettings.scaleMode,
            label = { mode ->
                stringResource(
                    when (mode) {
                        RuntimeScaleMode.FIT -> R.string.scale_fit
                        RuntimeScaleMode.INTEGER -> R.string.scale_integer
                        RuntimeScaleMode.STRETCH -> R.string.scale_stretch
                    },
                )
            },
            onSelected = { onRuntimeSettingsChange(runtimeSettings.copy(scaleMode = it)) },
        )
        ToggleSetting(
            title = stringResource(R.string.pixel_smoothing),
            description = stringResource(R.string.pixel_smoothing_description),
            checked = runtimeSettings.pixelSmoothing,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(pixelSmoothing = it)) },
        )
        ToggleSetting(
            title = stringResource(R.string.immersive_mode),
            description = stringResource(R.string.immersive_mode_description),
            checked = runtimeSettings.immersiveMode,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(immersiveMode = it)) },
        )
    }

    SettingsSection(stringResource(R.string.playback_section))
    SettingsCard {
        ToggleSetting(
            title = stringResource(R.string.pause_on_background),
            description = stringResource(R.string.pause_on_background_description),
            checked = runtimeSettings.pauseOnBackground,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(pauseOnBackground = it)) },
        )
        ToggleSetting(
            title = stringResource(R.string.game_vibration),
            description = stringResource(R.string.game_vibration_description),
            checked = runtimeSettings.vibrationEnabled,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(vibrationEnabled = it)) },
        )
    }

    if (!isWolfGame) {
        SettingsSection(stringResource(R.string.compatibility_section))
        SettingsCard {
            ChoiceSetting(
                title = stringResource(R.string.engine_mode),
                values = RuntimeEngineMode.entries,
                selected = runtimeSettings.engineMode,
                label = { mode ->
                    stringResource(
                        when (mode) {
                            RuntimeEngineMode.AUTO -> R.string.engine_auto
                            RuntimeEngineMode.MV -> R.string.engine_mv
                            RuntimeEngineMode.MZ -> R.string.engine_mz
                        },
                    )
                },
                onSelected = { onRuntimeSettingsChange(runtimeSettings.copy(engineMode = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.webgl_enabled),
                description = stringResource(R.string.webgl_description),
                checked = runtimeSettings.webGlEnabled,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(webGlEnabled = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.force_webgl2),
                description = stringResource(R.string.force_webgl2_description),
                checked = runtimeSettings.forceWebGl2,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(forceWebGl2 = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.force_will_read_frequently),
                description = stringResource(R.string.force_will_read_frequently_description),
                checked = runtimeSettings.forceWillReadFrequently,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(forceWillReadFrequently = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.nwjs_api),
                description = stringResource(R.string.nwjs_api_description),
                checked = runtimeSettings.nwJsApiEnabled,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(nwJsApiEnabled = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.external_modules),
                description = stringResource(R.string.external_modules_description),
                checked = runtimeSettings.externalModulesEnabled,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(externalModulesEnabled = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.desktop_mode),
                description = stringResource(R.string.desktop_mode_description),
                checked = runtimeSettings.desktopMode,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(desktopMode = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.bitmap_downscale),
                description = stringResource(R.string.bitmap_downscale_description),
                checked = runtimeSettings.bitmapDownscaleEnabled,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(bitmapDownscaleEnabled = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.use_pixi5),
                description = stringResource(R.string.use_pixi5_description),
                checked = runtimeSettings.usePixi5,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(usePixi5 = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.replace_core_script),
                description = stringResource(R.string.replace_core_script_description),
                checked = runtimeSettings.replaceCoreScript,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(replaceCoreScript = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.legacy_compatibility),
                description = stringResource(R.string.legacy_compatibility_description),
                checked = runtimeSettings.legacyCompatibility,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(legacyCompatibility = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.file_system_sandbox),
                description = stringResource(R.string.file_system_sandbox_description),
                checked = runtimeSettings.fileSystemSandboxEnabled,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(fileSystemSandboxEnabled = it)) },
            )
            ToggleSetting(
                title = stringResource(R.string.translator_mod),
                description = stringResource(R.string.translator_mod_description),
                checked = runtimeSettings.translatorModEnabled,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(translatorModEnabled = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.translator_runtime),
                description = stringResource(R.string.translator_runtime_description),
                checked = runtimeSettings.translatorRuntimeEnabled,
                onCheckedChange = {
                    onRuntimeSettingsChange(runtimeSettings.copy(translatorRuntimeEnabled = it))
                },
            )
            ToggleSetting(
                title = stringResource(R.string.ignore_missing_files),
                description = stringResource(R.string.ignore_missing_files_description),
                checked = runtimeSettings.ignoreMissingFiles,
                onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(ignoreMissingFiles = it)) },
            )
        }
        Text(
            stringResource(R.string.compatibility_restart_description),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SettingsSection(stringResource(R.string.performance_section))
    SettingsCard {
        ChoiceSetting(
            title = stringResource(R.string.fps_limit),
            values = listOf<Int?>(null) + SUPPORTED_FPS_LIMITS,
            selected = runtimeSettings.fpsLimit,
            label = { value ->
                value?.let { stringResource(R.string.fps_value, it) }
                    ?: stringResource(R.string.fps_auto)
            },
            onSelected = { onRuntimeSettingsChange(runtimeSettings.copy(fpsLimit = it)) },
        )
        ToggleSetting(
            title = stringResource(R.string.record_logs),
            description = stringResource(R.string.record_logs_description),
            checked = runtimeSettings.recordLogs,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(recordLogs = it)) },
        )
        ToggleSetting(
            title = stringResource(R.string.show_fps_counter),
            description = stringResource(R.string.show_fps_counter_description),
            checked = runtimeSettings.showFpsCounter,
            onCheckedChange = { onRuntimeSettingsChange(runtimeSettings.copy(showFpsCounter = it)) },
        )
    }

    SettingsSection(stringResource(R.string.runtime_modules_section))
    Text(
        stringResource(R.string.runtime_modules_description),
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SettingsCard {
        if (!isWolfGame) {
            ToggleSetting(
                title = stringResource(R.string.module_steam),
                description = stringResource(R.string.module_steam_description),
                checked = runtimeSettings.modules.steamCompatibility,
                onCheckedChange = {
                    onRuntimeSettingsChange(
                        runtimeSettings.copy(
                            modules = runtimeSettings.modules.copy(
                                steamCompatibility = it
                            )
                        ),
                    )
                },
            )
            ToggleSetting(
                title = stringResource(R.string.limit_background_load),
                description = stringResource(R.string.limit_background_load_description),
                checked = runtimeSettings.modules.limitWorkerCount,
                onCheckedChange = {
                    onRuntimeSettingsChange(
                        runtimeSettings.copy(modules = runtimeSettings.modules.copy(limitWorkerCount = it)),
                    )
                },
            )
            ToggleSetting(
                title = stringResource(R.string.module_performance),
                description = stringResource(R.string.module_performance_description),
                checked = runtimeSettings.modules.performanceOptimization,
                onCheckedChange = {
                    onRuntimeSettingsChange(
                        runtimeSettings.copy(
                            modules = runtimeSettings.modules.copy(performanceOptimization = it),
                        ),
                    )
                },
            )
            ToggleSetting(
                title = stringResource(R.string.module_visual_boosts),
                description = stringResource(R.string.module_visual_boosts_description),
                checked = runtimeSettings.modules.visualBoosts,
                onCheckedChange = {
                    onRuntimeSettingsChange(
                        runtimeSettings.copy(
                            modules = runtimeSettings.modules.copy(visualBoosts = it),
                        ),
                    )
                },
            )
        }
        ToggleSetting(
            title = stringResource(R.string.module_cheats),
            description = stringResource(R.string.module_cheats_description),
            checked = runtimeSettings.modules.cheatBridge,
            onCheckedChange = {
                onRuntimeSettingsChange(
                    runtimeSettings.copy(
                        modules = runtimeSettings.modules.copy(
                            cheatBridge = it
                        )
                    )
                )
            },
        )
        ToggleSetting(
            title = stringResource(R.string.module_diagnostics),
            description = stringResource(R.string.module_diagnostics_description),
            checked = runtimeSettings.modules.diagnosticsBridge,
            onCheckedChange = {
                onRuntimeSettingsChange(
                    runtimeSettings.copy(modules = runtimeSettings.modules.copy(diagnosticsBridge = it)),
                )
            },
        )
    }
}

@Composable
internal fun SettingsCard(
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            content = content,
        )
    }
}

@Composable
internal fun SettingsSection(title: String) {
    Text(
        title,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> ChoiceSetting(
    title: String,
    values: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = true },
        headlineContent = { Text(title, style = MaterialTheme.typography.titleMedium) },
        supportingContent = {
            Text(label(selected), color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            SettingsChevron()
        },
    )
    if (expanded) {
        ModalBottomSheet(onDismissRequest = { expanded = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    title,
                    modifier = Modifier.padding(start = 8.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.headlineSmall,
                )
                values.forEachIndexed { index, value ->
                    val isSelected = selected == value
                    val container by animateColorAsState(
                        targetValue = if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        label = "choiceContainer",
                    )
                    val corner by animateDpAsState(
                        targetValue = if (isSelected) 16.dp else 4.dp,
                        label = "choiceCorner",
                    )
                    val shape = RoundedCornerShape(
                        topStart = if (index == 0 || isSelected) 16.dp else corner,
                        topEnd = if (index == 0 || isSelected) 16.dp else corner,
                        bottomStart = if (index == values.lastIndex || isSelected) 16.dp else corner,
                        bottomEnd = if (index == values.lastIndex || isSelected) 16.dp else corner,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(container)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = {
                                    onSelected(value)
                                    expanded = false
                                },
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Text(
                            label(value),
                            modifier = Modifier.padding(start = 12.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
internal fun ToggleSetting(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        headlineContent = { Text(title, style = MaterialTheme.typography.titleMedium) },
        supportingContent = {
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Box(
                modifier = Modifier.width(52.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Switch(
                    checked = checked,
                    onCheckedChange = null,
                    thumbContent = {
                        Icon(
                            if (checked) Icons.Default.Check else Icons.Default.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
        },
    )
}

@Composable
private fun SettingsIconTile(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.size(40.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
private fun SettingsChevron() {
    Box(
        modifier = Modifier.width(52.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}