// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

const val LYRIC_FONT_DEFAULT_ID = ""

enum class BuiltinLyricFont(
    val id: String,
    val systemFamilyName: String,
) {
    FOLLOW_THEME(LYRIC_FONT_DEFAULT_ID, "default"),
    SANS_SERIF("builtin:sans", "sans-serif"),
    SERIF("builtin:serif", "serif"),
    ROUNDED("builtin:rounded", "sans-serif-rounded"),
    LIGHT("builtin:light", "sans-serif-light"),
    CONDENSED("builtin:condensed", "sans-serif-condensed"),
    MONOSPACE("builtin:monospace", "monospace"),
    ;

    companion object {
        fun fromId(id: String): BuiltinLyricFont? = entries.firstOrNull { it.id == id }
    }
}

data class LyricFontEntry(
    val id: String,
    val displayName: String,
    val fileName: String,
    val format: String,
    val familyName: String = "",
    val styleName: String = "",
    val sizeBytes: Long = 0L,
    val addedAt: Long = 0L,
    val sha256: String = "",
)

data class LyricFontConfig(
    val selectedFontId: String = LYRIC_FONT_DEFAULT_ID,
    val applyToPlayer: Boolean = true,
    val applyToFloatingLyrics: Boolean = true,
    val applyToLyricReader: Boolean = true,
    val overrideThemeFont: Boolean = true,
    val previewText: String = "",
)

data class LyricFontImportBatchResult(
    val imported: List<LyricFontEntry> = emptyList(),
    val skippedDuplicates: Int = 0,
    val failedNames: List<String> = emptyList(),
) {
    val totalProcessed: Int get() = imported.size + skippedDuplicates + failedNames.size
}

internal data class ParsedFontMetadata(
    val format: String,
    val familyName: String = "",
    val styleName: String = "",
)

internal object LyricFontValidator {
    private val supportedExtensions = setOf("ttf", "otf", "ttc")

    fun isSupportedExtension(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in supportedExtensions
    }

    fun isSupportedHeader(header: ByteArray): Boolean {
        if (header.size < 4) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val tag = String(header, 0, 4, StandardCharsets.US_ASCII)
        return isTtf || tag == "OTTO" || tag == "ttcf" || tag == "true"
    }

    fun detectFormat(header: ByteArray, fallbackFileName: String = ""): String {
        if (header.size >= 4) {
            val tag = String(header, 0, 4, StandardCharsets.US_ASCII)
            when {
                tag == "OTTO" -> return "OTF"
                tag == "ttcf" -> return "TTC"
                (header[0].toInt() and 0xFF) == 0x00 &&
                    (header[1].toInt() and 0xFF) == 0x01 &&
                    (header[2].toInt() and 0xFF) == 0x00 &&
                    (header[3].toInt() and 0xFF) == 0x00 -> return "TTF"
                tag == "true" -> return "TTF"
            }
        }
        return when (fallbackFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "otf" -> "OTF"
            "ttc" -> "TTC"
            else -> "TTF"
        }
    }

    fun sanitizeFileName(rawName: String?, fallbackFormat: String = "TTF"): String {
        val fallbackExt = fallbackFormat.lowercase(Locale.ROOT).takeIf { it in supportedExtensions } ?: "ttf"
        val cleaned = (rawName ?: "")
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
            .ifBlank { "CustomFont.$fallbackExt" }
        return if (isSupportedExtension(cleaned)) cleaned else "$cleaned.$fallbackExt"
    }

    fun defaultDisplayName(fileName: String, metadata: ParsedFontMetadata): String {
        if (metadata.familyName.isNotBlank()) {
            val style = metadata.styleName.trim()
            val showStyle = style.isNotEmpty() &&
                !style.equals("Regular", ignoreCase = true) &&
                !style.equals("Normal", ignoreCase = true) &&
                !metadata.familyName.contains(style, ignoreCase = true)
            return if (showStyle) "${metadata.familyName} $style" else metadata.familyName
        }
        return fileName.substringBeforeLast('.').trim().ifBlank { fileName }
    }

