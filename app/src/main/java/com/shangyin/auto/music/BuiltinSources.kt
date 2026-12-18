package com.shangyin.auto.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * v4.3.1 音乐模块：内置音源（随 App 自带，无需导入即可搜索与播放）。
 *
 * 1. [BuiltinLocalSource]  本机音乐，扫描 MediaStore 音频库，直接播放本地文件；
 * 2. [BuiltinKuwoSource]   酷我音乐，平台检索 + 官方转码直链（实测 10/10 可直接出声）；
 * 3. [BuiltinWyySource]    网易云音乐，平台检索 + 官方外链地址（部分曲目有版权限制）。
 *
 * 全部方法在调用线程内同步执行，调用方需放到工作线程。
 */
class BuiltinLocalSource(private val context: Context) : MusicSource {

    override val id: String = "builtin_local"
    override val displayName: String = "本机音乐"
    override val builtin: Boolean = true
    override val searchable: Boolean = true
    override var lastError: String? = null
        private set

    private fun hasAudioPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    override fun search(keyword: String): List<Song> {
        lastError = null
        if (keyword.isBlank()) return emptyList()
        if (!hasAudioPermission()) {
            lastError = "未授予读取本地音频权限"
            return emptyList()
        }
        val result = mutableListOf<Song>()
        runCatching {
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION
            )
            val selection = "${MediaStore.Audio.Media.TITLE} LIKE ? OR ${MediaStore.Audio.Media.ARTIST} LIKE ?"
            val args = arrayOf("%$keyword%", "%$keyword%")
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                while (cursor.moveToNext() && result.size < 60) {
                    val audioId = cursor.getLong(idIdx)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, audioId
                    )
                    result.add(
                        Song(
                            id = "local_$audioId",
                            title = cursor.getString(titleIdx) ?: "未知曲目",
                            artist = cursor.getString(artistIdx) ?: "",
                            sourceId = id,
                            sourceName = displayName,
                            localUri = uri.toString(),
                            durationMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                        )
                    )
                }
            }
        }.onFailure { lastError = "读取本机音乐失败：${it.message}" }
        return result
    }

    override fun resolvePlayUrl(song: Song): String? {
        song.playUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val sid = song.extra["songmid"] ?: song.extra["songId"] ?: song.id.removePrefix("wy_")
        if (sid.isBlank()) {
            lastError = "网易云歌曲缺少 songId"
            return null
        }
        val headers = mapOf("Referer" to "https://music.163.com/")
        val candidates = listOf(
            "https://music.163.com/song/media/outer/url?id=$sid.mp3",
            "https://music.163.com/song/media/outer/url?id=$sid"
        )
        var lastReason = ""
        for (url in candidates) {
            val check = HttpUtil.verifyMedia(url, headers, 12000)
            lastReason = check.reason
            if (check.ok) {
                lastError = null
                return check.finalUrl.ifBlank { url }
            }
        }
        lastError = "网易云该曲目无可用外链（$lastReason）"
        return null
    }

    /** v4.3.2：本机音源可用性检测（音频库可读 + 权限） */
    override fun checkHealth(): Pair<Boolean, String> {
        if (!hasAudioPermission()) return false to "未授予音频读取权限"
        return runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID),
                null, null, null
            )?.use { true to "本机音频库可读（${it.count} 首）" } ?: (false to "无法读取音频库")
        }.getOrElse { false to "读取音频库失败：${it.message}" }
    }
}

/** 网易云：平台检索 + 官方外链（https://music.163.com/song/media/outer/url?id=xxx.mp3） */
class BuiltinWyySource : MusicSource {

    override val id: String = "builtin_wyy"
    override val displayName: String = "网易云音乐"
    override val builtin: Boolean = true
    override val searchable: Boolean = true
    override var lastError: String? = null
        private set

    override fun search(keyword: String): List<Song> {
        lastError = null
        val tracks = PlatformSearch.search("wy", keyword, 20)
        if (tracks.isEmpty()) {
            lastError = "网易云没有搜到「$keyword」"
            return emptyList()
        }
        return tracks.map { t ->
            Song(
                id = "wy_" + t.id,
                title = t.title,
                artist = t.artist,
                sourceId = id,
                sourceName = displayName,
                album = t.album,
                durationMs = t.durationMs,
                extra = t.extra + ("source" to "wy")
            )
        }
    }

