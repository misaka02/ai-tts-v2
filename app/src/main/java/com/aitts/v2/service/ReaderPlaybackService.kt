package com.aitts.v2.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.aitts.v2.AiTtsApplication
import com.aitts.v2.di.AppContainer
import com.aitts.v2.reader.ReaderTtsState
import com.aitts.v2.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Media-grade foreground service owning MediaSession, AudioFocus, noisy headphone
 * pause handling, partial WakeLock, and lockscreen playback notification for built-in audiobooks.
 */
class ReaderPlaybackService : Service() {

    private lateinit var container: AppContainer
    private lateinit var audioManager: AudioManager
    private lateinit var mediaSession: MediaSession
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var noisyRegistered = false
    private var stateJob: Job? = null
    private var foregroundStarted = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> container.readerTts.pause(fromAudioFocus = true)
            AudioManager.AUDIOFOCUS_GAIN -> container.readerTts.resumeIfPausedByFocus()
            AudioManager.AUDIOFOCUS_LOSS -> container.readerTts.pause(fromAudioFocus = false)
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                container.readerTts.pause(fromAudioFocus = false)
            }
        }
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() = container.readerTts.resume()
        override fun onPause() = container.readerTts.pause(fromAudioFocus = false)
        override fun onStop() = container.readerTts.stop()
        override fun onSkipToNext() = container.readerTts.skipRelative(1)
        override fun onSkipToPrevious() = container.readerTts.skipRelative(-1)
    }

    override fun onCreate() {
        super.onCreate()
        container = (application as AiTtsApplication).container
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AiTtsV2:AudiobookPlayback").apply {
            setReferenceCounted(false)
        }
        PlaybackNotificationController.ensureChannel(this)
        mediaSession = MediaSession(this, "AiTtsReaderSession").apply {
            setCallback(sessionCallback)
            isActive = true
        }
        stateJob = serviceScope.launch {
            container.readerTts.stateFlow.collect { state -> syncPlaybackState(state) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREV -> container.readerTts.skipRelative(-1)
            ACTION_PLAY_PAUSE -> container.readerTts.togglePauseResume()
            ACTION_NEXT -> container.readerTts.skipRelative(1)
            ACTION_STOP -> {
                container.readerTts.stop()
                if (!container.readerTts.stateFlow.value.isSessionActive) stopSelf()
            }
            else -> syncPlaybackState(container.readerTts.stateFlow.value, forceForeground = true)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stateJob?.cancel()
        serviceScope.cancel()
        unregisterNoisyReceiver()
        releaseWakeLock()
        abandonAudioFocus()
        runCatching {
            mediaSession.isActive = false
            mediaSession.release()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncPlaybackState(state: ReaderTtsState, forceForeground: Boolean = false) {
        if (!state.isSessionActive && !forceForeground) {
            unregisterNoisyReceiver()
            releaseWakeLock()
            abandonAudioFocus()
            mediaSession.setPlaybackState(
                PlaybackState.Builder().setState(PlaybackState.STATE_STOPPED, 0L, 1f).build()
            )
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelf()
            return
        }

        val activeAudio = state.isSessionActive && !state.isPaused
        if (activeAudio) {
            requestAudioFocus()
            acquireWakeLock()
            registerNoisyReceiver()
        } else {
            unregisterNoisyReceiver()
            releaseWakeLock()
            if (state.isPaused && !state.pausedByAudioFocus) abandonAudioFocus()
        }

        updateMediaSession(state)
        val notification = buildMediaNotification(state)
        if (!foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(READER_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(READER_NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } else {
            runCatching {
                val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                mgr.notify(READER_NOTIFICATION_ID, notification)
            }
        }
    }

    private fun updateMediaSession(state: ReaderTtsState) {
        val pbState = when {
            state.isPaused -> PlaybackState.STATE_PAUSED
            state.isSynthesizing && !state.isPlaying -> PlaybackState.STATE_BUFFERING
            state.isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_NONE
        }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS

        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, 0L, if (state.isPaused) 0f else 1f)
                .build()
        )
        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, state.chapterTitle.ifBlank { state.bookTitle.ifBlank { "AI 听书" } })
                .putString(MediaMetadata.METADATA_KEY_ARTIST, state.bookTitle.ifBlank { "AI-TTS" })
                .putString(MediaMetadata.METADATA_KEY_ALBUM, state.providerName.ifBlank { "AI 语音引擎" })
                .build()
        )
    }

    private fun buildMediaNotification(state: ReaderTtsState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val prevPi = serviceActionPendingIntent(11, ACTION_PREV)
        val playPausePi = serviceActionPendingIntent(12, ACTION_PLAY_PAUSE)
        val nextPi = serviceActionPendingIntent(13, ACTION_NEXT)
        val stopPi = serviceActionPendingIntent(14, ACTION_STOP)

        val playPauseIcon = if (state.isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val playPauseLabel = if (state.isPaused) "继续" else "暂停"
        val title = state.bookTitle.ifBlank { "AI 听书" }
        val subtitle = state.chapterTitle.ifBlank { "第 ${state.chapterIndex + 1} 章" }
        val content = state.activeSentenceText.ifBlank { subtitle }

        return Notification.Builder(this, PlaybackNotificationController.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("$title · $subtitle")
            .setContentText(content)
            .setContentIntent(openIntent)
            .setOngoing(state.isSessionActive && !state.isPaused)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "上一句", prevPi).build())
            .addAction(Notification.Action.Builder(playPauseIcon, playPauseLabel, playPausePi).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "下一句", nextPi).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun serviceActionPendingIntent(reqCode: Int, action: String): PendingIntent =
        PendingIntent.getService(
            this,
            reqCode,
            Intent(this, ReaderPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun requestAudioFocus() {
        if (focusRequest != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        val granted = audioManager.requestAudioFocus(req)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || granted == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            focusRequest = req
        } else {
            container.readerTts.pause(fromAudioFocus = true)
        }
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    private fun acquireWakeLock() {
        runCatching {
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (wl.isHeld) wl.release()
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyRegistered) return
        noisyRegistered = false
        runCatching { unregisterReceiver(noisyReceiver) }
    }

    companion object {
        const val READER_NOTIFICATION_ID = 1002
        const val ACTION_PREV = "com.aitts.v2.READER_PREV"
        const val ACTION_PLAY_PAUSE = "com.aitts.v2.READER_PLAY_PAUSE"
        const val ACTION_NEXT = "com.aitts.v2.READER_NEXT"
        const val ACTION_STOP = "com.aitts.v2.READER_STOP"
        private const val WAKE_LOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, ReaderPlaybackService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ReaderPlaybackService::class.java)) }
        }
    }
}
