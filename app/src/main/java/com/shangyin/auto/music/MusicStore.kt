package com.shangyin.auto.music

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * v4.3.3：自建歌单模型。
 *
 * 只保存歌曲快照，与收藏 / 历史完全一致（复用 MusicStore 的 Song JSON 方案），
 * 不依赖在线歌单元数据；[cover] 为空时由 UI 回退取首曲封面。
 */
data class Playlist(
    val id: String,
    val title: String,
    val cover: String = "",
    val songs: List<Song> = emptyList(),
    /** 创建时间（毫秒） */
    val createdAt: Long = 0L,
    /** 最近更新时间（毫秒） */
    val updatedAt: Long = 0L
) {
    /** 歌单内歌曲数 */
    val count: Int
        get() = songs.size
}

/**
 * v4.3.3 第③段第三批：系统 DownloadManager 下载任务镜像。
 *
 * DownloadManager 自身不对外暴露「用户想下的是哪首歌」，重启后也无法按歌曲回查，
 * 因此本地额外保存 enqueue 返回的 [id]、目标文件名、标题与直链：
 * 完成后回填 [path]（公共 Music/上音 下的绝对路径），失败时凭 [url] 直接重试。
 */
data class DownloadTask(
    val id: Long,
    val name: String,
    val title: String,
    val url: String,
    val path: String = ""
)

/**
 * v4.3.3：音乐本地数据存储（收藏 / 播放历史 / 自建歌单 / 用户设置 / 下载记录）。
 *
 * 全部数据落在 SharedPreferences（单文件），歌曲以 JSON 数组保存，读写均为轻量字符串操作，
 * 不涉及磁盘大文件 IO；调用方按需在 IO 线程调用，避免主线程阻塞。
 */
object MusicStore {

    private const val SP_NAME = "shangyin_music_store"
    private const val KEY_FAV = "favorites"
    private const val KEY_HISTORY = "history"
    private const val KEY_THEME = "theme"
    private const val KEY_LANG = "lang"
    private const val KEY_QUALITY = "quality"
    private const val KEY_SPEED = "speed"
    private const val KEY_DEFAULT_TAB = "default_tab"
    private const val KEY_DOWNLOADS = "downloads"
    // v4.3.3 第③段第三批：DownloadManager 下载任务镜像（id / 文件名 / 标题 / 直链 / 完成后路径）
    private const val KEY_DL_TASKS = "dl_tasks"
    private const val KEY_PLAYLIST = "playlists"
    // v4.3.3 第③段第二批：定时关闭状态（挂钟截止时间 / 设定分钟 / 播完本曲停止）
    private const val KEY_SLEEP_AT = "sleep_at_wall"
    private const val KEY_SLEEP_MIN = "sleep_total_minutes"
    private const val KEY_SLEEP_TRACK = "sleep_after_track"
    // v4.3.3 第②段第四批：搜索关键词记录（最近搜索）
    private const val KEY_SEARCH_KEYS = "search_keys"
    // v4.3.3 阶段二：桌面歌词开关状态（重启后按此标记自动恢复悬浮窗）
    private const val KEY_DESK_LYRIC = "desk_lyric_on"
    // v4.3.5 设置页：音源总开关 / 自动播放 / 下载开关
    private const val KEY_SOURCE_ENABLED = "source_enabled"
    private const val KEY_AUTO_PLAY = "auto_play"
    private const val KEY_DL_ENABLED = "dl_enabled"
    // v4.3.5 设置页：主题自定义（颜色渐变 / 本地图片背景）
    private const val KEY_BG_GRADIENT_ON = "bg_gradient_on"
    private const val KEY_BG_GRADIENT_START = "bg_gradient_start"
    private const val KEY_BG_GRADIENT_END = "bg_gradient_end"
    private const val KEY_BG_IMAGE = "bg_image"
    // v4.3.5 设置页：上次播放现场（队列 / 索引 / 进度），供「自动播放」重启续播
    private const val KEY_LAST_QUEUE = "last_queue"
    private const val KEY_LAST_INDEX = "last_index"
    private const val KEY_LAST_POS = "last_pos"
    private const val MAX_HISTORY = 200
    /** 搜索关键词最多保留条数，超出后丢弃最旧的 */
    private const val MAX_SEARCH_KEYS = 20
    /** 单个歌单最多容纳的歌曲数，防止异常数据无限膨胀 */
    private const val MAX_PLAYLIST_SONGS = 1000

