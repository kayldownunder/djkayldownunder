package com.k.hosken.djkayldownunder.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.k.hosken.djkayldownunder.data.PlaybackStateRepository
import com.k.hosken.djkayldownunder.data.Playlist
import com.k.hosken.djkayldownunder.data.SkipListRepository
import com.k.hosken.djkayldownunder.data.Track
import com.k.hosken.djkayldownunder.playback.MusicPlaybackService
import com.k.hosken.djkayldownunder.playback.PlaybackLog
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "DJKaylResume"
private const val PLAYER_PREFS = "djkayl_player_preferences"
private const val SHUFFLE_ALL_ACTIVE_KEY = "shuffle_all_active"

// Songs per random "shuffle all" queue (about 30+ hours of music). When it runs out a fresh
// one is drawn. Capped so a huge library isn't all sent to the player at once.
private const val SHUFFLE_ALL_QUEUE_SIZE = 500

data class PlayerUiState(
    val currentTrack: Track? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 1f,
    val queue: List<Track> = emptyList(),         // playable queue - skipped tracks excluded
    val fullTrackList: List<Track> = emptyList(), // every track in the folder, for display
    val currentIndex: Int = -1,
    val currentPlaylistFolderUri: String? = null,
    val isShuffleEnabled: Boolean = false,
    val isShuffleAllActive: Boolean = false  // "Random Shuffle All Albums" mode - see PlayerViewModel
)

