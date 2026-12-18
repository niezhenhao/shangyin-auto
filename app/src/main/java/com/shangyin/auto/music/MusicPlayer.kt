package com.shangyin.auto.music

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.shangyin.auto.util.LogBus
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * v4.3.1：播放内核（进程内单例，Activity 销毁不影响播放）。
 *
 * 能力：播放/暂停、拖动进度、上一首/下一首、顺序/单曲循环/随机、音量、
 * 播放失败与切歌自动跳过、进度每秒回调。前台服务 [MusicPlayService] 与音乐页共用同一实例。
 *
 * 解析播放地址（网络）在单线程池执行，MediaPlayer 的创建与状态变更全部在主线程。
 */
object MusicPlayer {

    enum class Mode(val label: String) {
        SEQUENCE("顺序播放"),
        LOOP_ONE("单曲循环"),
        SHUFFLE("随机播放")
    }

    data class State(
        val song: Song? = null,
        val playing: Boolean = false,
        val preparing: Boolean = false,
        val positionMs: Int = 0,
        val durationMs: Int = 0,
        val mode: Mode = Mode.SEQUENCE,
        val queue: List<Song> = emptyList(),
        val index: Int = -1,
        val message: String? = null,
        val messageIsError: Boolean = false
    ) {
        val progressPercent: Int
            get() = if (durationMs <= 0) 0 else ((positionMs.toLong() * 100) / durationMs).toInt().coerceIn(0, 100)
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "music-resolve").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile
    var state: State = State()
        private set

    /** 由仓库注入的地址解析器（.js 音源需要走脚本） */
    @Volatile
    var resolver: ((Song) -> String?)? = null

