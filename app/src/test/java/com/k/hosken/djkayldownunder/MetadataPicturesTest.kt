package com.k.hosken.djkayldownunder

import com.k.hosken.djkayldownunder.data.METADATA_PICTURES_FOLDER_NAME
import com.k.hosken.djkayldownunder.data.isAlbumArt
import com.k.hosken.djkayldownunder.data.isPictureFile
import com.k.hosken.djkayldownunder.data.keepsItsPictures
import com.k.hosken.djkayldownunder.data.metadataPictureName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataPicturesTest {

    @Test
    fun folderIsCalledWhatKaylAskedFor() {
        assertEquals("DJKaylDownUnder metadata", METADATA_PICTURES_FOLDER_NAME)
    }

    @Test
    fun picturesBesideSongsAreAlbumArtWhateverTheyAreCalled() {
        // Real names from Kayl's phone, 24 Dec.
        assertTrue(isAlbumArt("musicrider.org.jpg", songsBeside = true, songsBelow = false, isMusicFolder = false))
        assertTrue(isAlbumArt("00-lady_gaga-sour_candy-single-web-2020-tosk.jpg", songsBeside = true, songsBelow = false, isMusicFolder = false))
        // An artist's picture, next to the album folders.
        assertTrue(isAlbumArt("the band.png", songsBeside = false, songsBelow = true, isMusicFolder = false))
    }

    @Test
    fun coversLeftInAFolderWithNoSongsStillCount() {
        for (name in listOf("Cover.jpeg", "cover.jpg", "Folder.jpg", "front (1).png", "cover_front.jpg", "AlbumArtSmall.jpg", "AlbumArt_{A1}_Large.jpg", "Album Art.jpg")) {
            assertTrue(name, isAlbumArt(name, songsBeside = false, songsBelow = false, isMusicFolder = false))
        }
    }

    @Test
    fun otherPicturesAreLeftAlone() {
        for (name in listOf("IMG_20261224.jpg", "Backyard.jpg", "recovered.png", "Frontier.jpg", "Screenshot 2026-12-08.png")) {
            assertFalse(name, isAlbumArt(name, songsBeside = false, songsBelow = false, isMusicFolder = false))
            // Songs in the folders below say nothing about a picture in the music folder itself.
            assertFalse(name, isAlbumArt(name, songsBeside = false, songsBelow = true, isMusicFolder = true))
        }
    }

    @Test
    fun thePhonesOwnThumbnailsAndTheWallpapersAreNotCovers() {
        assertTrue(keepsItsPictures(".thumbnails"))
        assertTrue(keepsItsPictures("background"))
        assertTrue(keepsItsPictures("Background"))
        assertTrue(keepsItsPictures(METADATA_PICTURES_FOLDER_NAME))
        assertFalse(keepsItsPictures("MetaData"))
        assertFalse(keepsItsPictures("Tool"))
    }

    @Test
    fun coversAreNamedAfterTheirAlbum() {
        assertEquals("Little Mix - Confetti (2020)_cover.jpg", metadataPictureName(listOf("Little Mix - Confetti (2020)"), "cover.jpg"))
        assertEquals("Tool - Lateralus_cover.jpg", metadataPictureName(listOf("Tool", "Lateralus"), "cover.jpg"))
        // Not named twice when the album sits in a folder of the same name.
        assertEquals("Bad Liar_Cover.jpeg", metadataPictureName(listOf("Bad Liar", "Bad Liar"), "Cover.jpeg"))
        assertEquals("AC_DC_cover.jpg", metadataPictureName(listOf("AC/DC"), "cover.jpg"))
    }

    @Test
    fun veryLongNamesAreCutDown() {
        assertEquals("Short album_cover.jpg", metadataPictureName(listOf("a".repeat(120), "Short album"), "cover.jpg"))
        assertEquals("b".repeat(100) + "_cover.jpg", metadataPictureName(listOf("b".repeat(300)), "cover.jpg"))
    }

    @Test
    fun picturesAreToldFromOtherFiles() {
        assertTrue(isPictureFile("Folder.JPG", null))
        assertTrue(isPictureFile("no extension", "image/png"))
        assertFalse(isPictureFile("song.mp3", "audio/mpeg"))
        assertFalse(isPictureFile("track_metadata.json", "application/json"))
        assertFalse(isPictureFile(null, null))
    }
}
