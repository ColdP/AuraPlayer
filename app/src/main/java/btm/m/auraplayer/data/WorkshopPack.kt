// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal const val MAX_PACK = 8 * 1024 * 1024
private const val MAX_EXPANDED = 16 * 1024 * 1024
private const val MAX_ASSET = 4 * 1024 * 1024
private val slot = Regex("textures/(player|mini|rear|play|pause|previous|next|settings)\\.png")
private val panelPath = Regex("panel/(?:[a-zA-Z0-9_-]+/)*[a-zA-Z0-9_-]+\\.(?:html|js|css|png|jpg|webp|woff2)")

internal fun InputStream.readLimited(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        require(output.size() + n <= limit) { "PACKAGE_TOO_LARGE" }
        output.write(buffer, 0, n)
    }
    return output.toByteArray()
}

class WorkshopPack internal constructor(internal val file: File, private val paths: Set<String>) {
    val hasPanel get() = "panel/index.html" in paths
    internal fun has(path: String) = path in paths
    internal fun read(path: String): ByteArray? {
        if (!has(path)) return null
        return ZipFile(file).use { zip ->
            zip.getInputStream(zip.getEntry(path) ?: return null).use { it.readLimited(MAX_ASSET) }
        }
    }
}

internal data class WorkshopImport(
    val raw: String,
    val manifest: WorkshopPluginManifest,
    val paths: Set<String> = emptySet(),
)

internal fun readWorkshopPackage(file: File, verify: Boolean): WorkshopImport {
    require(file.length() <= MAX_PACK) { "PACKAGE_TOO_LARGE" }
    val zipped = file.inputStream().use { it.read() == 80 && it.read() == 75 }
    if (!zipped) {
        require(file.length() <= WORKSHOP_MAX_MANIFEST_BYTES) { "PLUGIN_TOO_LARGE" }
        val raw = file.readText()
        val manifest = WorkshopCodec.parseManifest(raw)
        require(manifest.themePayload?.mod != true) { "ZIP_REQUIRED" }
        return WorkshopImport(raw, manifest)
    }
    return ZipFile(file).use { zip ->
        require(zip.size() in 1..96) { "INVALID_ENTRY_COUNT" }
        val paths = mutableSetOf<String>()
        var remaining = MAX_EXPANDED
        var pixels = 0L
        var raw: String? = null
        for (entry in zip.entries().asSequence()) {
            val name = entry.name
            require(name.length <= 160 && name.split('/').none { it == "." || it == ".." })
            if (entry.isDirectory) {
                require(name.matches(Regex("(?:[a-zA-Z0-9_-]+/)+")) && entry.size == 0L)
                continue
            }
            require(name == "plugin.json" || name == WORKSHOP_WIDGET_BACKGROUND || slot.matches(name) || panelPath.matches(name)) { "UNKNOWN_RESOURCE" }
            require(paths.add(name)) { "DUPLICATE_RESOURCE" }
            if (!verify && name != "plugin.json") continue
            val limit = if (name == "plugin.json") WORKSHOP_MAX_MANIFEST_BYTES else MAX_ASSET
            val bytes = zip.getInputStream(entry).use { it.readLimited(minOf(remaining, limit)) }
            remaining -= bytes.size
            require(bytes.isNotEmpty() && entry.size == bytes.size.toLong())
            require(CRC32().apply { update(bytes) }.value == entry.crc) { "BAD_CRC" }
            if (name == "plugin.json") raw = bytes.decodeToString(throwOnInvalidSequence = true)
            if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".webp")) {
                val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
                require(info.outWidth in 1..4096 && info.outHeight in 1..4096) { "INVALID_IMAGE" }
                if (slot.matches(name) || name == WORKSHOP_WIDGET_BACKGROUND) require(info.outMimeType == "image/png")
                if (name == WORKSHOP_WIDGET_BACKGROUND) {
                    require(info.outWidth <= 1024 && info.outHeight <= 512) { "INVALID_WIDGET_BACKGROUND" }
                }
                pixels += info.outWidth.toLong() * info.outHeight
                require(pixels <= 12_000_000) { "TOO_MANY_PIXELS" }
            }
        }
        val text = requireNotNull(raw) { "MISSING_PLUGIN_JSON" }
        val manifest = WorkshopCodec.parseManifest(text)
        paths.remove("plugin.json")
        if (manifest.category == WorkshopCategory.WIDGET) {
            require(paths == setOf(WORKSHOP_WIDGET_BACKGROUND)) { "INVALID_WIDGET_PACKAGE" }
        } else {
            require(WORKSHOP_WIDGET_BACKGROUND !in paths) { "INVALID_WIDGET_PACKAGE" }
            if (paths.isNotEmpty() || manifest.themePayload?.mod == true) {
                require(manifest.themePayload?.mod == true && (paths.any(slot::matches) || "panel/index.html" in paths))
            }
        }
        WorkshopImport(text, manifest, paths)
    }
}
