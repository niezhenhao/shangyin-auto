package com.shangyin.auto.music

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import com.shangyin.auto.util.LogBus

/**
 * v4.3.0 音乐模块：轻量播放器封装（MediaPlayer）。
 *
 * 与既有四平台自动化完全隔离：不注册 Service、不持有悬浮窗、不触碰 Runner，
 * 仅作为「音乐」Tab 的本地播放能力，任何异常都会吞掉并回调失败原因。
 */
class MusicPlayback(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    @Volatile
    var current: Song? = null
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    /** (歌曲, 是否正在播放, 错误信息) */
    var onChange: ((Song?, Boolean, String?) -> Unit)? = null

    fun play(song: Song, url: String): Boolean {
        release()
        return try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(url)
            mp.setOnPreparedListener {
                runCatching { it.start() }
                isPlaying = true
                notify(song, true, null)
            }
            mp.setOnCompletionListener {
                isPlaying = false
                notify(song, false, null)
            }
            mp.setOnErrorListener { _, what, extra ->
                isPlaying = false
                LogBus.warn("音乐播放出错：what=$what extra=$extra")
                notify(song, false, "播放失败（$what/$extra）")
                true
            }
            mp.prepareAsync()
            player = mp
            current = song
            true
        } catch (t: Throwable) {
            LogBus.warn("音乐播放失败：${t.message}")
            isPlaying = false
            notify(song, false, t.message ?: "播放失败")
            false
        }
    }

    fun toggle(): Boolean {
        val mp = player ?: return false
        return try {
            if (mp.isPlaying) {
                mp.pause()
                isPlaying = false
                notify(current, false, null)
            } else {
                mp.start()
                isPlaying = true
                notify(current, true, null)
            }
            true
        } catch (t: Throwable) {
            LogBus.warn("音乐暂停/继续失败：${t.message}")
            false
        }
    }

    fun stop() {
        runCatching {
            player?.let { if (it.isPlaying) it.pause() }
        }
        isPlaying = false
        notify(current, false, null)
    }

    fun release() {
        runCatching {
            player?.let {
                it.setOnPreparedListener(null)
                it.setOnCompletionListener(null)
                it.setOnErrorListener(null)
                it.reset()
                it.release()
            }
        }
        player = null
        isPlaying = false
    }

    private fun notify(song: Song?, playing: Boolean, error: String?) {
        val cb = onChange ?: return
        main.post { runCatching { cb(song, playing, error) } }
    }
}
