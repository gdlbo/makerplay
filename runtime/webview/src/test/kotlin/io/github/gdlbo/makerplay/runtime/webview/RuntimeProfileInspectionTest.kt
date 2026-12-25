package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.fixtures.RpgMakerFixtureGenerator
import io.github.gdlbo.makerplay.runtime.api.DeploymentLayout
import io.github.gdlbo.makerplay.runtime.api.EngineFingerprint
import io.github.gdlbo.makerplay.runtime.api.FingerprintEngine
import io.github.gdlbo.makerplay.runtime.api.FingerprintValue
import io.github.gdlbo.makerplay.runtime.api.RequirementStatus
import io.github.gdlbo.makerplay.runtime.api.RuntimeEngineMode
import io.github.gdlbo.makerplay.runtime.api.RuntimeSettings
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeProfileInspectionTest {
    private val inspector = DeploymentInspector()

    @Test
    fun `inspection scheduler has one worker and bounded queue`() {
        assertEquals(1 to 8, DeploymentInspector.inspectionSchedulerBounds())
    }

    @Test
    fun `inspect detects MZ root layout versions plugins and package requirements`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/rmmz_core.js" to "Utils.RPGMAKER_VERSION = '1.8.0'; PIXI.VERSION = '5.3.0';".encodeToByteArray(),
                "package.json" to """{"main":"index.html","node-main":"main.js","nwjs":"0.72","chromium":"110"}""".encodeToByteArray(),
                "js/plugins/FixturePlugin.js" to "require('x'); nw.Window.get(); require('bindings')".encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(FingerprintEngine.MZ, fingerprint.engine)
            assertEquals(DeploymentLayout.ROOT, fingerprint.deploymentLayout)
            assertEquals(FingerprintValue.Known("1.8.0"), fingerprint.coreVersion)
            assertEquals(FingerprintValue.Known(5), fingerprint.pixiMajor)
            assertEquals(listOf("FixturePlugin"), fingerprint.plugins)
            assertEquals(FingerprintValue.Known("index.html"), fingerprint.packageMetadata!!.main)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.commonJs)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.nwJs)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.nativeAddons)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `inspect detects MV www layout and unsupported process APIs`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mvInWww() + mapOf(
                "www/js/rpg_core.js" to "Utils.RPGMAKER_VERSION = '1.6.2';".encodeToByteArray(),
                "www/js/plugins.js" to "var ${'$'}plugins = [{\"name\":\"Desktop\",\"status\":true}];".encodeToByteArray(),
                "www/js/plugins/Desktop.js" to "require('child_process'); process.spawn('x')".encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(FingerprintEngine.MV, fingerprint.engine)
            assertEquals(DeploymentLayout.WWW, fingerprint.deploymentLayout)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.unsupportedProcessApis)
            assertEquals(FingerprintValue.UNKNOWN, fingerprint.pixiMajor)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `malformed and oversized metadata remains unknown`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "package.json" to "{".encodeToByteArray(),
                "js/plugins.js" to ByteArray(256 * 1024 + 1),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(FingerprintValue.Known("1.8.0"), fingerprint.coreVersion)
            assertEquals(RequirementStatus.UNKNOWN, fingerprint.commonJs)
            assertTrue(fingerprint.packageMetadata != null)
            assertEquals(FingerprintValue.UNKNOWN, fingerprint.packageMetadata!!.main)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `malformed plugin manifest leaves plugin-derived requirements unknown`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + ("js/plugins.js" to "var ${'$'}plugins = [".encodeToByteArray()),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(RequirementStatus.UNKNOWN, fingerprint.commonJs)
            assertEquals(RequirementStatus.UNKNOWN, fingerprint.nativeAddons)
            assertEquals(RequirementStatus.UNKNOWN, fingerprint.unsupportedProcessApis)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `marker substrings inside longer words do not count as requirements`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/rmmz_core.js" to "Utils.RPGMAKER_VERSION = '1.8.0';".encodeToByteArray(),
                "package.json" to "{}".encodeToByteArray(),
                "js/plugins.js" to "var ${'$'}plugins = [{\"name\":\"Probe\",\"status\":true}];".encodeToByteArray(),
                "js/plugins/Probe.js" to (
                    "var required = 1; xwindow; windowx; xnw.Window; xprocess.spawn(); " +
                        "DataManagerX; clusterX; module.exportsX = 1;"
                    ).encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertTrue(fingerprint.requiredGlobals.isEmpty())
            assertEquals(RequirementStatus.NOT_DETECTED, fingerprint.storageStyle)
            assertEquals(RequirementStatus.NOT_DETECTED, fingerprint.commonJs)
            assertEquals(RequirementStatus.NOT_DETECTED, fingerprint.nwJs)
            assertEquals(RequirementStatus.NOT_DETECTED, fingerprint.unsupportedProcessApis)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `whole word markers and call shapes count as requirements`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/rmmz_core.js" to "Utils.RPGMAKER_VERSION = '1.8.0';".encodeToByteArray(),
                "package.json" to "{}".encodeToByteArray(),
                "js/plugins.js" to "var ${'$'}plugins = [{\"name\":\"Probe\",\"status\":true}];".encodeToByteArray(),
                "js/plugins/Probe.js" to (
                    "window.document; localStorage; process.spawnX(); nw.Window; " +
                        "module.exports = {}; require ('x');"
                    ).encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(
                setOf("window", "document", "localStorage", "nw", "process"),
                fingerprint.requiredGlobals.toSet(),
            )
            assertEquals(RequirementStatus.REQUIRED, fingerprint.storageStyle)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.commonJs)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.nwJs)
            assertEquals(RequirementStatus.REQUIRED, fingerprint.unsupportedProcessApis)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `manifest with non object element is unreliable and yields no plugins`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/plugins.js" to "var ${'$'}plugins = [{\"name\":\"Probe\",\"status\":true}, 42];".encodeToByteArray(),
                "js/plugins/Probe.js" to "require('x');".encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertTrue(fingerprint.plugins.isEmpty())
            assertEquals(RequirementStatus.UNKNOWN, fingerprint.commonJs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `reliable manifest with mistyped fields yields no plugins but known requirements`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/rmmz_core.js" to "Utils.RPGMAKER_VERSION = '1.8.0';".encodeToByteArray(),
                "package.json" to "{}".encodeToByteArray(),
                "js/plugins.js" to "var ${'$'}plugins = [{\"name\":\"Probe\",\"status\":{}}];".encodeToByteArray(),
                "js/plugins/Probe.js" to "require('x');".encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertTrue(fingerprint.plugins.isEmpty())
            // The manifest itself parsed as an array of objects, so the
            // absence of plugin sources is a fact, not an unknown.
            assertEquals(RequirementStatus.NOT_DETECTED, fingerprint.commonJs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `disabled plugins are filtered from the manifest`() = runBlocking {
        val root = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/plugins.js" to (
                    "var ${'$'}plugins = [{\"name\":\"On\",\"status\":true}," +
                        "{\"name\":\"Off\",\"status\":false},{\"name\":\"On\",\"status\":true}];"
                    ).encodeToByteArray(),
            ),
        )
        try {
            val fingerprint = inspector.inspect(fileSystem(root))
            assertEquals(listOf("On"), fingerprint.plugins)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `profile resolution is deterministic and retains existing save selection`() {
        val fingerprint = EngineFingerprint(
            engine = FingerprintEngine.MZ,
            mzNativeSaves = RequirementStatus.REQUIRED,
        )
        val settings = RuntimeSettings(engineMode = RuntimeEngineMode.AUTO)
        val first = RuntimeProfileResolver.resolve(fingerprint, settings)
        val second = RuntimeProfileResolver.resolve(fingerprint, settings)

        assertEquals(first, second)
        assertEquals(RuntimeEngineMode.MZ, first.selectedEngine)
        assertTrue(first.useMzNativeSaves)
    }

    @Test
    fun `profile resolution records forced modes unknown capability facts and module reasons`() {
        val fingerprint = EngineFingerprint(
            engine = FingerprintEngine.UNKNOWN,
            deploymentLayout = DeploymentLayout.WWW,
            commonJs = RequirementStatus.REQUIRED,
            nwJs = RequirementStatus.NOT_DETECTED,
            nativeAddons = RequirementStatus.REQUIRED,
            unsupportedProcessApis = RequirementStatus.REQUIRED,
            mvNativeSaves = RequirementStatus.REQUIRED,
            plugins = io.github.gdlbo.makerplay.runtime.api.ImmutableList.copyOf(listOf("DesktopPlugin")),
        )
        val profile = RuntimeProfileResolver.resolve(
            fingerprint,
            RuntimeSettings(engineMode = RuntimeEngineMode.MV, legacyCompatibility = false)
        )

        assertEquals(RuntimeEngineMode.MV, profile.selectedEngine)
        assertTrue(profile.useMvNativeSaves)
        assertEquals("enabled:deployment=WWW", profile.moduleDecisions["layout"])
        assertEquals(
            "enabled:commonjs=required,nw=not_detected,desktop=unknown,package=false",
            profile.moduleDecisions["common-js"],
        )
        assertEquals("required:detected-native-addon", profile.moduleDecisions["native-addons"])
        assertEquals("required:detected-process-api", profile.moduleDecisions["unsupported-process"])
        assertEquals("disabled:user-setting", profile.moduleDecisions["legacy"])
    }

    @Test
    fun `commonjs bundle gate skips only a positively scanned plain web game`() = runBlocking {
        val plain = fixtureRoot(RpgMakerFixtureGenerator.mz())
        val desktop = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "package.json" to """{"main":"index.html"}""".encodeToByteArray(),
            ),
        )
        val fsOnly = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/plugins/FixturePlugin.js" to "require('fs');".encodeToByteArray(),
            ),
        )
        val electron = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/plugins/FixturePlugin.js" to "require('electron');".encodeToByteArray(),
            ),
        )
        val mainRequire = fixtureRoot(
            RpgMakerFixtureGenerator.mz() + mapOf(
                "js/main.js" to "require('fs');".encodeToByteArray(),
            ),
        )
        try {
            val plainPrint = inspector.inspect(fileSystem(plain))
            assertEquals(RequirementStatus.NOT_DETECTED, plainPrint.commonJs)
            assertEquals(RequirementStatus.NOT_DETECTED, plainPrint.desktopModules)
            assertFalse(plainPrint.needsCommonJsBundle())
            assertFalse(plainPrint.needsDesktopShims())

            val desktopPrint = inspector.inspect(fileSystem(desktop))
            assertTrue(desktopPrint.needsCommonJsBundle())
            assertTrue(desktopPrint.needsDesktopShims())

            // fs-only plugin: bundle yes, desktop shims no.
            val fsPrint = inspector.inspect(fileSystem(fsOnly))
            assertTrue(fsPrint.needsCommonJsBundle())
            assertFalse(fsPrint.needsDesktopShims())

            val electronPrint = inspector.inspect(fileSystem(electron))
            assertEquals(RequirementStatus.REQUIRED, electronPrint.desktopModules)
            assertTrue(electronPrint.needsDesktopShims())

            // require() in the entry script counts even with clean plugins.
            val mainPrint = inspector.inspect(fileSystem(mainRequire))
            assertEquals(RequirementStatus.REQUIRED, mainPrint.commonJs)
            assertTrue(mainPrint.needsCommonJsBundle())
        } finally {
            listOf(plain, desktop, fsOnly, electron, mainRequire).forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun `commonjs gate keeps the bundle when the scan is unknown`() {
        // Default fingerprint: everything UNKNOWN, as for smoke/unavailable.
        assertTrue(EngineFingerprint().needsCommonJsBundle())
        assertTrue(EngineFingerprint().needsDesktopShims())
        val unknownManifest = EngineFingerprint(
            commonJs = RequirementStatus.UNKNOWN,
            nwJs = RequirementStatus.NOT_DETECTED,
            nativeAddons = RequirementStatus.NOT_DETECTED,
            unsupportedProcessApis = RequirementStatus.NOT_DETECTED,
            desktopModules = RequirementStatus.NOT_DETECTED,
        )
        assertTrue(unknownManifest.needsCommonJsBundle())
        assertFalse(unknownManifest.needsDesktopShims())
    }

    private fun fileSystem(root: File) = GameFileSystem(GameFileIndex.build(root))

    private fun fixtureRoot(files: Map<String, ByteArray>): File =
        Files.createTempDirectory("makerplay-profile").toFile().also { root ->
            files.forEach { (path, bytes) ->
                File(root, path).apply {
                    parentFile?.mkdirs()
                    writeBytes(bytes)
                }
            }
        }
}
