package com.k.hosken.djkayldownunder.data

import android.net.Uri

/**
 * A single audio file found inside a playlist folder.
 */
data class Track(
    val uri: Uri,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String?
)

/**
 * A playlist = one subfolder directly inside the chosen root music directory.
 *
 * [hasFolderToItself] is false when the songs share their folder with other folders: loose ones
 * in the music folder itself, or singles next to an artist's albums. [folderUri] is then that
 * shared folder, and deleting it would take every album in it (see
 * MusicFolderRepository.deleteAlbum). Anything that can't tell leaves it false, the safe answer.
 */
data class Playlist(
    val folderUri: Uri,
    val name: String,
    val tracks: List<Track>,
    val hasFolderToItself: Boolean = false
) {
    val trackCount: Int get() = tracks.size

    /** Put together by hand in the app (see CustomPlaylistViewModel), so there is no folder behind it. */
    val isCustom: Boolean get() = folderUri.scheme == "custom"
}

/**
 * Best-effort "parent folder" grouping key derived purely from this folder URI's document
 * ID, without touching SAF - `DocumentFile.parentFile` is unreliable for a URI
 * reconstructed via `fromTreeUri` (it always returns null, since the parent chain is only
 * preserved on DocumentFile instances obtained by walking down from `listFiles()`, not on
 * one rebuilt fresh from a stored URI). Document IDs on the common external-storage
 * provider look like "primary:Music/Artist/Album", so two folder URIs sharing this key are
 * assumed to be sibling subfolders of the same parent directory (e.g. two Album folders
 * under the same Artist folder). Used for the Now Playing screen's "more from this
 * folder" recommendations.
 */
fun Uri.parentFolderKey(): String {
    val docId = Uri.decode(lastPathSegment ?: toString())
    return docId.substringBeforeLast('/', "")
}

/** Supported audio mime type prefixes when scanning folders. */
val SUPPORTED_AUDIO_MIME_PREFIX = "audio/"

/** Fallback check by extension, since some files report a generic mime type. */
val SUPPORTED_AUDIO_EXTENSIONS = setOf(
    "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "wma"
)

/** Playlist files that come bundled with albums: lists of songs, not songs. */
private val PLAYLIST_FILE_EXTENSIONS = setOf("m3u", "m3u8", "pls", "cue", "xspf", "asx", "wpl", "mpd", "ism")

/**
 * Whether a file is a playable song. Playlist files report an "audio/..." type too
 * (audio/x-mpegurl), so they used to be listed as songs. The player can't load an .m3u8 and
 * throws away the WHOLE list it's in, so one in a new album stopped "Random shuffle all" and
 * repeated the same song over and over (22 Dec).
 */
fun isSongFile(name: String?, mimeType: String?): Boolean {
    val ext = name?.substringAfterLast('.', "")?.trim()?.lowercase().orEmpty()
    if (ext in PLAYLIST_FILE_EXTENSIONS) return false
    val mime = mimeType?.lowercase().orEmpty()
    if ("mpegurl" in mime || "scpls" in mime) return false
    return mime.startsWith(SUPPORTED_AUDIO_MIME_PREFIX) || ext in SUPPORTED_AUDIO_EXTENSIONS
}

/**
 * Folder (directly under the user's chosen music root) for the metadata JSON cache (see
 * MetadataStore). Pictures don't go here any more: they're all in the phone's Pictures, in
 * [METADATA_PICTURES_FOLDER_NAME] (24 Dec).
 */
const val METADATA_FOLDER_NAME = "MetaData"

/** Fallback check by extension for image files, since some providers report generic mime types. */
val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

fun isPictureFile(name: String?, mimeType: String?): Boolean =
    mimeType?.startsWith("image/") == true ||
        name?.substringAfterLast('.', "")?.lowercase() in IMAGE_EXTENSIONS
