package btm.m.auraplayer.data

import org.junit.Assert.*
import org.junit.Test

class SongSortingTest {
    private val a = Song(1, "Alpha", "Zed", "Beta", uri = "local:1", added = 30, year = 2020, modified = 10, duration = 1000, composer = "Z", albumArtist = "A")
    private val b = Song(2, "Beta", "Alpha", "Zed", uri = "local:2", added = 10, year = 2024, modified = 30, duration = 3000, composer = "A", albumArtist = "Z")
    @Test fun sortsEveryRetroFieldWithCorrectDirection() {
        val expectedFirst = mapOf(SongSort.DEFAULT to a, SongSort.TITLE_ASC to a, SongSort.TITLE_DESC to b,
            SongSort.ARTIST to b, SongSort.ALBUM to a, SongSort.YEAR to b, SongSort.DATE_ADDED to a,
            SongSort.DATE_MODIFIED to b, SongSort.COMPOSER to b, SongSort.ALBUM_ARTIST to a, SongSort.DURATION to b)
        expectedFirst.forEach { (sort, first) -> assertEquals(sort.key, first, sort.apply(listOf(b, a)).first()) }
    }
    @Test fun breaksFieldTiesWithTitleAndKeepsMissingMetadata() {
        val missing = b.copy(title = "Alpha", year = 0, albumArtist = "")
        assertEquals(listOf(missing, b.copy(year = 0)), SongSort.YEAR.apply(listOf(b.copy(year = 0), missing)))
        assertEquals(2, SongSort.ALBUM_ARTIST.apply(listOf(a, missing)).size)
        assertEquals(SongSort.DEFAULT, SongSort.fromKey("removed-option"))
    }
    @Test fun parsesTrackNumbersFromCommonFormats() {
        assertEquals(1, parseTrackNumberValue("1"))
        assertEquals(4, parseTrackNumberValue("04"))
        assertEquals(3, parseTrackNumberValue("3/12"))
        assertEquals(4, parseTrackNumberValue(" 04 / 10 "))
        assertEquals(7, parseTrackNumberValue("Track 7"))
        assertEquals(0, parseTrackNumberValue(""))
        assertEquals(0, parseTrackNumberValue(null))
        assertEquals(0, parseTrackNumberValue("0"))
        assertEquals(0, parseTrackNumberValue("0/12"))
        assertEquals(0, parseTrackNumberValue("abc"))
    }
    @Test fun resolvesMediaStoreTrackWithFallbacksAndDiscEncoding() {
        assertEquals(5, resolveMediaStoreTrack(5, null, null))
        assertEquals(1005, resolveMediaStoreTrack(5, null, "1"))
        assertEquals(2003, resolveMediaStoreTrack(2003, null, null))
        assertEquals(2003, resolveMediaStoreTrack(0, "3/10", "2/2"))
        assertEquals(1007, resolveMediaStoreTrack(1000, "07/12", null))
        assertEquals(0, resolveMediaStoreTrack(1000, null, null))
        assertEquals(0, resolveMediaStoreTrack(0, "", ""))
    }
    @Test fun sortsLocalAlbumTracksByDiscAndTrackBeforeUntaggedSongs() {
        val t10 = Song(1, "Alpha", "A", "Alb", uri = "local:10", track = 10, fileName = "a.flac")
        val t2 = Song(2, "Zulu", "A", "Alb", uri = "local:2", track = 2, fileName = "z.flac")
        val t1 = Song(3, "Mike", "A", "Alb", uri = "local:1", track = 1, fileName = "m.flac")
        val missingA = Song(4, "Aardvark", "A", "Alb", uri = "local:4", track = 0, fileName = "01_a.flac")
        val missingDiscOnly = Song(5, "Beta", "A", "Alb", uri = "local:5", track = 1000, fileName = "02_b.flac")
        assertEquals(
            listOf(t1, t2, t10, missingA, missingDiscOnly),
            sortLocalAlbumTracks(listOf(missingDiscOnly, t10, missingA, t2, t1)),
        )

        val d2t1 = Song(6, "A", "A", "Alb", uri = "local:6", track = 2001)
        val d1t1 = Song(7, "Z", "A", "Alb", uri = "local:7", track = 1001)
        val d1t2NoDisc = Song(8, "M", "A", "Alb", uri = "local:8", track = 2)
        val d2t2 = Song(9, "B", "A", "Alb", uri = "local:9", track = 2002)
        assertEquals(
            listOf(d1t1, d1t2NoDisc, d2t1, d2t2),
            sortLocalAlbumTracks(listOf(d2t2, d1t2NoDisc, d2t1, d1t1)),
        )

        val overridden = sortLocalAlbumTracks(
            listOf(missingA, t2, t1),
            trackOverrides = mapOf(missingA.key to 1003),
        )
        assertEquals(listOf(t1, t2, missingA), overridden)
    }
}
