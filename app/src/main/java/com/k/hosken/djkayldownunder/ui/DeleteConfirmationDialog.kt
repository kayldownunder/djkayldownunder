package com.k.hosken.djkayldownunder.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.k.hosken.djkayldownunder.data.Playlist

/**
 * What a red bin asks before it deletes: what will be gone, and the button that agrees to it.
 * Every bin used to ask about "this file", even one about to take a whole folder of albums
 * (24 Dec).
 */
data class DeleteQuestion(val whatGoes: String, val yes: String) {
    companion object {
        val ThisFile = DeleteQuestion("This will permanently remove this file.", "Yes, I want to delete this file")

        fun folder(name: String) = DeleteQuestion(
            "This will permanently remove the folder \"$name\" and everything in it, albums included.",
            "Yes, I want to delete this folder"
        )

        fun album(name: String, songs: Int) = DeleteQuestion(
            "This will permanently remove the album \"$name\" and the ${if (songs == 1) "song" else "$songs songs"} in it.",
            "Yes, I want to delete this album"
        )

        fun looseSongs(folderName: String, songs: Int) = DeleteQuestion(
            "This will permanently remove the ${if (songs == 1) "loose song" else "$songs loose songs"} in " +
                "\"$folderName\". Nothing else in that folder is deleted.",
            if (songs == 1) "Yes, I want to delete this song" else "Yes, I want to delete these songs"
        )

        fun customPlaylist(name: String) = DeleteQuestion(
            "This will remove the playlist \"$name\". Its songs stay on your phone.",
            "Yes, I want to delete this playlist"
        )

        /** For an album tile: it has to promise exactly what MusicFolderRepository.deleteAlbum does. */
        fun of(playlist: Playlist): DeleteQuestion = when {
            playlist.isCustom -> customPlaylist(playlist.name)
            playlist.hasFolderToItself -> album(playlist.name, playlist.trackCount)
            else -> looseSongs(playlist.name, playlist.trackCount)
        }
    }
}

/**
 * Standard "permanently delete" confirmation used everywhere the app deletes a real file
 * or folder from device storage (song deletion in PlayerScreen, folder/album deletion in
 * the Library) - keeps the wording and destructive styling consistent across both.
 */
@Composable
fun DeleteConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    question: DeleteQuestion = DeleteQuestion.ThisFile
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text("${question.whatGoes} Do you wish to continue?") },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Text(question.yes)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Sorry, I made a mistake")
            }
        }
    )
}
