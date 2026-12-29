package btm.m.auraplayer.auramix

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Versioned memory + disk LRU cache for analyzed [TrackMixProfile] entries.
 * Persisted in `noBackupFilesDir` so replayed tracks resolve instantly without re-decoding.
 */
class AuraMixProfileCache(context: Context) {
    private val file: File = context.applicationContext.noBackupFilesDir.resolve(CACHE_FILE_NAME)
    private val memory = ConcurrentHashMap<String, CacheEntry>()
    private val lock = Any()

    private data class CacheEntry(
        val profile: TrackMixProfile,
        @Volatile var lastAccessMs: Long,
    )

    init {
        loadFromDisk()
    }

    fun get(mediaId: String, durationMs: Long, edge: AudioEdge): TrackMixProfile? {
        val key = key(mediaId, durationMs, edge)
        val entry = memory[key] ?: return null
        entry.lastAccessMs = System.currentTimeMillis()
        return entry.profile
    }

    fun put(mediaId: String, durationMs: Long, edge: AudioEdge, profile: TrackMixProfile) {
        val key = key(mediaId, durationMs, edge)
        memory[key] = CacheEntry(profile, System.currentTimeMillis())
        trimIfNeeded()
        persistToDisk()
    }

    fun clear() {
        memory.clear()
        synchronized(lock) {
            runCatching { file.delete() }
        }
    }

    private fun key(mediaId: String, durationMs: Long, edge: AudioEdge): String =
        "$mediaId:${durationMs.coerceAtLeast(0L)}:${edge.name}"

    private fun trimIfNeeded() {
        if (memory.size <= MAX_ENTRIES) return
        val victims = memory.entries
            .sortedBy { it.value.lastAccessMs }
            .take(memory.size - MAX_ENTRIES)
        for ((k, _) in victims) memory.remove(k)
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            if (!file.isFile) return
            runCatching {
                val root = JSONObject(file.readText())
                if (root.optString("version") != CACHE_VERSION) return
                val entries = root.optJSONObject("entries") ?: return
                val keys = entries.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val obj = entries.optJSONObject(k) ?: continue
                    val profile = decodeProfile(obj) ?: continue
                    memory[k] = CacheEntry(profile, obj.optLong("t", 0L))
                }
            }
        }
    }

    private fun persistToDisk() {
        synchronized(lock) {
            runCatching {
                val entriesObj = JSONObject()
                for ((k, v) in memory) {
                    entriesObj.put(k, encodeProfile(v.profile, v.lastAccessMs))
                }
                val root = JSONObject()
                    .put("version", CACHE_VERSION)
                    .put("entries", entriesObj)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.parentFile?.mkdirs()
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString())
                    tmp.delete()
                }
            }
        }
    }

    private fun encodeProfile(p: TrackMixProfile, accessMs: Long): JSONObject = JSONObject().apply {
        put("id", p.mediaId)
        put("d", p.durationMs)
        put("cs", p.contentStartMs)
        put("ce", p.contentEndMs)
        put("ls", p.leadingSilenceMs)
        put("ts", p.trailingSilenceMs)
        put("rms", p.rmsDb)
        put("pk", p.peakDb)
        put("lufs", p.loudnessLufs)
        put("bpm", p.bpm)
        put("bc", p.beatConfidence)
        put("beats", JSONArray().apply { p.beatsMs.forEach(::put) })
        put("downbeats", JSONArray().apply { p.downbeatsMs.forEach(::put) })
        if (p.key != null) {
            put("kp", p.key.pitchClass)
            put("km", p.key.isMinor)
        }
        put("kc", p.keyConfidence)
        put("oc", p.outroCueMs)
        put("ov", p.outroVocalEndMs)
        put("idrop", p.introDropMs)
        put("iv", p.introVocalStartMs)
        put("conf", p.confidence)
        put("br", p.beatRegularity)
        put("ovs", p.outroVocalSafeEndMs)
        put("tc", JSONArray().apply {
            p.tempoCandidates.forEach { c ->
                put(JSONObject().put("b", c.bpm).put("s", c.strength))
            }
        })
        put("rc", JSONArray().apply { p.rhythmCueCandidatesMs.forEach(::put) })
        put("t", accessMs)
    }

    private fun decodeProfile(o: JSONObject): TrackMixProfile? {
        val dur = o.optLong("d", 0L)
        if (dur <= 0L) return null
        val beatsArr = o.optJSONArray("beats")
        val beats = ArrayList<Long>(beatsArr?.length() ?: 0)
        if (beatsArr != null) for (i in 0 until beatsArr.length()) beats += beatsArr.optLong(i)
        val downArr = o.optJSONArray("downbeats")
        val downbeats = ArrayList<Long>(downArr?.length() ?: 0)
        if (downArr != null) for (i in 0 until downArr.length()) downbeats += downArr.optLong(i)
        val key = if (o.has("kp")) MusicalKey(o.optInt("kp"), o.optBoolean("km")) else null
        val cs = o.optLong("cs", 0L)
        val ce = o.optLong("ce", dur)
        val tcArr = o.optJSONArray("tc")
        val tempoCandidates = ArrayList<TempoCandidate>(tcArr?.length() ?: 0)
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val item = tcArr.optJSONObject(i) ?: continue
                tempoCandidates += TempoCandidate(item.optDouble("b", 0.0), item.optDouble("s", 0.0))
            }
        }
        val rcArr = o.optJSONArray("rc")
        val rhythmCues = ArrayList<Long>(rcArr?.length() ?: 0)
        if (rcArr != null) for (i in 0 until rcArr.length()) rhythmCues += rcArr.optLong(i)
        val ov = o.optLong("ov", ce)
        return TrackMixProfile(
            mediaId = o.optString("id"),
            durationMs = dur,
            contentStartMs = cs,
            contentEndMs = ce,
            leadingSilenceMs = o.optLong("ls", 0L),
            trailingSilenceMs = o.optLong("ts", 0L),
            rmsDb = o.optDouble("rms", -18.0),
            peakDb = o.optDouble("pk", -1.0),
            loudnessLufs = o.optDouble("lufs", o.optDouble("rms", -18.0)),
            bpm = o.optDouble("bpm", 0.0),
            beatConfidence = o.optDouble("bc", 0.0),
            beatsMs = beats,
            downbeatsMs = downbeats,
            key = key,
            keyConfidence = o.optDouble("kc", 0.0),
            outroCueMs = o.optLong("oc", ce),
            outroVocalEndMs = ov,
            introDropMs = o.optLong("idrop", cs),
            introVocalStartMs = o.optLong("iv", cs),
            confidence = o.optDouble("conf", 0.0),
            tempoCandidates = tempoCandidates,
            beatRegularity = o.optDouble("br", 0.0),
            rhythmCueCandidatesMs = rhythmCues,
            outroVocalSafeEndMs = o.optLong("ovs", ov),
        )
    }

    companion object {
        private const val CACHE_FILE_NAME = "auramix-profiles-v3.json"
        private const val CACHE_VERSION = "v3"
        private const val MAX_ENTRIES = 600
    }
}
