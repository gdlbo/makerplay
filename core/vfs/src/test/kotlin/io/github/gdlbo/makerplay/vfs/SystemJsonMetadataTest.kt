package io.github.gdlbo.makerplay.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class SystemJsonMetadataTest {

    @Test
    fun parsesModelledFieldsAndIgnoresTheRest() {
        val metadata = SystemJsonMetadata.parse(
            """{"gameTitle":"Game","hasEncryptedImages":true,"hasEncryptedAudio":false,""" +
                """"encryptionKey":"0123456789abcdef0123456789abcdef","startMapId":42,""" +
                """"title1Name":"Forest","title2Name":"Frame","titleBgm":{"name":"Theme1","volume":90},""" +
                """"switches":[null,"a","b"],"variables":[null,1,2],"terms":{"messages":{}},""" +
                """"pluginBlob":{"nested":[1,2,3]}}""",
        )

        assertEquals(
            SystemJsonMetadata(
                gameTitle = "Game",
                hasEncryptedImages = true,
                hasEncryptedAudio = false,
                encryptionKey = "0123456789abcdef0123456789abcdef",
                startMapId = 42,
                title1Name = "Forest",
                title2Name = "Frame",
                titleBgm = SystemJsonMetadata.TitleBgm(name = "Theme1"),
            ),
            metadata,
        )
    }

    @Test
    fun toleratesBomMissingAndNullFields() {
        assertEquals(
            SystemJsonMetadata(gameTitle = "Game"),
            SystemJsonMetadata.parse("\uFEFF{\"gameTitle\":\"Game\",\"hasEncryptedImages\":null," +
                "\"encryptionKey\":null,\"startMapId\":null,\"titleBgm\":null}"),
        )
        assertEquals(SystemJsonMetadata(), SystemJsonMetadata.parse("{}"))
    }

    @Test
    fun acceptsStringEncodedBooleanAndInt() {
        val metadata = SystemJsonMetadata.parse(
            """{"hasEncryptedImages":"true","startMapId":"7"}""",
        )

        assertEquals(true, metadata?.hasEncryptedImages)
        assertEquals(7, metadata?.startMapId)
    }

    @Test
    fun duplicateKeysKeepTheLastValue() {
        assertEquals(
            2,
            SystemJsonMetadata.parse("""{"startMapId":1,"startMapId":2}""")?.startMapId,
        )
    }

    /**
     * Hand-edited files with wrongly-typed fields must keep the old DOM
     * per-field semantics instead of failing the whole parse.
     */
    @Test
    fun wronglyTypedFieldsFallBackToDomSemantics() {
        val metadata = SystemJsonMetadata.parse(
            """{"gameTitle":42,"hasEncryptedImages":true,"encryptionKey":123,""" +
                """"startMapId":7.0,"title1Name":42,"titleBgm":{"name":42}}""",
        )

        assertEquals("42", metadata?.gameTitle)
        assertEquals(true, metadata?.hasEncryptedImages)
        assertEquals("123", metadata?.encryptionKey)
        assertNull(metadata?.startMapId)
        assertEquals("42", metadata?.title1Name)
        assertEquals("42", metadata?.titleBgm?.name)
    }

    @Test
    fun nonObjectTitleBgmIsIgnored() {
        assertNull(SystemJsonMetadata.parse("""{"titleBgm":"Theme1"}""")?.titleBgm)
        assertNull(SystemJsonMetadata.parse("""{"titleBgm":{"name":null}}""")?.titleBgm?.name)
    }

    @Test
    fun returnsNullForNonObjectsMalformedAndProtectedPayloads() {
        assertNull(SystemJsonMetadata.parse("[1,2,3]"))
        assertNull(SystemJsonMetadata.parse("{not-json"))
        assertNull(SystemJsonMetadata.parse(""))
        val container = ByteArray(32)
        "Salted__".toByteArray().copyInto(container)
        assertNull(
            SystemJsonMetadata.parse(Base64.getEncoder().encodeToString(container)),
        )
    }
}
