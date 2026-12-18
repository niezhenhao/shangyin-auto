package com.shangyin.auto.music

/**
 * v4.3.1 音乐模块：音源统一接口。
 *
 * - 内置音源（本机音乐 / 网易云 / iTunes 试听）由 Kotlin 原生实现，搜索与解析都在工作线程执行；
 * - 已导入的 .js 音源遵循洛雪音乐自定义源规范，可参与搜索（脚本声明 search 动作时）与播放地址解析。
 *
 * 所有方法均可能在后台线程调用，实现内部必须自行捕获异常，不得把异常抛到调用方的主流程。
 */
interface MusicSource {
    val id: String
    val displayName: String
    val builtin: Boolean

    /** 是否支持关键词搜索 */
    val searchable: Boolean

    /** 已导入脚本的版本号，内置音源为空 */
    val version: String
        get() = ""

    /** 已导入脚本的作者，内置音源为空 */
    val author: String
        get() = ""

    /** 来源标识：内置 / URL / 本地文件 */
    val origin: String
        get() = if (builtin) "内置" else "本地文件"

    /** .js 脚本声明的可用平台（kw / kg / tx / wy / mg），内置音源为空 */
    val supportedSources: List<String>
        get() = emptyList()

    /** .js 脚本支持的音质档位（128k / 320k / flac 等） */
    val qualities: List<String>
        get() = emptyList()

    /** 关键词搜索；失败返回空列表并由 [lastError] 提供原因 */
    fun search(keyword: String): List<Song>

    /** 解析出可播放地址（http(s) 或本地 content://）；失败返回 null */
    fun resolvePlayUrl(song: Song): String?

    /** 音源可用性检测：返回 (是否可用, 说明) */
    fun checkHealth(): Pair<Boolean, String>

    /** 最近一次失败原因，供 UI 可见提示 */
    val lastError: String?

    /** 释放脚本引擎等资源 */
    fun close() {}
}
