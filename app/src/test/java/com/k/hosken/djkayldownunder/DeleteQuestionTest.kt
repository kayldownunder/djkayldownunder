package com.k.hosken.djkayldownunder

import com.k.hosken.djkayldownunder.ui.DeleteQuestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteQuestionTest {

    @Test
    fun looseSongsSayThatNothingElseGoes() {
        // The tile on Kayl's phone whose bin took the whole music folder, 24 Dec.
        val question = DeleteQuestion.looseSongs("music-2026", 19)
        assertEquals(
            "This will permanently remove the 19 loose songs in \"music-2026\". Nothing else in that folder is deleted.",
            question.whatGoes
        )
        assertEquals("Yes, I want to delete these songs", question.yes)
    }

    @Test
    fun oneSongIsNotCalledSongs() {
        assertTrue("the loose song in \"Tool\"" in DeleteQuestion.looseSongs("Tool", 1).whatGoes)
        assertEquals("Yes, I want to delete this song", DeleteQuestion.looseSongs("Tool", 1).yes)
        assertTrue("and the song in it" in DeleteQuestion.album("Rain On Me", 1).whatGoes)
    }

    @Test
    fun albumsAndFoldersAreNamed() {
        assertTrue("the album \"Confetti\" and the 6 songs in it" in DeleteQuestion.album("Confetti", 6).whatGoes)
        assertTrue("the folder \"Tool\" and everything in it" in DeleteQuestion.folder("Tool").whatGoes)
    }

    @Test
    fun aHandMadePlaylistDoesNotTakeItsSongs() {
        val question = DeleteQuestion.customPlaylist("Gym")
        assertTrue("Its songs stay on your phone" in question.whatGoes)
        assertFalse("permanently" in question.whatGoes)
    }

    @Test
    fun aSingleFileIsStillAskedAboutTheSameWay() {
        assertEquals("This will permanently remove this file.", DeleteQuestion.ThisFile.whatGoes)
        assertEquals("Yes, I want to delete this file", DeleteQuestion.ThisFile.yes)
    }
}
