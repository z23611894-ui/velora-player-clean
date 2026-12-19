package com.velora.player.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.velora.player.MainActivity
import com.velora.player.audio.VeloraDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@OptIn(UnstableApi::class)
class VeloraPlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var mediaSession: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private var sleepEndAt = 0L
    private var sleepStartVolume = 1f
    private var savedVolume = 1f
    private var headsetTapCount = 0
    private var lastRestoringId: String? = null
    private var seekGeneration = 0L

    private val headsetTapAction = Runnable {
        when (headsetTapCount) {
            1 -> if (player.isPlaying) player.pause() else player.play()
            2 -> if (player.hasNextMediaItem()) player.seekToNextMediaItem()
            3 -> if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
        }
        headsetTapCount = 0
    }

    private val positionTicker = object : Runnable {
        override fun run() {
            if (::player.isInitialized && player.isPlaying) persistCurrentPosition()
            handler.postDelayed(this, POSITION_SAVE_INTERVAL_MS)
        }
    }

    private val sleepTicker = object : Runnable {
        override fun run() {
            if (sleepEndAt <= 0L || !::player.isInitialized) return
            val remaining = sleepEndAt - System.currentTimeMillis()
            if (remaining <= 0L) {
                persistCurrentPosition()
                player.pause()
                player.volume = sleepStartVolume
                sleepEndAt = 0L
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .remove(KEY_SLEEP_END).remove(KEY_SLEEP_START_VOLUME).apply()
                return
            }
            if (remaining <= FADE_DURATION_MS) {
                // Fade from the actual volume at timer start; this keeps a muted player muted.
                player.volume = (sleepStartVolume * remaining.toFloat() / FADE_DURATION_MS.toFloat())
                    .coerceIn(0f, sleepStartVolume)
            }
            handler.postDelayed(this, 200L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        savedVolume = prefs.getFloat(KEY_VOLUME, 1f).coerceIn(0f, 1f)
        player = ExoPlayer.Builder(this).build()
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        player.setWakeMode(C.WAKE_MODE_LOCAL)
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) persistCurrentPosition()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) seekGeneration++
                val oldId = oldPosition.mediaItem?.mediaId
                val newId = newPosition.mediaItem?.mediaId
                if (oldId != null && oldId != newId) {
                    persistPosition(oldId, oldPosition.positionMs)
                } else if (newId != null) {
                    persistPosition(newId, newPosition.positionMs)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                lastRestoringId = null
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                    mediaItem?.mediaId?.let { restoreSavedPosition(it) }
                }
            }
        })

        val openApp = Intent(this, MainActivity::class.java)
        val sessionActivity = PendingIntent.getActivity(
            this,
            10,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .setCallback(object : MediaSession.Callback {
                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    intent: Intent
                ): Boolean {
                    val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    val supported = event.keyCode in setOf(
                        KeyEvent.KEYCODE_HEADSETHOOK,
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE
                    )
                    if (!supported) return false
                    if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            headsetTapCount = (headsetTapCount + 1).coerceAtMost(3)
                            handler.removeCallbacks(headsetTapAction)
                            handler.postDelayed(headsetTapAction, 420L)
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            persistCurrentPosition()
                            if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            persistCurrentPosition()
                            if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); return true }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); return true }
                    }
                    return false
                }
            })
            .build()

        handler.post(positionTicker)
        sleepEndAt = prefs.getLong(KEY_SLEEP_END, 0L)
        sleepStartVolume = prefs.getFloat(KEY_SLEEP_START_VOLUME, savedVolume).coerceIn(0f, 1f)
        if (sleepEndAt > System.currentTimeMillis()) {
            player.volume = sleepStartVolume
            handler.post(sleepTicker)
        } else if (sleepEndAt != 0L) {
            prefs.edit().remove(KEY_SLEEP_END).remove(KEY_SLEEP_START_VOLUME).apply()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SET_SLEEP -> setSleepTimer(intent.getIntExtra(EXTRA_MINUTES, 0))
            ACTION_CANCEL_SLEEP -> cancelSleepTimer()
            ACTION_SET_VOLUME -> {
                savedVolume = intent.getFloatExtra(EXTRA_VOLUME, 1f).coerceIn(0f, 1f)
                player.volume = savedVolume
                if (sleepEndAt > 0L) sleepStartVolume = savedVolume
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putFloat(KEY_VOLUME, savedVolume)
                    .putFloat(KEY_SLEEP_START_VOLUME, sleepStartVolume)
                    .apply()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun setSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepTicker)
        if (minutes <= 0) return cancelSleepTimer()
        sleepStartVolume = player.volume.coerceIn(0f, 1f)
        savedVolume = sleepStartVolume
        sleepEndAt = System.currentTimeMillis() + minutes.coerceAtMost(24 * 60) * 60_000L
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putLong(KEY_SLEEP_END, sleepEndAt)
            .putFloat(KEY_SLEEP_START_VOLUME, sleepStartVolume)
            .apply()
        handler.post(sleepTicker)
    }

    private fun cancelSleepTimer() {
        handler.removeCallbacks(sleepTicker)
        sleepEndAt = 0L
        if (::player.isInitialized) player.volume = sleepStartVolume
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .remove(KEY_SLEEP_END).remove(KEY_SLEEP_START_VOLUME).apply()
    }

    private fun restoreSavedPosition(uri: String) {
        if (lastRestoringId == uri) return
        lastRestoringId = uri
        val seekAtRequest = seekGeneration
        serviceScope.launch {
            val track = runCatching {
                VeloraDatabase.get(this@VeloraPlaybackService).audioDao().byUri(uri)
            }.getOrNull()
            val position = track?.lastPositionMs?.coerceAtLeast(0L) ?: 0L
            withContext(Dispatchers.Main) {
                if (::player.isInitialized && player.currentMediaItem?.mediaId == uri &&
                    seekGeneration == seekAtRequest && position > 0L && player.currentPosition <= 250L
                ) {
                    val duration = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                    val safe = position.coerceAtMost((duration - 1L).coerceAtLeast(0L))
                    player.seekTo(safe)
                }
                if (player.currentMediaItem?.mediaId != uri) lastRestoringId = null
            }
        }
    }

    private fun persistCurrentPosition() {
        if (!::player.isInitialized) return
        val uri = player.currentMediaItem?.mediaId ?: return
        persistPosition(uri, player.currentPosition.coerceAtLeast(0L))
    }

    private fun persistPosition(uri: String, positionMs: Long) {
        serviceScope.launch {
            runCatching {
                writeMutex.withLock {
                    VeloraDatabase.get(this@VeloraPlaybackService)
                        .audioDao()
                        .updatePosition(uri, positionMs.coerceAtLeast(0L))
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistCurrentPositionBlocking()
        super.onTaskRemoved(rootIntent)
    }

    private fun persistCurrentPositionBlocking() {
        if (!::player.isInitialized) return
        val uri = player.currentMediaItem?.mediaId ?: return
        val position = player.currentPosition.coerceAtLeast(0L)
        runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                writeMutex.withLock {
                    VeloraDatabase.get(this@VeloraPlaybackService).audioDao().updatePosition(uri, position)
                }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        persistCurrentPositionBlocking()
        mediaSession?.run {
            player.release()
            release()
        } ?: run { if (::player.isInitialized) player.release() }
        mediaSession = null
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_SET_SLEEP = "com.velora.player.action.SET_SLEEP"
        const val ACTION_CANCEL_SLEEP = "com.velora.player.action.CANCEL_SLEEP"
        const val ACTION_SET_VOLUME = "com.velora.player.action.SET_VOLUME"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_VOLUME = "volume"
        const val PREFS = "velora_preferences"
        const val KEY_SLEEP_END = "sleep_end"
        const val KEY_SLEEP_START_VOLUME = "sleep_start_volume"
        const val KEY_VOLUME = "volume"
        private const val POSITION_SAVE_INTERVAL_MS = 1_000L
        private const val FADE_DURATION_MS = 5_000L
    }
}
