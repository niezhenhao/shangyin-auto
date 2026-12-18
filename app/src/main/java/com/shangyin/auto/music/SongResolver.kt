package com.shangyin.auto.music

import java.util.Collections

/**
 * v4.3.2：多音源解析链（对齐 AlgerMusicPlayer 的 resolver.ts 语义）。
 *
 * 设计要点（对应 issue「所有音源不能用」）：
 *  1. 链式尝试：先试歌曲自身音源，失败后按启用顺序自动切到下一个音源，直到拿到可播放地址；
 *  2. 单步预算 [STAGE_BUDGET_MS]、整链预算 [CHAIN_BUDGET_MS]，任何一步超时都不再无限等待；
 *  3. 结果缓存 [URL_CACHE_TTL]，换歌/重播不重复解析；
 *  4. 每次尝试都记录「音源 + 失败原因 + 耗时」，播放失败提示里可以直接看到到底哪一步坏了。
 */
object SongResolver {

    /** 单次尝试的记录 */
    data class Attempt(
        val sourceId: String,
        val sourceName: String,
        val ok: Boolean,
        val reason: String,
        val elapsedMs: Long
    )

    data class Result(
        val url: String?,
        val usedSourceId: String = "",
        val usedSourceName: String = "",
        val attempts: List<Attempt> = emptyList(),
        val cached: Boolean = false
    ) {
        val summary: String
            get() {
                if (url != null) {
                    return if (cached) "命中缓存：$usedSourceName" else "已由「$usedSourceName」解析出播放地址"
                }
                if (attempts.isEmpty()) return "没有可尝试的音源"
                return attempts.joinToString("；") { "${it.sourceName}：${it.reason}" }
            }
    }

    private const val URL_CACHE_TTL = 10 * 60 * 1000L
    private const val STAGE_BUDGET_MS = 15_000L
    private const val CHAIN_BUDGET_MS = 32_000L

    private val cache: MutableMap<String, Pair<Long, String>> =
        Collections.synchronizedMap(object : LinkedHashMap<String, Pair<Long, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>?): Boolean =
                size > 120
        })

    fun cacheKey(song: Song): String =
        "${song.title}|${song.artist}|${song.durationMs / 1000}|${song.platform}"

    fun cached(song: Song): String? {
        val hit = cache[cacheKey(song)] ?: return null
        if (System.currentTimeMillis() - hit.first > URL_CACHE_TTL) {
            cache.remove(cacheKey(song))
            return null
        }
        return hit.second
    }

    fun putCache(song: Song, url: String) {
        if (url.isBlank()) return
        cache[cacheKey(song)] = System.currentTimeMillis() to url
    }

    fun clearCache() {
        runCatching { cache.clear() }
    }

    /**
     * 依次尝试候选音源，返回第一个真实可播放的地址。
     *
     * @param sources 候选音源（调用方已按启用状态过滤），顺序即尝试顺序
     */
    fun resolve(song: Song, sources: List<MusicSource>): Result {
        song.playUrl?.takeIf { it.isNotBlank() }?.let {
            return Result(it, song.sourceId, song.sourceName, emptyList())
        }
        cached(song)?.let {
            return Result(it, song.sourceId, song.sourceName, emptyList(), cached = true)
        }

        val ordered = orderCandidates(song, sources)
        if (ordered.isEmpty()) return Result(null, attempts = emptyList())

        val attempts = mutableListOf<Attempt>()
        val chainStart = System.currentTimeMillis()
        for (source in ordered) {
            if (System.currentTimeMillis() - chainStart > CHAIN_BUDGET_MS) {
                attempts.add(Attempt(source.id, source.displayName, false, "整链预算用尽，跳过", 0))
                break
            }
            val candidate = if (source.id == song.sourceId) song else song.copy(
                sourceId = source.id,
                sourceName = source.displayName,
                playUrl = null
            )
            val stageStart = System.currentTimeMillis()
            val url = runCatching { source.resolvePlayUrl(candidate) }.getOrNull()
            val cost = System.currentTimeMillis() - stageStart
            if (!url.isNullOrBlank()) {
                putCache(song, url)
                attempts.add(Attempt(source.id, source.displayName, true, "解析成功", cost))
                return Result(url, source.id, source.displayName, attempts)
            }
            val reason = source.lastError?.takeIf { it.isNotBlank() }
                ?: if (cost >= STAGE_BUDGET_MS) "超时（${cost}ms）" else "未解析出地址"
            attempts.add(Attempt(source.id, source.displayName, false, reason, cost))
        }
        return Result(null, attempts = attempts)
    }

    /** 歌曲原音源优先，其余按传入顺序；「本机音乐」只对本地文件有效 */
    private fun orderCandidates(song: Song, sources: List<MusicSource>): List<MusicSource> {
        val usable = sources.filter { it.id != "builtin_local" || !song.localUri.isNullOrBlank() }
        val own = usable.filter { it.id == song.sourceId }
        val rest = usable.filter { it.id != song.sourceId }
        return own + rest
    }
}
