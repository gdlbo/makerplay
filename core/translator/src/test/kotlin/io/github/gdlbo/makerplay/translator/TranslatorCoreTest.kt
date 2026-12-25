package io.github.gdlbo.makerplay.translator

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TranslatorConfigTest {
    @Test
    fun `normalizes base url`() {
        assertEquals(
            "https://api.openai.com/v1",
            TranslatorConfig(baseUrl = " https://api.openai.com/v1/ ").normalizedBaseUrl(),
        )
        assertEquals(
            "https://api.openai.com/v1",
            TranslatorConfig(
                baseUrl = "https://api.openai.com/v1/chat/completions",
            ).normalizedBaseUrl(),
        )
        assertEquals(
            "http://127.0.0.1:1234/v1/chat/completions",
            TranslatorConfig(baseUrl = "http://127.0.0.1:1234/v1").chatCompletionsUrl(),
        )
        assertEquals(
            "https://api.openai.com/v1",
            TranslatorConfig(
                baseUrl = "https://api.openai.com/v1/responses",
            ).normalizedBaseUrl(),
        )
        assertEquals(
            "https://api.openai.com/v1/responses",
            TranslatorConfig().responsesUrl(),
        )
    }

    @Test
    fun `validation rejects remote http and missing key but allows local`() {
        assertTrue(
            TranslatorConfig(baseUrl = "http://example.com/v1", apiKey = "k")
                .validationProblems().isNotEmpty(),
        )
        assertTrue(
            TranslatorConfig(baseUrl = "https://api.openai.com/v1", apiKey = "")
                .validationProblems().isNotEmpty(),
        )
        assertTrue(
            TranslatorConfig(baseUrl = "http://192.168.1.10:11434/v1", apiKey = "", model = "qwen")
                .validationProblems().isEmpty(),
        )
        assertTrue(TranslatorConfig.isLocalHost("172.16.0.5"))
        assertFalse(TranslatorConfig.isLocalHost("172.32.0.5"))
        assertFalse(TranslatorConfig.isLocalHost("8.8.8.8"))
    }

    @Test
    fun `presets use current cheap models and limits`() {
        assertEquals("gpt-6-luna", TranslatorConfig.DEFAULT_MODEL)
        val byId = TRANSLATOR_PRESETS.associateBy { it.id }
        assertEquals("gpt-6-luna", byId.getValue("openai").defaultModel)
        assertEquals("openai/gpt-6-luna", byId.getValue("openrouter").defaultModel)
        assertEquals("deepseek-flash", byId.getValue("deepseek").defaultModel)
        assertEquals("openai/gpt-oss-20b", byId.getValue("groq").defaultModel)
        assertTrue(byId.getValue("openai").contextLimitTokens > 1_000_000)
        assertTrue(
            TranslatorConfig(contextLimitTokens = 4_096, maxOutputTokens = 8_192)
                .validationProblems().isNotEmpty(),
        )
        assertTrue(TranslatorConfig.estimateTokens("こんにちは") >= 5)
    }

    @Test
    fun `glossary round trip`() {
        val parsed = parseGlossary("# comment\n勇者 = Герой\n魔王 -> Владыка тьмы\nbroken line\n")
        assertEquals(mapOf("勇者" to "Герой", "魔王" to "Владыка тьмы"), parsed)
        assertEquals(parsed, parseGlossary(formatGlossary(parsed)))
    }
}

class PlaceholderProtectorTest {
    @Test
    fun `protects and restores escape codes`() {
        val source = "\\C[1]勇者\\C[0]は\\V[2]ゴールドを手に入れた！\\."
        val protected = PlaceholderProtector.protect(source)
        assertFalse(protected.text.contains("\\C"))
        assertEquals(4, protected.tokens.size)
        val translated = "⟦MP0⟧Герой⟦MP1⟧ получил ⟦MP2⟧ золота!⟦MP3⟧"
        assertEquals(
            "\\C[1]Герой\\C[0] получил \\V[2] золота!\\.",
            PlaceholderProtector.restore(translated, protected.tokens),
        )
    }

    @Test
    fun `rejects dropped duplicated and invented tokens`() {
        val tokens = listOf("\\C[1]", "\\C[0]")
        assertNull(PlaceholderProtector.restore("⟦MP0⟧text", tokens))
        assertNull(PlaceholderProtector.restore("⟦MP0⟧⟦MP0⟧⟦MP1⟧", tokens))
        assertNull(PlaceholderProtector.restore("⟦MP0⟧⟦MP1⟧⟦MP7⟧", tokens))
    }

