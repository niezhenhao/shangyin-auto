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
        val elapsedMs: Long,
        /** v4.3.3：所属轨道（A / B / L），便于播放失败提示里区分轨 */
        val track: String = ""
    ) {
        fun trackLabel(): String = when (track) {
            MusicSource.TRACK_A -> "A轨"
            MusicSource.TRACK_B -> "B轨"
            "L" -> "本机"
            else -> "音源"
        }
    }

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

    /**
     * v4.3.3 会话级手动选源：用户在「用此音源解析」里指定的音源，本次运行内对该曲优先生效。
     * 由 MusicExtras 写入，[resolve] / [SourceRepository.resolveAcrossTracks] 读取。
     */
    private val sessionPins = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun pinSource(songId: String, sourceId: String) {
        if (songId.isNotBlank() && sourceId.isNotBlank()) sessionPins[songId] = sourceId
    }

    fun unpinSource(songId: String) {
        sessionPins.remove(songId)
    }

    fun pinnedSource(songId: String): String? = sessionPins[songId]

    fun clearSessionPins() {
        sessionPins.clear()
    }

    private val cache: MutableMap<String, Pair<Long, String>> =
        Collections.synchronizedMap(object : LinkedHashMap<String, Pair<Long, String>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>?): Boolean =
                size > 120
        })

    /**
     * v4.3.3 修复：缓存键带上「本次会话手动选源」，否则用户手动切源后会命中上一次自动解析的缓存，
     * 导致「用此音源解析」看起来没生效。
     */
    fun cacheKey(song: Song): String =
        "${song.title}|${song.artist}|${song.durationMs / 1000}|${song.platform}|${pinnedSource(song.id) ?: "-"}"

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
     * v4.3.3 第③段第二批：用户音质偏好（flac / 320k / 128k，空串表示不干预）。
     * 解析时把该档位排到候选音质首位，使「音质选择」真正影响取流，而不只是改界面文案。
     */
    @Volatile
    var preferredQuality: String = ""

    /** 按用户音质偏好重排候选音质列表：优先档位排首位，脚本不支持该档位时保持原顺序 */
    fun orderedQualities(available: List<String>): List<String> {
        val prefer = preferredQuality
        if (prefer.isBlank() || available.isEmpty()) return available
        val hit = available.firstOrNull { it.equals(prefer, true) } ?: return available
        return listOf(hit) + available.filter { !it.equals(prefer, true) }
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
                attempts.add(Attempt(source.id, source.displayName, false, "整链预算用尽，跳过", 0, source.track))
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
                attempts.add(Attempt(source.id, source.displayName, true, "解析成功", cost, source.track))
                return Result(url, source.id, source.displayName, attempts)
            }
            val reason = source.lastError?.takeIf { it.isNotBlank() }
                ?: if (cost >= STAGE_BUDGET_MS) "超时（${cost}ms）" else "未解析出地址"
            attempts.add(Attempt(source.id, source.displayName, false, reason, cost, source.track))
        }
        return Result(null, attempts = attempts)
    }

    /**
     * v4.3.3 候选排序：歌曲原音源优先，其余按「A 轨第1个 → B 轨第1个 → A 轨第2个 → B 轨第2个 …」
     * 交替排列，实现「A 轨失败 → B 轨 → 再回 A 轨备用音源」的真实跨轨降级。
     * 「本机音乐」只对本地文件有效，排在最后。
     */
    private fun orderCandidates(song: Song, sources: List<MusicSource>): List<MusicSource> {
        val usable = sources.filter { s ->
            if (s.track == MusicSource.TRACK_LOCAL) {
                !song.localUri.isNullOrBlank() || s.id == song.sourceId
            } else {
                true
            }
        }
        val own = usable.filter { it.id == song.sourceId }
        val rest = usable.filter { it.id != song.sourceId }
        val a = rest.filter { it.track == MusicSource.TRACK_A }
        val b = rest.filter { it.track == MusicSource.TRACK_B }
        val local = rest.filter { it.track == MusicSource.TRACK_LOCAL }
        // v4.3.3 双轨顺序：先跑完 A 轨全部启用项，再跑 B 轨全部启用项，本机最后
        val interleaved = ArrayList<MusicSource>()
        interleaved.addAll(a)
        interleaved.addAll(b)
        val base = own + interleaved + local
        // v4.3.3：手动指定的音源本次播放内强制优先
        val pin = pinnedSource(song.id)
        if (pin.isNullOrBlank()) return base
        val hit = base.firstOrNull { it.id == pin } ?: return base
        return listOf(hit) + base.filter { it.id != hit.id }
    }
}
