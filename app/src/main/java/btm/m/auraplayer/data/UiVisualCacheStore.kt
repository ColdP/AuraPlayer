// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

internal data class PersistedBannerLab(
    val l: Float,
    val unitA: Float,
    val unitB: Float,
    val chroma: Float,
    val lowerL: Float,
    val lowerA: Float,
    val lowerB: Float,
)

/**
 * Lightweight, bounded disk persistence for derived visual metadata (cover aspect ratios,
 * extracted Monet/Oklab seed colors, and home banner dominant Oklab values) so cold starts
 * avoid duplicate image decodes and color-transition churn.
 */
internal object UiVisualCacheStore {
    private const val FILE_NAME = "ui-visual-cache.json"
    private const val SCHEMA_VERSION = 1
    private const val COVER_RATIO_LIMIT = 512
    private const val SEED_LIMIT = 512
    private const val BANNER_LAB_LIMIT = 64
    private const val SAVE_DEBOUNCE_MS = 1500L

    private val lock = Any()
    private val coverRatios = LinkedHashMap<String, Float>(64, 0.75f, true)
    private val monetSeeds = LinkedHashMap<String, Int>(64, 0.75f, true)
    private val oklabSeeds = LinkedHashMap<String, Int>(64, 0.75f, true)
    private val bannerLabs = LinkedHashMap<String, PersistedBannerLab>(16, 0.75f, true)

    private val warmed = AtomicBoolean(false)
    @Volatile
    private var appContext: Context? = null
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveJob: Job? = null

    private fun fileFor(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    fun warmAsync(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!warmed.compareAndSet(false, true)) return
        ioScope.launch {
            runCatching { loadFromDisk(ctx) }
        }
    }

