package io.github.gdlbo.makerplay.runtime.webview.internal.bridge

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.gdlbo.makerplay.runtime.api.CheatActorEntry
import io.github.gdlbo.makerplay.runtime.api.CheatActorStat
import io.github.gdlbo.makerplay.runtime.api.CheatCatalog
import io.github.gdlbo.makerplay.runtime.api.CheatCatalogEntry
import io.github.gdlbo.makerplay.runtime.api.CheatCommand
import io.github.gdlbo.makerplay.runtime.api.CheatInventoryKind
import io.github.gdlbo.makerplay.runtime.api.CheatOperation
import io.github.gdlbo.makerplay.runtime.api.CheatResource
import io.github.gdlbo.makerplay.runtime.api.CheatScene
import io.github.gdlbo.makerplay.runtime.api.RecoveryTarget
import io.github.gdlbo.makerplay.runtime.webview.internal.assets.renderRuntimeScript
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

internal object RuntimeCheatBridge {
    private const val MAX_SCRIPT_CHARS = 4096
    private const val CATALOG_OBJECT_NAME = "makerplayCheatCatalog"
    private const val MAX_CATALOG_ENTRIES = 2000
    private const val MAX_ACTOR_ENTRIES = 16
    private const val MAX_CATALOG_MESSAGE_CHARS = 512_000

    internal class Session internal constructor(
        internal val token: String,
        internal val scriptTemplate: String = "",
    ) {
        /** True once the full bridge script ran in the current document. */
        internal var injected: Boolean = false
    }

    internal fun source(template: String, session: Session): String = renderRuntimeScript(
        template,
        "__MAKERPLAY_SESSION_TOKEN__" to JsonPrimitive(session.token).toString(),
    )

