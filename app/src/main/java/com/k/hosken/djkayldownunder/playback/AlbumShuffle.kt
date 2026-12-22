package com.k.hosken.djkayldownunder.playback

import kotlin.random.Random

/**
 * Play order for "Random shuffle" (this album only). The queue holds the opened album followed by
 * the next ones (22 Dec), and the player's own shuffle would mix them all together. This mixes
 * the songs inside each album and keeps the albums in order. The playing song goes first in its
 * album, so all of that album's other songs still get played.
 *
 * [folders] is each queue item's album folder, in queue order.
 */
fun albumShuffleOrder(folders: List<String>, current: Int, random: Random = Random.Default): IntArray {
    val order = ArrayList<Int>(folders.size)
    var start = 0
    while (start < folders.size) {
        var end = start + 1
        while (end < folders.size && folders[end] == folders[start]) end++
        val album = (start until end).shuffled(random)
        if (current in start until end) {
            order += current
            order += album - current
        } else {
            order += album
        }
        start = end
    }
    return order.toIntArray()
}
