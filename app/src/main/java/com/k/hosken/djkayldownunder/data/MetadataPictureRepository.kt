package com.k.hosken.djkayldownunder.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.security.MessageDigest

private const val TAG = "MetadataPictures"

/**
 * The one folder every metadata picture lives in: album covers that came with the songs, and
 * the collages the app makes for artist folders. It is in the phone's Pictures, so the Gallery
 * shows it as a single album, and it stays the same whichever music folder is chosen.
 *
 * Until 24 Dec each music folder had its own "MetaData" folder for these, and a new album kept
 * its cover beside its songs until "Consolidate Album Art" was pressed, so Kayl's Gallery had a
 * separate one-picture album for every record.
 */
const val METADATA_PICTURES_FOLDER_NAME = "DJKaylDownUnder metadata"

// Must match BackgroundImageRepository's own folder name: the wallpapers picked for the Library
// and Settings screens, which are looked up by their place and aren't album art.
private const val WALLPAPER_FOLDER_NAME = "background"

// Names album covers go by, for one left behind in a folder that has no songs any more.
private val COVER_FILE_NAME =
    Regex("(covers?|folder|front|back|artwork)([^a-z].*)?|album ?art.*", RegexOption.IGNORE_CASE)

/**
 * Folders whose pictures are never moved: hidden ones (".thumbnails" is the phone's own store -
 * 714 of its thumbnails were once swept up as if they were covers), the wallpapers, and the
 * pictures folder itself.
 */
internal fun keepsItsPictures(folderName: String): Boolean =
    folderName.startsWith(".") ||
        folderName.equals(WALLPAPER_FOLDER_NAME, ignoreCase = true) ||
        folderName.equals(METADATA_PICTURES_FOLDER_NAME, ignoreCase = true)

/**
 * Whether a picture is album art, so safe to move without being asked: there are songs beside
 * it, or in folders below it (an artist's picture next to the albums), or it is named like a
 * cover. Everything is below the music folder itself, so that only counts for songs of its own -
 * otherwise a photo kept there for some other reason would be taken too.
 */
internal fun isAlbumArt(
    fileName: String,
    songsBeside: Boolean,
    songsBelow: Boolean,
    isMusicFolder: Boolean
): Boolean =
    songsBeside || (songsBelow && !isMusicFolder) ||
        COVER_FILE_NAME.matches(fileName.substringBeforeLast('.'))

/**
 * What a cover is called in the pictures folder: Tool/Lateralus/cover.jpg becomes
 * "Tool - Lateralus_cover.jpg", since nearly every album's cover is just "cover.jpg".
 * [folders] runs from the first folder below the music folder down to the picture's own.
 */
internal fun metadataPictureName(folders: List<String>, fileName: String): String {
    // An album that was unpacked into a folder of the same name isn't named twice.
    val path = folders.filterIndexed { i, name -> i == 0 || name != folders[i - 1] }
    val album = path.joinToString(" - ").takeIf { it.length <= MAX_ALBUM_NAME } ?: path.last().take(MAX_ALBUM_NAME)
    return "${album}_$fileName".replace(Regex("[\\\\/:*?\"<>|]"), "_")
}

private const val MAX_ALBUM_NAME = 100

/**
 * Keeps [METADATA_PICTURES_FOLDER_NAME]: moves album covers into it, saves collages into it,
 * and finds a folder's picture again afterwards.
 *
 * The phone lets an app add pictures of its own, and read those back, without asking for access
 * to the whole Gallery - so nothing here needs a permission. Android 9 and older can't do that;
 * there the folder is made inside the music folder instead.
 */
class MetadataPictureRepository(private val context: Context) {

    private val resolver = context.contentResolver

    // Where each picture came from -> where it is now, so a folder's cover can still be found
    // once it has moved. A cover's key is "<its folder's document ID>/<file name>"; a collage's
    // is its own file name. Not backed up (see backup_rules.xml): it only means anything on
    // this phone.
    private val prefs = context.getSharedPreferences("djkayl_metadata_pictures", Context.MODE_PRIVATE)

    private class FolderEntry(val uri: Uri, val id: String, val name: String, val mimeType: String?) {
        val isFolder: Boolean get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private class LooseCover(val file: FolderEntry, val key: String, val newName: String)

