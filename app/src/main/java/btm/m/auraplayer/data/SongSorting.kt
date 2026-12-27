package btm.m.auraplayer.data

import java.text.Collator

enum class SongSort(val key: String) {
    DEFAULT("default"), TITLE_ASC("title_asc"), TITLE_DESC("title_desc"), ARTIST("artist"), ALBUM("album"),
    YEAR("year"), DATE_ADDED("date_added"), DATE_MODIFIED("date_modified"), COMPOSER("composer"), ALBUM_ARTIST("album_artist"), DURATION("duration");

    fun apply(songs: List<Song>): List<Song> {
        val collator = Collator.getInstance()
        val titles = Comparator<Song> { a, b -> collator.compare(a.title, b.title) }
        val order = when (this) {
            DEFAULT, TITLE_ASC -> titles
            TITLE_DESC -> titles.reversed()
            ARTIST -> Comparator { a, b -> collator.compare(a.artist, b.artist) }
            ALBUM -> Comparator { a, b -> collator.compare(a.album, b.album) }
            COMPOSER -> Comparator { a, b -> collator.compare(a.composer, b.composer) }
            ALBUM_ARTIST -> Comparator { a, b -> collator.compare(a.albumArtist, b.albumArtist) }
            YEAR -> compareByDescending { it.year }
            DATE_ADDED -> compareByDescending { it.added }
            DATE_MODIFIED -> compareByDescending { it.modified }
            DURATION -> compareByDescending { it.duration }
        }
        return songs.sortedWith(order.then(titles).thenBy { it.key })
    }
    fun applyToPlaylist(songs: List<Song>): List<Song> = if (this == DEFAULT) songs else apply(songs)

    companion object { fun fromKey(key: String) = entries.firstOrNull { it.key == key } ?: DEFAULT }
}

internal data class AlbumTrackOrder(val disc: Int, val track: Int)

private val TRACK_DIGITS_REGEX = Regex("\\d+")

internal fun parseTrackNumberValue(raw: String?): Int {
    val head = raw?.trim()?.substringBefore('/')?.trim().orEmpty()
    if (head.isEmpty()) return 0
    head.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
    return TRACK_DIGITS_REGEX.find(head)?.value?.toIntOrNull()?.takeIf { it > 0 } ?: 0
}

internal fun resolveMediaStoreTrack(rawTrack: Int, cdTrackNumber: String?, discNumber: String?): Int {
    val rawDisc = if (rawTrack >= 1000) rawTrack / 1000 else 0
    val rawNo = if (rawTrack >= 1000) rawTrack % 1000 else rawTrack.coerceAtLeast(0)
    val effectiveNo = if (rawNo > 0) rawNo else parseTrackNumberValue(cdTrackNumber)
    if (effectiveNo <= 0) return 0
    val effectiveDisc = if (rawDisc > 0) rawDisc else parseTrackNumberValue(discNumber)
    return if (effectiveDisc > 0 && effectiveNo < 1000) effectiveDisc * 1000 + effectiveNo else effectiveNo
}

internal fun decodeAlbumTrackOrder(rawTrack: Int): AlbumTrackOrder? {
    if (rawTrack <= 0) return null
    val disc = if (rawTrack >= 1000) rawTrack / 1000 else 0
    val trackNo = if (rawTrack >= 1000) rawTrack % 1000 else rawTrack
    if (trackNo <= 0) return null
    return AlbumTrackOrder(disc = if (disc > 0) disc else 1, track = trackNo)
}

internal fun sortLocalAlbumTracks(
    songs: List<Song>,
    trackOverrides: Map<String, Int> = emptyMap(),
): List<Song> {
    if (songs.size <= 1) return songs
    val collator = Collator.getInstance()
    return songs.sortedWith { a, b ->
        val orderA = decodeAlbumTrackOrder(trackOverrides[a.key] ?: a.track)
        val orderB = decodeAlbumTrackOrder(trackOverrides[b.key] ?: b.track)
        when {
            (orderA != null) != (orderB != null) -> if (orderA != null) -1 else 1
            orderA != null && orderB != null && orderA.disc != orderB.disc -> orderA.disc.compareTo(orderB.disc)
            orderA != null && orderB != null && orderA.track != orderB.track -> orderA.track.compareTo(orderB.track)
            else -> {
                val titleCmp = collator.compare(a.title, b.title)
                if (titleCmp != 0) titleCmp
                else {
                    val fileCmp = collator.compare(a.fileName, b.fileName)
                    if (fileCmp != 0) fileCmp else a.key.compareTo(b.key)
                }
            }
        }
    }
}