    @Test
    fun `translatable detection`() {
        assertTrue(PlaceholderProtector.isTranslatable("こんにちは"))
        assertTrue(PlaceholderProtector.isTranslatable("\\C[1]Hello\\C[0]"))
        assertFalse(PlaceholderProtector.isTranslatable("12345"))
        assertFalse(PlaceholderProtector.isTranslatable("\\C[1]\\I[2]"))
        assertFalse(PlaceholderProtector.isTranslatable("img/pictures/title.png"))
        assertFalse(PlaceholderProtector.isTranslatable("https://example.com/help"))
    }

    @Test
    fun `already in target script`() {
        assertTrue(PlaceholderProtector.looksAlreadyInTargetScript("Привет, мир", "ru"))
        assertFalse(PlaceholderProtector.looksAlreadyInTargetScript("こんにちは", "ru"))
        assertFalse(PlaceholderProtector.looksAlreadyInTargetScript("Hello", "ru"))
        assertFalse(PlaceholderProtector.looksAlreadyInTargetScript("Hello", "en"))
    }
}

class OpenAiCompatibleClientTest {
    private fun config() = TranslatorConfig(apiKey = "test-key", model = "test-model")

    private fun chatResponse(content: String): String =
        """{"choices":[{"message":{"role":"assistant","content":${jsonString(content)}}}]}"""

    private fun responsesResponse(content: String): String =
        """{"id":"resp_1","status":"completed","output":[{"type":"reasoning"},""" +
            """{"type":"message","content":[{"type":"output_text","text":${jsonString(content)}}]}]}"""

    private fun jsonString(value: String): String =
        kotlinx.serialization.json.JsonPrimitive(value).toString()

    @Test
    fun `translates batch and sends auth`() = runBlocking {
        var seenRequest: HttpRequest? = null
        val client = OpenAiCompatibleClient(transport = HttpTransport { request ->
            seenRequest = request
            HttpResponse(200, responsesResponse("""{"translations":["Привет","Мир"]}"""))
        })
        val result = client.translateBatch(listOf("Hello", "World"), config())
        assertEquals(listOf("Привет", "Мир"), result)
        assertEquals("Bearer test-key", seenRequest?.headers?.get("Authorization"))
        assertEquals("https://api.openai.com/v1/responses", seenRequest?.url)
        assertTrue(seenRequest?.body?.contains("\"text\"") == true)
        assertTrue(seenRequest?.body?.contains("json_schema") == true)
        assertTrue(seenRequest?.body?.contains("\"store\":false") == true)
        assertTrue(seenRequest?.body?.contains("\"max_output_tokens\":8192") == true)
        assertTrue(seenRequest?.body?.contains("\"effort\":\"none\"") == true)
    }

    @Test
    fun `falls back when structured output is rejected`() = runBlocking {
        var calls = 0
        val client = OpenAiCompatibleClient(transport = HttpTransport { request ->
            calls++
            if (request.body?.contains("json_schema") == true) {
                HttpResponse(400, """{"error":{"message":"text.format json_schema is not supported"}}""")
            } else {
                HttpResponse(200, responsesResponse("""["Привет"]"""))
            }
        })
        assertEquals(listOf("Привет"), client.translateBatch(listOf("Hello"), config()))
        assertEquals(2, calls)
    }

    @Test
    fun `falls back to chat completions and remembers it`() = runBlocking {
        val urls = mutableListOf<String>()
        val client = OpenAiCompatibleClient(transport = HttpTransport { request ->
            urls += request.url
            if (request.url.endsWith("/responses")) {
                HttpResponse(404, """{"error":{"message":"not found"}}""")
            } else {
                HttpResponse(200, chatResponse("""{"translations":["Привет"]}"""))
            }
        })
        assertEquals(listOf("Привет"), client.translateBatch(listOf("Hello"), config()))
        assertEquals(listOf("Привет"), client.translateBatch(listOf("Hello"), config()))
        assertEquals(
            listOf(
                "https://api.openai.com/v1/responses",
                "https://api.openai.com/v1/chat/completions",
                "https://api.openai.com/v1/chat/completions",
            ),
            urls,
        )
    }

