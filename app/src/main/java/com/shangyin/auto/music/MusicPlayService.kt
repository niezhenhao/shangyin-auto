package com.shangyin.auto.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.shangyin.auto.MainActivity
import com.shangyin.auto.R

/**
 * v4.3.1：音乐前台服务。
 *
 * 作用：让播放离开 Activity 也能持续（防止后台被回收），并在通知栏提供 上一首 / 播放暂停 / 下一首 控制。
 * 播放内核仍是 [MusicPlayer] 单例；本服务只做后台保活 + 通知展示，按下按钮后回调内核。
 */
class MusicPlayService : Service() {

    companion object {
        const val CHANNEL_ID = "shangyin_music_v431"
        const val NOTIFY_ID = 43101
        const val ACTION_TOGGLE = "com.shangyin.auto.music.action.TOGGLE"
        const val ACTION_NEXT = "com.shangyin.auto.music.action.NEXT"
        const val ACTION_PREV = "com.shangyin.auto.music.action.PREV"
        const val ACTION_STOP = "com.shangyin.auto.music.action.STOP"
        const val ACTION_OPEN = "com.shangyin.auto.music.action.OPEN"
        const val ACTION_SEEK = "com.shangyin.auto.music.action.SEEK"
        const val EXTRA_SEEK_POSITION = "extra_seek_position"

        /** 启动（或唤醒）前台服务；调用方应已在 Activity 前台 */
        fun start(context: Context, action: String? = null) {
            runCatching {
                val intent = Intent(context, MusicPlayService::class.java)
                if (action != null) intent.action = action
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, MusicPlayService::class.java)) }
        }
    }

    private val listener: (MusicPlayer.State) -> Unit = { state -> render(state) }

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        MusicPlayer.attach(this)
        createChannel()
        setupSession()
        MusicPlayer.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> MusicPlayer.toggle()
            ACTION_NEXT -> MusicPlayer.next()
            ACTION_PREV -> MusicPlayer.prev()
            ACTION_SEEK -> {
                val position = intent?.getIntExtra(EXTRA_SEEK_POSITION, -1) ?: -1
                if (position >= 0) MusicPlayer.seekTo(position)
            }
            ACTION_STOP -> {
                MusicPlayer.pause()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        updateSession(MusicPlayer.state)
        pushForeground(MusicPlayer.state)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        MusicPlayer.removeListener(listener)
        runCatching {
            session?.isActive = false
            session?.release()
        }
        session = null
        super.onDestroy()
    }

    /** 建立系统媒体会话：锁屏/蓝牙/耳机线控与通知 MediaStyle 共用同一入口 */
    private fun setupSession() {
        if (session != null) return
        val s = MediaSession(this, "ShangYinMusic")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                MusicPlayer.play()
            }

            override fun onPause() {
                MusicPlayer.pause()
            }

            override fun onSkipToNext() {
                MusicPlayer.next()
            }

            override fun onSkipToPrevious() {
                MusicPlayer.prev()
            }

            override fun onStop() {
                MusicPlayer.pause()
                stopSelf()
            }

            override fun onSeekTo(pos: Long) {
                if (pos >= 0) MusicPlayer.seekTo(pos.toInt())
            }
        })
        s.setSessionActivity(openMusicIntent())
        s.isActive = true
        session = s
        updateSession(MusicPlayer.state)
    }

    /** 把播放器状态同步给系统（进度、播放态、元数据） */
    private fun updateSession(state: MusicPlayer.State) {
        val s = session ?: return
        val song = state.song
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO
        val playbackState = when {
            state.preparing -> PlaybackState.STATE_BUFFERING
            state.playing -> PlaybackState.STATE_PLAYING
            song != null -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_NONE
        }
        val builder = PlaybackState.Builder()
            .setActions(actions)
            .setState(playbackState, state.positionMs.toLong(), if (state.playing) 1f else 0f)
        if (state.durationMs > 0) builder.setBufferedPosition(state.durationMs.toLong())
        s.setPlaybackState(builder.build())

        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song?.title ?: "上音音乐")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, song?.artist ?: "")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, song?.album ?: "")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs.toLong())
        val cover = coverUrlOf(song)
        if (cover != null) metadata.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, cover)
        localCoverBitmap(song)?.let {
            metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            metadata.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
        }
        s.setMetadata(metadata.build())
    }

    private fun render(state: MusicPlayer.State) {
        updateSession(state)
        if (state.song == null) return
        pushForeground(state)
    }

    private fun pushForeground(state: MusicPlayer.State) {
        val notification = buildNotification(state)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFY_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFY_ID, notification)
            }
        }.onFailure {
            runCatching { startForeground(NOTIFY_ID, notification) }
        }
    }

    private fun coverUrlOf(song: Song?): String? =
        song?.extra?.get("pic")?.takeIf { it.isNotBlank() }
            ?: song?.extra?.get("img")?.takeIf { it.isNotBlank() }

    /** 仅本地文件封面可直接解码为大图；在线封面以 URI 形式交给系统 */
    private fun localCoverBitmap(song: Song?): Bitmap? {
        val raw = coverUrlOf(song) ?: return null
        val path = when {
            raw.startsWith("file://") -> raw.removePrefix("file://")
            raw.startsWith("/") -> raw
            else -> return null
        }
        return runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
    }

    private fun openMusicIntent(): PendingIntent = PendingIntent.getActivity(
        this, 21,
        Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("open_music_tab", true)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(state: MusicPlayer.State): Notification {
        val song = state.song
        val title = song?.title ?: "上音音乐"
        val artist = song?.let { if (it.artist.isBlank()) it.sourceName else "${it.artist} · ${it.sourceName}" }
            ?: "点击进入音乐页"

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(openMusicIntent())
            .setOngoing(state.playing || state.preparing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(actionOf(R.drawable.ic_skip_prev, "上一首", ACTION_PREV, 11))
            .addAction(
                actionOf(
                    if (state.playing) R.drawable.ic_pause else R.drawable.ic_play,
                    if (state.playing) "暂停" else "播放",
                    ACTION_TOGGLE, 12
                )
            )
            .addAction(actionOf(R.drawable.ic_skip_next, "下一首", ACTION_NEXT, 13))
            .addAction(actionOf(R.drawable.ic_close, "停止", ACTION_STOP, 14))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        if (state.durationMs > 0) {
            val progress = (state.positionMs.toLong() * 1000 / state.durationMs).toInt().coerceIn(0, 1000)
            builder.setProgress(1000, progress, false)
        }

        localCoverBitmap(song)?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun actionOf(icon: Int, title: String, action: String, requestCode: Int): Notification.Action =
        Notification.Action.Builder(icon, title, serviceIntent(action, requestCode)).build()

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, MusicPlayService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "音乐播放", NotificationManager.IMPORTANCE_LOW).apply {
            description = "音乐页播放控制常驻通知"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }
}
