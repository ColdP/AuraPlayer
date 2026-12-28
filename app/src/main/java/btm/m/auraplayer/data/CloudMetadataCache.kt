package btm.m.auraplayer.data

import android.util.JsonReader
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Bounded, disposable metadata only. Session cookies and expiring audio URLs are never stored. */
class CloudMetadataCache(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = 32L * 1024 * 1024,
) {
    companion object {
        const val FRESH_MS = 15L * 60 * 1000
        private const val RETAIN_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_ENTRIES = 1024
        private const val MEMORY_CACHE_LIMIT = 128
        private const val TOUCH_INTERVAL_MS = 5L * 60 * 1000
        private const val PRUNE_EVERY_WRITES = 16
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private data class MemoryEntry(val savedAt: Long, val rawJson: String)

    private val memoryCache = LinkedHashMap<String, MemoryEntry>(32, 0.75f, true)
    private var writesSincePrune = 0

    private fun putMemory(key: String, savedAt: Long, rawJson: String) {
        memoryCache[key] = MemoryEntry(savedAt, rawJson)
        while (memoryCache.size > MEMORY_CACHE_LIMIT) {
            val oldest = memoryCache.entries.firstOrNull()?.key ?: break
            memoryCache.remove(oldest)
        }
    }

    @Synchronized
    fun read(key: String, stale: Boolean = false): JSONObject? =
        read(key, FRESH_MS, stale)

    @Synchronized
    fun read(key: String, freshMs: Long, stale: Boolean = false): JSONObject? = runCatching {
        val currentMs = now()
        val maxAge = if (stale) RETAIN_MS else freshMs
        memoryCache[key]?.let { cached ->
            val age = currentMs - cached.savedAt
            if (age in 0..maxAge) {
                return@runCatching JSONObject(cached.rawJson)
            }
            if (age < 0 || age > RETAIN_MS) {
                memoryCache.remove(key)
            } else {
                return@runCatching null
            }
        }
        val file = File(directory, digest(key) + ".json")
        if (!file.isFile) return@runCatching null
        val entry = JSONObject(file.readText())
        val savedAt = entry.getLong("savedAt")
        val data = entry.getJSONObject("data")
        val rawData = data.toString()
        val age = currentMs - savedAt
        if (age in 0..RETAIN_MS) {
            putMemory(key, savedAt, rawData)
        }
        if (age < 0 || age > maxAge) return null
        if (currentMs - file.lastModified() > TOUCH_INTERVAL_MS) {
            file.setLastModified(currentMs)
        }
        data
    }.getOrNull()

    @Synchronized
    fun write(key: String, data: JSONObject) {
        runCatching {
            val currentMs = now()
            val rawData = data.toString()
            putMemory(key, currentMs, rawData)
            directory.mkdirs()
            val file = File(directory, digest(key) + ".json")
            val pending = File(directory, file.name + ".tmp")
            pending.writeText(JSONObject().put("key", key).put("savedAt", currentMs).put("data", data).toString())
            java.nio.file.Files.move(pending.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            writesSincePrune++
            if (writesSincePrune >= PRUNE_EVERY_WRITES) {
                writesSincePrune = 0
                val files = directory.listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.lastModified() }
                var bytes = files.sumOf { it.length() }
                var count = files.size
                for (old in files) {
                    if (bytes <= maxBytes && count <= MAX_ENTRIES) break
                    val size = old.length()
                    if (old.delete()) { bytes -= size; count-- }
                }
            }
        }
    }

    private fun readEntryKey(file: File): String? = runCatching {
        JsonReader(file.bufferedReader()).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "key") {
                    return@runCatching reader.nextString()
                } else {
                    reader.skipValue()
                }
            }
            null
        }
    }.getOrNull()

    @Synchronized
    fun remove(key: String) {
        memoryCache.remove(key)
        runCatching { File(directory, digest(key) + ".json").delete() }
    }

    @Synchronized
    fun removePrefix(prefix: String) {
        removePrefixes(listOf(prefix))
    }

    @Synchronized
    fun removePrefixes(prefixes: Collection<String>) {
        if (prefixes.isEmpty()) return
        val iterator = memoryCache.keys.iterator()
        while (iterator.hasNext()) {
            val k = iterator.next()
            if (prefixes.any { k.startsWith(it) }) {
                iterator.remove()
            }
        }
        directory.listFiles { f -> f.extension == "json" }.orEmpty().forEach { file ->
            val key = readEntryKey(file) ?: return@forEach
            if (prefixes.any { key.startsWith(it) }) {
                runCatching { file.delete() }
            }
        }
    }

    @Synchronized
    fun clear() {
        memoryCache.clear()
        writesSincePrune = 0
        directory.listFiles().orEmpty().filter { it.isFile }.forEach { file ->
            check(file.delete() || !file.exists()) { "CACHE_DELETE_FAILED" }
        }
    }
}
