package com.deekshith.droidserve.tv

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure JVM tests for the TV m3u parser — in particular the MAX_CHANNELS ceiling that keeps a huge
 *  index.m3u from exhausting a low-RAM stick's heap. */
class TvPlaylistTest {

    @Test fun parse_capsAtMaxChannels() {
        val sb = StringBuilder("#EXTM3U\n")
        repeat(MAX_CHANNELS + 500) { i -> sb.append("#EXTINF:-1,Chan $i\nhttp://h/$i.ts\n") }
        assertEquals(MAX_CHANNELS, TvPlaylist.parse(sb.toString()).size)
    }

    @Test fun parse_respectsExplicitMax() {
        val sb = StringBuilder("#EXTM3U\n")
        repeat(20) { i -> sb.append("#EXTINF:-1,C$i\nhttp://h/$i\n") }
        assertEquals(5, TvPlaylist.parse(sb.toString(), max = 5).size)
    }

    @Test fun parseLines_streamsFromSequence_andCaps() {
        val lines = sequence {
            yield("#EXTM3U")
            repeat(MAX_CHANNELS + 10) { i -> yield("#EXTINF:-1,C$i"); yield("http://h/$i") }
        }
        assertEquals(MAX_CHANNELS, TvPlaylist.parseLines(lines).size)
    }

    @Test fun parse_twoPlaylistsHaveNoOverlappingIds() {
        // Regression: sequential "c0","c1"… ids collided across playlists, so Discovery's distinctBy
        // dropped the second playlist's channels. Deterministic content ids must not overlap.
        val a = TvPlaylist.parse("#EXTM3U\n#EXTINF:-1,Telugu A\nhttp://a/1\n#EXTINF:-1,Telugu B\nhttp://a/2")
        val b = TvPlaylist.parse("#EXTM3U\n#EXTINF:-1,Kids A\nhttp://b/1\n#EXTINF:-1,Kids B\nhttp://b/2")
        val overlap = a.map { it.id }.toSet() intersect b.map { it.id }.toSet()
        assertEquals("no id overlap across distinct playlists", emptySet<String>(), overlap)
        assertEquals(4, (a + b).distinctBy { it.id }.size)
    }

    @Test fun parse_sameUrlAndLabelIsSameId() {
        val id1 = TvPlaylist.parse("#EXTM3U\n#EXTINF:-1,Star Maa\nhttp://s/maa").single().id
        val id2 = TvPlaylist.parse("#EXTM3U\n#EXTINF:-1,Star Maa\nhttp://s/maa").single().id
        assertEquals(id1, id2)
    }

    @Test fun parse_capturesMetadata() {
        val m3u = "#EXTM3U url-tvg=\"http://g/x.xml\"\n" +
            "#EXTINF:-1 tvg-id=\"a\" tvg-logo=\"http://l\" group-title=\"News\",Alpha\n" +
            "#EXTVLCOPT:http-user-agent=UA\n#EXTVLCOPT:http-referrer=http://r\nhttp://s/a.ts"
        val c = TvPlaylist.parse(m3u).single()
        assertEquals("Alpha", c.label)
        assertEquals("News", c.group)
        assertEquals("a", c.tvgId)
        assertEquals("UA", c.userAgent)
        assertEquals("http://r", c.referrer)
        assertEquals("http://g/x.xml", c.tvgUrl)
    }
}
