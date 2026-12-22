package com.k.hosken.djkayldownunder

import com.k.hosken.djkayldownunder.playback.albumShuffleOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumShuffleTest {
    private val folders = List(12) { "A" } + listOf("B") + List(5) { "C" }

    @Test
    fun albumsStayInOrderAndEverySongIsKept() {
        repeat(50) {
            val order = albumShuffleOrder(folders, current = 7)
            assertEquals(folders.indices.toSet(), order.toSet())
            assertEquals(folders, order.map { folders[it] })
            assertEquals(7, order.first()) // the playing song first, so none of its album is missed
        }
    }

    @Test
    fun playingSongLeadsItsOwnAlbumOnly() {
        val order = albumShuffleOrder(folders, current = 15)
        assertEquals(15, order[13])
        assertEquals(0, albumShuffleOrder(emptyList(), current = 0).size)
    }
}