@UnstableApi
class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private var controller: MediaController? = null
    private var currentQueue: List<Track> = emptyList()
    private var currentFolderUri: String? = null
    private var currentPlaylist: Playlist? = null

    // "Random Shuffle All Albums" mode: the full library its random queue is drawn from.
    private var shuffleAllPool: List<Playlist> = emptyList()

    // Every album, whatever the mode: what an opened album carries on into (see albumTail).
    private var library: List<Playlist> = emptyList()

    // The last album opened, so it can be found again even if it isn't a library folder
    // (e.g. a custom playlist).
    private var openedPlaylist: Playlist? = null

    // Songs deleted since the app started. A list made before the delete can still hold them.
    private val deletedUris = HashSet<Uri>()

    private val playbackStateRepository = PlaybackStateRepository(application)
    private val skipListRepository = SkipListRepository(application)

    private val playerPreferences = application.getSharedPreferences(PLAYER_PREFS, 0)
    private val _uiState = MutableStateFlow(
        PlayerUiState(
            isShuffleAllActive = playerPreferences.getBoolean(SHUFFLE_ALL_ACTIVE_KEY, false)
        )
    )
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    init {
        val context = getApplication<Application>()
        PlaybackLog.init(context)
        val sessionToken = SessionToken(context, ComponentName(context, MusicPlaybackService::class.java))
        val controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture.addListener({
            // TEMPORARY DEBUG LOGGING (TAG) - added to chase down a playback lockup where
            // the player stops responding entirely (no audio, taps do nothing) until the
            // phone is rebooted, reported after moving files / updating metadata. Remove
            // once the cause is confirmed from a captured logcat.
            try {
                controller = controllerFuture.get()
                Log.d(TAG, "MediaController connected")
                attachListener()
                syncStateFromController()
            } catch (e: Exception) {
                Log.e(TAG, "MediaController failed to connect - playback will silently do nothing until this succeeds", e)
                PlaybackLog.log("APP could not connect to the player: $e")
            }
        }, MoreExecutors.directExecutor())
        observePosition()
    }

    private fun attachListener() {
        controller?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Log.d(TAG, "onIsPlayingChanged isPlaying=$isPlaying playbackState=${controller?.playbackState}")
                _uiState.value = _uiState.value.copy(isPlaying = isPlaying)
                if (!isPlaying) saveProgress()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val index = controller?.currentMediaItemIndex ?: -1
                val track = currentQueue.getOrNull(index) ?: mediaItem?.let { trackFromMediaItem(it) }
                // Each MediaItem's mediaId carries the URI of the folder it came from (set
                // in playPlaylist/playSingleTrack) - re-reading it on every transition
                // keeps the skip-this-song row correct even when the queue spans multiple
                // folders (shuffle-all), not just the folder active when playback started.
                val folderUriStr = mediaItem?.mediaId?.takeIf { it.isNotBlank() }
                Log.d(TAG, "onMediaItemTransition index=$index track=${track?.displayName} reason=$reason")
                val leftFolder = currentFolderUri
                val movedOn = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && index > _uiState.value.currentIndex)
                if (movedOn && leftFolder != null && folderUriStr != null && folderUriStr != leftFolder) {
                    // That album was played or skipped through to its end: it starts from the top
                    // next time. Starting on its last song made the first Skip leave the album.
                    playbackStateRepository.save(leftFolder, "", 0L)
                }
                currentFolderUri = folderUriStr ?: currentFolderUri
                showAlbumOf(folderUriStr)
                _uiState.value = _uiState.value.copy(
                    currentTrack = track,
                    currentIndex = index,
                    durationMs = controller?.duration?.coerceAtLeast(0) ?: 0L,
                    currentPlaylistFolderUri = folderUriStr ?: _uiState.value.currentPlaylistFolderUri
                )
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                _uiState.value = _uiState.value.copy(isShuffleEnabled = shuffleModeEnabled)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val stateName = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> "UNKNOWN($playbackState)"
                }
                Log.d(TAG, "onPlaybackStateChanged state=$stateName currentTrack=${_uiState.value.currentTrack?.displayName}")
                // "Random Shuffle All Albums" got through its whole random list - load a fresh one.
                if (playbackState == Player.STATE_ENDED && _uiState.value.isShuffleAllActive) {
                    loadShuffleAllQueue(keepCurrent = false)
                }
            }

            // This is the gap most likely behind "playback locks up and won't respond until
            // reboot": if ExoPlayer hits an unrecoverable error (e.g. a track's content Uri
            // became invalid after being moved/renamed), nothing was previously listening
            // for it - isPlaying just silently goes false with no record of why, indistinguishable
            // from a normal pause. Logged with full detail so a captured logcat pinpoints
            // exactly which track/error caused it.
            //
            // Skipping past a file that won't load (moved/renamed/deleted) is done by
            // MusicPlaybackService itself (7 Dec), so it also happens with the app closed.
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.e(
                    TAG,
                    "onPlayerError code=${error.errorCode} (${error.errorCodeName}) " +
                        "currentIndex=${controller?.currentMediaItemIndex} " +
                        "currentTrack=${_uiState.value.currentTrack?.displayName} " +
                        "currentTrackUri=${_uiState.value.currentTrack?.uri} " +
                        "playWhenReady=${controller?.playWhenReady} " +
                        "playbackState=${controller?.playbackState}",
                    error
                )
            }
        })
    }

    /** Best-effort Track reconstructed from a MediaItem's own uri/title - see [syncStateFromController]. */
    private fun trackFromMediaItem(item: MediaItem): Track? {
        val uri = item.localConfiguration?.uri ?: return null
        val title = item.mediaMetadata.title?.toString() ?: uri.lastPathSegment.orEmpty()
        return Track(uri = uri, displayName = title, fileName = title, sizeBytes = 0L, mimeType = null)
    }

    /**
     * Rebuilds UI state directly from whatever the MediaController already has loaded, for
     * when this ViewModel (re)connects to a playback session that was started by an earlier,
     * now-gone instance (e.g. the app process was restarted while background playback kept
     * running in MusicPlaybackService). Without this, opening the Now Playing screen via the
     * dock shortcut right after such a restart showed "Nothing playing" and hid the
     * volume/skip/delete row even though a track was audibly playing - this instance's
     * in-memory currentQueue/currentTrack simply hadn't been populated yet, since that
     * normally only happens via an explicit playPlaylist call or a later transition event.
     * Skipped entirely if playPlaylist/toggleShuffleAllAlbums already populated state first.
     */
    private fun syncStateFromController() {
        val c = controller ?: return
        if (_uiState.value.currentTrack != null || c.mediaItemCount == 0) return

        val items = (0 until c.mediaItemCount).map { c.getMediaItemAt(it) }
        val tracks = items.mapNotNull { trackFromMediaItem(it) }
        val index = c.currentMediaItemIndex.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))
        val folderUriStr = items.getOrNull(index)?.mediaId?.takeIf { it.isNotBlank() }

        currentQueue = tracks
        currentFolderUri = folderUriStr
        _uiState.value = _uiState.value.copy(
            queue = tracks,
            fullTrackList = tracks,
            currentTrack = tracks.getOrNull(index),
            currentIndex = index,
            currentPlaylistFolderUri = folderUriStr,
            isPlaying = c.isPlaying,
            positionMs = c.currentPosition.coerceAtLeast(0),
            durationMs = c.duration.coerceAtLeast(0),
            isShuffleEnabled = c.shuffleModeEnabled
        )
        showAlbumOf(folderUriStr)
    }

    private fun albumFor(folderUriStr: String): Playlist? =
        (openedPlaylist?.takeIf { it.folderUri.toString() == folderUriStr }
            ?: library.find { it.folderUri.toString() == folderUriStr }
            ?: shuffleAllPool.find { it.folderUri.toString() == folderUriStr })?.withoutDeleted()

    private fun Playlist.withoutDeleted(): Playlist =
        if (tracks.none { it.uri in deletedUris }) this else copy(tracks = tracks.filterNot { it.uri in deletedUris })

    /** Lists the playing song's own album on screen once the music has moved on into it. */
    private fun showAlbumOf(folderUriStr: String?) {
        if (folderUriStr == null || _uiState.value.isShuffleAllActive) return
        if (currentPlaylist?.folderUri?.toString() == folderUriStr) return
        val album = albumFor(folderUriStr) ?: return
        currentPlaylist = album
        _uiState.value = _uiState.value.copy(fullTrackList = album.tracks)
    }

    private fun playableTracks(playlist: Playlist): List<Pair<Track, String>> {
        val folderUriStr = playlist.folderUri.toString()
        return playlist.tracks
            .filterNot { it.uri in deletedUris || skipListRepository.isSkipped(folderUriStr, it.uri.toString()) }
            .map { it to folderUriStr }
    }

    /**
     * What plays after [playlist]: random songs with "Random shuffle all" on, otherwise the
     * library's next albums in order, round to the start again. Part of the player's own queue,
     * so the music carries on and Skip works from the car or lock screen too. A one-song album
     * used to be the whole queue: it stopped at the end and Skip did nothing (22 Dec).
     */
    private fun albumTail(playlist: Playlist): List<Pair<Track, String>> {
        val own = playlist.tracks.mapTo(HashSet()) { it.uri }
        if (_uiState.value.isShuffleAllActive) return randomPicks(exclude = own)
        val at = library.indexOfFirst { it.folderUri == playlist.folderUri }.takeIf { it >= 0 }
            ?: library.indexOfLast { album -> album.tracks.any { it.uri in own } }
        val following = library.drop(at + 1) + library.take(at.coerceAtLeast(0))
        return following.asSequence()
            .flatMap { playableTracks(it) }
            .filterNot { it.first.uri in own }
            .take(SHUFFLE_ALL_QUEUE_SIZE)
            .toList()
    }

    /**
     * Polls playback position twice a second while actually playing, and saves resume
     * progress roughly every 5s. Skipped entirely while paused/idle - position doesn't
     * change then anyway, and this state feeds MiniPlayerBar which is visible on almost
     * every screen, so emitting unchanged values would recompose it for nothing.
     */
    private fun observePosition() {
        viewModelScope.launch {
            var tick = 0
            while (true) {
                controller?.let { c ->
                    if (c.isPlaying) {
                        _uiState.value = _uiState.value.copy(
                            positionMs = c.currentPosition.coerceAtLeast(0),
                            durationMs = c.duration.coerceAtLeast(0)
                        )
                        tick++
                        if (tick % 10 == 0) saveProgress()
                    }
                }
                delay(500)
            }
        }
    }

    private fun saveProgress() {
        val folderUri = currentFolderUri
        val trackUri = _uiState.value.currentTrack?.uri?.toString()
        if (folderUri == null || trackUri == null) {
            Log.d(TAG, "saveProgress skipped - folderUri=$folderUri trackUri=$trackUri")
            return
        }
        val pos = controller?.currentPosition ?: 0L
        Log.d(TAG, "saveProgress folder=$folderUri track=$trackUri pos=$pos")
        playbackStateRepository.save(folderUri, trackUri, pos)
    }

    /**
     * Loads a playlist and starts playback. The full track list (including skipped tracks)
     * is kept in fullTrackList for display; the actual playable queue excludes skipped
     * tracks. If this playlist was played before, resumes from the last remembered track
     * and position - unless forceRestart is true or startTrackUri overrides it.
     */
    fun playPlaylist(chosen: Playlist, forceRestart: Boolean = false, startTrackUri: String? = null) {
        val playlist = chosen.withoutDeleted()
        currentPlaylist = playlist
        openedPlaylist = playlist
        val folderUriStr = playlist.folderUri.toString()
        currentFolderUri = folderUriStr

        val effectiveTracks = playlist.tracks.filterNot {
            skipListRepository.isSkipped(folderUriStr, it.uri.toString())
        }
        val tail = if (effectiveTracks.isEmpty()) emptyList() else albumTail(playlist)
        val mixed = _uiState.value.isShuffleAllActive && tail.isNotEmpty()
        // Null means "mixed queue" to restoreQueueForCurrentTrack.
        if (mixed) currentPlaylist = null
        currentQueue = effectiveTracks + tail.map { it.first }

        var startIndex = 0
        var startPositionMs = 0L

        if (startTrackUri != null) {
            val idx = effectiveTracks.indexOfFirst { it.uri.toString() == startTrackUri }
            if (idx >= 0) startIndex = idx
            Log.d(TAG, "playPlaylist explicit startTrackUri=$startTrackUri -> index=$idx")
        } else if (!forceRestart && effectiveTracks.size > 1) { // a single always starts from the top
            val resume = playbackStateRepository.load(folderUriStr)
            Log.d(TAG, "playPlaylist folder=$folderUriStr loaded resume=$resume")
            resume?.let {
                val idx = effectiveTracks.indexOfFirst { t -> t.uri.toString() == it.trackUri }
                Log.d(TAG, "resume track match index=$idx (looking for ${it.trackUri})")
                // A remembered song whose file is gone fails to play and is skipped straight
                // away; when it was the album's last, that threw every opening of the album into
                // the next one (Shawn Mendes, 23 Dec). Start from the top instead.
                if (idx >= 0 && fileExists(effectiveTracks[idx].uri)) {
                    startIndex = idx
                    startPositionMs = it.positionMs
                }
            }
        }

        val mediaItems = effectiveTracks.map { mediaItemFor(it, folderUriStr) } +
            tail.map { (track, folder) -> mediaItemFor(track, folder) }
        Log.d(TAG, "setMediaItems count=${mediaItems.size} startIndex=$startIndex startPositionMs=$startPositionMs controllerNull=${controller == null}")
        controller?.apply {
            setMediaItems(mediaItems, startIndex, startPositionMs)
            prepare()
            play()
            // A resume position saved from a previous full play-through can land at or
            // past the track's actual duration - ExoPlayer then reaches STATE_ENDED
            // immediately instead of audibly playing anything, and play() alone can't
            // recover from ENDED (it just sets playWhenReady, which has nothing left to
            // play). Catch that on the very next state change and restart from the top.
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    removeListener(this)
                    if (playbackState == Player.STATE_ENDED) {
                        Log.d(TAG, "playPlaylist landed on STATE_ENDED immediately - restarting from top")
                        seekTo(startIndex, 0L)
                        play()
                    }
                }
            })
        }
        _uiState.value = _uiState.value.copy(
            queue = currentQueue,
            // Same list as the queue when it's mixed, so tapping a row plays that row.
            fullTrackList = if (mixed) currentQueue else playlist.tracks,
            currentIndex = startIndex,
            currentPlaylistFolderUri = folderUriStr
        )
    }

    private fun fileExists(uri: Uri): Boolean =
        runCatching { DocumentFile.fromSingleUri(getApplication(), uri)?.exists() == true }.getOrDefault(false)

    /**
     * Toggles Media3's built-in shuffle mode, which randomizes only the playback order
     * within whatever queue is currently loaded (e.g. the tracks of the album/folder
     * playing on the Now Playing screen) - skipNext/skipPrevious then walk that shuffled
     * order automatically.
     */
    fun toggleShuffle() {
        val enabled = !(controller?.shuffleModeEnabled ?: false)
        controller?.shuffleModeEnabled = enabled
        _uiState.value = _uiState.value.copy(isShuffleEnabled = enabled)
    }

    /**
     * "Random shuffle this album" (Now Playing, 3 Oct): random order within the album/folder the
     * current track belongs to. If "Random Shuffle All Albums" is on, it's switched off first,
     * which reloads this track's own album as the queue (see [restoreQueueForCurrentTrack]),
     * then Media3's shuffle randomizes that album only. Tapping again turns it off.
     */
    fun toggleShuffleCurrentAlbum() {
        if (_uiState.value.isShuffleAllActive) {
            toggleShuffleAllAlbums(shuffleAllPool)
            controller?.shuffleModeEnabled = true
            _uiState.value = _uiState.value.copy(isShuffleEnabled = true)
            return
        }
        toggleShuffle()
    }

    /**
     * Toggles "Random Shuffle All Albums" mode (the shuffle-all shortcut on the Player,
     * Library, and Play Lists screens). Turning it on never interrupts whatever's already
     * loaded - it just switches Next/Previous/end-of-track over to the random-across-every-
     * album behavior below - except when nothing is loaded yet (e.g. the shortcut is
     * tapped before anything has ever played), in which case it bootstraps by picking a
     * random track itself. Turning it off simply stops applying that behavior going
     * forward; whatever's currently playing keeps playing.
     */
    fun toggleShuffleAllAlbums(playlists: List<Playlist>) {
        // TEMPORARY DEBUG LOGGING (TAG) - this is the only place isShuffleAllActive ever
        // changes, so if the shortcut is observed turning itself off without being tapped,
        // this log line (with a stack trace, since the caller isn't otherwise identifiable)
        // is what will show whether toggleShuffleAllAlbums is really being invoked a second
        // time (e.g. a stray/duplicate tap) versus something else being responsible. Remove
        // once the cause is confirmed from a captured logcat.
        Log.d(
            TAG,
            "toggleShuffleAllAlbums called, currently active=${_uiState.value.isShuffleAllActive}, " +
                "poolSize=${playlists.size}",
            Exception("toggleShuffleAllAlbums call site")
        )
        shuffleAllPool = playlists
        val activating = !_uiState.value.isShuffleAllActive
        _uiState.value = _uiState.value.copy(isShuffleAllActive = activating)
        playerPreferences.edit()
            .putBoolean(SHUFFLE_ALL_ACTIVE_KEY, activating)
            .apply()
        if (!activating) {
            restoreQueueForCurrentTrack()
            return
        }
        loadShuffleAllQueue(keepCurrent = true)
    }

    /**
     * Supplies the current library to a restored random-playback session. The random mode flag
     * is persisted, but the library itself is deliberately rebuilt from the user's selected
     * folder rather than serialised into preferences. This is called when the library scan is
     * available after a ViewModel/media-controller recreation.
     */
    fun restoreShuffleAllPool(playlists: List<Playlist>) {
        library = playlists
        showAlbumOf(currentFolderUri)
        if (!_uiState.value.isShuffleAllActive || playlists.isEmpty()) return

        shuffleAllPool = playlists

        // If Android recreated both the playback service and the ViewModel, there may be no
        // current item left to continue. Start a new random item once the library is restored.
        if (_uiState.value.currentTrack == null && controller?.mediaItemCount == 0) {
            loadShuffleAllQueue(keepCurrent = false)
        }
    }

    /**
     * Turning "Random Shuffle All Albums" off needs to undo what [loadShuffleAllQueue] did:
     * the queue is a random mix from every album, not this track's own album. Reloads the actual
     * playlist the current track belongs to (from [shuffleAllPool]) around the current
     * position so normal queue navigation resumes. No-op if the current track wasn't loaded
     * via shuffle-all in the first place (currentPlaylist already set - queue is intact).
     */
    private fun restoreQueueForCurrentTrack() {
        if (currentPlaylist != null) return
        val current = _uiState.value.currentTrack ?: return
        val folderUriStr = currentFolderUri ?: return
        val playlist = albumFor(folderUriStr) ?: return

        currentPlaylist = playlist
        val effectiveTracks = playlist.tracks.filterNot {
            skipListRepository.isSkipped(folderUriStr, it.uri.toString())
        }
        val tail = albumTail(playlist)
        currentQueue = effectiveTracks + tail.map { it.first }
        val startIndex = effectiveTracks.indexOfFirst { it.uri == current.uri }.coerceAtLeast(0)
        val startPositionMs = controller?.currentPosition?.coerceAtLeast(0) ?: 0L

        val mediaItems = effectiveTracks.map { mediaItemFor(it, folderUriStr) } +
            tail.map { (track, folder) -> mediaItemFor(track, folder) }
        controller?.apply {
            setMediaItems(mediaItems, startIndex, startPositionMs)
            prepare()
            play()
        }
        _uiState.value = _uiState.value.copy(
            queue = currentQueue,
            fullTrackList = playlist.tracks,
            currentIndex = startIndex,
            currentPlaylistFolderUri = folderUriStr
        )
    }

    /**
     * "Random Shuffle All Albums": loads a real random queue drawn from every album in
     * [shuffleAllPool] (skipped tracks excluded per their own folder's skip list).
     *
     * Until 7 Dec this mode loaded ONE track at a time and this ViewModel picked the next one.
     * Two faults in Kayl's car came from that: the music stopped at the end of a song whenever
     * the app's screen had been closed (no ViewModel left to pick the next track), and the car's
     * own Next/Previous buttons did nothing (the player had no next item to skip to). With a
     * full queue the player itself moves on, and any controller - the car, the lock screen,
     * a Bluetooth button - can skip and go back.
     *
     * [keepCurrent] keeps the track that is playing now at the front, without interrupting it.
     */
    private fun loadShuffleAllQueue(keepCurrent: Boolean) {
        val pool = shuffleAllSongs()
        if (pool.isEmpty()) return
        PlaybackLog.log("APP shuffle all: loading a random list (library ${pool.size} songs, keepCurrent=$keepCurrent)")

        val current = _uiState.value.currentTrack
        val c = controller
        val keep = keepCurrent && current != null && c != null && c.mediaItemCount > 0
        val picks = randomPicks(exclude = setOfNotNull(current?.uri), pool = pool).ifEmpty { pool }

        currentPlaylist = null
        if (keep) {
            // Leave the playing track where it is and swap everything around it for the random
            // list, so the music doesn't stop or restart.
            val index = c!!.currentMediaItemIndex
            if (index + 1 < c.mediaItemCount) c.removeMediaItems(index + 1, c.mediaItemCount)
            if (index > 0) c.removeMediaItems(0, index)
            c.addMediaItems(picks.map { (track, folder) -> mediaItemFor(track, folder) })
            currentQueue = listOf(current!!) + picks.map { it.first }
            _uiState.value = _uiState.value.copy(
                queue = currentQueue,
                fullTrackList = currentQueue,
                currentIndex = 0
            )
            return
        }

        currentQueue = picks.map { it.first }
        currentFolderUri = picks.first().second
        c?.apply {
            setMediaItems(picks.map { (track, folder) -> mediaItemFor(track, folder) }, 0, 0L)
            prepare()
            play()
        }
        _uiState.value = _uiState.value.copy(
            queue = currentQueue,
            fullTrackList = currentQueue,
            currentTrack = currentQueue.first(),
            currentIndex = 0,
            currentPlaylistFolderUri = currentFolderUri
        )
    }

    /** Every library song (with its folder) that isn't marked to be skipped. */
    private fun shuffleAllSongs(): List<Pair<Track, String>> = shuffleAllPool.flatMap { playableTracks(it) }

    private fun randomPicks(
        exclude: Set<Uri>,
        pool: List<Pair<Track, String>> = shuffleAllSongs()
    ): List<Pair<Track, String>> =
        pool.filterNot { it.first.uri in exclude }.shuffled().take(SHUFFLE_ALL_QUEUE_SIZE)

    private fun mediaItemFor(track: Track, folderUriStr: String): MediaItem =
        MediaItem.Builder()
            .setUri(track.uri)
            .setMediaId(folderUriStr)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.displayName)
                    .build()
            )
            .build()

    fun togglePlayPause() {
        controller?.let { c ->
            if (c.isPlaying) {
                c.pause()
            } else {
                // Once playback reaches STATE_ENDED (e.g. the queue played through to the
                // end), play() alone won't restart it - it only sets playWhenReady, and
                // there's nothing left queued up to play. Seek back to the start first.
                if (c.playbackState == Player.STATE_ENDED) c.seekTo(0, 0L)
                c.play()
            }
        }
    }

    // Shuffle-all is a real queue now (see loadShuffleAllQueue), so Next/Previous walk it the
    // same way the car's buttons do.
    fun skipNext() {
        controller?.seekToNextMediaItem()
    }

    fun skipPrevious() {
        controller?.seekToPreviousMediaItem()
    }

    fun seekTo(positionMs: Long) = controller?.seekTo(positionMs)

    /** Jumps straight to a specific track already in the playable queue. */
    fun playQueueIndex(index: Int) {
        controller?.apply {
            seekToDefaultPosition(index)
            play()
        }
    }

    /**
     * Called when tapping a track in the playlist that currently has a line through it
     * (marked to skip). Un-skips it and rebuilds the queue so it plays right away.
     */
    fun unskipAndPlay(trackUri: String) {
        val playlist = currentPlaylist ?: return
        val folderUriStr = playlist.folderUri.toString()
        skipListRepository.setSkipped(folderUriStr, trackUri, false)
        playPlaylist(playlist, forceRestart = false, startTrackUri = trackUri)
    }

    /**
     * Permanently deletes the currently playing file from device storage and removes it from
     * both the playable queue and the displayed track list. Playback continues with whichever
     * track now occupies the deleted track's position in the queue, or stops cleanly if the
     * deleted track was the last one remaining. Returns the deleted song's Uri so the library
     * can drop it too, or null if nothing was deleted.
     */
    fun deleteCurrentTrack(): Uri? {
        val trackToDelete = _uiState.value.currentTrack ?: return null
        val deletedIndex = currentQueue.indexOfFirst { it.uri == trackToDelete.uri }
        if (deletedIndex < 0) return null

        val context = getApplication<Application>()
        DocumentFile.fromSingleUri(context, trackToDelete.uri)?.delete()
        deletedUris += trackToDelete.uri

        currentQueue = currentQueue.filterNot { it.uri == trackToDelete.uri }
        currentPlaylist = currentPlaylist?.let { playlist ->
            playlist.copy(tracks = playlist.tracks.filterNot { it.uri == trackToDelete.uri })
        }

        controller?.removeMediaItem(deletedIndex)

        val updatedFullTrackList = currentPlaylist?.tracks ?: currentQueue

        if (deletedIndex < currentQueue.size) {
            val nextTrack = currentQueue[deletedIndex]
            controller?.apply {
                seekToDefaultPosition(deletedIndex)
                play()
            }
            _uiState.value = _uiState.value.copy(
                queue = currentQueue,
                fullTrackList = updatedFullTrackList,
                currentTrack = nextTrack,
                currentIndex = deletedIndex
            )
        } else {
            controller?.stop()
            _uiState.value = _uiState.value.copy(
                queue = currentQueue,
                fullTrackList = updatedFullTrackList,
                currentTrack = null,
                isPlaying = false,
                currentIndex = -1,
                positionMs = 0L,
                durationMs = 0L
            )
        }
        return trackToDelete.uri
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        controller?.volume = clamped
        _uiState.value = _uiState.value.copy(volume = clamped)
    }

    override fun onCleared() {
        PlaybackLog.log("APP screen closed (player screen gone; music carries on in the service)")
        saveProgress()
        controller?.release()
        controller = null
        super.onCleared()
    }
}