    /**
     * Extracts font family (Name ID 16/1) and style (Name ID 17/2) from SFNT TTF/OTF/TTC files.
     * Bounded and fault-tolerant: returns empty strings on malformed tables.
     */
    fun parseMetadata(file: File, fallbackFileName: String = file.name): ParsedFontMetadata {
        val header = ByteArray(4)
        val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        val format = detectFormat(if (read >= 4) header else ByteArray(0), fallbackFileName)
        if (read < 4 || !isSupportedHeader(header)) return ParsedFontMetadata(format = format)
        return runCatching {
            file.inputStream().use { stream ->
                val maxHeaderRead = minOf(file.length(), 4L * 1024L * 1024L).toInt().coerceAtLeast(16)
                // Read just enough of the SFNT directory to locate the 'name' table, or read bounded file prefix.
                val bytes = ByteArray(maxHeaderRead)
                var total = 0
                while (total < maxHeaderRead) {
                    val count = stream.read(bytes, total, maxHeaderRead - total)
                    if (count <= 0) break
                    total += count
                }
                parseSfntNames(bytes, total, format)
            }
        }.getOrDefault(ParsedFontMetadata(format = format))
    }

    private fun parseSfntNames(bytes: ByteArray, length: Int, format: String): ParsedFontMetadata {
        if (length < 16) return ParsedFontMetadata(format = format)
        val buf = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.BIG_ENDIAN)
        val sfntOffset = if (String(bytes, 0, 4, StandardCharsets.US_ASCII) == "ttcf") {
            if (length < 16) return ParsedFontMetadata(format = format)
            val numFonts = buf.getInt(8)
            if (numFonts <= 0) return ParsedFontMetadata(format = format)
            buf.getInt(12)
        } else {
            0
        }
        if (sfntOffset < 0 || sfntOffset + 12 > length) return ParsedFontMetadata(format = format)
        val numTables = buf.getShort(sfntOffset + 4).toInt() and 0xFFFF
        if (numTables <= 0 || numTables > 128) return ParsedFontMetadata(format = format)

        var nameTableOffset = -1
        var nameTableLength = 0
        val tableDirStart = sfntOffset + 12
        for (i in 0 until numTables) {
            val recPos = tableDirStart + i * 16
            if (recPos + 16 > length) break
            if (bytes[recPos] == 'n'.code.toByte() &&
                bytes[recPos + 1] == 'a'.code.toByte() &&
                bytes[recPos + 2] == 'm'.code.toByte() &&
                bytes[recPos + 3] == 'e'.code.toByte()
            ) {
                nameTableOffset = buf.getInt(recPos + 8)
                nameTableLength = buf.getInt(recPos + 12)
                break
            }
        }
        if (nameTableOffset < 0 || nameTableOffset + 6 > length || nameTableLength <= 6) {
            return ParsedFontMetadata(format = format)
        }

        val count = buf.getShort(nameTableOffset + 2).toInt() and 0xFFFF
        val stringOffset = buf.getShort(nameTableOffset + 4).toInt() and 0xFFFF
        val storageStart = nameTableOffset + stringOffset
        if (count <= 0 || count > 2048 || storageStart > length) {
            return ParsedFontMetadata(format = format)
        }

        var bestFamily = ""
        var bestFamilyPriority = -1
        var bestPreferredFamily = ""
        var bestPreferredFamilyPriority = -1
        var bestStyle = ""
        var bestStylePriority = -1
        var bestPreferredStyle = ""
        var bestPreferredStylePriority = -1