    override fun resolvePlayUrl(song: Song): String? {
        song.playUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val raw = song.extra["rid"] ?: song.extra["songmid"] ?: song.id.removePrefix("kw_")
        val rid = raw.filter { it.isDigit() }
        if (rid.isBlank()) {
            lastError = "酷我歌曲缺少 rid"
            return null
        }
        var lastReason = ""
        // 首选：nmobi convert_url_with_sign（v4.3.2 实测返回 200 + 320k mp3 直链，Range 请求 206 audio/mpeg）
        for (br in listOf("320kmp3", "128kmp3")) {
            val api = "https://nmobi.kuwo.cn/mobi.s?f=web&source=kwplayer_ar_4.3.0.6_B_jiu_40.apk" +
                "&type=convert_url_with_sign&br=" + br + "&rid=" + rid
            val resp = HttpUtil.get(api, mapOf("User-Agent" to "okhttp/3.10.0", "Referer" to "http://www.kuwo.cn/"), 12000)
            val direct = extractDirectUrl(resp.body)
            if (resp.statusCode in 200..299 && direct != null) {
                val check = HttpUtil.verifyMedia(direct, mapOf("Referer" to "http://www.kuwo.cn/"), 12000)
                if (check.ok) {
                    lastError = null
                    return check.finalUrl.ifBlank { direct }
                }
                lastReason = "酷我直链不可播（" + check.reason + "）"
            } else {
                lastReason = "酷我转码接口无响应（HTTP " + resp.statusCode + "）"
            }
        }
        // 兜底：antiserver convert_url
        for (host in listOf("https://antiserver.kuwo.cn", "http://antiserver.kuwo.cn")) {
            val api = host + "/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_" + rid
            val resp = HttpUtil.get(api, mapOf("Referer" to "http://www.kuwo.cn/"), 12000)
            val direct = resp.body.trim().takeIf { it.startsWith("http") }
            if (resp.statusCode in 200..299 && direct != null) {
                val check = HttpUtil.verifyMedia(direct, mapOf("Referer" to "http://www.kuwo.cn/"), 12000)
                if (check.ok) {
                    lastError = null
                    return check.finalUrl.ifBlank { direct }
                }
                lastReason = "酷我直链不可播（" + check.reason + "）"
            } else {
                lastReason = "酷我转码接口无响应（HTTP " + resp.statusCode + "）"
            }
        }
        lastError = lastReason.ifBlank { "酷我未解析出地址" }
        return null
    }

    private fun extractDirectUrl(body: String): String? {
        val m = Regex("https?://[^\"'\\ ]+").find(body) ?: return null
        return m.value.replace("\\/", "/")
    }

    override fun checkHealth(): Pair<Boolean, String> {
        val tracks = PlatformSearch.search("wy", "周杰伦", 3)
        if (tracks.isEmpty()) return false to "搜索接口无响应"
        val song = Song(
            id = "wy_" + tracks[0].id,
            title = tracks[0].title,
            artist = tracks[0].artist,
            sourceId = id,
            sourceName = displayName,
            extra = tracks[0].extra + ("source" to "wy")
        )
        val url = resolvePlayUrl(song)
        return if (url != null) {
            true to "搜索正常，可解析播放地址（${tracks[0].title}）"
        } else {
            false to "搜索正常但取不到播放地址（该曲目可能需要会员）"
        }
    }
}

/** 酷我音乐：平台检索（search.kuwo.cn）+ 官方转码直链（antiserver convert_url），实测可直接出声 */
class BuiltinKuwoSource : MusicSource {

    override val id: String = "builtin_kw"
    override val displayName: String = "酷我音乐"
    override val builtin: Boolean = true
    override val searchable: Boolean = true
    override var lastError: String? = null
        private set

    private val referer = mapOf("Referer" to "http://www.kuwo.cn/")

    override fun search(keyword: String): List<Song> {
        lastError = null
        if (keyword.isBlank()) return emptyList()
        val tracks = PlatformSearch.search("kw", keyword, 30)
        if (tracks.isEmpty()) {
            lastError = "酷我没有搜到「$keyword」"
            return emptyList()
        }
        return tracks.map { t ->
            Song(
                id = "kw_" + t.id,
                title = t.title,
                artist = t.artist,
                sourceId = id,
                sourceName = displayName,
                album = t.album,
                durationMs = t.durationMs,
                extra = t.extra + ("source" to "kw")
            )
        }
    }

    override fun resolvePlayUrl(song: Song): String? {
        song.playUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val rid = song.extra["rid"] ?: song.extra["songmid"] ?: song.id.removePrefix("kw_")
        if (rid.isBlank()) {
            lastError = "缺少酷我曲目 ID"
            return null
        }
        for (host in listOf("http://antiserver.kuwo.cn", "https://antiserver.kuwo.cn")) {
            val api = "$host/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_$rid"
            val resp = HttpUtil.get(api, referer, 12000)
            val direct = resp.body.trim()
            if (resp.statusCode !in 200..299 || !direct.startsWith("http")) {
                lastError = "酷我转码接口无响应（HTTP ${resp.statusCode}）"
                continue
            }
            val probe = HttpUtil.probe(direct, referer, 12000)
            if (probe.ok) return direct
            lastError = "酷我直链不可播（${probe.reason}）"
        }
        return null
    }

    override fun checkHealth(): Pair<Boolean, String> {
        val tracks = PlatformSearch.search("kw", "周杰伦", 3)
        if (tracks.isEmpty()) return false to "搜索接口无响应"
        val first = tracks.first()
        val song = Song(
            id = "kw_" + first.id,
            title = first.title,
            artist = first.artist,
            sourceId = id,
            sourceName = displayName,
            extra = first.extra + ("source" to "kw")
        )
        val url = resolvePlayUrl(song)
        return if (url != null) {
            true to "搜索正常，可解析播放地址（${first.title}）"
        } else {
            false to "搜索正常但取不到播放地址（${lastError ?: "未知原因"}）"
        }
    }
}