    /** 明暗主题 */
    const val THEME_DARK = "dark"
    const val THEME_LIGHT = "light"

    /** 界面语言 */
    const val LANG_ZH = "zh"
    const val LANG_EN = "en"

    /** 音质档位：与 lx 脚本 qualitys 键对齐 */
    const val QUALITY_FLAC = "flac"
    const val QUALITY_320 = "320k"
    const val QUALITY_128 = "128k"

    private var sp: SharedPreferences? = null

    fun init(context: Context) {
        if (sp == null) {
            sp = context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun prefs(): SharedPreferences? {
        return sp
    }

    // ------------------------------------------------------------------ 歌曲序列化
    fun toJson(song: Song): JSONObject = JSONObject().apply {
        put("id", song.id)
        put("title", song.title)
        put("artist", song.artist)
        put("sourceId", song.sourceId)
        put("sourceName", song.sourceName)
        put("album", song.album)
        put("durationMs", song.durationMs)
        put("localUri", song.localUri)
        put("playUrl", song.playUrl)
        if (song.extra.isNotEmpty()) {
            val ex = JSONObject()
            song.extra.forEach { (k, v) -> ex.put(k, v) }
            put("extra", ex)
        }
    }

    fun fromJson(o: JSONObject): Song {
        val extra = LinkedHashMap<String, String>()
        o.optJSONObject("extra")?.let { ex ->
            ex.keys().forEach { k -> extra[k] = ex.optString(k, "") }
        }
        return Song(
            id = o.optString("id", ""),
            title = o.optString("title", ""),
            artist = o.optString("artist", ""),
            sourceId = o.optString("sourceId", ""),
            sourceName = o.optString("sourceName", ""),
            playUrl = o.optString("playUrl", ""),
            localUri = o.optString("localUri", ""),
            album = o.optString("album", ""),
            durationMs = o.optLong("durationMs", 0L),
            extra = extra
        )
    }

    private fun readList(key: String): MutableList<Song> {
        val raw = prefs()?.getString(key, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<Song>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val song = fromJson(o)
                if (song.title.isNotBlank()) out.add(song)
            }
            out
        }.getOrDefault(mutableListOf())
    }

    private fun writeList(key: String, list: List<Song>) {
        val arr = JSONArray()
        list.forEach { runCatching { arr.put(toJson(it)) } }
        prefs()?.edit()?.putString(key, arr.toString())?.apply()
    }

    // ------------------------------------------------------------------ 收藏
    fun favorites(): List<Song> = readList(KEY_FAV)

    fun isFavorite(song: Song): Boolean = readList(KEY_FAV).any { sameSong(it, song) }

    fun toggleFavorite(song: Song): Boolean {
        val list = readList(KEY_FAV)
        val idx = list.indexOfFirst { sameSong(it, song) }
        val added: Boolean
        if (idx >= 0) {
            list.removeAt(idx)
            added = false
        } else {
            list.add(0, song)
            added = true
        }
        writeList(KEY_FAV, list)
        return added
    }

    fun removeFavorite(song: Song) {
        val list = readList(KEY_FAV)
        list.removeAll { sameSong(it, song) }
        writeList(KEY_FAV, list)
    }

    // ------------------------------------------------------------------ 播放历史
    fun history(): List<Song> = readList(KEY_HISTORY)

    fun addHistory(song: Song) {
        if (song.title.isBlank()) return
        val list = readList(KEY_HISTORY)
        list.removeAll { sameSong(it, song) }
        list.add(0, song)
        while (list.size > MAX_HISTORY) list.removeAt(list.size - 1)
        writeList(KEY_HISTORY, list)
    }

    fun clearHistory() {
        prefs()?.edit()?.remove(KEY_HISTORY)?.apply()
    }

    /** 同一首歌的判定：id 相同即视为同一首；无 id 时退化到 标题+歌手 */
    private fun sameSong(a: Song, b: Song): Boolean {
        if (a.id.isNotBlank() && b.id.isNotBlank()) return a.id == b.id && a.sourceId == b.sourceId
        return a.title == b.title && a.artist == b.artist
    }

    // ------------------------------------------------------------------ 搜索历史（第②段第四批）

    /** 搜索关键词字符串数组读取：跳过空串、按顺序去重（保留最新在前的顺序） */
    private fun readSearchKeys(): MutableList<String> {
        val raw = prefs()?.getString(KEY_SEARCH_KEYS, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val key = arr.optString(i, "").trim()
                if (key.isNotBlank() && out.none { it.equals(key, ignoreCase = true) }) out.add(key)
            }
            out
        }.getOrDefault(mutableListOf())
    }

