package com.shangyin.auto.music

/**
 * v4.3.1 音乐模块：统一歌曲模型。
 *
 * 不参与既有自动化链路，仅服务于「音乐」页的搜索与播放。
 */
data class Song(
    /** 歌曲在本音源内的唯一标识（本机音乐为 MediaStore id，在线为平台标识 / trackId） */
    val id: String,
    val title: String,
    val artist: String,
    /** 来源音源 id / 展示名 */
    val sourceId: String,
    val sourceName: String,
    /** 已由搜索阶段拿到的可直接播放地址（如在线预览地址） */
    val playUrl: String? = null,
    /** 本机音乐的 content:// 地址 */
    val localUri: String? = null,
    val album: String = "",
    /** 时长（毫秒），未知为 0 */
    val durationMs: Long = 0,
    /**
     * 附加标识，供 lx 自定义音源解析时使用。
     * 常见键：source(平台 kw/kg/tx/wy/mg)、songmid、hash、rid、songId、album、duration
     */
    val extra: Map<String, String> = emptyMap()
) {
    /** 播放列表展示用的一行摘要 */
    val subtitle: String
        get() = if (artist.isBlank()) sourceName else "$artist · $sourceName"

    /** lx 平台标识（kw / kg / tx / wy / mg），本机与 iTunes 结果为空 */
    val platform: String
        get() = extra["source"] ?: ""
}
