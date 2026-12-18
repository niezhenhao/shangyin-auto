package com.shangyin.auto.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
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

    override fun onCreate() {
        super.onCreate()
        MusicPlayer.attach(this)
        createChannel()
        MusicPlayer.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> MusicPlayer.toggle()
            ACTION_NEXT -> MusicPlayer.next()
            ACTION_PREV -> MusicPlayer.prev()
            ACTION_STOP -> {
                MusicPlayer.pause()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        pushForeground(MusicPlayer.state)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        MusicPlayer.removeListener(listener)
        super.onDestroy()
    }

    private fun render(state: MusicPlayer.State) {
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

    private fun buildNotification(state: MusicPlayer.State): Notification {
        val song = state.song
        val title = song?.title ?: "上音音乐"
        val artist = song?.let { if (it.artist.isBlank()) it.sourceName else "${it.artist} · ${it.sourceName}" }
            ?: "点击进入音乐页"

        val views = RemoteViews(packageName, R.layout.notification_music)
        views.setTextViewText(R.id.nTitle, title)
        views.setTextViewText(R.id.nArtist, artist)
        views.setTextViewText(R.id.nTime, "${MusicPlayer.formatTime(state.positionMs)} / ${MusicPlayer.formatTime(state.durationMs)}")
        views.setProgressBar(R.id.nProgress, 100, state.progressPercent, false)
        views.setImageViewResource(
            R.id.nPlay,
            if (state.playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        views.setOnClickPendingIntent(R.id.nPrev, serviceIntent(ACTION_PREV, 11))
        views.setOnClickPendingIntent(R.id.nPlay, serviceIntent(ACTION_TOGGLE, 12))
        views.setOnClickPendingIntent(R.id.nNext, serviceIntent(ACTION_NEXT, 13))
        views.setOnClickPendingIntent(R.id.nStop, serviceIntent(ACTION_STOP, 14))

        val openIntent = PendingIntent.getActivity(
            this, 21,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("open_music_tab", true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(openIntent)
            .setOngoing(state.playing || state.preparing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())

        runCatching {
            BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)?.let { builder.setLargeIcon(it) }
        }
        return builder.build()
    }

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