    /**
     * Registers the catalog listener and the tiny dialog-skip stub, but
     * not the full bridge: its 39 KiB only compile on the first cheat
     * command (see [apply]), which is also when the cheat menu opens
     * (it requests a catalog refresh). Hold-to-skip-dialog, the one
     * default-on flag, lives in the stub so it works from boot.
     */
    fun install(
        webView: WebView,
        allowedOrigin: String,
        scriptTemplate: String,
        dialogSkipScript: String,
        onCatalogChanged: (CheatCatalog) -> Unit = {},
    ): Session? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return null
        require(Uri.parse(allowedOrigin).scheme.equals("https", ignoreCase = true)) {
            "Cheat bridge requires an HTTPS origin"
        }
        val session = Session(UUID.randomUUID().toString(), scriptTemplate)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView,
                CATALOG_OBJECT_NAME,
                setOf(allowedOrigin),
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame ||
                    !sourceOrigin.sameOrigin(Uri.parse(allowedOrigin)) ||
                    message.type != WebMessageCompat.TYPE_STRING
                ) return@addWebMessageListener
                parseCatalog(message.data.orEmpty(), session.token)?.let(onCatalogChanged)
            }
        }
        WebViewCompat.addDocumentStartJavaScript(
            webView,
            dialogSkipScript,
            setOf(allowedOrigin),
        )
        return session
    }

    fun uninstall(webView: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, CATALOG_OBJECT_NAME)
        }
    }

    fun apply(webView: WebView, session: Session, command: CheatCommand) {
        val commandScript = script(session, command)
        if (session.injected || session.scriptTemplate.isEmpty()) {
            webView.evaluateJavascript(commandScript, null)
        } else {
            // First use in this document: compile the bridge and run the
            // command in the same evaluation, so no command is dropped.
            session.injected = true
            webView.evaluateJavascript(source(session.scriptTemplate, session) + "\n" + commandScript, null)
        }
    }

    /** Syncs only the dialog-skip stub, without loading the full bridge. */
    fun applyHoldToSkipDialog(webView: WebView, enabled: Boolean) {
        webView.evaluateJavascript(
            "globalThis.__makerplayHoldToSkipDialog=$enabled;",
            null,
        )
    }

    internal fun script(session: Session, command: CheatCommand): String {
        val payload = when (val operation = command.operation) {
            is CheatOperation.SetFlags -> {
                val playerSpeedMultiplier = operation.playerSpeedMultiplier.boundedSpeed()
                val gameSpeedMultiplier = operation.gameSpeedMultiplier.boundedSpeed()
                buildString {
                    append("\"op\":\"flags\"")
                    append(",\"godMode\":${operation.godMode}")
                    append(",\"infiniteHp\":${operation.infiniteHp}")
                    append(",\"infiniteMp\":${operation.infiniteMp}")
                    append(",\"playerSpeedMultiplier\":$playerSpeedMultiplier")
                    append(",\"gameSpeedMultiplier\":$gameSpeedMultiplier")
                    append(",\"noClip\":${operation.noClip}")
                    append(",\"holdToSkipDialog\":${operation.holdToSkipDialog}")
                    append(",\"noEncounters\":${operation.noEncounters}")
                    append(",\"oneHitKill\":${operation.oneHitKill}")
                    append(",\"infiniteItems\":${operation.infiniteItems}")
                }
            }

            is CheatOperation.AddGold -> "\"op\":\"gold\",\"amount\":${
                operation.amount.coerceIn(-1_000_000_000, 1_000_000_000)
            }"

            is CheatOperation.SetGold -> "\"op\":\"setGold\",\"amount\":${
                operation.amount.coerceIn(0, 1_000_000_000)
            }"

            is CheatOperation.AddExperience ->
                "\"op\":\"experience\",\"actorId\":${
                    operation.actorId.coerceIn(1, 9999)
                },\"amount\":${operation.amount.coerceIn(-1_000_000_000, 1_000_000_000)}"

            is CheatOperation.AddParameter ->
                "\"op\":\"parameter\",\"actorId\":${
                    operation.actorId.coerceIn(1, 9999)
                },\"parameterId\":${
                    operation.parameterId.coerceIn(0, 7)
                },\"amount\":${operation.amount.coerceIn(-1_000_000_000, 1_000_000_000)}"

            is CheatOperation.SetActorStat ->
                "\"op\":\"actorStat\",\"actorId\":${
                    operation.actorId.coerceIn(1, 9999)
                },\"stat\":\"${operation.stat.payloadName()}\",\"value\":${
                    operation.value.coerceIn(0, 1_000_000_000)
                }"

            is CheatOperation.AddInventory ->
                "\"op\":\"inventory\",\"kind\":\"${
                    when (operation.kind) {
                        CheatInventoryKind.ITEM -> "item"
                        CheatInventoryKind.WEAPON -> "weapon"
                        CheatInventoryKind.ARMOR -> "armor"
                    }
                }\",\"id\":${operation.id.coerceIn(1, 9999)},\"amount\":${
                    operation.amount.coerceIn(-9999, 9999)
                }"

            is CheatOperation.Teleport ->
                "\"op\":\"teleport\",\"mapId\":${
                    operation.mapId.coerceIn(1, 9999)
                },\"x\":${operation.x.coerceIn(0, 9999)},\"y\":${operation.y.coerceIn(0, 9999)}"

            is CheatOperation.SavePosition ->
                "\"op\":\"savePosition\",\"slot\":${operation.slot.coerceIn(0, 2)}"

            is CheatOperation.RecallPosition ->
                "\"op\":\"recallPosition\",\"slot\":${operation.slot.coerceIn(0, 2)}"

            is CheatOperation.SetVariable -> {
                val encoded = JsonPrimitive(operation.value.take(160)).toString()
                "\"op\":\"variable\",\"id\":${operation.id.coerceIn(1, 9999)},\"value\":$encoded"
            }

            is CheatOperation.SetSwitch ->
                "\"op\":\"switch\",\"id\":${
                    operation.id.coerceIn(1, 9999)
                },\"enabled\":${operation.enabled}"

            is CheatOperation.Recover ->
                "\"op\":\"recover\",\"target\":\"${operation.target.payloadName()}\""

            is CheatOperation.RefillResource -> "\"op\":\"refill\",\"target\":\"${
                operation.target.payloadName()
            }\",\"resource\":\"${operation.resource.payloadName()}\""

            is CheatOperation.ClearStates ->
                "\"op\":\"clearStates\",\"target\":\"${operation.target.payloadName()}\""

            is CheatOperation.SetHpToOne ->
                "\"op\":\"hpOne\",\"target\":\"${operation.target.payloadName()}\""

            is CheatOperation.Defeat ->
                "\"op\":\"defeat\",\"target\":\"${operation.target.payloadName()}\""

            is CheatOperation.SetLevel ->
                "\"op\":\"level\",\"actorId\":${
                    operation.actorId.coerceIn(1, 9999)
                },\"level\":${operation.level.coerceIn(1, 999)}"

            is CheatOperation.LearnAllSkills ->
                "\"op\":\"learnAllSkills\",\"actorId\":${operation.actorId.coerceIn(1, 9999)}"

            is CheatOperation.ChangePartyMember ->
                "\"op\":\"partyMember\",\"actorId\":${
                    operation.actorId.coerceIn(1, 9999)
                },\"add\":${operation.add}"

            is CheatOperation.OpenScene ->
                "\"op\":\"openScene\",\"scene\":\"${
                    when (operation.scene) {
                        CheatScene.SAVE -> "save"
                        CheatScene.LOAD -> "load"
                        CheatScene.MENU -> "menu"
                    }
                }\""

            is CheatOperation.RunCommonEvent ->
                "\"op\":\"commonEvent\",\"id\":${operation.id.coerceIn(1, 9999)}"

            CheatOperation.RefreshCatalog -> "\"op\":\"catalog\""
        }
        val script = "globalThis.__makerplayApplyCheat(\"${session.token}\",{\"v\":1,$payload});"
        require(script.length <= MAX_SCRIPT_CHARS)
        return script
    }

    internal fun parseCatalog(message: String, expectedToken: String): CheatCatalog? {
        if (message.length > MAX_CATALOG_MESSAGE_CHARS) return null
        return runCatching {
            val root = Json.parseToJsonElement(message).jsonObject
            if (root["v"]?.jsonPrimitive?.intOrNull != 1 ||
                root["token"]?.jsonPrimitive?.content != expectedToken
            ) return null

            fun parseEntries(key: String, limit: Int = MAX_CATALOG_ENTRIES): List<CheatCatalogEntry> =
                root[key]?.jsonArray
                    ?.take(limit)
                    ?.mapNotNull { element ->
                        val item = element.jsonObject
                        val id = item["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                        val name = item["name"]?.jsonPrimitive?.content?.trim().orEmpty()
                        if (id !in 1..9999 || name.isEmpty()) return@mapNotNull null
                        CheatCatalogEntry(
                            id = id,
                            name = name.take(128),
                            value = item["value"]?.jsonPrimitive?.content.orEmpty().take(160),
                        )
                    }
                    .orEmpty()

            fun parseActors(): List<CheatActorEntry> =
                root["actors"]?.jsonArray
                    ?.take(MAX_ACTOR_ENTRIES)
                    ?.mapNotNull { element ->
                        val item = element.jsonObject
                        val id = item["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                        val name = item["name"]?.jsonPrimitive?.content?.trim().orEmpty()
                        if (id !in 1..9999 || name.isEmpty()) return@mapNotNull null
                        CheatActorEntry(
                            id = id,
                            name = name.take(128),
                            level = item["level"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 9999) ?: 1,
                            hp = item["hp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                            mhp = item["mhp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                            mp = item["mp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                            mmp = item["mmp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                            tp = item["tp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                            exp = item["exp"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0,
                        )
                    }
                    .orEmpty()

            CheatCatalog(
                gold = root["gold"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 1_000_000_000) ?: 0,
                mapId = root["mapId"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 9999) ?: 0,
                mapX = root["mapX"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 9999) ?: 0,
                mapY = root["mapY"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 9999) ?: 0,
                actors = parseActors(),
                items = parseEntries("items", 800),
                weapons = parseEntries("weapons", 800),
                armors = parseEntries("armors", 800),
                variables = parseEntries("variables"),
                switches = parseEntries("switches"),
            )
        }.getOrNull()
    }

    private fun Uri.sameOrigin(expected: Uri): Boolean =
        scheme.equals(expected.scheme, ignoreCase = true) &&
                host.equals(expected.host, ignoreCase = true) &&
                effectivePort() == expected.effectivePort()

    private fun Uri.effectivePort(): Int = when {
        port != -1 -> port
        scheme.equals("https", ignoreCase = true) -> 443
        else -> -1
    }

    private fun RecoveryTarget.payloadName(): String = when (this) {
        RecoveryTarget.LEADER -> "leader"
        RecoveryTarget.PARTY -> "party"
        RecoveryTarget.ENEMIES -> "enemies"
        RecoveryTarget.ALL -> "all"
    }

    private fun CheatResource.payloadName(): String = when (this) {
        CheatResource.HP -> "hp"
        CheatResource.MP -> "mp"
        CheatResource.TP -> "tp"
    }

    private fun CheatActorStat.payloadName(): String = when (this) {
        CheatActorStat.HP -> "hp"
        CheatActorStat.MP -> "mp"
        CheatActorStat.TP -> "tp"
        CheatActorStat.EXP -> "exp"
    }

    private fun Double.boundedSpeed(): Double =
        takeIf { it.isFinite() }?.coerceIn(1.0, 8.0) ?: 1.0
}