        for (i in 0 until count) {
            val recPos = nameTableOffset + 6 + i * 12
            if (recPos + 12 > length) break
            val platformId = buf.getShort(recPos).toInt() and 0xFFFF
            val encodingId = buf.getShort(recPos + 2).toInt() and 0xFFFF
            val languageId = buf.getShort(recPos + 4).toInt() and 0xFFFF
            val nameId = buf.getShort(recPos + 6).toInt() and 0xFFFF
            if (nameId != 1 && nameId != 2 && nameId != 16 && nameId != 17) continue
            val strLen = buf.getShort(recPos + 8).toInt() and 0xFFFF
            val strOff = buf.getShort(recPos + 10).toInt() and 0xFFFF
            val absStart = storageStart + strOff
            if (strLen <= 0 || strLen > 512 || absStart < 0 || absStart + strLen > length) continue

            val decoded = decodeNameRecord(bytes, absStart, strLen, platformId, encodingId)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: continue
            val priority = languagePriority(platformId, languageId)
            when (nameId) {
                16 -> if (priority > bestPreferredFamilyPriority) {
                    bestPreferredFamily = decoded
                    bestPreferredFamilyPriority = priority
                }
                1 -> if (priority > bestFamilyPriority) {
                    bestFamily = decoded
                    bestFamilyPriority = priority
                }
                17 -> if (priority > bestPreferredStylePriority) {
                    bestPreferredStyle = decoded
                    bestPreferredStylePriority = priority
                }
                2 -> if (priority > bestStylePriority) {
                    bestStyle = decoded
                    bestStylePriority = priority
                }
            }
        }
        return ParsedFontMetadata(
            format = format,
            familyName = bestPreferredFamily.ifBlank { bestFamily },
            styleName = bestPreferredStyle.ifBlank { bestStyle },
        )
    }

    private fun decodeNameRecord(
        bytes: ByteArray,
        offset: Int,
        len: Int,
        platformId: Int,
        encodingId: Int,
    ): String? {
        val raw = when {
            platformId == 0 || (platformId == 3 && (encodingId == 1 || encodingId == 10 || encodingId == 0)) -> {
                String(bytes, offset, len, StandardCharsets.UTF_16BE)
            }
            platformId == 1 && encodingId == 0 -> {
                String(bytes, offset, len, StandardCharsets.ISO_8859_1)
            }
            else -> return null
        }
        val cleaned = raw.filter { it >= ' ' && it != '\u007F' }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun languagePriority(platformId: Int, languageId: Int): Int = when {
        // Prefer Simplified Chinese (0x0804) -> Traditional Chinese -> English (0x0409) -> Unicode -> Mac English
        platformId == 3 && languageId == 0x0804 -> 100
        platformId == 3 && (languageId == 0x0404 || languageId == 0x0C04 || languageId == 0x1004) -> 90
        platformId == 3 && languageId == 0x0409 -> 80
        platformId == 0 -> 70
        platformId == 3 -> 60
        platformId == 1 && languageId == 0 -> 50
        else -> 20
    }
}

