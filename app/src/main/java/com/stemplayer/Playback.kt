package com.stemplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat

/** Trạng thái phát nhạc dùng chung giữa giao diện và PlaybackService (nhạc vẫn phát khi thoát app). */
object Playback {
    val player = StemPlayer()
    @Volatile var track: TrackEntity? = null
    @Volatile var stems: List<String> = emptyList()
    @Volatile var title: String = ""
    /** Service đăng ký để biết khi trạng thái đổi ngoài ý muốn (hết bài, mất audio focus). */
    @Volatile var listener: (() -> Unit)? = null

    private var am: AudioManager? = null
    private var focusReq: AudioFocusRequest? = null
    private var resumeOnGain = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnGain = false; player.pause(); listener?.invoke() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (player.isPlaying) { resumeOnGain = true; player.pause(); listener?.invoke() }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnGain) { resumeOnGain = false; player.play(); listener?.invoke() }
            }
            else -> {}
        }
    }

    fun init(ctx: Context) {
        if (am == null) am = ctx.applicationContext.getSystemService(AudioManager::class.java)
        player.onEnded = { listener?.invoke() }
    }

    fun play() { requestFocus(); player.play() }
    fun pause() { player.pause() }
    fun seekMs(ms: Long) { player.seekToFrame(ms * StemPlayer.SR / 1000) }
    fun positionMs(): Long = player.framePos * 1000 / StemPlayer.SR
    fun durationMs(): Long = player.totalFrames * 1000 / StemPlayer.SR

    private fun requestFocus() {
        val m = am ?: return
        val req = focusReq ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setOnAudioFocusChangeListener(focusListener).build().also { focusReq = it }
        m.requestAudioFocus(req)
    }

    fun clear() {
        player.release()
        track = null; stems = emptyList(); title = ""
        focusReq?.let { am?.abandonAudioFocusRequest(it) }
    }
}

/** Thông báo điều khiển nhạc + MediaSession (màn hình khoá, tai nghe, Bluetooth). */
class PlaybackService : Service() {
    companion object {
        const val ACTION_SYNC = "com.stemplayer.SYNC"
        const val ACTION_PLAY = "com.stemplayer.PLAY"
        const val ACTION_PAUSE = "com.stemplayer.PAUSE"
        const val ACTION_STOP = "com.stemplayer.STOP"
        private const val CH = "playback"
        private const val NOTIF_ID = 1003
        @Volatile var running = false

        fun sync(ctx: Context) {
            val i = Intent(ctx, PlaybackService::class.java).setAction(ACTION_SYNC)
            if (Playback.player.isPlaying) ContextCompat.startForegroundService(ctx, i)
            else if (running) ctx.startService(i)
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, PlaybackService::class.java)) }
    }

    private lateinit var session: MediaSession
    private val handler = Handler(Looper.getMainLooper())
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) { Playback.pause(); refresh() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        Playback.init(this)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Phát nhạc", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "STEMStudio")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { Playback.play(); refresh() }
            override fun onPause() { Playback.pause(); refresh() }
            override fun onSeekTo(pos: Long) { Playback.seekMs(pos); refresh() }
            override fun onStop() { Playback.pause(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        })
        session.isActive = true
        Playback.listener = { handler.post { refresh() } }
        ContextCompat.registerReceiver(
            this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> Playback.play()
            ACTION_PAUSE -> Playback.pause()
            ACTION_STOP -> { Playback.pause(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        }
        enterForeground(buildNotification())   // bắt buộc sau startForegroundService
        refresh()
        return START_NOT_STICKY
    }

    private fun enterForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIF_ID, n)
    }

    private fun refresh() {
        if (Playback.track == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
        val playing = Playback.player.isPlaying
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, Playback.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "STEMStudio")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, Playback.durationMs()).build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    Playback.positionMs(), if (playing) Playback.player.tempo else 0f,
                ).build()
        )
        val n = buildNotification()
        if (playing) enterForeground(n)
        else {
            stopForeground(STOP_FOREGROUND_DETACH)   // khi tạm dừng cho phép vuốt bỏ thông báo
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
        }
    }

    private fun buildNotification(): Notification {
        val playing = Playback.player.isPlaying
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun act(res: Int, label: String, action: String): Notification.Action {
            val pi = PendingIntent.getService(
                this, action.hashCode(), Intent(this, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return Notification.Action.Builder(Icon.createWithResource(this, res), label, pi).build()
        }
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(Playback.title.ifBlank { "STEMStudio" })
            .setContentText(if (playing) "Đang phát" else "Đã tạm dừng")
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true).setOngoing(playing).setShowWhen(false)
            .addAction(
                if (playing) act(android.R.drawable.ic_media_pause, "Tạm dừng", ACTION_PAUSE)
                else act(android.R.drawable.ic_media_play, "Phát", ACTION_PLAY)
            )
            .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", ACTION_STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }

    override fun onDestroy() {
        running = false
        Playback.listener = null
        try { unregisterReceiver(noisy) } catch (e: Exception) { }
        session.release()
        super.onDestroy()
    }
}