    /**
     * Moves the covers lying about in the music folder - and anything still in the old
     * "MetaData" folder - into the pictures folder, and returns how many were moved. Runs after
     * every library scan, so a new album's cover is put away without a button being pressed.
     * [everyPicture] also takes pictures that don't look like album art (see [isAlbumArt]);
     * that's only for when the user asks for it in Settings.
     */
    suspend fun moveCovers(rootUri: Uri, everyPicture: Boolean): Int = withContext(Dispatchers.IO) {
        moveLock.withLock {
            val covers = mutableListOf<LooseCover>()
            collectCovers(rootUri, folderId(rootUri), emptyList(), everyPicture, covers)
            val moved = covers.count { cover ->
                ensureActive()
                runCatching { moveCover(rootUri, cover) }
                    .onFailure { Log.w(TAG, "Couldn't move ${cover.file.name}", it) }
                    .getOrDefault(false)
            }
            if (covers.isNotEmpty()) Log.i(TAG, "Moved $moved of ${covers.size} covers")
            moved
        }
    }

    /** The cover that was moved out of this folder, if there was one. */
    fun findCover(folderUri: Uri): Uri? {
        val inFolder = "${folderId(folderUri)}/"
        return prefs.all.keys
            .filter { it.startsWith(inFolder) && '/' !in it.removePrefix(inFolder) }
            .sortedBy { it.lowercase() }
            .firstNotNullOfOrNull { savedPicture(it) }
    }

    /** A collage saved earlier under this name, if it's still there. */
    fun findCollage(name: String): Uri? = savedPicture(name)

    /** Saves a collage, replacing the one already kept under [name]. */
    fun saveCollage(rootUri: Uri, name: String, collage: Bitmap): Uri? {
        val previous = savedPicture(name)
        val saved = savePicture(rootUri, name, "image/jpeg") { out ->
            check(collage.compress(Bitmap.CompressFormat.JPEG, 85, out)) { "Couldn't write the collage" }
        } ?: return null
        remember(name, saved)
        previous?.let { discard(it) }
        return saved
    }

    /**
     * Deletes the covers that came out of a folder the user has just deleted, and its collage.
     * They were inside it, and went with it, before they were moved.
     */
    fun deletePicturesOf(folderUri: Uri, collageName: String) {
        val inFolder = "${folderId(folderUri)}/"
        prefs.all.filterKeys { it.startsWith(inFolder) || it == collageName }.forEach { (key, picture) ->
            discard(Uri.parse(picture.toString()))
            prefs.edit().remove(key).apply()
        }
    }

    /** Adds this folder's covers, and those of the folders below it, to [out]. Returns whether any songs were found. */
    private fun collectCovers(
        rootUri: Uri,
        folderId: String,
        folders: List<String>,
        everyPicture: Boolean,
        out: MutableList<LooseCover>
    ): Boolean {
        val children = listFolder(rootUri, folderId)
        var songsBelow = false
        children.filter { it.isFolder && !keepsItsPictures(it.name) }.forEach { sub ->
            if (collectCovers(rootUri, sub.id, folders + sub.name, everyPicture, out)) songsBelow = true
        }
        val songsBeside = children.any { !it.isFolder && isSongFile(it.name, it.mimeType) }
        // Everything in the old folder was put there by this app, already named after its album.
        val isOldFolder = folders == listOf(METADATA_FOLDER_NAME)

        children
            .filter { !it.isFolder && !it.name.startsWith(".") && isPictureFile(it.name, it.mimeType) }
            .filter {
                everyPicture || isOldFolder ||
                    isAlbumArt(it.name, songsBeside, songsBelow, isMusicFolder = folders.isEmpty())
            }
            .mapTo(out) { picture ->
                LooseCover(
                    file = picture,
                    key = if (isOldFolder && picture.name.startsWith("collage_")) picture.name else "$folderId/${picture.name}",
                    newName = if (isOldFolder) picture.name else metadataPictureName(
                        folders.ifEmpty { listOf(folderId.substringAfterLast('/').substringAfterLast(':')) },
                        picture.name
                    )
                )
            }
        return songsBeside || songsBelow
    }

