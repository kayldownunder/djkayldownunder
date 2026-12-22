package com.k.hosken.djkayldownunder.playback

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.k.hosken.djkayldownunder.data.AudioNormalizationRepository

// TEMPORARY DEBUG LOGGING TAG - see the matching one in PlayerViewModel. Chasing a
// playback lockup (no audio, taps do nothing until the phone is rebooted) reported after
// moving files / updating metadata. Remove all of it once the cause is confirmed.
private const val TAG = "DJKaylPlaybackSvc"

// A Bluetooth device commonly sends an AVRCP pause command right before it drops its
// connection (going to sleep, powering off, out of range). If that pause happens within this
// window of the device actually disconnecting, treat it as caused by the disconnect - rather
// than a pause the user meant to stick - so playback can resume when the device comes back.
private const val BLUETOOTH_RESUME_WINDOW_MS = 5_000L

private fun isBluetoothOutput(device: AudioDeviceInfo): Boolean {
    if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
}

// Stop skipping after this many files in a row fail to play.
private const val MAX_ERROR_SKIPS = 20

// Library ids shown to Android Auto (see libraryCallback).
private const val ROOT_ID = "root"
private const val QUEUE_ID = "queue"
private const val QUEUE_ITEM_PREFIX = "queue:"

@UnstableApi
class MusicPlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null
    private val normalizationProcessor = AudioNormalizationProcessor()
    private lateinit var normalizationRepository: AudioNormalizationRepository
    private var normalizationListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var diagnostics: PlaybackDiagnostics? = null
    private var speakerNotice: SpeakerChangeNotice? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        normalizationRepository = AudioNormalizationRepository(this)
        normalizationProcessor.enabled = normalizationRepository.isEnabled()
        normalizationListener = normalizationRepository.registerChangeListener { enabled ->
            normalizationProcessor.enabled = enabled
            diagnostics?.log("Volume normalization toggled enabled=$enabled")
        }

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(normalizationProcessor))
                    .build()
            }
        }
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setHandleAudioBecomingNoisy(true)
            // Android 17 "audio hardening" (22 Oct 2026): a new AudioTrack started in the background
            // is muted unless the app holds audio focus ("AudioHardening background playback muted"
            // in logcat). Each track change makes a new AudioTrack, so with the screen off the next
            // song played silently while the player still said "playing". Handling focus fixes it.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .build()

        diagnostics = PlaybackDiagnostics(this, player).also {
            it.start()
            it.log("Volume normalization enabled=${normalizationProcessor.enabled}")
        }

        var consecutiveErrors = 0
        var lastPauseElapsedRealtime = 0L
        var resumeOnBluetoothReconnect = false
        // The songs the shuffle order was last made for: setting an order reports a queue change
        // itself, which must not make another one.
        var shuffledQueue: List<MediaItem>? = null
        fun shuffleWithinAlbums() {
            if (!player.shuffleModeEnabled || player.mediaItemCount == 0) {
                shuffledQueue = null
                return
            }
            val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
            if (queue == shuffledQueue) return
            shuffledQueue = queue
            val order = albumShuffleOrder(queue.map { it.mediaId }, player.currentMediaItemIndex)
            player.setShuffleOrder(DefaultShuffleOrder(order, System.nanoTime()))
        }
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.e(
                    TAG,
                    "Service-level onPlayerError code=${error.errorCode} (${error.errorCodeName}) " +
                        "currentMediaItem=${player.currentMediaItem?.mediaId} " +
                        "playbackState=${player.playbackState}",
                    error
                )
                // A file that won't load (moved, renamed, deleted) used to stop the music for good
                // while driving (7 Dec). Skip it and carry on, here in the service so it works with
                // the app's screen closed. Capped so a folder of bad files can't loop forever.
                if (player.hasNextMediaItem() && consecutiveErrors < MAX_ERROR_SKIPS) {
                    consecutiveErrors++
                    diagnostics?.log("Skipping a track that failed to play (${error.errorCodeName})")
                    player.seekToNextMediaItem()
                    player.prepare()
                    player.play()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) consecutiveErrors = 0
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) = shuffleWithinAlbums()

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = shuffleWithinAlbums()

            // The app has no repeat button, but Bluetooth head units (the Ford Ranger, 22 Oct 2026)
            // can set repeat-one through the media session. It then stuck on one song until the
            // phone was rebooted, even on other Bluetooth devices. Always turn it back off.
            override fun onRepeatModeChanged(repeatMode: Int) {
                if (repeatMode != Player.REPEAT_MODE_OFF) {
                    diagnostics?.log("Repeat mode $repeatMode requested by a controller - resetting to off")
                    player.repeatMode = Player.REPEAT_MODE_OFF
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) {
                    lastPauseElapsedRealtime = SystemClock.elapsedRealtime()
                }
            }
        })

        speakerNotice = SpeakerChangeNotice(this) { diagnostics?.log(it) }
        val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = manager
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                removedDevices.firstOrNull(::isBluetoothOutput)?.let {
                    speakerNotice?.onBluetoothOutputRemoved(it.productName.toString())
                }
                if (removedDevices.any(::isBluetoothOutput) &&
                    !player.isPlaying &&
                    player.mediaItemCount > 0 &&
                    SystemClock.elapsedRealtime() - lastPauseElapsedRealtime < BLUETOOTH_RESUME_WINDOW_MS
                ) {
                    Log.d(TAG, "Paused right as a Bluetooth output disconnected - will resume when it reconnects")
                    resumeOnBluetoothReconnect = true
                }
            }

            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                addedDevices.firstOrNull(::isBluetoothOutput)?.let {
                    // The phone may pause for a moment while it swaps devices, so a pause in the
                    // last few seconds still counts as playing.
                    val playing = player.playWhenReady ||
                        SystemClock.elapsedRealtime() - lastPauseElapsedRealtime < BLUETOOTH_RESUME_WINDOW_MS
                    speakerNotice?.onBluetoothOutputAdded(it.productName.toString(), playing)
                }
                if (resumeOnBluetoothReconnect && addedDevices.any(::isBluetoothOutput)) {
                    resumeOnBluetoothReconnect = false
                    Log.d(TAG, "Bluetooth output reconnected - resuming playback")
                    player.play()
                }
            }
        }
        manager.registerAudioDeviceCallback(deviceCallback, null)
        audioDeviceCallback = deviceCallback

        mediaSession = MediaLibrarySession.Builder(this, player, libraryCallback).build()
    }

    /**
     * Lets the car's own screen (Android Auto) and other controllers see and drive the player
     * (7 Dec: Kayl couldn't use his car's touch screen to skip or pause). Android Auto only lists
     * music apps that offer a browsable library, so this offers one folder: "Now playing", the
     * songs in the current queue. Tapping one jumps to it.
     */
    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            // Shows in playback_diagnostics.log whether the car ever reached the app.
            diagnostics?.log("Controller connected: ${controller.packageName}")
            return super.onConnect(session, controller)
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            diagnostics?.log("Controller disconnected: ${controller.packageName}")
        }

        // Every play/pause/skip from any controller (car screen, steering wheel, lock screen,
        // the app) - shows whether the car's touches ever reach the app.
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int
        ): Int {
            if (controller.packageName != packageName) {
                diagnostics?.log("Button from ${controller.packageName}: ${commandName(playerCommand)}")
            }
            return SessionResult.RESULT_SUCCESS
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folderItem(ROOT_ID, "DJ KaylDownUnder"), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = when (parentId) {
                ROOT_ID -> listOf(folderItem(QUEUE_ID, "Now playing"))
                QUEUE_ID -> queueItems()
                else -> emptyList()
            }
            val from = (page * pageSize).coerceAtMost(items.size)
            val to = (from + pageSize).coerceAtMost(items.size)
            return Futures.immediateFuture(LibraryResult.ofItemList(items.subList(from, to), params))
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // A song tapped on the car's screen: keep the queue, just jump to that song.
            val tapped = mediaItems.singleOrNull()?.mediaId?.removePrefix(QUEUE_ITEM_PREFIX)
                ?.takeIf { mediaItems.single().mediaId.startsWith(QUEUE_ITEM_PREFIX) }
                ?.toIntOrNull()
            val player = mediaSession.player
            if (tapped != null && tapped < player.mediaItemCount) {
                val current = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
                return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(current, tapped, 0L))
            }
            // The app's own screen sends real files - play them as they are.
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
            )
        }
    }

    private fun commandName(command: Int) = when (command) {
        Player.COMMAND_PLAY_PAUSE -> "play/pause"
        Player.COMMAND_STOP -> "stop"
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> "next"
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> "previous"
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> "seek"
        Player.COMMAND_SET_REPEAT_MODE -> "repeat"
        Player.COMMAND_SET_SHUFFLE_MODE -> "shuffle"
        Player.COMMAND_SET_MEDIA_ITEM -> "play a song"
        Player.COMMAND_PREPARE -> "prepare"
        else -> "command $command"
    }

    private fun folderItem(id: String, title: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    private fun queueItems(): List<MediaItem> {
        val player = mediaSession?.player ?: return emptyList()
        return (0 until player.mediaItemCount).map { index ->
            val item = player.getMediaItemAt(index)
            MediaItem.Builder()
                .setMediaId("$QUEUE_ITEM_PREFIX$index")
                .setMediaMetadata(
                    item.mediaMetadata.buildUpon()
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                        .build()
                )
                .build()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        Log.d(TAG, "onGetSession requested by ${controllerInfo.packageName}, returning session=${mediaSession != null}")
        return mediaSession
    }

    // Android 17 gives a foreground service "while-in-use" rights only if it was started while the
    // app was visible (or by a notification tap / media key). Media3 drops out of the foreground
    // when paused, so pressing play later from the lock screen or a Bluetooth button restarted the
    // service from the background without those rights and the audio was muted ("AudioHardening
    // background playback muted ... level: full", 22 Oct 2026). Staying in the foreground while
    // paused keeps the rights from when the user first started playing.
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired || session.player.mediaItemCount > 0)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        val shouldStop = player == null || !player.playWhenReady || player.mediaItemCount == 0
        Log.d(TAG, "onTaskRemoved playWhenReady=${player?.playWhenReady} mediaItemCount=${player?.mediaItemCount} shouldStop=$shouldStop")
        diagnostics?.log("onTaskRemoved (app swiped away) playWhenReady=${player?.playWhenReady} shouldStop=$shouldStop")
        if (shouldStop) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        diagnostics?.stop()
        diagnostics = null
        normalizationListener?.let { normalizationRepository.unregisterChangeListener(it) }
        audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
