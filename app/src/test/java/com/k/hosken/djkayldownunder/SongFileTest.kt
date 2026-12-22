package com.k.hosken.djkayldownunder

import com.k.hosken.djkayldownunder.data.isSongFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongFileTest {
    @Test
    fun playlistFilesAreNotSongs() {
        // The real files that broke "Random shuffle all" on 22 Dec.
        assertFalse(isSongFile("Dua Lipa - Future Nostalgia (The Moonlight Edition) .m3u8", "audio/x-mpegurl"))
        assertFalse(isSongFile("Playlist.m3u", "audio/x-mpegurl"))
        assertFalse(isSongFile("cover.jpg", "image/jpeg"))
        assertFalse(isSongFile(null, null))
    }

    @Test
    fun songsStillCount() {
        assertTrue(isSongFile("01. shut up.flac", "audio/flac"))
        assertTrue(isSongFile("song.MP3", null))
        assertTrue(isSongFile("song.m4a", "application/octet-stream"))
        assertTrue(isSongFile("no extension", "audio/mpeg"))
    }
}