class LyricFontStore(private val context: Context) {
    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "lyric_fonts")
    private val indexFile = File(directory, "index.json")
    private val prefs = appContext.getSharedPreferences("aura.lyric-fonts.v1", Context.MODE_PRIVATE)

    private val lock = Any()
    private val typefaceCache = ConcurrentHashMap<String, Typeface>()
    private val fontFamilyCache = ConcurrentHashMap<String, FontFamily>()

    private val _entries = MutableStateFlow(readEntries())
    val entriesState: StateFlow<List<LyricFontEntry>> = _entries.asStateFlow()

    private val _config = MutableStateFlow(sanitizeConfig(readConfig(), _entries.value))
    val configState: StateFlow<LyricFontConfig> = _config.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    val currentConfig: LyricFontConfig get() = _config.value

    fun entries(): List<LyricFontEntry> = synchronized(lock) {
        val current = readEntries()
        _entries.value = current
        current
    }

    fun updateConfig(change: (LyricFontConfig) -> LyricFontConfig) = synchronized(lock) {
        val next = sanitizeConfig(change(_config.value), _entries.value)
        if (next == _config.value) return@synchronized
        _config.value = next
        writeConfig(next)
        _revision.value += 1L
    }

    fun selectFont(fontId: String) {
        updateConfig { it.copy(selectedFontId = fontId) }
    }

    fun resolveTypeface(fontId: String): Typeface? {
        if (fontId.isBlank()) return null
        BuiltinLyricFont.fromId(fontId)?.let { builtin ->
            if (builtin == BuiltinLyricFont.FOLLOW_THEME) return null
            return typefaceCache.computeIfAbsent(builtin.id) {
                Typeface.create(builtin.systemFamilyName, Typeface.NORMAL)
            }
        }
        typefaceCache[fontId]?.let { return it }
        val file = fontFileOrNull(fontId) ?: return null
        if (!file.isFile) return null
        return runCatching { Typeface.createFromFile(file) }.getOrNull()?.also { tf ->
            typefaceCache[fontId] = tf
        }
    }

    fun resolveFontFamily(fontId: String): FontFamily? {
        if (fontId.isBlank()) return null
        BuiltinLyricFont.fromId(fontId)?.let { builtin ->
            return when (builtin) {
                BuiltinLyricFont.FOLLOW_THEME -> null
                BuiltinLyricFont.SANS_SERIF -> FontFamily.SansSerif
                BuiltinLyricFont.SERIF -> FontFamily.Serif
                BuiltinLyricFont.MONOSPACE -> FontFamily.Monospace
                BuiltinLyricFont.ROUNDED,
                BuiltinLyricFont.LIGHT,
                BuiltinLyricFont.CONDENSED,
                -> fontFamilyCache.computeIfAbsent(builtin.id) {
                    FontFamily(Typeface.create(builtin.systemFamilyName, Typeface.NORMAL))
                }
            }
        }
        fontFamilyCache[fontId]?.let { return it }
        val tf = resolveTypeface(fontId) ?: return null
        return FontFamily(tf).also { fontFamilyCache[fontId] = it }
    }

    fun resolveActivePlayerTypeface(config: LyricFontConfig = _config.value): Pair<String, Typeface?> {
        if (!config.applyToPlayer || config.selectedFontId.isBlank()) return LYRIC_FONT_DEFAULT_ID to null
        val tf = resolveTypeface(config.selectedFontId)
        return if (tf != null) config.selectedFontId to tf else LYRIC_FONT_DEFAULT_ID to null
    }

    fun resolveActiveFloatingTypeface(config: LyricFontConfig = _config.value): Typeface? {
        if (!config.applyToFloatingLyrics || config.selectedFontId.isBlank()) return null
        return resolveTypeface(config.selectedFontId)
    }

    fun resolveActiveReaderFontFamily(config: LyricFontConfig = _config.value): FontFamily? {
        if (!config.applyToLyricReader || config.selectedFontId.isBlank()) return null
        return resolveFontFamily(config.selectedFontId)
    }

    fun findEntry(id: String): LyricFontEntry? = _entries.value.firstOrNull { it.id == id }

    fun importFromUri(uri: Uri): Result<LyricFontEntry> = runCatching {
        val displayName = queryDocumentDisplayName(uri) ?: "CustomFont.ttf"
        val bytes = readBoundedBytesFromUri(uri, MAX_SINGLE_FONT_BYTES)
            ?: error("Unable to open font file")
        importBytesInternal(
            rawFileName = displayName,
            bytes = bytes,
            customDisplayName = null,
            skipIfDuplicate = false,
        ) ?: error("Duplicate font")
    }

    fun importFromUris(uris: List<Uri>): LyricFontImportBatchResult {
        val imported = mutableListOf<LyricFontEntry>()
        val failed = mutableListOf<String>()
        var skipped = 0
        for (uri in uris) {
            val rawName = queryDocumentDisplayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "font"
            val result = runCatching {
                val bytes = readBoundedBytesFromUri(uri, MAX_SINGLE_FONT_BYTES)
                    ?: error("Unable to open font file")
                importBytesInternal(
                    rawFileName = rawName,
                    bytes = bytes,
                    customDisplayName = null,
                    skipIfDuplicate = uris.size > 1,
                )
            }
            result.onSuccess { entry ->
                if (entry != null) imported += entry else skipped++
            }.onFailure {
                failed += rawName
            }
        }
        return LyricFontImportBatchResult(imported = imported, skippedDuplicates = skipped, failedNames = failed)
    }

    /**
     * Scans Download/Aura Player/Fonts (the shared font folder also used by Lyric Share)
     * and imports any valid fonts not already present in the library.
     */
    fun importFromDownloadsFolder(): LyricFontImportBatchResult {
        val imported = mutableListOf<LyricFontEntry>()
        val failed = mutableListOf<String>()
        var skipped = 0
        val seenNames = HashSet<String>()

        val resolver = appContext.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("%$FONT_DOWNLOAD_SUBDIR%"),
                "${MediaStore.Downloads.DISPLAY_NAME} ASC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val fileName = cursor.getString(nameCol) ?: continue
                    if (!LyricFontValidator.isSupportedExtension(fileName)) continue
                    if (!seenNames.add(fileName.lowercase(Locale.ROOT))) continue
                    val id = cursor.getLong(idCol)
                    val contentUri = Uri.withAppendedPath(collection, id.toString())
                    val result = runCatching {
                        val bytes = readBoundedBytesFromUri(contentUri, MAX_SINGLE_FONT_BYTES)
                            ?: error("Unable to read download font")
                        importBytesInternal(
                            rawFileName = fileName,
                            bytes = bytes,
                            customDisplayName = null,
                            skipIfDuplicate = true,
                        )
                    }
                    result.onSuccess { entry ->
                        if (entry != null) imported += entry else skipped++
                    }.onFailure {
                        failed += fileName
                    }
                }
            }
        }

        runCatching {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                FONT_DOWNLOAD_SUBDIR,
            )
            publicDir.listFiles()
                ?.filter { it.isFile && LyricFontValidator.isSupportedExtension(it.name) }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?.forEach { file ->
                    if (!seenNames.add(file.name.lowercase(Locale.ROOT))) return@forEach
                    val result = runCatching {
                        require(file.length() in 4L..MAX_SINGLE_FONT_BYTES)
                        val bytes = file.readBytes()
                        importBytesInternal(
                            rawFileName = file.name,
                            bytes = bytes,
                            customDisplayName = null,
                            skipIfDuplicate = true,
                        )
                    }
                    result.onSuccess { entry ->
                        if (entry != null) imported += entry else skipped++
                    }.onFailure {
                        failed += file.name
                    }
                }
        }

        return LyricFontImportBatchResult(imported = imported, skippedDuplicates = skipped, failedNames = failed)
    }

    fun replaceFontFile(id: String, uri: Uri): Result<LyricFontEntry> = runCatching {
        val rawName = queryDocumentDisplayName(uri) ?: "CustomFont.ttf"
        val bytes = readBoundedBytesFromUri(uri, MAX_SINGLE_FONT_BYTES)
            ?: error("Unable to open font file")
        require(bytes.size >= 4 && LyricFontValidator.isSupportedHeader(bytes)) { "Invalid font header" }

        synchronized(lock) {
            val current = readEntries().toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            require(idx >= 0) { "Font entry not found" }
            val existing = current[idx]

            directory.mkdirs()
            val probe = File(directory, "$id.probe.tmp")
            val verifiedTypeface: Typeface
            val metadata: ParsedFontMetadata
            try {
                probe.writeBytes(bytes)
                verifiedTypeface = Typeface.createFromFile(probe)
                metadata = LyricFontValidator.parseMetadata(probe, rawName)
            } catch (t: Throwable) {
                probe.delete()
                throw t
            }

            val ext = metadata.format.lowercase(Locale.ROOT)
            val target = fontFile(id, ext)
            fontFilesForId(id).filter { it != probe && it != target }.forEach { it.delete() }
            if (target.exists()) target.delete()
            check(probe.renameTo(target)) { "Failed to commit font file" }

            val safeName = LyricFontValidator.sanitizeFileName(rawName, metadata.format)
            val updated = existing.copy(
                fileName = safeName,
                format = metadata.format,
                familyName = metadata.familyName,
                styleName = metadata.styleName,
                sizeBytes = target.length(),
                sha256 = sha256Hex(bytes),
            )
            current[idx] = updated
            writeIndex(current)
            typefaceCache[id] = verifiedTypeface
            fontFamilyCache[id] = FontFamily(verifiedTypeface)
            _entries.value = current
            _revision.value += 1L
            updated
        }
    }

    fun rename(id: String, newDisplayName: String): Boolean = synchronized(lock) {
        val trimmed = newDisplayName.trim().take(120)
        if (trimmed.isEmpty()) return@synchronized false
        val current = readEntries().toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        current[idx] = current[idx].copy(displayName = trimmed)
        writeIndex(current)
        _entries.value = current
        _revision.value += 1L
        true
    }

    fun delete(id: String) = delete(setOf(id))

    fun delete(ids: Set<String>) = synchronized(lock) {
        if (ids.isEmpty()) return@synchronized
        val next = readEntries().filterNot { it.id in ids }
        ids.forEach { id ->
            typefaceCache.remove(id)
            fontFamilyCache.remove(id)
            fontFilesForId(id).forEach { runCatching { it.delete() } }
        }
        writeIndex(next)
        _entries.value = next
        val sanitized = sanitizeConfig(_config.value, next)
        if (sanitized != _config.value) {
            _config.value = sanitized
            writeConfig(sanitized)
        }
        _revision.value += 1L
    }

    fun writeFontFile(id: String, output: OutputStream) {
        val file = fontFileOrNull(id) ?: error("Font file missing")
        require(file.isFile) { "Font file missing" }
        file.inputStream().use { input -> input.copyTo(output) }
    }

    fun writeZip(selected: List<LyricFontEntry>, output: OutputStream) {
        require(selected.isNotEmpty())
        ZipOutputStream(output.buffered()).use { zip ->
            val manifest = JSONArray()
            val usedNames = HashSet<String>()
            selected.forEach { entry ->
                val file = fontFileOrNull(entry.id) ?: return@forEach
                if (!file.isFile) return@forEach
                val ext = entry.format.lowercase(Locale.ROOT).takeIf { it in setOf("ttf", "otf", "ttc") } ?: "ttf"
                var zipFileName = "${safeZipStem(entry.displayName)}-${entry.id.take(8)}.$ext"
                var suffix = 1
                while (!usedNames.add(zipFileName.lowercase(Locale.ROOT))) {
                    zipFileName = "${safeZipStem(entry.displayName)}-${entry.id.take(8)}-$suffix.$ext"
                    suffix++
                }
                manifest.put(
                    JSONObject()
                        .put("id", entry.id)
                        .put("displayName", entry.displayName)
                        .put("fileName", entry.fileName)
                        .put("format", entry.format)
                        .put("zipEntryName", zipFileName),
                )
                zip.putNextEntry(ZipEntry(zipFileName))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry(ZIP_MANIFEST_NAME))
            zip.write(manifest.toString(2).toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
    }

    /**
     * Imports either an Aura exported font-pack ZIP (with fonts.json) or any standard ZIP
     * containing .ttf / .otf / .ttc font files.
     */
    fun importZip(input: InputStream): LyricFontImportBatchResult {
        val files = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    val normalizedName = entry.name.replace('\\', '/').trimStart('/')
                    if (normalizedName.isNotBlank() && !normalizedName.contains("..") && normalizedName !in files) {
                        val isManifest = normalizedName.equals(ZIP_MANIFEST_NAME, ignoreCase = true)
                        val isFont = LyricFontValidator.isSupportedExtension(normalizedName)
                        if (isManifest || isFont) {
                            val remaining = MAX_ZIP_TOTAL_BYTES - totalBytes
                            if (remaining > 0L) {
                                val limit = minOf(remaining, if (isManifest) 2L * 1024L * 1024L else MAX_SINGLE_FONT_BYTES)
                                val bytes = runCatching { readBoundedStream(zip, limit) }.getOrNull()
                                if (bytes != null && bytes.isNotEmpty()) {
                                    totalBytes += bytes.size
                                    files[normalizedName] = bytes
                                }
                            }
                        }
                    }
                }
                zip.closeEntry()
            }
        }

        val imported = mutableListOf<LyricFontEntry>()
        val failed = mutableListOf<String>()
        var skipped = 0

        val manifestBytes = files.entries.firstOrNull { it.key.equals(ZIP_MANIFEST_NAME, ignoreCase = true) }?.value
        if (manifestBytes != null) {
            val manifest = JSONArray(manifestBytes.toString(StandardCharsets.UTF_8))
            val count = minOf(manifest.length(), MAX_FONTS_PER_ZIP)
            for (i in 0 until count) {
                val obj = manifest.optJSONObject(i) ?: continue
                val zipEntryName = obj.optString("zipEntryName").ifBlank { obj.optString("fileName") }
                val rawFileName = obj.optString("fileName").ifBlank { zipEntryName.substringAfterLast('/') }
                val displayName = obj.optString("displayName").trim().ifBlank { null }
                val bytes = files[zipEntryName]
                if (bytes == null) {
                    failed += rawFileName.ifBlank { zipEntryName }
                    continue
                }
                val result = runCatching {
                    importBytesInternal(
                        rawFileName = rawFileName,
                        bytes = bytes,
                        customDisplayName = displayName,
                        skipIfDuplicate = true,
                    )
                }
                result.onSuccess { entry ->
                    if (entry != null) imported += entry else skipped++
                }.onFailure {
                    failed += rawFileName
                }
            }
        } else {
            val fontEntries = files.entries
                .filter { LyricFontValidator.isSupportedExtension(it.key) }
                .take(MAX_FONTS_PER_ZIP)
            require(fontEntries.isNotEmpty()) { "No supported font files found in ZIP" }
            for ((path, bytes) in fontEntries) {
                val baseName = path.substringAfterLast('/')
                val result = runCatching {
                    importBytesInternal(
                        rawFileName = baseName,
                        bytes = bytes,
                        customDisplayName = null,
                        skipIfDuplicate = true,
                    )
                }
                result.onSuccess { entry ->
                    if (entry != null) imported += entry else skipped++
                }.onFailure {
                    failed += baseName
                }
            }
        }
        return LyricFontImportBatchResult(imported = imported, skippedDuplicates = skipped, failedNames = failed)
    }

    private fun importBytesInternal(
        rawFileName: String,
        bytes: ByteArray,
        customDisplayName: String?,
        skipIfDuplicate: Boolean,
    ): LyricFontEntry? {
        require(bytes.size >= 4 && LyricFontValidator.isSupportedHeader(bytes)) { "Unsupported font format" }
        val hash = sha256Hex(bytes)

        return synchronized(lock) {
            val current = readEntries().toMutableList()
            if (skipIfDuplicate && current.any { it.sha256 == hash && it.sha256.isNotEmpty() }) {
                return@synchronized null
            }
            directory.mkdirs()
            val id = UUID.randomUUID().toString()
            val probe = File(directory, "$id.probe.tmp")
            val verifiedTypeface: Typeface
            val metadata: ParsedFontMetadata
            try {
                probe.writeBytes(bytes)
                verifiedTypeface = Typeface.createFromFile(probe)
                metadata = LyricFontValidator.parseMetadata(probe, rawFileName)
            } catch (t: Throwable) {
                probe.delete()
                throw t
            }
            val safeFileName = LyricFontValidator.sanitizeFileName(rawFileName, metadata.format)
            val ext = metadata.format.lowercase(Locale.ROOT)
            val target = fontFile(id, ext)
            if (target.exists()) target.delete()
            check(probe.renameTo(target)) { "Failed to store font file" }

            val baseDisplayName = customDisplayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: LyricFontValidator.defaultDisplayName(safeFileName, metadata)
            val uniqueDisplayName = deduplicateDisplayName(baseDisplayName, current)

            val entry = LyricFontEntry(
                id = id,
                displayName = uniqueDisplayName,
                fileName = safeFileName,
                format = metadata.format,
                familyName = metadata.familyName,
                styleName = metadata.styleName,
                sizeBytes = target.length(),
                addedAt = System.currentTimeMillis(),
                sha256 = hash,
            )
            current.add(0, entry)
            writeIndex(current)
            typefaceCache[id] = verifiedTypeface
            fontFamilyCache[id] = FontFamily(verifiedTypeface)
            _entries.value = current
            _revision.value += 1L
            entry
        }
    }

    private fun deduplicateDisplayName(base: String, existing: List<LyricFontEntry>): String {
        val taken = existing.mapTo(HashSet()) { it.displayName.lowercase(Locale.ROOT) }
        if (base.lowercase(Locale.ROOT) !in taken) return base
        var idx = 2
        while (true) {
            val candidate = "$base ($idx)"
            if (candidate.lowercase(Locale.ROOT) !in taken) return candidate
            idx++
        }
    }

    private fun readEntries(): List<LyricFontEntry> = runCatching {
        if (!indexFile.isFile) return@runCatching emptyList()
        val array = JSONArray(indexFile.readText(StandardCharsets.UTF_8))
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty() || !ID_REGEX.matches(id)) continue
                val file = fontFileOrNull(id) ?: continue
                if (!file.isFile || file.length() < 4L) continue
                val fileName = item.optString("fileName").trim().ifBlank { file.name }
                val format = item.optString("format").trim().uppercase(Locale.ROOT)
                    .takeIf { it in setOf("TTF", "OTF", "TTC") } ?: "TTF"
                val displayName = item.optString("displayName").trim()
                    .ifBlank { fileName.substringBeforeLast('.') }
                add(
                    LyricFontEntry(
                        id = id,
                        displayName = displayName,
                        fileName = fileName,
                        format = format,
                        familyName = item.optString("familyName").trim(),
                        styleName = item.optString("styleName").trim(),
                        sizeBytes = item.optLong("sizeBytes", file.length()).takeIf { it > 0L } ?: file.length(),
                        addedAt = item.optLong("addedAt", file.lastModified()),
                        sha256 = item.optString("sha256").trim(),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun writeIndex(entries: List<LyricFontEntry>) {
        directory.mkdirs()
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("displayName", entry.displayName)
                    .put("fileName", entry.fileName)
                    .put("format", entry.format)
                    .put("familyName", entry.familyName)
                    .put("styleName", entry.styleName)
                    .put("sizeBytes", entry.sizeBytes)
                    .put("addedAt", entry.addedAt)
                    .put("sha256", entry.sha256),
            )
        }
        val tmp = File(directory, "index.json.tmp")
        tmp.writeText(array.toString(2), StandardCharsets.UTF_8)
        if (indexFile.exists()) indexFile.delete()
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(array.toString(2), StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readConfig(): LyricFontConfig = runCatching {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return@runCatching LyricFontConfig()
        val j = JSONObject(raw)
        val defaults = LyricFontConfig()
        LyricFontConfig(
            selectedFontId = j.optString("selectedFontId", defaults.selectedFontId).trim(),
            applyToPlayer = j.optBoolean("applyToPlayer", defaults.applyToPlayer),
            applyToFloatingLyrics = j.optBoolean("applyToFloatingLyrics", defaults.applyToFloatingLyrics),
            applyToLyricReader = j.optBoolean("applyToLyricReader", defaults.applyToLyricReader),
            overrideThemeFont = j.optBoolean("overrideThemeFont", defaults.overrideThemeFont),
            previewText = j.optString("previewText", defaults.previewText).take(240),
        )
    }.getOrDefault(LyricFontConfig())

    private fun writeConfig(config: LyricFontConfig) {
        val json = JSONObject()
            .put("selectedFontId", config.selectedFontId)
            .put("applyToPlayer", config.applyToPlayer)
            .put("applyToFloatingLyrics", config.applyToFloatingLyrics)
            .put("applyToLyricReader", config.applyToLyricReader)
            .put("overrideThemeFont", config.overrideThemeFont)
            .put("previewText", config.previewText)
        prefs.edit().putString(KEY_CONFIG, json.toString()).apply()
    }

    private fun sanitizeConfig(config: LyricFontConfig, entries: List<LyricFontEntry>): LyricFontConfig {
        val id = config.selectedFontId
        val valid = id.isEmpty() ||
            BuiltinLyricFont.fromId(id) != null ||
            entries.any { it.id == id }
        return if (valid) config else config.copy(selectedFontId = LYRIC_FONT_DEFAULT_ID)
    }

    private fun fontFile(id: String, ext: String): File {
        require(ID_REGEX.matches(id))
        val safeExt = ext.lowercase(Locale.ROOT).takeIf { it in setOf("ttf", "otf", "ttc") } ?: "ttf"
        return File(directory, "$id.$safeExt")
    }

    private fun fontFilesForId(id: String): List<File> {
        if (!ID_REGEX.matches(id)) return emptyList()
        return listOf("ttf", "otf", "ttc").map { File(directory, "$id.$it") }.filter { it.exists() }
    }

    internal fun fontFileOrNull(id: String): File? {
        if (!ID_REGEX.matches(id)) return null
        return listOf("ttf", "otf", "ttc")
            .map { File(directory, "$id.$it") }
            .firstOrNull { it.isFile }
    }

    private fun queryDocumentDisplayName(uri: Uri): String? =
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun readBoundedBytesFromUri(uri: Uri, maxBytes: Long): ByteArray? =
        appContext.contentResolver.openInputStream(uri)?.use { stream ->
            readBoundedStream(stream, maxBytes)
        }

    private fun readBoundedStream(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var size = 0L
        while (true) {
            val count = input.read(buffer)
            if (count <= 0) break
            size += count
            require(size <= limit) { "File exceeds maximum size limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    private fun safeZipStem(name: String): String =
        name.replace(Regex("[^A-Za-z0-9\\u4E00-\\u9FFF_-]+"), "_")
            .trim('_')
            .take(40)
            .ifBlank { "font" }

    companion object {
        private val ID_REGEX = Regex("[A-Za-z0-9-]+")
        private const val KEY_CONFIG = "config"
        private const val ZIP_MANIFEST_NAME = "fonts.json"
        private const val FONT_DOWNLOAD_SUBDIR = "Aura Player/Fonts"
        private const val MAX_SINGLE_FONT_BYTES = 64L * 1024L * 1024L
        private const val MAX_ZIP_TOTAL_BYTES = 256L * 1024L * 1024L
        private const val MAX_FONTS_PER_ZIP = 64
    }
}