    private fun writeSearchKeys(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs()?.edit()?.putString(KEY_SEARCH_KEYS, arr.toString())?.apply()
    }

    /** 最近搜索关键词（最新在前，最多 [MAX_SEARCH_KEYS] 条） */
    fun searchKeys(): List<String> = readSearchKeys()

    /**
     * 记录一次真实发起过的搜索：同词（忽略大小写）先去重，再插到最前，
     * 超出上限时从尾部丢弃最旧记录。
     */
    fun addSearchKey(key: String) {
        val kw = key.trim()
        if (kw.isBlank()) return
        val list = readSearchKeys()
        list.removeAll { it.equals(kw, ignoreCase = true) }
        list.add(0, kw)
        while (list.size > MAX_SEARCH_KEYS) list.removeAt(list.size - 1)
        writeSearchKeys(list)
    }

    /** 删除单条搜索关键词；不存在返回 false */
    fun removeSearchKey(key: String): Boolean {
        val kw = key.trim()
        if (kw.isBlank()) return false
        val list = readSearchKeys()
        val removed = list.removeAll { it.equals(kw, ignoreCase = true) }
        if (!removed) return false
        writeSearchKeys(list)
        return true
    }

    /** 清空全部搜索关键词（只删登记关系，不动任何文件） */
    fun clearSearchKeys() {
        prefs()?.edit()?.remove(KEY_SEARCH_KEYS)?.apply()
    }

    // ------------------------------------------------------------------ 自建歌单