    @Test
    fun `unsupported reasoning level steps down`() = runBlocking {
        val efforts = mutableListOf<String?>()
        val client = OpenAiCompatibleClient(transport = HttpTransport { request ->
            val effort = Regex("\"effort\":\"([a-z]+)\"")
                .find(request.body.orEmpty())?.groupValues?.get(1)
            efforts += effort
            if (effort == "max" || effort == "xhigh") {
                HttpResponse(
                    400,
                    """{"error":{"message":"reasoning.effort unsupported value"}}""",
                )
            } else {
                HttpResponse(200, responsesResponse("""{"translations":["ok"]}"""))
            }
        })
        val result = client.translateBatch(
            listOf("hi"),
            config().copy(reasoningEffort = "max"),
        )
        assertEquals(listOf("ok"), result)
        assertEquals(listOf("max", "xhigh", "high"), efforts)
    }

    @Test
    fun `parses fenced and index-keyed replies`() {
        assertEquals(
            listOf("a", "b"),
            OpenAiCompatibleClient.parseTranslationContent(
                "```json\n{\"translations\":[\"a\",\"b\"]}\n```",
                2,
            ),
        )
        assertEquals(
            listOf("a", "b"),
            OpenAiCompatibleClient.parseTranslationContent("""{"1":"b","0":"a"}""", 2),
        )
        assertEquals(
            listOf("a"),
            OpenAiCompatibleClient.parseTranslationContent(
                "Here you go: {\"translations\":[\"a\"]} hope it helps",
                1,
            ),
        )
        assertNull(OpenAiCompatibleClient.parseTranslationContent("""["only"]""", 2))
    }

    @Test
    fun `auth error is not retried`() = runBlocking {
        var calls = 0
        val client = OpenAiCompatibleClient(transport = HttpTransport {
            calls++
            HttpResponse(401, """{"error":{"message":"Invalid API key"}}""")
        })
        try {
            client.translateBatch(listOf("Hello"), config())
            fail("expected TranslatorException")
        } catch (expected: TranslatorException) {
            assertEquals(TranslatorErrorKind.AUTH, expected.kind)
            assertEquals("Invalid API key", expected.message)
        }
        assertEquals(1, calls)
    }

    @Test
    fun `rate limit retries then succeeds`() = runBlocking {
        var calls = 0
        val client = OpenAiCompatibleClient(transport = HttpTransport {
            calls++
            if (calls == 1) {
                HttpResponse(429, """{"error":{"message":"slow down"}}""", retryAfterSeconds = 0)
            } else {
                HttpResponse(200, chatResponse("""{"translations":["ok"]}"""))
            }
        })
        assertEquals(listOf("ok"), client.translateBatch(listOf("hi"), config()))
        assertEquals(2, calls)
    }

    @Test
    fun `test connection lists models and tolerates missing endpoint`() = runBlocking {
        val withModels = OpenAiCompatibleClient(transport = HttpTransport {
            HttpResponse(200, """{"data":[{"id":"gpt-6-luna"},{"id":"gpt-6.1-terra"}]}""")
        })
        assertEquals(listOf("gpt-6-luna", "gpt-6.1-terra"), withModels.testConnection(config()))
        val withoutModels = OpenAiCompatibleClient(transport = HttpTransport {
            HttpResponse(404, "{}")
        })
        assertEquals(emptyList<String>(), withoutModels.testConnection(config()))
    }
}

class TranslationEngineTest {
    private class FakeProvider(
        private val transform: (String) -> String = { "T:$it" },
    ) : TranslationProvider {
        val batches = mutableListOf<List<String>>()
        override suspend fun translateBatch(
            texts: List<String>,
            config: TranslatorConfig,
        ): List<String> {
            batches += texts
            return texts.map(transform)
        }

        override suspend fun testConnection(config: TranslatorConfig): List<String> = emptyList()
    }

