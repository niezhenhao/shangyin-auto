package com.shangyin.auto.music

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Build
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

    enum class Mode(val key: String) {
        SEQUENCE("mode_sequence"),
        LOOP_ONE("mode_loop_one"),
        SHUFFLE("mode_shuffle");

        /** 本地化标签：由 I18n 词条实时取词，严禁再写死中文 */
        val label: String get() = I18n.t(key)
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
            if (playingNow) {
                checkSleepTimer()
                main.postDelayed(this, 500)
            }
        }
    }

    // ------------------------------------------------------------------ 生命周期

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext ?: context
        // v4.3.3 第③段：恢复音质偏好与定时状态（应用重启后倒计时仍在）
        restorePreferences()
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

    /**
     * v4.3.3 第③段第二批：按当前音质偏好重新解析并播放当前曲。
     * 清掉解析缓存后重跑解析链（换音质后地址会变），并尽量回到原播放位置。
     */
    fun reloadCurrent() {
        val song = state.song ?: return
        resumePosMs = if (state.positionMs > 0) state.positionMs else 0
        failureStreak = 0
        runCatching { SongResolver.clearCache() }
        val queue = state.queue
        if (queue.isNotEmpty() && state.index in queue.indices) {
            playAt(state.index)
        } else {
            playSong(song)
        }
    }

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

    /** 倍速（0.5x - 3.0x），切歌或重新准备后自动重新应用；赋值即生效 */
    @Volatile
    var speed: Float = 1f
        set(value) {
            field = value.coerceIn(0.5f, 3.0f)
            applySpeed(player)
        }

    /** 定时关闭时间点（uptimeMillis），<=0 表示未启用 */
    @Volatile
    private var sleepAtUptime: Long = 0L

    /** v4.3.3 第③段：定时关闭的挂钟时间点（epochMillis），用于应用重启后按真实时间恢复倒计时 */
    @Volatile
    private var sleepAtWall: Long = 0L

    /** v4.3.3 第③段：「播完当前曲目再停」模式，本曲结束即暂停，不排下一首 */
    @Volatile
    private var sleepAfterTrack: Boolean = false

    /** v4.3.3 第③段：本次定时设定的分钟数（0 表示播完本曲模式 / 未启用） */
    @Volatile
    private var sleepTotalMinutes: Int = 0

    /** v4.3.3 第③段第二批：解析出「需要按音质重新解析」前的位置（毫秒），由 startUrl 消费一次 */
    private var resumePosMs: Int = 0

    /**
     * v4.3.5：设置页「自动播放」重新打开应用续播——把上次进度预置给下一次解析，
     * 解析成功后自动 seek 回原位置（与换音质的 reloadCurrent 共用同一恢复通道）。
     */
    fun setPendingResume(positionMs: Int) {
        resumePosMs = positionMs.coerceAtLeast(0)
    }

    /** v4.3.3 第③段：定时状态是否已从本地存储恢复，避免重复恢复 */
    private var sleepRestored = false

    /** EQ 挂接点：播放器准备完成时把 audioSessionId 交给均衡器 */
    @Volatile
    var onAudioSession: ((Int) -> Unit)? = null

    /** EQ 解挂点：播放器（及音频会话）释放时通知，避免均衡器挂在已销毁的会话上 */
    @Volatile
    var onPlayerRelease: (() -> Unit)? = null

    /** 当前播放器音频会话号（未播放 / 已释放为 -1），供均衡器与调试读取 */
    @Volatile
    var audioSessionId: Int = -1
        private set

    private fun applySpeed(mp: MediaPlayer?) {
        val p = mp ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val want = speed
        val applied = runCatching {
            val params = p.playbackParams
            params.speed = want
            p.playbackParams = params
        }.isSuccess
        if (!applied && want > 2.0f) {
            // 系统 MediaPlayer 的倍速通常只支持到 2.0x：超出被拒时回落到 2.0x，不中断播放
            runCatching {
                val params = p.playbackParams
                params.speed = 2.0f
                p.playbackParams = params
            }
            update {
                it.copy(
                    message = "本机播放器最高支持 2.0x，已按 2.0x 播放",
                    messageIsError = false
                )
            }
        }
    }

    /** 设置定时关闭（分钟），<=0 表示取消；状态写入本地存储，重启后仍生效 */
    fun setSleepTimer(minutes: Int) {
        sleepAfterTrack = false
        if (minutes <= 0) {
            sleepAtUptime = 0L
            sleepAtWall = 0L
            sleepTotalMinutes = 0
        } else {
            sleepAtUptime = SystemClock.uptimeMillis() + minutes * 60_000L
            sleepAtWall = System.currentTimeMillis() + minutes * 60_000L
            sleepTotalMinutes = minutes
        }
        persistSleepTimer()
        update {
            it.copy(
                message = if (minutes <= 0) "定时关闭已取消" else "已设置 $minutes 分钟后停止播放",
                messageIsError = false
            )
        }
        startTicker()
    }

    /** v4.3.3 第③段：设定「播完当前曲目后停止」（本曲结束触发暂停，不停服务、不排下一首） */
    fun setSleepAfterTrack(enabled: Boolean = true) {
        sleepAfterTrack = enabled
        if (enabled) {
            sleepAtUptime = 0L
            sleepAtWall = 0L
            sleepTotalMinutes = 0
        }
        persistSleepTimer()
        update {
            it.copy(
                message = if (enabled) "已设置：播完当前曲目后停止" else "定时关闭已取消",
                messageIsError = false
            )
        }
        startTicker()
    }

    /** v4.3.3 第③段：取消定时（倒计时与「播完本曲」一并清除，并同步清掉本地存储） */
    fun cancelSleepTimer() {
        sleepAtUptime = 0L
        sleepAtWall = 0L
        sleepAfterTrack = false
        sleepTotalMinutes = 0
        persistSleepTimer()
        update { it.copy(message = "定时关闭已取消", messageIsError = false) }
    }

    /** 定时是否生效（倒计时中或已设置播完本曲停止） */
    fun sleepActive(): Boolean = sleepAtUptime > 0L || sleepAfterTrack

    /** 是否为「播完当前曲目停止」模式 */
    fun sleepStopAfterTrack(): Boolean = sleepAfterTrack

    /** 本次定时设定的总分钟数（0 表示播完本曲 / 未启用） */
    fun sleepTotal(): Int = if (sleepAfterTrack) 0 else sleepTotalMinutes

    /** 剩余秒数（无倒计时返回 0） */
    fun sleepRemainSeconds(): Int {
        val at = sleepAtUptime
        if (at <= 0L) return 0
        val left = at - SystemClock.uptimeMillis()
        return if (left <= 0L) 0 else (left / 1000L).toInt()
    }

    fun sleepRemainMinutes(): Int {
        val sec = sleepRemainSeconds()
        return if (sec <= 0) 0 else (sec + 59) / 60
    }

    /** 定时状态一句话文案：倒计时显示 mm:ss，播完本曲模式显示固定文案（中英随语言切换） */
    fun sleepCountdownLabel(): String {
        val en = I18n.isEnglish()
        return when {
            sleepAfterTrack -> if (en) "stop after this song" else "播完本曲后停止"
            sleepAtUptime > 0L -> {
                val sec = sleepRemainSeconds()
                val body = String.format("%02d:%02d", sec / 60, sec % 60)
                if (en) "$body left" else "剩余 $body"
            }
            else -> if (en) "off" else "未启用"
        }
    }

    /** 定时状态写入本地存储（分钟数 + 挂钟截止时间 + 播完本曲标记） */
    private fun persistSleepTimer() {
        MusicStore.sleepAfterTrack = sleepAfterTrack
        MusicStore.sleepTotalMinutes = sleepTotalMinutes
        MusicStore.sleepAtWall = if (sleepAfterTrack) 0L else sleepAtWall
    }

    /** 恢复音质偏好与定时状态：挂钟截止时间已过期则直接清除 */
    private fun restorePreferences() {
        if (sleepRestored) return
        sleepRestored = true
        SongResolver.preferredQuality = MusicStore.quality
        val wall = MusicStore.sleepAtWall
        val afterTrack = MusicStore.sleepAfterTrack
        val minutes = MusicStore.sleepTotalMinutes
        if (afterTrack) {
            sleepAfterTrack = true
            sleepAtUptime = 0L
            sleepAtWall = 0L
            sleepTotalMinutes = 0
            return
        }
        if (wall <= 0L) return
        val left = wall - System.currentTimeMillis()
        if (left <= 0L) {
            // 应用未运行期间定时已到点：直接清掉，避免恢复出一个负数倒计时
            MusicStore.sleepAtWall = 0L
            MusicStore.sleepTotalMinutes = 0
            return
        }
        sleepAtWall = wall
        sleepAtUptime = SystemClock.uptimeMillis() + left
        sleepTotalMinutes = minutes
    }

    private fun checkSleepTimer() {
        val at = sleepAtUptime
        if (at > 0L && SystemClock.uptimeMillis() >= at) {
            sleepAtUptime = 0L
            sleepAtWall = 0L
            sleepAfterTrack = false
            sleepTotalMinutes = 0
            persistSleepTimer()
            pause()
            update { it.copy(message = "定时关闭：已暂停播放", messageIsError = false) }
        }
    }

    /** 解析歌曲自带请求头（bilibili 等需要 Referer），存于 extra["headers"]，形如 "Referer: xxx\nUser-Agent: yyy" */
    private fun headersOf(song: Song): Map<String, String> {
        val raw = song.extra["headers"] ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        raw.split('\n').forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                val k = line.substring(0, idx).trim()
                val v = line.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        }
        return map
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
                // EQ 挂接：取得本次播放的 audioSessionId（切歌 / 重新解析都会重新取得并重挂）
                audioSessionId = runCatching { prepared.audioSessionId }.getOrDefault(-1)
                runCatching { onAudioSession?.invoke(audioSessionId) }
                applySpeed(prepared)
                // v4.3.3 第③段第二批：换音质重新解析后回到原播放位置
                val restoreTo = resumePosMs
                resumePosMs = 0
                if (restoreTo > 0) runCatching { prepared.seekTo(restoreTo) }
                runCatching { prepared.start() }
                runCatching { MusicStore.addHistory(song) }
                failureStreak = 0
                state = state.copy(
                    song = song,
                    playing = true,
                    preparing = false,
                    positionMs = if (restoreTo > 0) restoreTo else 0,
                    durationMs = runCatching { prepared.duration }.getOrDefault(0).coerceAtLeast(0),
                    message = "正在播放：${song.title}",
                    messageIsError = false
                )
                emit()
                startTicker()
            }
            mp.setOnCompletionListener { onCompleted(token) }
            mp.setOnErrorListener { _, what, extra ->
                onFailure(song, I18n.t("player_error_code", what, extra), token)
                true
            }
            if (url.startsWith("content://") || url.startsWith("file://")) {
                if (ctx == null) throw IllegalStateException("上下文缺失")
                mp.setDataSource(ctx, Uri.parse(url))
            } else {
                val hdrs = headersOf(song)
                if (hdrs.isEmpty()) {
                    mp.setDataSource(url)
                } else {
                    // bilibili 等直链必须带 Referer，否则 403；
                    // MediaPlayer 只有 setDataSource(Context, Uri, Map) 支持请求头
                    if (ctx == null) throw IllegalStateException("上下文缺失")
                    mp.setDataSource(ctx, Uri.parse(url), hdrs)
                }
            }
            mp.prepareAsync()
        }.onFailure {
            onFailure(song, "无法加载音频：${it.message}", token)
        }
    }

    private fun onCompleted(token: Int) {
        if (token != loadToken) return
        // v4.3.3 第③段：播完当前曲目停止 —— 本曲结束时暂停，不排下一首、不释放服务
        if (sleepAfterTrack) {
            sleepAfterTrack = false
            sleepAtUptime = 0L
            sleepAtWall = 0L
            sleepTotalMinutes = 0
            persistSleepTimer()
            runCatching { player?.takeIf { it.isPlaying }?.pause() }
            update {
                it.copy(
                    playing = false,
                    preparing = false,
                    positionMs = if (it.durationMs > 0) it.durationMs else it.positionMs,
                    message = "播完当前曲目：已暂停播放",
                    messageIsError = false
                )
            }
            return
        }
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
            state = state.copy(message = I18n.t("player_all_skipped", reason), messageIsError = true)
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
        audioSessionId = -1
        // 会话已销毁，通知均衡器解挂（下次准备完成会重新挂接并保持已选预设）
        runCatching { onPlayerRelease?.invoke() }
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
