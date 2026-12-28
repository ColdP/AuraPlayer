package btm.m.auraplayer.lyrics

/** Build the initial viewport's masks before publishing a new lyric layout. Includes overlap
 * groups and multiline rows, using exactly the renderer's initial scroll anchor. */
internal fun initialLyricMaskDepths(
    lines: List<LyricLine>, heights: FloatArray, positionMs: Int,
    viewportHeight: Float, gap: Float, overscan: Float,
): List<Pair<Int, Int>> {
    if (lines.isEmpty() || heights.size != lines.size || viewportHeight <= 0f) return emptyList()
    val focus = LyricFocus()
    val fallback = lines.indexOfLast { it.start <= positionMs }.coerceAtLeast(0)
    focus.update(lines, positionMs, LyricFocus.DEFAULT_LIMIT, fallback)
    var top = 0f
    val base = FloatArray(lines.size) { i -> top.also { top += heights[i] + gap } }
    focus.layout(base, heights, gap)
    val scroll = focus.position(focus.last, base)
    val anchor = viewportHeight * .15f
    return lines.indices.mapNotNull { i ->
        val y = anchor + focus.position(i, base) - scroll
        if (focus.contains(i) || y + heights[i] < -overscan || y > viewportHeight + overscan) null
        else i to focus.distance(i).coerceIn(1, 4)
    }
}

internal fun lyricMaskKey(index: Int, distance: Int): Long =
    (index.toLong() shl 4) or (distance.toLong() and 0xFL)

/** Masks arriving after the first frame blend in instead of replacing sharp glyphs at once. */
internal class LyricMaskBlend {
    private val amounts = mutableMapOf<String, Float>()
    private var longKeys = LongArray(64) { EMPTY_KEY }
    private var longValues = FloatArray(64)
    private var longSize = 0

    fun reset(prepared: Set<String>) {
        amounts.clear()
        prepared.forEach { amounts[it] = 1f }
    }

    fun resetLongs(prepared: Set<Long>) {
        val needed = maxOf(64, (prepared.size * 2).takeHighestOneBit() shl 1)
        if (longKeys.size < needed) {
            longKeys = LongArray(needed) { EMPTY_KEY }
            longValues = FloatArray(needed)
        } else {
            longKeys.fill(EMPTY_KEY)
            longValues.fill(0f)
        }
        longSize = 0
        for (key in prepared) {
            putLong(key, 1f)
        }
    }

    fun amount(key: String, ready: Boolean, dt: Float): Float {
        if (!ready) { amounts.remove(key); return 0f }
        val previous = amounts[key] ?: 0f
        val next = LyricMotion.approach(previous, 1f, dt.coerceIn(0f, .05f), .10f)
        return (if (next > .995f) 1f else next).also { amounts[key] = it }
    }

    fun amount(key: Long, ready: Boolean, dt: Float): Float {
        if (!ready) {
            removeLong(key)
            return 0f
        }
        val slot = findLongSlot(key)
        val previous = if (slot >= 0) longValues[slot] else 0f
        val next = LyricMotion.approach(previous, 1f, dt.coerceIn(0f, .05f), .10f)
        val clamped = if (next > .995f) 1f else next
        if (slot >= 0) {
            longValues[slot] = clamped
        } else {
            putLong(key, clamped)
        }
        return clamped
    }

    private fun findLongSlot(key: Long): Int {
        val mask = longKeys.size - 1
        var idx = hashLong(key) and mask
        while (true) {
            val k = longKeys[idx]
            if (k == key) return idx
            if (k == EMPTY_KEY) return -1
            idx = (idx + 1) and mask
        }
    }

    private fun putLong(key: Long, value: Float) {
        if ((longSize + 1) * 4 >= longKeys.size * 3) rehashLongs()
        val mask = longKeys.size - 1
        var idx = hashLong(key) and mask
        while (true) {
            val k = longKeys[idx]
            if (k == EMPTY_KEY) {
                longKeys[idx] = key
                longValues[idx] = value
                longSize++
                return
            }
            if (k == key) {
                longValues[idx] = value
                return
            }
            idx = (idx + 1) and mask
        }
    }

    private fun removeLong(key: Long) {
        var idx = findLongSlot(key)
        if (idx < 0) return
        val mask = longKeys.size - 1
        longKeys[idx] = EMPTY_KEY
        longValues[idx] = 0f
        longSize--
        var scan = (idx + 1) and mask
        while (true) {
            val k = longKeys[scan]
            if (k == EMPTY_KEY) break
            val ideal = hashLong(k) and mask
            val distToScan = (scan - ideal) and mask
            val distToHole = (idx - ideal) and mask
            if (distToHole < distToScan) {
                longKeys[idx] = k
                longValues[idx] = longValues[scan]
                longKeys[scan] = EMPTY_KEY
                longValues[scan] = 0f
                idx = scan
            }
            scan = (scan + 1) and mask
        }
    }

    private fun rehashLongs() {
        val oldKeys = longKeys
        val oldValues = longValues
        longKeys = LongArray(oldKeys.size shl 1) { EMPTY_KEY }
        longValues = FloatArray(longKeys.size)
        longSize = 0
        for (i in oldKeys.indices) {
            val k = oldKeys[i]
            if (k != EMPTY_KEY) putLong(k, oldValues[i])
        }
    }

    private fun hashLong(key: Long): Int {
        var h = key xor (key ushr 32)
        h = (h xor (h ushr 16)) * 0x7feb352dL
        return (h xor (h ushr 16)).toInt()
    }

    private companion object {
        const val EMPTY_KEY = Long.MIN_VALUE
    }
}