    @Test
    fun `dedupes skips untranslatable and uses glossary and cache`() = runBlocking {
        val dir = Files.createTempDirectory("translator-test").toFile()
        val cache = TranslationCache(File(dir, "cache.json"), "ru")
        cache.put("cached", "из кэша")
        val provider = FakeProvider()
        val engine = TranslationEngine(provider, cache)
        val config = TranslatorConfig(
            apiKey = "k",
            glossary = mapOf("hero" to "герой"),
        )
        val result = engine.translateAll(
            listOf("hello", "hello", "123", "hero", "cached", "Привет"),
            config,
        )
        assertEquals("T:hello", result.translations["hello"])
        assertEquals("123", result.translations["123"])
        assertEquals("герой", result.translations["hero"])
        assertEquals("из кэша", result.translations["cached"])
        assertEquals("Привет", result.translations["Привет"]) // already Russian
        assertEquals(1, result.fromCache)
        assertEquals(listOf(listOf("hello")), provider.batches)
        // Second run is served from the persisted cache.
        val reloaded = TranslationCache(File(dir, "cache.json"), "ru")
        assertEquals("T:hello", reloaded.get("hello"))
    }

    @Test
    fun `broken placeholder falls back to original and is not cached`() = runBlocking {
        val dir = Files.createTempDirectory("translator-test").toFile()
        val cache = TranslationCache(File(dir, "cache.json"), "ru")
        val provider = FakeProvider { "no tokens here" }
        val engine = TranslationEngine(provider, cache)
        val result = engine.translateAll(
            listOf("\\C[1]danger"),
            TranslatorConfig(apiKey = "k"),
        )
        assertEquals("\\C[1]danger", result.translations["\\C[1]danger"])
        assertEquals(1, result.failed)
        assertNull(cache.get("\\C[1]danger"))
    }

    @Test
    fun `chunks by batch size and reports progress`() = runBlocking {
        val provider = FakeProvider()
        val engine = TranslationEngine(provider)
        val progress = mutableListOf<TranslationProgress>()
        val result = engine.translateAll(
            (1..5).map { "line $it" },
            TranslatorConfig(apiKey = "k", batchSize = 2, parallelBatches = 1),
            onProgress = { progress += it },
        )
        assertEquals(5, result.translated)
        assertEquals(3, provider.batches.size)
        assertEquals(5, progress.last().completed)
        assertEquals(5, progress.last().total)
    }
}

class RpgmDataTranslatorTest {
    private val mapJson = """
        {"displayName":"始まりの村","note":"<quest:1>","events":[null,
          {"id":1,"name":"EV001","note":"","pages":[{"list":[
            {"code":101,"indent":0,"parameters":["Actor1",0,0,2,"村長"]},
            {"code":401,"indent":0,"parameters":["\\C[1]勇者\\C[0]よ、よく来た。"]},
            {"code":102,"indent":0,"parameters":[["はい","いいえ"],1,0,2,0]},
            {"code":402,"indent":0,"parameters":[0,"はい"]},
            {"code":108,"indent":0,"parameters":["comment for plugins"]},
            {"code":355,"indent":0,"parameters":["${'$'}gameMessage.add('script')"]},
            {"code":111,"indent":0,"parameters":[4,1,1,"勇者"]},
            {"code":320,"indent":0,"parameters":[1,"勇者"]},
            {"code":0,"indent":0,"parameters":[]}
          ]}]}
        ]}
    """.trimIndent()

    @Test
    fun `extracts dialogue choices and speaker but not logic`() {
        val strings = RpgmDataTranslator.extract("Map001.json", mapJson)
        assertEquals(
            setOf("始まりの村", "村長", "\\C[1]勇者\\C[0]よ、よく来た。", "はい", "いいえ", "勇者"),
            strings,
        )
    }

    @Test
    fun `apply rewrites branch mirror and name comparison`() {
        val translations = mapOf(
            "始まりの村" to "Деревня начала",
            "村長" to "Староста",
            "\\C[1]勇者\\C[0]よ、よく来た。" to "\\C[1]Герой\\C[0], добро пожаловать.",
            "はい" to "Да",
            "いいえ" to "Нет",
            "勇者" to "Герой",
        )
        val applied = RpgmDataTranslator.apply("Map001.json", mapJson, translations)
        assertTrue(applied.contains("Деревня начала"))
        assertTrue(applied.contains("\"parameters\":[0,\"Да\"]"))
        assertTrue(applied.contains("\"parameters\":[4,1,1,\"Герой\"]"))
        assertTrue(applied.contains("comment for plugins"))
        assertTrue(applied.contains("<quest:1>"))
        assertFalse(applied.contains("はい"))
    }