    /** Lists a folder with one question to the phone. DocumentFile asks several per file, too slow to do again after every scan. */
    private fun listFolder(rootUri: Uri, folderId: String): List<FolderEntry> {
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return resolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, folderId), columns, null, null, null
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    add(
                        FolderEntry(
                            uri = DocumentsContract.buildDocumentUriUsingTree(rootUri, id),
                            id = id,
                            name = cursor.getString(1).orEmpty(),
                            mimeType = cursor.getString(2)
                        )
                    )
                }
            }
        }.orEmpty()
    }

    private fun moveCover(rootUri: Uri, cover: LooseCover): Boolean {
        val contents = fingerprint(cover.file.uri) ?: return false

        // The same cover can turn up again: the album was copied onto the phone a second time,
        // or the app was closed between the copy and the delete below. It's already put away,
        // so only the loose one has to go.
        val alreadySaved = prefs.getString(cover.key, null)?.let { fingerprint(Uri.parse(it)) } == contents
        if (!alreadySaved) {
            val saved = savePicture(rootUri, cover.newName, pictureType(cover.file)) { out ->
                checkNotNull(resolver.openInputStream(cover.file.uri)).use { it.copyTo(out) }
            } ?: return false
            // The original only goes once the copy has been read back and is the same.
            if (fingerprint(saved) != contents) {
                discard(saved)
                return false
            }
            remember(cover.key, saved)
        }
        return DocumentsContract.deleteDocument(resolver, cover.file.uri)
    }

    /** Creates a picture in the pictures folder and fills it with [write]; leaves nothing behind if that fails. */
    private fun savePicture(rootUri: Uri, name: String, mimeType: String, write: (OutputStream) -> Unit): Uri? {
        val picture = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) newGalleryPicture(name, mimeType)
            else newMusicFolderPicture(rootUri, name, mimeType)
        }.onFailure { Log.w(TAG, "Couldn't create $name", it) }.getOrNull() ?: return null

        return runCatching {
            checkNotNull(resolver.openOutputStream(picture)).use(write)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) showInGallery(picture)
            picture
        }.onFailure {
            Log.w(TAG, "Couldn't save $name", it)
            discard(picture)
        }.getOrNull()
    }

    /** Made hidden ("pending") first, so the Gallery never shows a half-written picture. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun newGalleryPicture(name: String, mimeType: String): Uri? = resolver.insert(
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/$METADATA_PICTURES_FOLDER_NAME"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    )

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun showInGallery(picture: Uri) {
        resolver.update(picture, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    private fun newMusicFolderPicture(rootUri: Uri, name: String, mimeType: String): Uri? {
        val root = DocumentFile.fromTreeUri(context, rootUri) ?: return null
        val folder = root.findFile(METADATA_PICTURES_FOLDER_NAME)?.takeIf { it.isDirectory }
            ?: root.createDirectory(METADATA_PICTURES_FOLDER_NAME)
        return folder?.createFile(mimeType, name)?.uri
    }

    /** Where the picture kept under [key] is now, or null if it has since been deleted or moved elsewhere. */
    private fun savedPicture(key: String): Uri? {
        val picture = prefs.getString(key, null)?.let { Uri.parse(it) } ?: return null
        val canRead = runCatching { resolver.openFileDescriptor(picture, "r")?.use { true } }.getOrNull()
        return picture.takeIf { canRead == true }
    }

    // commit(), not apply(): this has to be on the phone before the original picture is deleted.
    private fun remember(key: String, picture: Uri) {
        prefs.edit().putString(key, picture.toString()).commit()
    }

    private fun discard(picture: Uri) {
        runCatching {
            if (DocumentsContract.isDocumentUri(context, picture)) {
                DocumentsContract.deleteDocument(resolver, picture)
            } else {
                resolver.delete(picture, null, null)
            }
        }.onFailure { Log.w(TAG, "Couldn't delete $picture", it) }
    }

    /** Tells two pictures' contents apart; null if the picture can't be read. */
    private fun fingerprint(picture: Uri): String? = runCatching {
        resolver.openInputStream(picture)?.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()

    private fun pictureType(file: FolderEntry): String =
        file.mimeType?.takeIf { it.startsWith("image/") }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
            ?: "image/jpeg"

    private fun folderId(folderUri: Uri): String =
        if (DocumentsContract.isDocumentUri(context, folderUri)) DocumentsContract.getDocumentId(folderUri)
        else DocumentsContract.getTreeDocumentId(folderUri)

    companion object {
        // Shared by every instance: two scans can finish close together, and the second must
        // not start on covers the first is half way through moving.
        private val moveLock = Mutex()
    }
}
