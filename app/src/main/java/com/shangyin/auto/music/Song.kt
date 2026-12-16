package com.shangyin.auto.music

/**
 * v4.3.0 音乐模块：统一歌曲模型。
 *
 * 不参与既有自动化链路，仅服务于「音乐」Tab 的搜索与播放。
 */
data class Song(
    /** 歌曲在本音源内的唯一标识（本地音乐为 MediaStore id，在线为接口 trackId） */
    val id: String,
    val title: String,
    val artist: String,
    /** 来源音源 id / 展示名 */
    val sourceId: String,
    val sourceName: String,
    /** 已由搜索阶段拿到的可直接播放地址（如在线预览地址） */
    val playUrl: String? = null,
    /** 本地音乐的 content:// 地址 */
    val localUri: String? = null,
    /** 供 lx 自定义音源解析时使用的附加字段（hash / songmid / rid 等） */
    val extra: Map<String, String> = emptyMap()
) {
    /** 播放列表展示用的一行摘要 */
    val subtitle: String
        get() = if (artist.isBlank()) sourceName else "$artist · $sourceName"
}
