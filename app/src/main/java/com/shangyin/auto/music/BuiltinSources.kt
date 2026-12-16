package com.shangyin.auto.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * v4.3.0 音乐模块：内置音源（随 App 自带，无需导入即可搜索与播放）。
 *
 * 1. [BuiltinLocalSource]：本机音乐，扫描 MediaStore 音频库，按歌名 / 歌手关键词匹配，直接播放本地文件；
 * 2. [BuiltinOnlineSource]：在线检索演示音源（Apple iTunes 公开检索接口），返回可直接播放的试听地址。
 *
 * 两者都在调用线程内同步执行，调用方需放到工作线程。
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
            lastError = "未授予读取本地音频权限，仅在线音源可用"
            return emptyList()
        }
        val result = mutableListOf<Song>()
        runCatching {
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST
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
                while (cursor.moveToNext() && result.size < 30) {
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
                            localUri = uri.toString()
                        )
                    )
                }
            }
        }.onFailure { lastError = "读取本机音乐失败：${it.message}" }
        return result
    }

    override fun resolvePlayUrl(song: Song): String? = song.localUri
}

class BuiltinOnlineSource : MusicSource {

    override val id: String = "builtin_online"
    override val displayName: String = "在线试听"
    override val builtin: Boolean = true
    override val searchable: Boolean = true
    override var lastError: String? = null
        private set

    override fun search(keyword: String): List<Song> {
        if (keyword.isBlank()) return emptyList()
        val list = mutableListOf<Song>()
        runCatching {
            val encoded = URLEncoder.encode(keyword, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$encoded&media=music&limit=20&country=cn"
            val resp = HttpUtil.get(url)
            if (resp.statusCode !in 200..299) {
                lastError = "在线搜索失败：HTTP ${resp.statusCode}"
                return emptyList()
            }
            val arr: JSONArray = JSONObject(resp.body).optJSONArray("results") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val preview = item.optString("previewUrl")
                if (preview.isBlank()) continue
                list.add(
                    Song(
                        id = "itunes_" + item.optString("trackId"),
                        title = item.optString("trackName").ifBlank { "未知曲目" },
                        artist = item.optString("artistName"),
                        sourceId = id,
                        sourceName = displayName,
                        playUrl = preview,
                        extra = mapOf(
                            "album" to item.optString("collectionName"),
                            "trackId" to item.optString("trackId")
                        )
                    )
                )
            }
        }.onFailure { lastError = "在线搜索失败：${it.message}" }
        if (list.isEmpty() && lastError == null) lastError = "没有搜到「$keyword」，换个关键词试试"
        return list
    }

    override fun resolvePlayUrl(song: Song): String? = song.playUrl
}
