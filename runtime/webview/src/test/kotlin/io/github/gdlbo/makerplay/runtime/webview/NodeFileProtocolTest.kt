package io.github.gdlbo.makerplay.runtime.webview

import android.webkit.JavascriptInterface
import io.github.gdlbo.makerplay.runtime.api.FileGameSaveStore
import io.github.gdlbo.makerplay.runtime.api.GameSaveStore
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64

class NodeFileProtocolTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun malformedReadFieldsReturnProtocolFailures() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        listOf(
            """{"v":1,"id":{},"op":"read","path":"/game/file"}""",
            """{"v":1,"id":"1","op":"read","path":[]}""",
            """{"v":1,"id":"1","op":"readRange","path":"/game/file","position":{},"size":1}""",
        ).forEach { message ->
            val result = Json.parseToJsonElement(protocol.handle(message)).jsonObject
            assertEquals("false", result.getValue("ok").jsonPrimitive.content)
        }
    }

    @Test
    fun scannedRequestsAcceptAnyFieldOrderAndUnknownFlatFields() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        val write = Json.parseToJsonElement(
            protocol.handle(
                """{"data":"${base64("payload")}","path":"/game/order.txt","op":"write","id":"s1","v":1,"note":"x","attempt":2}""",
            ),
        )
        assertTrue(write.ok())
        assertEquals("payload", readText(protocol, "/game/order.txt"))

        // String-encoded integers read through primitive content, as they
        // did through the DOM parser.
        val range = Json.parseToJsonElement(
            protocol.handle(
                """{"v":"1","id":"s2","op":"readRange","path":"/game/order.txt","position":"1","size":"3"}""",
            ),
        ).jsonObject
        assertTrue(range.ok())
        assertEquals(
            "ayl",
            Base64.getDecoder().decode(range.getValue("data").jsonPrimitive.content).decodeToString(),
        )
    }

    @Test
    fun scannedRequestsDecodeEscapedPathsAndPayloads() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        val write = Json.parseToJsonElement(
            protocol.handle(
                """{"v":1,"id":"e1","op":"write","path":"/game/esc\u0061ped.txt","data":"\u0061GVsbG8="}""",
            ),
        )
        assertTrue(write.ok())
        assertEquals("hello", readText(protocol, "/game/escaped.txt"))
    }

    @Test
    fun duplicateKeysKeepLastValueAndNestedFieldsFallBackToDom() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        val duplicate = Json.parseToJsonElement(
            protocol.handle(
                """{"v":1,"id":"d1","op":"write","path":"/game/dup.txt","data":"aGk=","op":"exists"}""",
            ),
        )
        assertTrue(duplicate.ok())
        assertFalse(duplicate.dataBoolean())

        val nested = Json.parseToJsonElement(
            protocol.handle(
                """{"v":1,"id":"n1","op":"write","path":"/game/nested.txt","data":"aGk=","meta":{"tags":[1,2]}}""",
            ),
        )
        assertTrue(nested.ok())
        assertEquals("hi", readText(protocol, "/game/nested.txt"))
    }

    @Test
    fun malformedScannedRequestsStayInvalid() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        listOf(
            """{"v":1,"id":"m1","op":"exists","path":"/game/x"} trailing""",
            """{"v":1,"id":"m1","op":"exists","path":"/game/x",}""",
            """{'v':1,'id':'m1','op':'exists','path':'/game/x'}""",
            """{"v":1e2,"id":"m1","op":"exists","path":"/game/x"}""",
            """{"v":1,"id":"m1","op":"write","path":"/game/x","data":"\q=="}""",
        ).forEach { message ->
            val result = Json.parseToJsonElement(protocol.handle(message))
            assertFalse(message, result.ok())
        }
    }

    @Test
    fun largeScannedWriteRoundTripsAndBusyExtractsId() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        val payload = ByteArray(1024 * 1024) { index -> (index * 31 % 251).toByte() }
        val message =
            """{"data":"${base64(payload)}","path":"/game/big.bin","op":"write","id":"big-1","v":1}"""
        assertTrue(Json.parseToJsonElement(protocol.handle(message)).ok())
        val read = Json.parseToJsonElement(
            protocol.handle("""{"v":1,"id":"big-2","op":"read","path":"/game/big.bin"}"""),
        ).jsonObject
        assertArrayEquals(
            payload,
            Base64.getDecoder().decode(read.getValue("data").jsonPrimitive.content),
        )

        val busy = Json.parseToJsonElement(protocol.busy(message)).jsonObject
        assertEquals("big-1", busy.getValue("id").jsonPrimitive.content)
        assertEquals("busy", busy.getValue("error").jsonPrimitive.content)
        val busyMalformed = Json.parseToJsonElement(protocol.busy("not-json")).jsonObject
        assertEquals("invalid", busyMalformed.getValue("id").jsonPrimitive.content)
    }

    @Test
    fun generatedOverlayHeadProbeReturnsOnlyMetadata() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        response(protocol, "write", "/game/generated.txt", data = base64("payload"))
        val metadata = protocol.overlayMetadata("generated.txt") as OverlayAsset.Metadata
        assertEquals(7L, metadata.length)
        assertEquals("payload", (protocol.overlayAsset("generated.txt") as OverlayAsset.Present).bytes.decodeToString())
    }

    @Test
    fun readsGameFilesAndRejectsPathsOutsideVirtualRoots() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "js/module.js").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("module.exports = 42;")
        }
        val protocol = protocol(gameRoot)

        val exists = response(protocol, "exists", "/game/js/module.js")
        assertTrue(exists.jsonObject.getValue("data").jsonPrimitive.content.toBoolean())
        val read = response(protocol, "read", "/game/js/module.js")
        val payload =
            Base64.getDecoder().decode(read.jsonObject.getValue("data").jsonPrimitive.content)
        assertEquals("module.exports = 42;", payload.decodeToString())
        val entries = response(protocol, "readdir", "/game/js").jsonObject
            .getValue("data").toString()
        assertTrue(entries.contains("module.js"))

        listOf("/game/../secret", "C:/secret", "/storage/emulated/0/secret").forEach { path ->
            val rejected = response(protocol, "read", path)
            assertFalse(rejected.jsonObject.getValue("ok").jsonPrimitive.content.toBoolean())
        }
    }

    @Test
    fun hostPathsRequireExplicitlyDisablingTheFilesystemSandbox() {
        val game = temporaryFolder.newFolder("host-game")
        File(game, "asset.txt").writeText("game asset")
        val outside = temporaryFolder.newFolder("host-outside")
        val external = File(outside, "external.txt").apply { writeText("external") }
        val enabled = protocol(game)
        assertFalse(response(enabled, "read", external.absolutePath).ok())
        assertFalse(response(enabled, "write", external.absolutePath, data = base64("blocked")).ok())
        assertEquals("external", external.readText())

        val disabled = protocol(game, dataRoot = temporaryFolder.newFolder("unrestricted-data"), fileSystemSandboxEnabled = false)
        assertEquals("external", readText(disabled, external.absolutePath))
        assertTrue(response(disabled, "write", external.absolutePath, data = base64("updated")).ok())
        assertEquals("updated", external.readText())
        assertTrue(response(disabled, "readdir", outside.absolutePath).toString().contains("external.txt"))
        assertTrue(response(disabled, "stat", external.absolutePath).ok())
        val copy = File(outside, "copy.txt")
        assertTrue(response(disabled, "copy", external.absolutePath, target = copy.absolutePath).ok())
        assertEquals("updated", copy.readText())
        assertTrue(response(disabled, "unlink", copy.absolutePath).ok())
        assertFalse(copy.exists())
        // Virtual game and save paths retain their existing semantics in both modes.
        assertEquals("game asset", readText(disabled, "/game/asset.txt"))
        assertTrue(response(disabled, "write", "/data/local.txt", data = base64("local")).ok())
        assertEquals("local", readText(disabled, "/data/local.txt"))
        // New sessions with default settings restore the boundary.
        assertFalse(response(protocol(game, dataRoot = temporaryFolder.newFolder("restored-data")), "read", external.absolutePath).ok())
    }

    @Test
    fun reportsMissingFilesAsEnoentCompatibleFailures() {
        val protocol = protocol(temporaryFolder.newFolder("game"))

        listOf("/game/save/config.rpgsave", "/data/missing.json").forEach { path ->
            val missing = response(protocol, "read", path).jsonObject

            assertFalse(missing.getValue("ok").jsonPrimitive.content.toBoolean())
            assertEquals("missing", missing.getValue("error").jsonPrimitive.content)
        }
    }

    @Test
    fun sharesMvSaveFilesWithCommonJsFsOperations() {
        val saveStore = FileGameSaveStore(temporaryFolder.newFolder("saves"))
        saveStore.write("game", "file3", "slot-three".encodeToByteArray())
        val protocol = protocol(temporaryFolder.newFolder("game"), saveStore = saveStore)

        assertTrue(response(protocol, "exists", "/game/save/file3.rpgsave").dataBoolean())
        assertEquals("slot-three", readText(protocol, "/game/save/file3.rpgsave"))
        assertTrue(
            response(
                protocol,
                "copy",
                "/game/save/file3.rpgsave",
                target = "/game/save/lastsave.autobak",
            ).ok(),
        )
        assertEquals(
            "slot-three",
            saveStore.read("game", "node-lastsave.autobak")?.decodeToString(),
        )

        val slotSeven = Base64.getEncoder().encodeToString("slot-seven".encodeToByteArray())
        assertTrue(response(protocol, "write", "/game/save/file7.rpgsave", slotSeven).ok())
        assertEquals("slot-seven", saveStore.read("game", "file7")?.decodeToString())
        val entries =
            response(protocol, "readdir", "/game/save").jsonObject.getValue("data").toString()
        assertTrue(entries.contains("file3.rpgsave"))
        assertTrue(entries.contains("file7.rpgsave"))
        assertTrue(entries.contains("lastsave.autobak"))

        assertTrue(response(protocol, "unlink", "/game/save/file3.rpgsave").ok())
        assertFalse("file3" in saveStore.keys("game"))
    }

    @Test
    fun overlaysGameWritesInsideDataRootAndBridgeRequiresItsToken() {
        val gameRoot = temporaryFolder.newFolder("game")
        val dataRoot = temporaryFolder.newFolder("data")
        val protocol = protocol(gameRoot, dataRoot)
        val encoded = Base64.getEncoder().encodeToString("settings".encodeToByteArray())

        assertTrue(response(protocol, "write", "/data/config/value", encoded).ok())
        assertEquals("settings", File(dataRoot, "config/value").readText())
        assertTrue(response(protocol, "write", "/logs/runtime.log", encoded).ok())
        assertEquals("settings", File(dataRoot, "logs/runtime.log").readText())
        assertTrue(
            response(
                protocol,
                "rename",
                "/logs/runtime.log",
                target = "/logs/renamed.log"
            ).ok()
        )
        assertEquals("settings", File(dataRoot, "logs/renamed.log").readText())
        assertTrue(response(protocol, "write", "/game/config", encoded).ok())
        assertEquals("settings", File(dataRoot, "game-overlay/config").readText())
        assertFalse(File(gameRoot, "config").exists())
        val overlaid = response(protocol, "read", "/game/config")
        val overlaidPayload = Base64.getDecoder().decode(
            overlaid.jsonObject.getValue("data").jsonPrimitive.content,
        )
        assertEquals("settings", overlaidPayload.decodeToString())

        val bridge = SynchronousNodeBridge("secret", protocol)
        val request = request("exists", "/data/config/value")
        assertFalse(Json.parseToJsonElement(bridge.transact("wrong", request)).jsonObject.ok())
        assertTrue(Json.parseToJsonElement(bridge.transact("secret", request)).jsonObject.ok())
        val exposed = SynchronousNodeBridge::class.java.declaredMethods.filter {
            it.getAnnotation(JavascriptInterface::class.java) != null
        }
        assertEquals(listOf("exists", "readText", "transact", "writeText"), exposed.map { it.name }.sorted())
    }


    @Test
    fun rawTextBridgeRoundTripsSentinelLikeContentAndReportsErrors() {
        val gameRoot = temporaryFolder.newFolder("game")
        val protocol = protocol(gameRoot)
        val bridge = SynchronousNodeBridge("secret", protocol)
        val tricky = "\uFFFFmp1:ok:not a frame \u0414\u0430\u043D\u043D\u044B\u0435"

        assertEquals(
            RawBridgeSentinel.error("forbidden"),
            bridge.writeText("wrong", "/game/note.txt", tricky, false),
        )
        assertEquals(RawBridgeSentinel.ok(), bridge.writeText("secret", "/game/note.txt", tricky, false))
        assertEquals(RawBridgeSentinel.ok(tricky), bridge.readText("secret", "/game/note.txt"))
        assertEquals(
            RawBridgeSentinel.ok(),
            bridge.writeText("secret", "/game/note.txt", " tail", true),
        )
        assertEquals(RawBridgeSentinel.ok(tricky + " tail"), bridge.readText("secret", "/game/note.txt"))
        assertEquals(
            RawBridgeSentinel.error("missing"),
            bridge.readText("secret", "/game/absent.txt"),
        )
        assertEquals(1, bridge.exists("secret", "/game/note.txt"))
        assertEquals(0, bridge.exists("secret", "/game/absent.txt"))
        assertEquals(-1, bridge.exists("wrong", "/game/note.txt"))

        // An unpaired surrogate is stored as U+FFFD, matching Node.
        assertEquals(
            RawBridgeSentinel.ok(),
            bridge.writeText("secret", "/game/surrogate.txt", "a\uD800b", false),
        )
        assertEquals(
            RawBridgeSentinel.ok("a\uFFFDb"),
            bridge.readText("secret", "/game/surrogate.txt"),
        )
    }

    @Test
    fun binaryBridgeFramesCarryRawPayloads() {
        val gameRoot = temporaryFolder.newFolder("game")
        val protocol = protocol(gameRoot)
        val payload = byteArrayOf(0, 1, 2, 10, 13, -6, -5)

        fun frame(header: String, body: ByteArray = byteArrayOf()): ByteArray =
            header.toByteArray(Charsets.UTF_8) + byteArrayOf(10) + body

        fun split(frame: ByteArray): Pair<String, ByteArray> {
            val end = frame.indexOf(10.toByte())
            return String(frame, 0, end, Charsets.UTF_8) to
                frame.copyOfRange(end + 1, frame.size)
        }

        val written = protocol.handleBinary(
            frame(
                """{"v":2,"id":"b1","op":"write","path":"/game/blob.bin"}""",
                payload,
            ),
        )
        assertTrue(split(written).first.contains("\"ok\":true"))

        val read = protocol.handleBinary(
            frame("""{"v":2,"id":"b2","op":"read","path":"/game/blob.bin"}"""),
        )
        val (readHeader, readPayload) = split(read)
        assertTrue(readHeader.contains("\"id\":\"b2\""))
        assertArrayEquals(payload, readPayload)

        val ranged = protocol.handleBinary(
            frame(
                """{"v":2,"id":"b3","op":"readRange","path":"/game/blob.bin","position":2,"size":3}""",
            ),
        )
        assertArrayEquals(payload.copyOfRange(2, 5), split(ranged).second)

        val missing = protocol.handleBinary(
            frame("""{"v":2,"id":"b4","op":"read","path":"/game/absent.bin"}"""),
        )
        assertTrue(split(missing).first.contains("\"error\":\"missing\""))

        val busy = protocol.busyBinary(
            frame("""{"v":2,"id":"b5","op":"read","path":"/game/blob.bin"}"""),
        )
        assertTrue(split(busy).first.contains("\"error\":\"busy\""))

        // Malformed frames fail closed instead of throwing across the bridge.
        val malformed = protocol.handleBinary(byteArrayOf(1, 2, 3))
        assertTrue(split(malformed).first.contains("\"ok\":false"))
    }

    @Test
    fun rejectsTraversalAndRuntimeInternalDataPaths() {
        val gameRoot = temporaryFolder.newFolder("game")
        val dataRoot = temporaryFolder.newFolder("data")
        val outside = temporaryFolder.newFolder("outside")
        val protocol = protocol(gameRoot, dataRoot)
        val encoded = Base64.getEncoder().encodeToString("blocked".encodeToByteArray())

        listOf(
            "/game/../escape.bin",
            "/data/../escape.bin",
            "../escape.bin",
            "C:/escape.bin",
            "//server/share/escape.bin",
            "/data/game-overlay/escape.bin",
            "/data/game-deleted/escape.bin",
            "/data/.makerplay-last-cleanup",
        ).forEach { path ->
            assertFalse(response(protocol, "write", path, encoded).ok())
        }

        val dataEntries = response(protocol, "readdir", "/data").jsonObject
            .getValue("data").toString()
        assertFalse(dataEntries.contains("game-overlay"))
        assertFalse(dataEntries.contains("game-deleted"))
        assertFalse(dataEntries.contains(".makerplay-last-cleanup"))
        assertTrue(outside.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun rejectsSymlinkedGameOverlayRoot() {
        val gameRoot = temporaryFolder.newFolder("game")
        val dataRoot = temporaryFolder.newFolder("data")
        val outside = temporaryFolder.newFolder("outside")
        createSymbolicLinkOrSkip(File(dataRoot, "game-overlay"), outside)

        assertThrows(IllegalArgumentException::class.java) {
            protocol(gameRoot, dataRoot)
        }
    }

    @Test
    fun allowsDataRootBelowSymlinkedSystemAncestor() {
        val gameRoot = temporaryFolder.newFolder("game")
        val actualParent = temporaryFolder.newFolder("actual-parent")
        val linkedParent = File(temporaryFolder.root, "linked-parent")
        createSymbolicLinkOrSkip(linkedParent, actualParent)

        val protocol = protocol(gameRoot, File(linkedParent, "data"))

        assertTrue(response(protocol, "mkdir", "/data/config").ok())
        assertTrue(File(actualParent, "data/config").isDirectory)
    }

    @Test
    fun rejectsNestedSymlinkWritesAndDoesNotFollowLinksDuringRecursiveRemoval() {
        val gameRoot = temporaryFolder.newFolder("game")
        val dataRoot = temporaryFolder.newFolder("data")
        val outside = temporaryFolder.newFolder("outside")
        val retained = File(outside, "keep.bin").apply { writeText("keep") }
        val protocol = protocol(gameRoot, dataRoot)
        val encoded = Base64.getEncoder().encodeToString("blocked".encodeToByteArray())

        createSymbolicLinkOrSkip(File(dataRoot, "game-overlay/link"), outside)
        assertFalse(response(protocol, "write", "/game/link/escape.bin", encoded).ok())
        assertFalse(File(outside, "escape.bin").exists())

        val sandbox = File(dataRoot, "sandbox").apply { mkdirs() }
        createSymbolicLinkOrSkip(File(sandbox, "outside"), outside)
        assertTrue(response(protocol, "rm", "/data/sandbox", recursive = true).ok())
        assertTrue(retained.isFile)
    }

    @Test
    fun supportsNativeCopyTruncateAndBoundedRecursiveRemoval() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        val payload = Base64.getEncoder().encodeToString("abcdef".encodeToByteArray())

        assertTrue(response(protocol, "write", "/data/folder/source", payload).ok())
        val entries = response(protocol, "readdirStat", "/data/folder").jsonObject
            .getValue("data").toString()
        assertTrue(entries.contains("source"))
        assertTrue(
            response(
                protocol,
                "copy",
                "/data/folder/source",
                target = "/data/folder/copy"
            ).ok()
        )
        assertTrue(response(protocol, "truncate", "/data/folder/copy", size = 2).ok())
        val replacement = Base64.getEncoder().encodeToString("XY".encodeToByteArray())
        assertTrue(
            response(
                protocol,
                "writeRange",
                "/data/folder/copy",
                replacement,
                position = 1
            ).ok()
        )
        val range = response(protocol, "readRange", "/data/folder/copy", position = 1, size = 2)
        assertEquals(
            "XY",
            Base64.getDecoder().decode(range.jsonObject.getValue("data").jsonPrimitive.content)
                .decodeToString(),
        )
        val read = response(protocol, "read", "/data/folder/copy")
        assertEquals(
            "aXY",
            Base64.getDecoder().decode(read.jsonObject.getValue("data").jsonPrimitive.content)
                .decodeToString()
        )
        assertTrue(response(protocol, "rm", "/data/folder", recursive = true).ok())
        assertFalse(
            response(protocol, "exists", "/data/folder/source").jsonObject
                .getValue("data").jsonPrimitive.content.toBoolean(),
        )
    }

    @Test
    fun readsImmutableGameRangesWithoutLoadingTheWholeAsset() {
        val gameRoot = temporaryFolder.newFolder("game")
        val large = File(gameRoot, "audio/large.ogg").apply {
            requireNotNull(parentFile).mkdirs()
        }
        val firstUnreadableOffset = 16 * 1024 * 1024
        RandomAccessFile(large, "rw").use { output ->
            output.setLength(firstUnreadableOffset.toLong() + 1L)
            output.seek(firstUnreadableOffset.toLong())
            output.write('Z'.code)
        }
        val protocol = protocol(gameRoot)

        val range = response(
            protocol,
            "readRange",
            "/game/audio/large.ogg",
            position = firstUnreadableOffset,
            size = 1,
        ).jsonObject
        assertTrue(range.ok())
        assertEquals(
            "Z",
            Base64.getDecoder().decode(range.getValue("data").jsonPrimitive.content).decodeToString(),
        )
        val eof = response(
            protocol,
            "readRange",
            "/game/audio/large.ogg",
            position = firstUnreadableOffset + 1,
            size = 1,
        ).jsonObject
        assertTrue(eof.ok())
        assertArrayEquals(byteArrayOf(), Base64.getDecoder().decode(eof.getValue("data").jsonPrimitive.content))
    }

    @Test
    fun immutableGameFilesSupportAppendDeleteAndOverlayRecreation() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "js/base.js").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("base")
        }
        val protocol = protocol(gameRoot)
        val appended = Base64.getEncoder().encodeToString("!".encodeToByteArray())
        assertTrue(response(protocol, "append", "/game/js/base.js", appended).ok())
        assertEquals("base!", readText(protocol, "/game/js/base.js"))
        assertTrue(response(protocol, "unlink", "/game/js/base.js").ok())
        assertFalse(
            response(protocol, "exists", "/game/js/base.js").jsonObject
                .getValue("data").jsonPrimitive.content.toBoolean(),
        )
        assertTrue(response(protocol, "unlink", "/game/js/base.js").ok())
        val replacement = Base64.getEncoder().encodeToString("replacement".encodeToByteArray())
        assertTrue(response(protocol, "write", "/game/js/base.js", replacement).ok())
        assertEquals("replacement", readText(protocol, "/game/js/base.js"))
    }

    @Test
    fun softlyRemovesOnlyExpiredManagedGarbage() {
        val dataRoot = temporaryFolder.newFolder("data")
        val temp = File(dataRoot, "tmp").apply { mkdirs() }
        val expired = File(temp, "expired.bin").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
        }
        val recent = File(temp, "recent.bin").apply { writeBytes(byteArrayOf(2)) }
        val persistent = File(dataRoot, "player-data.bin").apply { writeBytes(byteArrayOf(3)) }

        protocol(temporaryFolder.newFolder("game"), dataRoot)

        assertFalse(expired.exists())
        assertTrue(recent.isFile)
        assertTrue(persistent.isFile)
    }

    @Test
    fun closeClearsTransientCachesButKeepsPersistentGameData() {
        val gameRoot = temporaryFolder.newFolder("game")
        val dataRoot = temporaryFolder.newFolder("data")
        val protocol = protocol(gameRoot, dataRoot)
        File(dataRoot, "tmp/nested/scratch.bin").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("scratch")
        }
        File(dataRoot, "cache/blob.bin").writeText("cached")
        File(dataRoot, "logs/session.log").writeText("log")
        File(dataRoot, "game-overlay/config").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("settings")
        }
        File(dataRoot, "player-data.bin").writeText("persistent")

        // Pre-fix state: scratch output is present, so the emptiness assertions below can only
        // pass once the close path actually clears it.
        assertTrue(File(dataRoot, "tmp/nested/scratch.bin").isFile)
        assertTrue(File(dataRoot, "cache/blob.bin").isFile)
        assertTrue(File(dataRoot, "logs/session.log").isFile)

        protocol.clearTransientCaches()

        listOf("tmp", "cache", "logs").forEach { name ->
            assertTrue("$name must be empty", File(dataRoot, name).listFiles().orEmpty().isEmpty())
        }
        assertEquals("settings", File(dataRoot, "game-overlay/config").readText())
        assertEquals("persistent", File(dataRoot, "player-data.bin").readText())
    }

    @Test
    fun reportsNodeCompatibleErrorReasonsForMissingAndNonDirectoryPaths() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "js/base.js").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("base")
        }
        val protocol = protocol(gameRoot)

        listOf(
            "stat" to "/game/js/missing.js",
            "readdir" to "/game/js/missing",
            "readdirStat" to "/game/js/missing",
        ).forEach { (op, path) ->
            assertEquals(
                "missing",
                response(protocol, op, path).jsonObject.getValue("error").jsonPrimitive.content,
            )
        }
        listOf("readdir" to "/game/js/base.js", "readdirStat" to "/game/js/base.js")
            .forEach { (op, path) ->
                assertEquals(
                    "notdir",
                    response(protocol, op, path).jsonObject.getValue("error").jsonPrimitive.content,
                )
            }
        assertEquals(
            "isdir",
            response(protocol, "read", "/game/js").jsonObject
                .getValue("error").jsonPrimitive.content,
        )

        assertTrue(response(protocol, "unlink", "/game/js/base.js").ok())
        assertEquals(
            "missing",
            response(protocol, "stat", "/game/js/base.js").jsonObject
                .getValue("error").jsonPrimitive.content,
        )
    }

    @Test
    fun resolvesWwwPrefixedPathsForGamesMountedFromTheWwwDirectory() {
        val packageRoot = temporaryFolder.newFolder("package")
        val contentRoot = File(packageRoot, "www").apply { mkdirs() }
        File(contentRoot, "index.html").writeText("<html></html>")
        File(contentRoot, "img/pictures/scenes").apply { mkdirs() }
        File(contentRoot, "img/pictures/hero.rpgmvp").writeBytes("encrypted".toByteArray())
        File(contentRoot, "img/pictures/scenes/one.png").writeBytes("png".toByteArray())

        // MakerPlay mounts `www/` as the game root, while NW.js plugins address it through the
        // package root (`process.cwd()`), so both forms have to resolve.
        val protocol = protocol(contentRoot)

        assertTrue(response(protocol, "exists", "/game/www/index.html").dataBoolean())
        assertEquals("<html></html>", readText(protocol, "/game/www/index.html"))
        assertEquals("<html></html>", readText(protocol, "/game/index.html"))

        val entries = response(protocol, "readdirStat", "/game/www/img/pictures").jsonObject
            .getValue("data").toString()
        assertTrue(entries.contains("\"name\":\"hero.rpgmvp\""))
        assertTrue(entries.contains("\"name\":\"scenes\""))
        assertTrue(entries.contains("\"directory\":true"))

        val nested = response(protocol, "readdirStat", "/game/www/img/pictures/scenes/").jsonObject
            .getValue("data").toString()
        assertTrue(nested.contains("one.png"))

        val encoded = Base64.getEncoder().encodeToString("settings".encodeToByteArray())
        assertTrue(response(protocol, "write", "/game/www/img/pictures/added.bin", encoded).ok())
        assertEquals("settings", readText(protocol, "/game/img/pictures/added.bin"))

        val stat = response(protocol, "stat", "/game/www/img/pictures").jsonObject
            .getValue("data").jsonObject
        assertTrue(stat.getValue("directory").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun prefersARealWwwDirectoryOverThePackageRootAlias() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "index.html").writeText("<html></html>")
        File(gameRoot, "www/real.txt").apply {
            requireNotNull(parentFile).mkdirs()
            writeText("real")
        }
        val protocol = protocol(gameRoot)

        assertEquals("real", readText(protocol, "/game/www/real.txt"))
        assertEquals(
            "missing",
            response(protocol, "readdirStat", "/game/www/img/pictures").jsonObject
                .getValue("error").jsonPrimitive.content,
        )
    }

    @Test
    fun hashesCompressesAndRejectsMalformedStreams() {
        val protocol = protocol(temporaryFolder.newFolder("game"))

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hex(decoded(protocol, "hash", base64("abc"), algo = "sha256")),
        )
        assertEquals("900150983cd24fb0d6963f7d28e17f72", hex(decoded(protocol, "hash", base64("abc"), algo = "md5")))
        assertEquals(
            "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
            hex(
                decoded(
                    protocol,
                    "hmac",
                    base64("The quick brown fox jumps over the lazy dog"),
                    algo = "sha256",
                    key = base64("key"),
                ),
            ),
        )

        val payload = ByteArray(8 * 1024) { index -> (index % 251).toByte() }
        listOf(
            "deflate" to "inflate",
            "deflateRaw" to "inflateRaw",
            "gzip" to "gunzip",
        ).forEach { (compress, decompress) ->
            val compressed = decoded(protocol, "zlib", base64(payload), format = compress, level = 6)
            assertTrue(compress, compressed.size < payload.size)
            assertArrayEquals(payload, decoded(protocol, "zlib", base64(compressed), format = decompress))
        }
        assertEquals(
            payload.decodeToString(),
            decoded(protocol, "zlib", base64(payload), format = "gzip").let {
                decoded(protocol, "zlib", base64(it), format = "gunzip")
            }.decodeToString(),
        )

        assertEquals("zdata", failureReason(protocol, "zlib", base64(ByteArray(32) { 7 }), format = "inflate"))
        assertEquals("zdata", failureReason(protocol, "zlib", base64("plain"), format = "gunzip"))
        assertEquals("invalid", failureReason(protocol, "hash", base64("abc"), algo = "nope"))
        assertEquals("invalid", failureReason(protocol, "zlib", base64("abc"), format = "nope"))
    }

    private fun base64(value: String): String = base64(value.encodeToByteArray())

    private fun base64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    private fun hex(value: ByteArray): String = value.joinToString("") { byte -> "%02x".format(byte) }

    private fun decoded(
        protocol: NodeFileProtocol,
        op: String,
        data: String,
        algo: String? = null,
        format: String? = null,
        level: Int? = null,
        key: String? = null,
    ): ByteArray = Base64.getDecoder().decode(
        response(
            protocol,
            op,
            "",
            data = data,
            algo = algo,
            format = format,
            level = level,
            key = key,
        ).jsonObject.getValue("data").jsonPrimitive.content,
    )

    @Test
    fun statNativeSaveUsesSizeWithoutReadingPayload() {
        val backing = FileGameSaveStore(temporaryFolder.newFolder("saves"))
        backing.write("game", "file1", "slot-one".encodeToByteArray())
        var reads = 0
        val counting = object : GameSaveStore by backing {
            override fun read(gameId: String, key: String): ByteArray? {
                reads++
                return backing.read(gameId, key)
            }
        }
        val protocol = protocol(temporaryFolder.newFolder("game"), saveStore = counting)

        val stat = response(protocol, "stat", "/game/save/file1.rpgsave").jsonObject
        assertTrue(stat.ok())
        assertEquals(
            "8",
            stat.getValue("data").jsonObject.getValue("size").jsonPrimitive.content,
        )
        assertTrue(response(protocol, "exists", "/game/save/file1.rpgsave").dataBoolean())
        assertEquals(0, reads)
    }

    @Test
    fun readdirStatReportsKindsForGameDataAndSaveEntries() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "img").mkdirs()
        File(gameRoot, "img/picture.png").writeText("png")
        File(gameRoot, "index.html").writeText("<html/>")
        val saveStore = FileGameSaveStore(temporaryFolder.newFolder("saves"))
        saveStore.write("game", "file1", "slot".encodeToByteArray())
        val protocol = protocol(gameRoot, saveStore = saveStore)
        val encoded = Base64.getEncoder().encodeToString("x".encodeToByteArray())
        assertTrue(response(protocol, "write", "/game/img/overlay.txt", encoded).ok())
        assertTrue(response(protocol, "write", "/data/folder/note.txt", encoded).ok())
        assertTrue(response(protocol, "mkdir", "/data/folder/sub").ok())

        fun kinds(path: String): Map<String, Pair<Boolean, Boolean>> {
            val data = response(protocol, "readdirStat", path).jsonObject
                .getValue("data").toString()
            val entries = Json.parseToJsonElement(data) as kotlinx.serialization.json.JsonArray
            return entries.associate { entry ->
                val obj = entry.jsonObject
                obj.getValue("name").jsonPrimitive.content to
                    (obj.getValue("file").jsonPrimitive.content.toBoolean() to
                        obj.getValue("directory").jsonPrimitive.content.toBoolean())
            }
        }

        assertEquals(
            mapOf(
                "overlay.txt" to (true to false),
                "picture.png" to (true to false),
            ),
            kinds("/game/img"),
        )
        assertEquals(mapOf("file1.rpgsave" to (true to false)), kinds("/game/save"))
        assertEquals(
            mapOf("note.txt" to (true to false), "sub" to (false to true)),
            kinds("/data/folder"),
        )
        val rootKinds = kinds("/game")
        assertEquals(true to false, rootKinds["index.html"])
        assertEquals(false to true, rootKinds["img"])
    }

    @Test
    fun deletedMarkersPersistAcrossInstancesAndClearOnWrite() {
        val gameRoot = temporaryFolder.newFolder("game")
        File(gameRoot, "data").mkdirs()
        File(gameRoot, "data/actors.json").writeText("[]")
        File(gameRoot, "data/items.json").writeText("[]")
        val dataRoot = temporaryFolder.newFolder("data")

        val first = protocol(gameRoot, dataRoot)
        assertTrue(response(first, "unlink", "/game/data/actors.json").ok())
        assertFalse(response(first, "exists", "/game/data/actors.json").dataBoolean())
        assertTrue(response(first, "exists", "/game/data/items.json").dataBoolean())

        // A new session loads the on-disk deletion index once.
        val second = protocol(gameRoot, dataRoot)
        assertFalse(response(second, "exists", "/game/data/actors.json").dataBoolean())
        val entries = response(second, "readdir", "/game/data").jsonObject
            .getValue("data").toString()
        assertFalse(entries.contains("actors.json"))
        assertTrue(entries.contains("items.json"))

        val encoded = Base64.getEncoder().encodeToString("[1]".encodeToByteArray())
        assertTrue(response(second, "write", "/game/data/actors.json", encoded).ok())
        assertTrue(response(second, "exists", "/game/data/actors.json").dataBoolean())
        assertEquals("[1]", readText(second, "/game/data/actors.json"))
    }

    @Test
    fun concurrentSafeClassificationKeepsMutationsExclusive() {
        val protocol = protocol(temporaryFolder.newFolder("game"))
        fun message(op: String, data: String? = null) = buildJsonObject {
            put("v", JsonPrimitive(1))
            put("id", JsonPrimitive("c1"))
            put("op", JsonPrimitive(op))
            put("path", JsonPrimitive("/game/file.txt"))
            data?.let { put("data", JsonPrimitive(it)) }
        }.toString()

        val safe = listOf(
            "read", "readRange", "exists", "stat", "readdir", "readdirStat", "hash", "zlib",
        )
        for (op in safe) {
            assertTrue(op, protocol.isConcurrentSafeRequest(message(op)))
        }
        val mutations = listOf(
            "write", "append", "writeRange", "unlink", "mkdir", "rename", "rm", "copy",
            "truncate",
        )
        for (op in mutations) {
            assertFalse(op, protocol.isConcurrentSafeRequest(message(op, data = "eA==")))
        }
        assertFalse(protocol.isConcurrentSafeRequest("not json"))
        assertFalse(protocol.isConcurrentSafeRequest("{\"op\":{\"nested\":1}}"))
    }

    private fun failureReason(
        protocol: NodeFileProtocol,
        op: String,
        data: String,
        algo: String? = null,
        format: String? = null,
        level: Int? = null,
        key: String? = null,
    ): String = response(
        protocol,
        op,
        "",
        data = data,
        algo = algo,
        format = format,
        level = level,
        key = key,
    ).jsonObject.getValue("error").jsonPrimitive.content

    private fun protocol(
        gameRoot: File,
        dataRoot: File = temporaryFolder.newFolder("data"),
        saveStore: GameSaveStore? = null,
        fileSystemSandboxEnabled: Boolean = true,
    ) = NodeFileProtocol(
        GameFileSystem(GameFileIndex.build(gameRoot)),
        dataRoot,
        gameId = "game".takeIf { saveStore != null },
        saveStore = saveStore,
        fileSystemSandboxEnabled = fileSystemSandboxEnabled,
    )

    private fun request(
        op: String,
        path: String,
        data: String? = null,
        target: String? = null,
        size: Int? = null,
        position: Int? = null,
        append: Boolean? = null,
        recursive: Boolean? = null,
        force: Boolean? = null,
        algo: String? = null,
        format: String? = null,
        level: Int? = null,
        key: String? = null,
    ): String = buildJsonObject {
        put("v", JsonPrimitive(1))
        put("id", JsonPrimitive("test-1"))
        put("op", JsonPrimitive(op))
        put("path", JsonPrimitive(path))
        data?.let { put("data", JsonPrimitive(it)) }
        target?.let { put("target", JsonPrimitive(it)) }
        size?.let { put("size", JsonPrimitive(it)) }
        position?.let { put("position", JsonPrimitive(it)) }
        append?.let { put("append", JsonPrimitive(it)) }
        recursive?.let { put("recursive", JsonPrimitive(it)) }
        force?.let { put("force", JsonPrimitive(it)) }
        algo?.let { put("algo", JsonPrimitive(it)) }
        format?.let { put("format", JsonPrimitive(it)) }
        level?.let { put("level", JsonPrimitive(it)) }
        key?.let { put("key", JsonPrimitive(it)) }
    }.toString()

    private fun response(
        protocol: NodeFileProtocol,
        op: String,
        path: String,
        data: String? = null,
        target: String? = null,
        size: Int? = null,
        position: Int? = null,
        append: Boolean? = null,
        recursive: Boolean? = null,
        force: Boolean? = null,
        algo: String? = null,
        format: String? = null,
        level: Int? = null,
        key: String? = null,
    ) = Json.parseToJsonElement(
        protocol.handle(
            request(
                op, path, data, target, size, position, append, recursive, force, algo, format, level, key,
            ),
        ),
    )

    private fun readText(protocol: NodeFileProtocol, path: String): String = Base64.getDecoder()
        .decode(response(protocol, "read", path).jsonObject.getValue("data").jsonPrimitive.content)
        .decodeToString()

    private fun createSymbolicLinkOrSkip(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (error: Exception) {
            Assume.assumeNoException(error)
        }
    }

    private fun kotlinx.serialization.json.JsonElement.ok(): Boolean = jsonObject.ok()

    private fun kotlinx.serialization.json.JsonElement.dataBoolean(): Boolean =
        jsonObject.getValue("data").jsonPrimitive.content.toBoolean()

    private fun kotlinx.serialization.json.JsonObject.ok(): Boolean =
        getValue("ok").jsonPrimitive.content.toBoolean()
}