    private fun loadFromDisk(context: Context) {
        val file = fileFor(context)
        if (!file.isFile) return
        val root = JSONObject(file.readText())
        if (root.optInt("version", 0) != SCHEMA_VERSION) return
        synchronized(lock) {
            root.optJSONObject("coverRatios")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optDouble(key, Double.NaN).toFloat()
                    if (value.isFinite() && value > 0f && key !in coverRatios) {
                        coverRatios[key] = value
                    }
                }
                trimLocked(coverRatios, COVER_RATIO_LIMIT)
            }
            root.optJSONObject("monetSeeds")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key !in monetSeeds) {
                        monetSeeds[key] = obj.optInt(key)
                    }
                }
                trimLocked(monetSeeds, SEED_LIMIT)
            }
            root.optJSONObject("oklabSeeds")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key !in oklabSeeds) {
                        oklabSeeds[key] = obj.optInt(key)
                    }
                }
                trimLocked(oklabSeeds, SEED_LIMIT)
            }
            root.optJSONObject("bannerLabs")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val entry = obj.optJSONObject(key) ?: continue
                    if (key !in bannerLabs) {
                        val lab = PersistedBannerLab(
                            l = entry.optDouble("l", 0.5).toFloat(),
                            unitA = entry.optDouble("ua", 0.0).toFloat(),
                            unitB = entry.optDouble("ub", 0.0).toFloat(),
                            chroma = entry.optDouble("c", 0.0).toFloat(),
                            lowerL = entry.optDouble("ll", entry.optDouble("l", 0.5)).toFloat(),
                            lowerA = entry.optDouble("la", 0.0).toFloat(),
                            lowerB = entry.optDouble("lb", 0.0).toFloat(),
                        )
                        if (lab.l.isFinite() && lab.unitA.isFinite() && lab.unitB.isFinite() &&
                            lab.chroma.isFinite() && lab.lowerL.isFinite() &&
                            lab.lowerA.isFinite() && lab.lowerB.isFinite()
                        ) {
                            bannerLabs[key] = lab
                        }
                    }
                }
                trimLocked(bannerLabs, BANNER_LAB_LIMIT)
            }
        }
    }

    fun getCoverRatio(uri: String): Float? {
        if (uri.isBlank()) return null
        return synchronized(lock) { coverRatios[uri] }
    }

    fun putCoverRatio(uri: String, ratio: Float, context: Context? = null) {
        if (uri.isBlank() || !ratio.isFinite() || ratio <= 0f) return
        val changed = synchronized(lock) {
            val prev = coverRatios[uri]
            coverRatios[uri] = ratio
            trimLocked(coverRatios, COVER_RATIO_LIMIT)
            prev != ratio
        }
        if (changed) scheduleSave(context)
    }

    fun getArtworkSeed(uri: String, useOklab: Boolean): Int? {
        if (uri.isBlank()) return null
        return synchronized(lock) {
            (if (useOklab) oklabSeeds else monetSeeds)[uri]
        }
    }

    fun putArtworkSeed(uri: String, seed: Int, useOklab: Boolean, context: Context? = null) {
        if (uri.isBlank()) return
        val changed = synchronized(lock) {
            val map = if (useOklab) oklabSeeds else monetSeeds
            val prev = map[uri]
            map[uri] = seed
            trimLocked(map, SEED_LIMIT)
            prev != seed
        }
        if (changed) scheduleSave(context)
    }

    fun getBannerLab(uri: String): PersistedBannerLab? {
        if (uri.isBlank()) return null
        return synchronized(lock) { bannerLabs[uri] }
    }

    fun putBannerLab(uri: String, lab: PersistedBannerLab, context: Context? = null) {
        if (uri.isBlank()) return
        val changed = synchronized(lock) {
            val prev = bannerLabs[uri]
            bannerLabs[uri] = lab
            trimLocked(bannerLabs, BANNER_LAB_LIMIT)
            prev != lab
        }
        if (changed) scheduleSave(context)
    }

    fun clear(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            saveJob?.cancel()
            saveJob = null
            coverRatios.clear()
            monetSeeds.clear()
            oklabSeeds.clear()
            bannerLabs.clear()
        }
        runCatching {
            val file = fileFor(ctx)
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
        }
    }

    fun diskSizeBytes(context: Context): Long {
        val file = fileFor(context.applicationContext)
        return if (file.isFile) file.length() else 0L
    }

    private fun scheduleSave(context: Context?) {
        val ctx = context?.applicationContext ?: appContext ?: return
        appContext = ctx
        synchronized(lock) {
            saveJob?.cancel()
            saveJob = ioScope.launch {
                delay(SAVE_DEBOUNCE_MS)
                runCatching { persistToDisk(ctx) }
            }
        }
    }

    private fun persistToDisk(context: Context) {
        val payload = synchronized(lock) {
            JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("coverRatios", JSONObject().apply {
                    for ((k, v) in coverRatios) put(k, v.toDouble())
                })
                .put("monetSeeds", JSONObject().apply {
                    for ((k, v) in monetSeeds) put(k, v)
                })
                .put("oklabSeeds", JSONObject().apply {
                    for ((k, v) in oklabSeeds) put(k, v)
                })
                .put("bannerLabs", JSONObject().apply {
                    for ((k, v) in bannerLabs) {
                        put(
                            k,
                            JSONObject()
                                .put("l", v.l.toDouble())
                                .put("ua", v.unitA.toDouble())
                                .put("ub", v.unitB.toDouble())
                                .put("c", v.chroma.toDouble())
                                .put("ll", v.lowerL.toDouble())
                                .put("la", v.lowerA.toDouble())
                                .put("lb", v.lowerB.toDouble()),
                        )
                    }
                })
                .toString()
        }
        val target = fileFor(context)
        target.parentFile?.mkdirs()
        val pending = File(target.parentFile, "${target.name}.tmp")
        pending.writeText(payload)
        Files.move(pending.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun <V> trimLocked(map: LinkedHashMap<String, V>, limit: Int) {
        while (map.size > limit) {
            val oldest = map.entries.firstOrNull()?.key ?: break
            map.remove(oldest)
        }
    }
}