    @Test
    fun `system terms extracted switches and title untouched`() {
        val system = """
            {"gameTitle":"Game","currencyUnit":"G","elements":["","炎"],
             "switches":["","switch_one"],"variables":["","var_one"],
             "terms":{"basic":["レベル","HP"],"commands":["戦う"],"params":["攻撃力"],
                      "messages":{"obtainGold":"%1\\Gを手に入れた！"}}}
        """.trimIndent()
        val strings = RpgmDataTranslator.extract("System.json", system)
        assertEquals(
            setOf("G", "炎", "レベル", "HP", "戦う", "攻撃力", "%1\\Gを手に入れた！"),
            strings,
        )
        val applied = RpgmDataTranslator.apply(
            "System.json",
            system,
            mapOf("戦う" to "Бой", "炎" to "Огонь"),
        )
        assertTrue(applied.contains("\"gameTitle\":\"Game\""))
        assertTrue(applied.contains("switch_one"))
        assertTrue(applied.contains("Бой"))
    }

    @Test
    fun `database fields and broken json`() {
        val actors = """[null,{"id":1,"name":"勇者","nickname":"希望","profile":"旅人",
            "faceName":"Actor1","note":"<tag>"}]"""
        assertEquals(
            setOf("勇者", "希望", "旅人"),
            RpgmDataTranslator.extract("Actors.json", actors),
        )
        assertEquals(emptySet<String>(), RpgmDataTranslator.extract("Map001.json", "{broken"))
        assertEquals("{broken", RpgmDataTranslator.apply("Map001.json", "{broken", emptyMap()))
    }
}

class TranslationModTest {
    @Test
    fun `generates overlay dictionary plugin and manifest`() = runBlocking {
        val root = Files.createTempDirectory("translator-game").toFile()
        val data = File(root, "data").apply { mkdirs() }
        File(data, "System.json").writeText(
            """{"gameTitle":"Game","currencyUnit":"G","terms":{"basic":[],"commands":["戦う"],"params":[],"messages":{}}}""",
        )
        File(data, "Map001.json").writeText(
            """{"displayName":"村","events":[null,{"pages":[{"list":[
                {"code":401,"indent":0,"parameters":["こんにちは"]}]}]}]}""",
        )
        val provider = object : TranslationProvider {
            override suspend fun translateBatch(
                texts: List<String>,
                config: TranslatorConfig,
            ): List<String> = texts.map { "RU:$it" }

            override suspend fun testConnection(config: TranslatorConfig) = emptyList<String>()
        }
        val modRoot = File(root, "mod")
        val manifest = TranslationModGenerator(TranslationEngine(provider)).generate(
            gameRoot = root,
            modRoot = modRoot,
            config = TranslatorConfig(apiKey = "k"),
        )
        assertEquals(4, manifest.stringCount)
        assertEquals(4, manifest.translatedCount)
        assertTrue(File(modRoot, "data/Map001.json").readText().contains("RU:こんにちは"))
        assertTrue(File(modRoot, "dictionary.json").readText().contains("RU:村"))
        assertTrue(
            File(modRoot, TranslationModManifest.PLUGIN_FILE_NAME)
                .readText().contains("MakerPlay translation dictionary"),
        )
        assertEquals(manifest, readTranslationManifest(modRoot))
        val overlay = loadTranslationOverlay(modRoot, "data/")
        assertTrue(overlay.containsKey("data/map001.json"))
        assertTrue(overlay.containsKey("www/data/map001.json"))
        // Game data files are untouched; the text inventory is saved in
        // its own folder inside the game folder, with substitution places.
        assertTrue(File(data, "Map001.json").readText().contains("こんにちは"))
        assertFalse(File(data, "Map001.json").readText().contains("RU:"))
        val inventory = File(root, "makerplay-translation/texts.json").readText()
        assertTrue(inventory.contains("こんにちは"))
        assertTrue(inventory.contains("RU:こんにちは"))
        assertTrue(inventory.contains("Map001.json"))
        assertTrue(inventory.contains("dialogue"))
        assertTrue(inventory.contains("parameters[0]"))
        assertTrue(
            File(root, "makerplay-translation/prompt.txt").readText()
                .contains("translations"),
        )
        val locations = RpgmDataTranslator.extractLocations(
            "Map001.json",
            File(data, "Map001.json").readText(),
        )
        assertEquals("dialogue", locations.getValue("こんにちは").single().kind)
    }
}
