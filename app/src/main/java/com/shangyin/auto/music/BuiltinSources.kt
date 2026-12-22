package com.shangyin.auto.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat

/**
 * v4.3.3 音乐模块：内置音源。
 *
 * **音源策略变更（v4.3.3）**：v4.3.1 内置的「酷我音乐」「网易云音乐」两个官方直连音源已移除，
 * 原因是官方接口在 2026 年已大面积失效（截图中的「搜索接口无响应」）且正版曲目普遍需要 VIP，
 * 解析不出可播放直链。按产品要求，在线音源统一改为 lx 脚本音源（见 assets/lx/builtin-lx-source.js
 * 与用户自行导入的 .js 脚本），宿主不再直连任何官方音乐接口。
 *
 * 目前内置仅保留 [BuiltinLocalSource]（本机音乐）。
 */
class BuiltinLocalSource(private val context: Context) : MusicSource {

    override val id: String = "builtin_local"
    override val displayName: String = "本机音乐"
    override val builtin: Boolean = true

    /** v4.3.3：本机音乐单独成轨，不参与在线双轨降级 */
    override val track: String = MusicSource.TRACK_LOCAL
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

    /** 本机音乐直接播放 MediaStore 的 content:// 地址，不做网络解析 */
    override fun resolvePlayUrl(song: Song): String? {
        val uri = song.localUri?.takeIf { it.isNotBlank() }
            ?: song.playUrl?.takeIf { it.isNotBlank() }
            ?: ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                song.id.removePrefix("local_").toLongOrNull() ?: 0L
            ).toString().takeIf { it != "content://media/external/audio/media/0" }
        if (uri.isNullOrBlank()) {
            lastError = "本机曲目地址缺失（可能是文件已被移动或删除）"
            return null
        }
        lastError = null
        return uri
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