    private var appContext: Context? = null
    private var player: MediaPlayer? = null
    private var volume: Float = 1f
    private var failureStreak = 0
    private var loadToken = 0

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val playingNow = runCatching { p.isPlaying }.getOrDefault(false)
            val pos = runCatching { p.currentPosition }.getOrDefault(0)
            val dur = runCatching { p.duration }.getOrDefault(0)
            if (pos >= 0) {
                state = state.copy(
                    positionMs = pos,
                    durationMs = if (dur > 0) dur else state.durationMs,
                    playing = playingNow
                )
                emit()
            }
            if (playingNow) main.postDelayed(this, 500)
        }
    }

    // ------------------------------------------------------------------ 生命周期

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext ?: context
    }

    fun addListener(listener: (State) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    private fun emit() {
        val snapshot = state
        listeners.forEach { l -> main.post { runCatching { l(snapshot) } } }
    }

    private fun update(block: (State) -> State) {
        state = block(state)
        emit()
    }

    // ------------------------------------------------------------------ 队列控制

    fun setQueue(songs: List<Song>, startIndex: Int = 0, autoPlay: Boolean = true) {
        if (songs.isEmpty()) return
        val idx = startIndex.coerceIn(0, songs.size - 1)
        failureStreak = 0
        update { it.copy(queue = songs, index = idx, message = null) }
        if (autoPlay) playAt(idx) else {
            update { it.copy(song = songs[idx], preparing = false, playing = false, positionMs = 0) }
        }
    }

    fun playSong(song: Song, queue: List<Song>? = null) {
        val list = queue?.takeIf { it.isNotEmpty() } ?: listOf(song)
        val idx = list.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        setQueue(list, idx, true)
    }

    fun toggle() {
        val p = player
        if (p == null) {
            val song = state.song ?: state.queue.getOrNull(state.index) ?: return
            playSong(song)
            return
        }
        runCatching {
            if (p.isPlaying) {
                p.pause()
                update { it.copy(playing = false) }
            } else {
                p.start()
                update { it.copy(playing = true) }
                startTicker()
            }
        }.onFailure {
            onFailure(state.song, "播放状态切换失败：${it.message}")
        }
    }

    fun play() {
        if (player == null) {
            val song = state.song ?: state.queue.getOrNull(state.index) ?: return
            playSong(song)
            return
        }
        runCatching {
            player?.start()
            update { it.copy(playing = true) }
            startTicker()
        }
    }

    fun pause() {
        runCatching {
            player?.takeIf { it.isPlaying }?.pause()
            update { it.copy(playing = false) }
        }
    }

    fun next(manual: Boolean = true) {
        val queue = state.queue
        if (queue.isEmpty()) return
        val idx = when (state.mode) {
            Mode.SHUFFLE -> if (queue.size == 1) 0 else {
                var n = state.index
                while (n == state.index) n = (Math.random() * queue.size).toInt().coerceIn(0, queue.size - 1)
                n
            }
            else -> (state.index + 1) % queue.size
        }
        playAt(idx)
    }

    fun prev() {
        val queue = state.queue
        if (queue.isEmpty()) return
        val idx = when (state.mode) {
            Mode.SHUFFLE -> if (queue.size == 1) 0 else {
                var n = state.index
                while (n == state.index) n = (Math.random() * queue.size).toInt().coerceIn(0, queue.size - 1)
                n
            }
            else -> if (state.index - 1 < 0) queue.size - 1 else state.index - 1
        }
        playAt(idx)
    }

    fun cycleMode(): Mode {
        val nextMode = when (state.mode) {
            Mode.SEQUENCE -> Mode.LOOP_ONE
            Mode.LOOP_ONE -> Mode.SHUFFLE
            Mode.SHUFFLE -> Mode.SEQUENCE
        }
        update { it.copy(mode = nextMode) }
        return nextMode
    }

    fun setMode(mode: Mode) {
        update { it.copy(mode = mode) }
    }

    fun seekTo(positionMs: Int) {
        val p = player ?: return
        val dur = state.durationMs
        val target = if (dur > 0) positionMs.coerceIn(0, dur) else positionMs.coerceAtLeast(0)
        runCatching { p.seekTo(target) }
        update { it.copy(positionMs = target) }
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        runCatching { player?.setVolume(volume, volume) }
    }

    fun currentVolume(): Float = volume

    fun stop() {
        loadToken++
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.reset()
                it.release()
            }
        }
        player = null
        update { it.copy(playing = false, preparing = false, positionMs = 0) }
    }

    fun release() {
        loadToken++
        main.removeCallbacks(ticker)
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
        state = State()
        emit()
    }

    // ------------------------------------------------------------------ 内部播放流程

    private fun playAt(index: Int) {
        val queue = state.queue
        val song = queue.getOrNull(index) ?: return
        val token = ++loadToken
        state = state.copy(
            song = song,
            index = index,
            preparing = true,
            playing = false,
            positionMs = 0,
            durationMs = song.durationMs.toInt().coerceAtLeast(0),
            message = null,
            messageIsError = false
        )
        emit()
        io.execute {
            val direct = song.playUrl?.takeIf { it.isNotBlank() }
            val url = direct ?: runCatching { resolver?.invoke(song) }.getOrNull()
            if (token != loadToken) return@execute
            if (url.isNullOrBlank()) {
                val reason = runCatching { (resolver?.let { MusicSourceErrors.last }) }.getOrNull()
                    ?: "该音源未能给出可播放地址"
                main.post { onFailure(song, "「${song.title}」无法播放：$reason", token) }
                return@execute
            }
            main.post {
                if (token != loadToken) return@post
                startUrl(url, song, token)
            }
        }
    }

    private fun startUrl(url: String, song: Song, token: Int) {
        releasePlayer()
        val ctx = appContext
        val mp = MediaPlayer()
        player = mp
        runCatching {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setVolume(volume, volume)
            mp.setOnPreparedListener { prepared ->
                if (token != loadToken) return@setOnPreparedListener
                runCatching { prepared.start() }
                failureStreak = 0
                state = state.copy(
                    song = song,
                    playing = true,
                    preparing = false,
                    positionMs = 0,
                    durationMs = runCatching { prepared.duration }.getOrDefault(0).coerceAtLeast(0),
                    message = "正在播放：${song.title}",
                    messageIsError = false
                )
                emit()
                startTicker()
            }
            mp.setOnCompletionListener { onCompleted(token) }
            mp.setOnErrorListener { _, what, extra ->
                onFailure(song, "播放失败（错误码 $what/$extra）", token)
                true
            }
            if (url.startsWith("content://") || url.startsWith("file://")) {
                if (ctx == null) throw IllegalStateException("上下文缺失")
                mp.setDataSource(ctx, Uri.parse(url))
            } else {
                mp.setDataSource(url)
            }
            mp.prepareAsync()
        }.onFailure {
            onFailure(song, "无法加载音频：${it.message}", token)
        }
    }

    private fun onCompleted(token: Int) {
        if (token != loadToken) return
        if (state.mode == Mode.LOOP_ONE) {
            val song = state.song
            if (song != null) {
                state = state.copy(positionMs = 0)
                playAt(state.index)
            }
        } else {
            next(false)
        }
    }

    private fun onFailure(song: Song?, reason: String, token: Int = loadToken) {
        if (token != loadToken) return
        failureStreak++
        releasePlayer()
        val queueSize = state.queue.size
        state = state.copy(
            preparing = false,
            playing = false,
            message = "${song?.title ?: "曲目"}：$reason",
            messageIsError = true
        )
        emit()
        LogBus.warn("播放失败：$reason")
        if (queueSize > 1 && failureStreak < queueSize) {
            main.postDelayed({
                state = state.copy(message = "已自动跳过，正在试下一首…")
                emit()
                next(false)
            }, 600)
        } else {
            failureStreak = 0
            state = state.copy(message = "$reason（已跳过全部曲目）", messageIsError = true)
            emit()
        }
    }

    private fun releasePlayer() {
        main.removeCallbacks(ticker)
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.reset()
                it.release()
            }
        }
        player = null
    }

    private fun startTicker() {
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 500)
    }

    /** 供 UI 做「拖动进度」时避免 ticker 抢值 */
    fun isSeeking(): Boolean = false

    fun elapsedLabel(): String = formatTime(state.positionMs)

    fun durationLabel(): String = formatTime(state.durationMs)

    fun formatTime(ms: Int): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val m = total / 60
        val s = total % 60
        return "%02d:%02d".format(m, s)
    }

    fun uptimeMillis(): Long = SystemClock.elapsedRealtime()
}

/** .js 音源解析失败原因的旁路记录（避免把异常穿透到播放器） */
object MusicSourceErrors {
    @Volatile
    var last: String? = null
}
