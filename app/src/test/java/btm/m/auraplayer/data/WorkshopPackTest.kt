// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkshopPackTest {
    private val manifest = """
        {"schemaVersion":1,"id":"test.mod","name":"Example","category":"THEME","payload":{"modVersion":1}}
    """.trimIndent()

    private fun withArchive(vararg paths: String, check: (File) -> Unit) {
        val root = File("../.verification").apply { mkdirs() }
        val file = File.createTempFile("workshop-", ".zip", root)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                for (name in listOf("plugin.json") + paths) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write((if (name == "plugin.json") manifest else "example").toByteArray())
                    zip.closeEntry()
                }
            }
            check(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun panelCanBeRestoredFromArchive() {
        withArchive("panel/index.html", "panel/deck.js") { file ->
            val installed = readWorkshopPackage(file, verify = true)
            val restored = readWorkshopPackage(file, verify = false)
            assertEquals(installed.paths, restored.paths)
            val pack = WorkshopPack(file, restored.paths)
            assertTrue(pack.hasPanel)
            assertEquals("example", pack.read("panel/deck.js")?.decodeToString())
            assertEquals(null, pack.read("plugin.json"))
        }
    }

    @Test
    fun rejectsMissingEntrypointAndUnknownFiles() {
        for (name in listOf("panel/deck.js", "other.html", "../panel/index.html", "nested/plugin.json")) {
            withArchive(name) { file ->
                assertTrue(runCatching { readWorkshopPackage(file, verify = true) }.isFailure)
            }
        }
    }

    @Test
    fun restoresSettingsTextureAndRejectsUnknownSlots() {
        withArchive("textures/settings.png") { file ->
            assertTrue("textures/settings.png" in readWorkshopPackage(file, verify = false).paths)
        }
        withArchive("textures/unknown.png") { file ->
            assertTrue(runCatching { readWorkshopPackage(file, verify = false) }.isFailure)
        }
    }

    @Test
    fun kugouSourceUsesBuiltinCatalogAndOptionalResolver() {
        val source = WorkshopCodec.parseManifest("""
            {"schemaVersion":1,"id":"test.kugou","name":"KuGou","category":"SOURCE",
             "payload":{"source":{"protocol":"KUGOU_BUILTIN","fields":["baseUrl","token"],
             "auth":{"type":"BEARER"}}}}
        """.trimIndent()).sourcePayload!!
        assertEquals(WorkshopSourceProtocol.KUGOU_BUILTIN, source.protocol)
        assertTrue(source.supportsBuiltinApi)
        assertEquals("BEARER", source.authType)
        assertEquals(listOf("baseUrl", "token"), source.authFields)
    }

    @Test
    fun streamLimitIsInclusive() {
        assertEquals(64, ByteArray(64).inputStream().readLimited(64).size)
        assertTrue(runCatching { ByteArray(65).inputStream().readLimited(64) }.isFailure)
    }
}