    /** 歌单 -> JSON：歌曲数组复用 toJson，与收藏 / 历史同一套序列化 */
    private fun playlistToJson(p: Playlist): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("title", p.title)
        put("cover", p.cover)
        put("createdAt", p.createdAt)
        put("updatedAt", p.updatedAt)
        val arr = JSONArray()
        p.songs.forEach { runCatching { arr.put(toJson(it)) } }
        put("songs", arr)
    }

    private fun playlistFromJson(o: JSONObject): Playlist {
        val songs = mutableListOf<Song>()
        o.optJSONArray("songs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val so = arr.optJSONObject(i) ?: continue
                val song = fromJson(so)
                if (song.title.isNotBlank()) songs.add(song)
            }
        }
        return Playlist(
            id = o.optString("id", ""),
            title = o.optString("title", ""),
            cover = o.optString("cover", ""),
            songs = songs,
            createdAt = o.optLong("createdAt", 0L),
            updatedAt = o.optLong("updatedAt", 0L)
        )
    }

    private fun readPlaylists(): MutableList<Playlist> {
        val raw = prefs()?.getString(KEY_PLAYLIST, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<Playlist>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = playlistFromJson(o)
                if (p.id.isNotBlank()) out.add(p)
            }
            out
        }.getOrDefault(mutableListOf())
    }

    private fun writePlaylists(list: List<Playlist>) {
        val arr = JSONArray()
        list.forEach { runCatching { arr.put(playlistToJson(it)) } }
        prefs()?.edit()?.putString(KEY_PLAYLIST, arr.toString())?.apply()
    }

    /** 全部自建歌单（按创建顺序，新建的在前） */
    fun playlists(): List<Playlist> = readPlaylists()

    /** 取单个歌单，不存在返回 null */
    fun playlist(id: String): Playlist? {
        if (id.isBlank()) return null
        return readPlaylists().firstOrNull { it.id == id }
    }

    /** 新建歌单，标题为空时回退为「我的歌单」；返回新建的歌单 */
    fun createPlaylist(title: String): Playlist {
        val now = System.currentTimeMillis()
        val playlist = Playlist(
            id = "pl_" + UUID.randomUUID().toString().replace("-", "").take(16),
            title = title.trim().ifBlank { "我的歌单" },
            cover = "",
            songs = emptyList(),
            createdAt = now,
            updatedAt = now
        )
        val list = readPlaylists()
        list.add(0, playlist)
        writePlaylists(list)
        return playlist
    }

    /** 重命名歌单；不存在或标题为空返回 false */
    fun renamePlaylist(id: String, title: String): Boolean {
        val name = title.trim()
        if (id.isBlank() || name.isBlank()) return false
        val list = readPlaylists()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        list[idx] = list[idx].copy(title = name, updatedAt = System.currentTimeMillis())
        writePlaylists(list)
        return true
    }

    /** 删除整个歌单；不存在返回 false */
    fun deletePlaylist(id: String): Boolean {
        if (id.isBlank()) return false
        val list = readPlaylists()
        val removed = list.removeAll { it.id == id }
        if (!removed) return false
        writePlaylists(list)
        return true
    }

    /**
     * 加歌到歌单末尾，同曲去重（判定复用 sameSong）。
     * @return true 表示已加入；false 表示歌单不存在、歌曲无标题或歌单内已存在同一首
     */
    fun addSongToPlaylist(id: String, song: Song): Boolean {
        if (id.isBlank() || song.title.isBlank()) return false
        val list = readPlaylists()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val p = list[idx]
        if (p.songs.any { sameSong(it, song) }) return false
        if (p.songs.size >= MAX_PLAYLIST_SONGS) return false
        val songs = p.songs.toMutableList()
        songs.add(song)
        list[idx] = p.copy(
            songs = songs,
            cover = p.cover.ifBlank { coverOf(song) },
            updatedAt = System.currentTimeMillis()
        )
        writePlaylists(list)
        return true
    }

    /** 从歌单移除指定歌（按 song.id 匹配）；返回是否真的移除了 */
    fun removeSongFromPlaylist(id: String, songId: String): Boolean {
        if (id.isBlank() || songId.isBlank()) return false
        val list = readPlaylists()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val p = list[idx]
        val songs = p.songs.filterNot { it.id == songId }
        if (songs.size == p.songs.size) return false
        list[idx] = p.copy(
            songs = songs,
            cover = if (songs.isEmpty()) "" else p.cover,
            updatedAt = System.currentTimeMillis()
        )
        writePlaylists(list)
        return true
    }

    /** 歌单内调整歌曲顺序：把 from 位置的歌移到 to 位置；下标越界返回 false */
    fun moveSong(id: String, from: Int, to: Int): Boolean {
        if (id.isBlank()) return false
        val list = readPlaylists()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val songs = list[idx].songs.toMutableList()
        if (from !in songs.indices || to !in songs.indices) return false
        if (from == to) return true
        val song = songs.removeAt(from)
        songs.add(to, song)
        list[idx] = list[idx].copy(songs = songs, updatedAt = System.currentTimeMillis())
        writePlaylists(list)
        return true
    }

    /** 尽力从 song.extra 里取一张封面，取不到返回空串（UI 侧再回退首曲封面） */
    private fun coverOf(song: Song): String {
        val keys = arrayOf("cover", "pic", "coverUrl", "artwork", "img")
        for (k in keys) {
            val v = song.extra[k]
            if (!v.isNullOrBlank()) return v
        }
        return ""
    }

    // ------------------------------------------------------------------ 设置
    var theme: String
        get() = prefs()?.getString(KEY_THEME, THEME_DARK) ?: THEME_DARK
        set(value) = prefs()?.edit()?.putString(KEY_THEME, value)?.apply() ?: Unit

    var isLightTheme: Boolean
        get() = theme == THEME_LIGHT
        set(value) {
            theme = if (value) THEME_LIGHT else THEME_DARK
        }

    /**
     * v4.3.4：音乐页黑白主题切换会重建 Activity（避免 ActivityResultRegistry 重复注册），
     * 该字段让重建后仍停留在音乐页；进程内有效，不落盘。
     */
    var lastTabMusic: Boolean = false

    /**
     * v4.3.11：预设下次打开的默认底部 tab。
     * "home" = 首页（默认），"music" = 音乐。
     */
    var defaultTab: String
        get() = prefs()?.getString(KEY_DEFAULT_TAB, "home") ?: "home"
        set(value) = prefs()?.edit()?.putString(KEY_DEFAULT_TAB, value)?.apply() ?: Unit

    var language: String
        get() = prefs()?.getString(KEY_LANG, LANG_ZH) ?: LANG_ZH
        set(value) = prefs()?.edit()?.putString(KEY_LANG, value)?.apply() ?: Unit

    var quality: String
        get() = prefs()?.getString(KEY_QUALITY, QUALITY_320) ?: QUALITY_320
        set(value) = prefs()?.edit()?.putString(KEY_QUALITY, value)?.apply() ?: Unit

    var speed: Float
        get() = prefs()?.getFloat(KEY_SPEED, 1f) ?: 1f
        set(value) = prefs()?.edit()?.putFloat(KEY_SPEED, value)?.apply() ?: Unit

    /** v4.3.3 第③段第二批：定时关闭的挂钟截止时间（epochMillis，0 表示未启用） */
    var sleepAtWall: Long
        get() = prefs()?.getLong(KEY_SLEEP_AT, 0L) ?: 0L
        set(value) = prefs()?.edit()?.putLong(KEY_SLEEP_AT, value)?.apply() ?: Unit

    /** v4.3.3 第③段第二批：定时设定的总分钟数 */
    var sleepTotalMinutes: Int
        get() = prefs()?.getInt(KEY_SLEEP_MIN, 0) ?: 0
        set(value) = prefs()?.edit()?.putInt(KEY_SLEEP_MIN, value)?.apply() ?: Unit

    /** v4.3.3 第③段第二批：是否处于「播完当前曲目后停止」模式 */
    var sleepAfterTrack: Boolean
        get() = prefs()?.getBoolean(KEY_SLEEP_TRACK, false) ?: false
        set(value) = prefs()?.edit()?.putBoolean(KEY_SLEEP_TRACK, value)?.apply() ?: Unit

    /** v4.3.3 阶段二：桌面歌词是否处于开启状态（用于重启后自动恢复悬浮窗） */
    var deskLyricOn: Boolean
        get() = prefs()?.getBoolean(KEY_DESK_LYRIC, false) ?: false
        set(value) = prefs()?.edit()?.putBoolean(KEY_DESK_LYRIC, value)?.apply() ?: Unit

    /** v4.3.5：音源总开关——关闭后不再尝试任何在线音源解析（本机音乐不受影响），默认开启 */
    var sourceEnabled: Boolean
        get() = prefs()?.getBoolean(KEY_SOURCE_ENABLED, true) ?: true
        set(value) = prefs()?.edit()?.putBoolean(KEY_SOURCE_ENABLED, value)?.apply() ?: Unit

    /** v4.3.5：重新打开应用时是否自动继续上次播放，默认开启 */
    var autoPlayOnLaunch: Boolean
        get() = prefs()?.getBoolean(KEY_AUTO_PLAY, true) ?: true
        set(value) = prefs()?.edit()?.putBoolean(KEY_AUTO_PLAY, value)?.apply() ?: Unit

    /** v4.3.5：下载开关——关闭后不再发起新的下载任务，默认开启 */
    var downloadEnabled: Boolean
        get() = prefs()?.getBoolean(KEY_DL_ENABLED, true) ?: true
        set(value) = prefs()?.edit()?.putBoolean(KEY_DL_ENABLED, value)?.apply() ?: Unit

    // ------------------------------------------------------- v4.3.5 主题自定义

    /** 是否启用自定义颜色渐变背景（关闭后回落到跟随黑白主题的纯色底） */
    var bgGradientOn: Boolean
        get() = prefs()?.getBoolean(KEY_BG_GRADIENT_ON, false) ?: false
        set(value) = prefs()?.edit()?.putBoolean(KEY_BG_GRADIENT_ON, value)?.apply() ?: Unit

    /** 渐变起始色（ARGB），0 表示尚未自定义 */
    var bgGradientStart: Int
        get() = prefs()?.getInt(KEY_BG_GRADIENT_START, 0) ?: 0
        set(value) = prefs()?.edit()?.putInt(KEY_BG_GRADIENT_START, value)?.apply() ?: Unit

    /** 渐变结束色（ARGB），0 表示尚未自定义 */
    var bgGradientEnd: Int
        get() = prefs()?.getInt(KEY_BG_GRADIENT_END, 0) ?: 0
        set(value) = prefs()?.edit()?.putInt(KEY_BG_GRADIENT_END, value)?.apply() ?: Unit

    /** 本地图片背景的内容 URI（空串表示未设置） */
    var bgImageUri: String
        get() = prefs()?.getString(KEY_BG_IMAGE, "") ?: ""
        set(value) = prefs()?.edit()?.putString(KEY_BG_IMAGE, value)?.apply() ?: Unit

    // ------------------------------------------------------- v4.3.5 上次播放现场

    /** 记录一次播放现场：队列快照 + 当前索引 + 进度（毫秒） */
    fun saveLastPlayback(songs: List<Song>, index: Int, positionMs: Long) {
        if (songs.isEmpty()) return
        val arr = JSONArray()
        songs.take(300).forEach { runCatching { arr.put(toJson(it)) } }
        prefs()?.edit()
            ?.putString(KEY_LAST_QUEUE, arr.toString())
            ?.putInt(KEY_LAST_INDEX, index.coerceIn(0, songs.size - 1))
            ?.putLong(KEY_LAST_POS, positionMs.coerceAtLeast(0L))
            ?.apply()
    }

    /** 上次播放队列（空表示没有可续播的现场） */
    fun lastQueue(): List<Song> {
        val raw = prefs()?.getString(KEY_LAST_QUEUE, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<Song>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val song = fromJson(o)
                if (song.title.isNotBlank()) out.add(song)
            }
            out
        }.getOrDefault(emptyList())
    }

    /** 上次播放到的队列索引 */
    fun lastIndex(): Int = prefs()?.getInt(KEY_LAST_INDEX, 0) ?: 0

    /** 上次播放进度（毫秒） */
    fun lastPositionMs(): Long = prefs()?.getLong(KEY_LAST_POS, 0L) ?: 0L

    /** 清空播放现场（用户手动清空队列或关闭自动播放时调用） */
    fun clearLastPlayback() {
        prefs()?.edit()
            ?.remove(KEY_LAST_QUEUE)
            ?.remove(KEY_LAST_INDEX)
            ?.remove(KEY_LAST_POS)
            ?.apply()
    }

    /** 音质展示名 */
    fun qualityLabel(q: String = quality): String = when (q) {
        QUALITY_FLAC -> "无损 FLAC"
        QUALITY_320 -> "高品质 320K"
        else -> "标准 128K"
    }

    // ------------------------------------------------------------------ 下载记录
    private fun downloadList(): MutableList<String> {
        val raw = prefs()?.getString(KEY_DOWNLOADS, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) out.add(arr.optString(i, ""))
            out.filter { it.isNotBlank() }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    fun downloads(): List<String> = downloadList()

    fun addDownload(path: String) {
        val list = downloadList()
        if (!list.contains(path)) list.add(0, path)
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs()?.edit()?.putString(KEY_DOWNLOADS, arr.toString())?.apply()
    }

    /** v4.3.3 第③段第三批：删除一条已完成下载记录（只删登记，不动磁盘文件） */
    fun removeDownload(path: String) {
        val list = downloadList()
        if (list.remove(path)) {
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            prefs()?.edit()?.putString(KEY_DOWNLOADS, arr.toString())?.apply()
        }
    }

    // -------------------------------------------------------------- 下载任务镜像（DownloadManager）
    private fun downloadTaskList(): MutableList<DownloadTask> {
        val raw = prefs()?.getString(KEY_DL_TASKS, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<DownloadTask>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optLong("id", -1L)
                if (id <= 0L) continue
                out.add(
                    DownloadTask(
                        id = id,
                        name = o.optString("name", ""),
                        title = o.optString("title", ""),
                        url = o.optString("url", ""),
                        path = o.optString("path", "")
                    )
                )
            }
            out
        }.getOrDefault(mutableListOf())
    }

    private fun saveDownloadTasks(list: List<DownloadTask>) {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("title", t.title)
                    put("url", t.url)
                    put("path", t.path)
                }
            )
        }
        prefs()?.edit()?.putString(KEY_DL_TASKS, arr.toString())?.apply()
    }

    /** 全部下载任务（新的在前，与下载页展示顺序一致） */
    fun downloadTasks(): List<DownloadTask> = downloadTaskList()

    fun addDownloadTask(task: DownloadTask) {
        val list = downloadTaskList().filterNot { it.id == task.id }.toMutableList()
        list.add(0, task)
        saveDownloadTasks(list)
    }

    /** 下载成功后回填公共目录绝对路径，供「点击播放」直接使用 */
    fun updateDownloadTaskPath(id: Long, path: String) {
        val list = downloadTaskList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0 || list[idx].path == path) return
        list[idx] = list[idx].copy(path = path)
        saveDownloadTasks(list)
    }

    fun removeDownloadTask(id: Long) {
        val list = downloadTaskList()
        if (list.removeAll { it.id == id }) saveDownloadTasks(list)
    }
}
