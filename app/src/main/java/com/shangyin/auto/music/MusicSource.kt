package com.shangyin.auto.music

/**
 * v4.3.0 音乐模块：音源统一接口。
 *
 * - 内置音源（[BuiltinLocalSource] / [BuiltinOnlineSource]）由 Kotlin 原生实现，搜索与解析都在工作线程执行；
 * - 导入的 .js 音源（[JsMusicSource]）遵循洛雪音乐自定义源规范，用于把搜索结果解析成可播放地址。
 *
 * 所有方法均可能在后台线程调用，实现内部必须自行捕获异常，不得把异常抛到调用方的主流程。
 */
interface MusicSource {
    val id: String
    val displayName: String
    val builtin: Boolean

    /** 是否支持关键词搜索（自定义 .js 音源规范里没有搜索能力，返回 false） */
    val searchable: Boolean

    /** 关键词搜索；失败返回空列表并由 [lastError] 提供原因 */
    fun search(keyword: String): List<Song>

    /** 解析出可播放地址（http(s) 或本地 content://）；失败返回 null */
    fun resolvePlayUrl(song: Song): String?

    /** 最近一次失败原因，供 UI 可见提示 */
    val lastError: String?
}
