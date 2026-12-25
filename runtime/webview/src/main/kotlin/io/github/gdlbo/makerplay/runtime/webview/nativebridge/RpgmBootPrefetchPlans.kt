package io.github.gdlbo.makerplay.runtime.webview.nativebridge

import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.SystemJsonMetadata
import io.github.gdlbo.makerplay.vfs.VfsOpenResult

/**
 * Boot dependencies only; unrelated maps, pictures and audio remain demand-loaded.
 *
 * Callers that mounted the game pass the [SystemJsonMetadata] parsed during
 * mount, so System.json is read and parsed once per launch. Without it the
 * plans fall back to reading the file themselves (one parse per plan).
 */
internal object RpgmBootPrefetchPlans {
    fun plaintextHotPaths(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata? = null,
    ): List<String> {
        val paths = linkedSetOf(
            "data/System.json", "data/CommonEvents.json", "data/MapInfos.json",
            "data/Actors.json", "data/Classes.json", "data/Skills.json", "data/Items.json",
            "data/Weapons.json", "data/Armors.json", "data/Enemies.json", "data/Troops.json",
            "data/States.json", "data/Animations.json", "data/Tilesets.json",
        )
        val startMap = system(fileSystem, systemMetadata)?.startMapId ?: 1
        if (startMap > 0) paths += "data/Map${startMap.toString().padStart(3, '0')}.json"
        return paths.filter { fileSystem.resolve(it) != null }
    }

    fun mediaLogicalPaths(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata? = null,
    ): List<String> {
        val paths = linkedSetOf("img/system/Window.png", "img/system/IconSet.png")
        system(fileSystem, systemMetadata)?.let { system ->
            fun addImage(name: String?, directory: String) {
                name?.takeIf(String::isNotBlank)?.let {
                    paths += "$directory/$it.png"
                }
            }
            addImage(system.title1Name, "img/titles1")
            addImage(system.title2Name, "img/titles2")
            system.titleBgm?.name?.takeIf(String::isNotBlank)
                ?.let { paths += "audio/bgm/$it.ogg" }
        }
        return paths.filter { fileSystem.resolve(it) != null }
    }

    fun encryptedLogicalPaths(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata? = null,
    ): List<String> =
        mediaLogicalPaths(fileSystem, systemMetadata)
            .filter { fileSystem.resolve(it)?.codecId != null }

    fun plaintextMediaPaths(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata? = null,
    ): List<String> =
        mediaLogicalPaths(fileSystem, systemMetadata)
            .filter { fileSystem.resolve(it)?.codecId == null }

    fun readEncryptionKey(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata? = null,
    ): String? =
        system(fileSystem, systemMetadata)?.encryptionKey
            ?.takeIf { it.length == 32 && it.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' } }

    private fun system(
        fileSystem: GameFileSystem,
        systemMetadata: SystemJsonMetadata?,
    ): SystemJsonMetadata? = systemMetadata ?: runCatching {
        val opened = fileSystem.open("data/System.json") as? VfsOpenResult.Found ?: return null
        opened.stream.use { stream ->
            if (opened.contentLength > 1024 * 1024) return null
            SystemJsonMetadata.parse(stream.bufferedReader().readText())
        }
    }.getOrNull()
}
