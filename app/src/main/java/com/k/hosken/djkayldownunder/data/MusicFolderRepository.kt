package com.k.hosken.djkayldownunder.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One entry when browsing a folder level: either something to navigate into, or a playable playlist. */
sealed class FolderBrowseItem {
    /**
     * [hasDirectTracks] is true only when this folder has audio files directly inside it,
     * alongside its subfolders (e.g. an artist folder with a few loose singles next to its
     * Album subfolders) - false for a folder that contains only nested subfolders and no
     * songs of its own, which is what the Library screen uses to hide the "Update Metadata"
     * icon on folders that have nothing of their own to fetch a shortcut for.
     */
    data class SubFolder(val uri: Uri, val name: String, val hasDirectTracks: Boolean = false) : FolderBrowseItem()
    data class LeafPlaylist(val playlist: Playlist) : FolderBrowseItem()

    val sortName: String get() = when (this) {
        is SubFolder -> name
        is LeafPlaylist -> playlist.name
    }
}

/**
 * Handles everything related to the user-chosen root music directory:
 * - persisting permission to access it across app restarts
 * - scanning the entire folder tree (any depth) for playable playlists, used by Search,
 *   Settings' "Fetch All", and the Skip Review screen
 * - level-by-level browsing for the Library tab itself, so nested folders like
 *   Band/Album/track.mp3 can be navigated into one level at a time
 */
class MusicFolderRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("djkayl_prefs", Context.MODE_PRIVATE)
    private val pictures = MetadataPictureRepository(context)

    // SAF's listFiles() is a ContentProvider round-trip per folder, so repeatedly
    // re-browsing the same folder (e.g. navigating back and forth) would otherwise redo
    // that walk every time. Cached per session and cleared whenever the underlying
    // folder contents might have changed (new root chosen, or an explicit refresh/delete).
    private val folderLevelCache = mutableMapOf<String, List<FolderBrowseItem>>()

    companion object {
        private const val KEY_ROOT_URI = "root_music_uri"
    }

    fun invalidateFolderCache() {
        folderLevelCache.clear()
    }

    /** Call this right after the SAF picker returns a URI. */
    fun persistRootFolder(uri: Uri) {
        // Take persistable permission so we can still read it after the app/device restarts.
        val takeFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, takeFlags)

        prefs.edit().putString(KEY_ROOT_URI, uri.toString()).apply()
    }

    /** Returns the saved root folder URI, or null if none has been chosen yet. */
    fun getSavedRootFolder(): Uri? {
        val raw = prefs.getString(KEY_ROOT_URI, null) ?: return null
        return Uri.parse(raw)
    }

    /**
     * Walks the ENTIRE folder tree below rootUri, at any depth, collecting every folder
     * that directly contains audio files as a Playlist. A folder that only contains other
     * folders (e.g. a "Band" folder holding several "Album" subfolders) is traversed but
     * not itself added as a playlist. Used anywhere the app needs the complete flat list:
     * Search, "Fetch Metadata for All Playlists", and Skip Review.
     */
    suspend fun scanPlaylists(rootUri: Uri): List<Playlist> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, rootUri) ?: return@withContext emptyList()
        if (!root.isDirectory) return@withContext emptyList()

        val results = mutableListOf<Playlist>()
        collectPlaylistsRecursive(root, results)
        results.sortedBy { it.name.lowercase() }
    }

    private fun collectPlaylistsRecursive(folder: DocumentFile, out: MutableList<Playlist>) {
        val children = folder.listFiles()
        val folders = children.filter { it.isDirectory }
        val audioFiles = children.filter { it.isFile && isAudioFile(it) }

        if (audioFiles.isNotEmpty()) {
            out.add(buildPlaylist(folder, audioFiles, foldersBeside = folders))
        }
        folders.filterNot { isHiddenFolderName(it.name) }.forEach { collectPlaylistsRecursive(it, out) }
    }

    /**
     * Lists just the immediate children of one folder, for the Library tab's level-by-level
     * browsing. A child folder that itself contains subfolders is returned as a SubFolder
     * (navigate into it to go deeper); a child folder with audio files directly inside and
     * no further subfolders is returned as a ready-to-play LeafPlaylist.
     */
    suspend fun listFolderLevel(folderUri: Uri): List<FolderBrowseItem> {
        val cacheKey = folderUri.toString()
        folderLevelCache[cacheKey]?.let { return it }
        return listFolderLevelUncached(folderUri).also { folderLevelCache[cacheKey] = it }
    }

    private suspend fun listFolderLevelUncached(folderUri: Uri): List<FolderBrowseItem> = withContext(Dispatchers.IO) {
        val folder = DocumentFile.fromTreeUri(context, folderUri) ?: return@withContext emptyList()
        if (!folder.isDirectory) return@withContext emptyList()

        val children = folder.listFiles()
        val folders = children.filter { it.isDirectory }

        val subfolderItems = folders
            .filterNot { isHiddenFolderName(it.name) }
            .mapNotNull { sub ->
                val subChildren = sub.listFiles()
                val hasSubfolders = subChildren.any { it.isDirectory }
                if (hasSubfolders) {
                    val hasDirectTracks = subChildren.any { it.isFile && isAudioFile(it) }
                    FolderBrowseItem.SubFolder(sub.uri, sub.name ?: "Untitled", hasDirectTracks)
                } else {
                    val audioFiles = subChildren.filter { it.isFile && isAudioFile(it) }
                    if (audioFiles.isEmpty()) null // empty folder, nothing to show
                    else FolderBrowseItem.LeafPlaylist(buildPlaylist(sub, audioFiles, foldersBeside = emptyList()))
                }
            }

        // A folder can contain audio files directly alongside its subfolders (e.g. a band
        // folder with Album subfolders plus a few loose singles) - surface those as their
        // own playable entry so they aren't silently hidden from this level.
        val directAudioFiles = children.filter { it.isFile && isAudioFile(it) }
        val ownTracksItem = if (directAudioFiles.isEmpty()) {
            emptyList()
        } else {
            listOf(FolderBrowseItem.LeafPlaylist(buildPlaylist(folder, directAudioFiles, foldersBeside = folders)))
        }

        (subfolderItems + ownTracksItem).sortedBy { it.sortName.lowercase() }
    }

    private fun buildPlaylist(
        folder: DocumentFile,
        audioFiles: List<DocumentFile>,
        foldersBeside: List<DocumentFile>
    ): Playlist {
        val tracks = audioFiles
            .mapNotNull { file ->
                val name = file.name ?: return@mapNotNull null
                Track(
                    uri = file.uri,
                    displayName = name.substringBeforeLast('.'),
                    fileName = name,
                    sizeBytes = file.length(),
                    mimeType = file.type
                )
            }
            .sortedBy { it.displayName.lowercase() }

        return Playlist(
            folderUri = folder.uri,
            name = folder.name ?: "Untitled Playlist",
            tracks = tracks,
            hasFolderToItself = foldersBeside.isEmpty() && !isMusicFolder(folder)
        )
    }

    /** The folder chosen in Settings, which everything else is inside. */
    private fun isMusicFolder(folder: DocumentFile): Boolean =
        DocumentsContract.getDocumentId(folder.uri) == DocumentsContract.getTreeDocumentId(folder.uri)

    /**
     * Resolves any folder - leaf or branching, any depth - into a single playable Playlist
     * containing every track nested anywhere inside it. Used to favorite/sync a whole
     * branching folder (e.g. an artist folder with several albums) as one unit, even
     * though the Library browses it level by level. Returns null if the folder no longer
     * exists.
     */
    suspend fun buildAggregatePlaylist(folderUri: Uri): Playlist? {
        val name = withContext(Dispatchers.IO) {
            DocumentFile.fromTreeUri(context, folderUri)?.name
        } ?: return null
        val nested = scanPlaylists(folderUri)
        return Playlist(folderUri = folderUri, name = name, tracks = nested.flatMap { it.tracks })
    }

    /**
     * Permanently deletes a folder and everything inside it (files and nested subfolders,
     * any depth) from device storage. Children are deleted individually before their
     * parent, since not every SAF provider supports removing a non-empty directory in a
     * single call. The covers that were moved out of it go too, as they did when they were
     * still inside it. Returns true only if the folder itself was successfully removed; the
     * chosen music folder never is, whatever asks for it. For an album tile, use [deleteAlbum].
     */
    suspend fun deleteFolderRecursively(folderUri: Uri): Boolean = withContext(Dispatchers.IO) {
        val folder = DocumentFile.fromTreeUri(context, folderUri)
        val deleted = folder != null && !isMusicFolder(folder) && deleteRecursive(folder)
        if (deleted) pictures.deletePicturesOf(folderUri, collageFileName(folderUri))
        invalidateFolderCache()
        deleted
    }

    /**
     * Permanently deletes what one album tile stands for: the folder, if the album has it to
     * itself, or else only the songs. Loose songs carry the address of the folder they share -
     * for the ones in the music folder, that is the music folder - and their red bin used to
     * delete it, with every album inside (24 Dec). The folder is looked at again here, in case
     * albums were put in it since the last scan.
     */
    suspend fun deleteAlbum(album: Playlist) {
        withContext(Dispatchers.IO) {
            if (album.hasFolderToItself && holdsNoFolders(album.folderUri)) {
                deleteFolderRecursively(album.folderUri)
            } else {
                album.tracks.forEach { DocumentFile.fromSingleUri(context, it.uri)?.delete() }
            }
        }
        invalidateFolderCache()
    }

    /** Whether there are no folders in this one. If the phone can't list it just now, the answer is no. */
    private fun holdsNoFolders(folderUri: Uri): Boolean = runCatching {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            folderUri, DocumentsContract.getDocumentId(folderUri)
        )
        val columns = arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE)
        checkNotNull(context.contentResolver.query(children, columns, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR) return false
            }
        }
        true
    }.getOrDefault(false)

    private fun deleteRecursive(file: DocumentFile): Boolean {
        if (file.isDirectory) {
            file.listFiles().forEach { child -> deleteRecursive(child) }
        }
        return file.delete()
    }

    /**
     * True for a folder name that should never show up as an artist/album entry in the
     * Library, Search, or Skip Review - e.g. a stray "settings" folder some users end up
     * with alongside their real artist folders in the root music directory, which isn't
     * music content and just clutters the library.
     */
    private fun isHiddenFolderName(name: String?): Boolean {
        return name != null && HIDDEN_LIBRARY_FOLDER_NAMES.any { it.equals(name, ignoreCase = true) }
    }

    private fun isAudioFile(file: DocumentFile): Boolean = isSongFile(file.name, file.type)

    /** Puts the album covers lying about in the music folder away - see [MetadataPictureRepository.moveCovers]. */
    suspend fun moveCoversToPictures(rootUri: Uri, everyPicture: Boolean): Int =
        pictures.moveCovers(rootUri, everyPicture)

    private fun isImageFile(file: DocumentFile): Boolean = isPictureFile(file.name, file.type)

    /**
     * Returns a previously-generated collage thumbnail for a branching folder (see
     * [generateCollageThumbnail]) without doing any of the work to build one, so browsing
     * the Library can show whatever's already cached without a rescan. Null if none has
     * been generated yet.
     */
    suspend fun findCollageThumbnail(folderUri: Uri): Uri? = withContext(Dispatchers.IO) {
        pictures.findCollage(collageFileName(folderUri))
    }

    /**
     * Builds (or rebuilds) a thumbnail for a branching folder - one that contains other
     * album subfolders rather than tracks directly (e.g. an artist folder holding several
     * album subfolders, like "AC/DC") - by compositing up to 4 of its subfolders' own cover
     * art into a single square collage image, and saves it into the shared pictures folder
     * (see [MetadataPictureRepository]) alongside the album covers, rather than recomputing it
     * every time or scattering it across the library. Source art comes only from tracks'
     * embedded artwork (no network fetch), so this works offline and doesn't depend on online
     * metadata having been fetched first. Returns the saved collage's Uri, or null if no
     * source art could be found anywhere inside, or it couldn't be saved.
     */
    suspend fun generateCollageThumbnail(rootUri: Uri, folderUri: Uri): Uri? = withContext(Dispatchers.IO) {
        val folder = DocumentFile.fromTreeUri(context, folderUri) ?: return@withContext null

        val sourceImages = mutableListOf<ByteArray>()
        folder.listFiles()
            .filter { it.isDirectory }
            .sortedBy { it.name?.lowercase() ?: "" }
            .forEach { subAlbum ->
                if (sourceImages.size >= 4) return@forEach
                firstEmbeddedArt(subAlbum)?.let { sourceImages.add(it) }
            }
        if (sourceImages.isEmpty()) return@withContext null

        val collage = composeCollage(sourceImages) ?: return@withContext null
        val saved = pictures.saveCollage(rootUri, collageFileName(folderUri), collage)
        collage.recycle()
        saved
    }

    /**
     * Looks for a custom cover image sitting directly inside a branching folder (e.g. an
     * image dropped straight into an artist folder like "AC/DC", alongside its Album
     * subfolders) - this lets a user override the auto-generated collage (see
     * [generateCollageThumbnail]) just by adding a picture to that folder, no explicit
     * "set cover" action needed. Only looks at the folder's own direct children, not any
     * nested subfolders. Returns the first image found (alphabetically); once the picture has
     * been put away with the others, the one that came from this folder. Null if neither.
     */
    suspend fun findFolderCoverImage(folderUri: Uri): Uri? = withContext(Dispatchers.IO) {
        val folder = DocumentFile.fromTreeUri(context, folderUri) ?: return@withContext null
        if (!folder.isDirectory) return@withContext null
        folder.listFiles()
            .filter { it.isFile && isImageFile(it) }
            .minByOrNull { it.name?.lowercase() ?: "" }
            ?.uri
            ?: pictures.findCover(folderUri)
    }

    /**
     * Fallback cover art for a branching folder that has no custom cover image and no
     * generated collage yet (most commonly one with only nested subfolders and no songs
     * of its own, which never gets an auto-generated collage since there's no "fetch
     * metadata" shortcut to trigger it - see hasDirectTracks on [FolderBrowseItem.SubFolder]).
     * Borrows whatever cover the first subfolder (alphabetically) would itself show: that
     * subfolder's own dropped-in cover image if it has one, else the first embedded track
     * art found anywhere inside it (recursing through further nested subfolders via
     * [firstEmbeddedArt] if that first subfolder is itself just more subfolders). Returns
     * null if there's no subfolder, or nothing usable was found inside it.
     */
    suspend fun findFirstChildCoverArt(folderUri: Uri): ByteArray? = withContext(Dispatchers.IO) {
        val folder = DocumentFile.fromTreeUri(context, folderUri) ?: return@withContext null
        val firstSubfolder = folder.listFiles()
            .filter { it.isDirectory }
            .minByOrNull { it.name?.lowercase() ?: "" } ?: return@withContext null

        val customCover = findFolderCoverImage(firstSubfolder.uri)
        val customCoverBytes = customCover?.let { image ->
            runCatching {
                context.contentResolver.openInputStream(image)?.use { it.readBytes() }
            }.getOrNull()
        }

        customCoverBytes ?: firstEmbeddedArt(firstSubfolder)
    }

    /** Depth-first search for the first track with embedded art anywhere inside [folder]. */
    private fun firstEmbeddedArt(folder: DocumentFile, depth: Int = 0): ByteArray? {
        if (depth > 6) return null // guard against pathological nesting
        val children = folder.listFiles()
        children.filter { it.isFile && isAudioFile(it) }
            .sortedBy { it.name?.lowercase() ?: "" }
            .forEach { audio ->
                val bytes = LocalMetadataReader(context).readEmbeddedArt(audio.uri)
                if (bytes != null) return bytes
            }
        children.filter { it.isDirectory }
            .sortedBy { it.name?.lowercase() ?: "" }
            .forEach { sub ->
                firstEmbeddedArt(sub, depth + 1)?.let { return it }
            }
        return null
    }

    /** Composites 1-4 source images into a single square bitmap - a plain center-cropped image for one, a 2x2 tiled grid (repeating images to fill gaps) for more. */
    private fun composeCollage(images: List<ByteArray>): Bitmap? {
        if (images.size == 1) return decodeCenterCropped(images[0], COLLAGE_SIZE_PX, COLLAGE_SIZE_PX)

        val cell = COLLAGE_SIZE_PX / 2
        val output = Bitmap.createBitmap(COLLAGE_SIZE_PX, COLLAGE_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        for (i in 0 until 4) {
            val bytes = images[i % images.size]
            val cellBitmap = decodeCenterCropped(bytes, cell, cell) ?: continue
            canvas.drawBitmap(cellBitmap, ((i % 2) * cell).toFloat(), ((i / 2) * cell).toFloat(), null)
            cellBitmap.recycle()
        }
        return output
    }

    /** Decodes [bytes] downsampled, then center-crops/scales to an exact [targetPx] x [targetPx] square. */
    private fun decodeCenterCropped(bytes: ByteArray, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= targetW && bounds.outHeight / (sampleSize * 2) >= targetH) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null

        val srcSize = minOf(decoded.width, decoded.height)
        val x = (decoded.width - srcSize) / 2
        val y = (decoded.height - srcSize) / 2
        val cropped = if (srcSize == decoded.width && srcSize == decoded.height) decoded
            else Bitmap.createBitmap(decoded, x, y, srcSize, srcSize)
        val scaled = if (cropped.width == targetW && cropped.height == targetH) cropped
            else Bitmap.createScaledBitmap(cropped, targetW, targetH, true)

        if (cropped !== decoded) decoded.recycle()
        if (scaled !== cropped) cropped.recycle()
        return scaled
    }

    /** Stable, collision-free filename for a folder's collage - independent of same-named folders under different parents. */
    private fun collageFileName(folderUri: Uri): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest(folderUri.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "collage_$digest.jpg"
    }
}

private const val COLLAGE_SIZE_PX = 480

// Folder names that never represent real artist/album content and should be filtered out
// of Library browsing and Search/Skip Review scans wherever they turn up in the tree.
private val HIDDEN_LIBRARY_FOLDER_NAMES = setOf("settings")
