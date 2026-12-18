package com.shangyin.auto.core

import com.shangyin.auto.util.LogBus

/**
 * v4.1.8：广告页右上角倒计时守卫（四平台共用）。
 *
 * 背景：汽水音乐 / QQ音乐 / 酷狗 / 网易云的激励广告页右上角常见
 * 「05秒后可领取奖励 ×」「00:05」「剩余 5 秒」这类倒计时文案，文字与关闭叉
 * 往往落在同一个 OCR 文本块里。旧逻辑只要识别到顶部关闭文案、或广告页特征
 * 连续命中若干轮就点右上角，结果倒计时还没走完就点了叉，奖励没到账。
 *
 * 现在的统一规则：
 * 1. 识别到倒计时且剩余秒数 > 阈值（可配置）→ 一律不点关闭，继续等；
 * 2. 倒计时归零（剩余秒数 <= 阈值）或文案消失 → 允许点关闭；
 * 3. 页面上完全没有倒计时文案时，按"广告页停留时长"判定，未达标不点关闭。
 *
 * v4.2.3 汽水音乐提前触发修复：
 * - 阈值默认改为 0（即「必须读到 00 秒/00:00 归零」才放行），01 秒及以上一律不动作；
 * - 倒计时文字被动画遮挡、只 OCR 到「秒后可领取奖励」这类丢了数字的片段时，
 *   视为倒计时仍在进行，继续等待，绝不按「无倒计时」提前放行；
 * - 倒计时文案已消失时，以页面就绪态文案（领取奖励 / 恭喜获得 / 已完成 等）为放行依据；
 * - 原有的停留时长与超时兜底全部保留。
 *
 * 只做判定与日志，不发起任何点击，调用方原有的失败兜底与逐级返回逻辑不受影响。
 */
object AdCountdown {

    /** 倒计时文案优先在这一高度比例内找（右上角区域） */
    private const val TOP_RATIO = 0.30f

    /** 右上角找不到时，放宽到上半屏并限定语境词再找一次 */
    private const val UPPER_RATIO = 0.55f

    /**
     * v4.3.2：右上角「白色倒计时」的水平下界。
     * 广告页右侧常另有黑/灰时间（如「第10日免费听」旁的时间），位置 + 文案长度可区分。
     */
    private const val RIGHT_MIN_X = 0.50f

    /** 两次等待日志的最小间隔，避免每轮刷屏 */
    private const val LOG_GAP_MS = 3000L

    /** 解析出的倒计时信息 */
    data class Info(val remainSeconds: Int, val text: String, val cx: Float, val cy: Float)

    // 05秒后可领取奖励 / 5 秒后关闭 / 3s后跳过
    private val SECOND_AFTER = Regex("(\\d{1,3})\\s*(?:秒|s|S)\\s*(?:后|之后)")
    // 剩余5秒 / 剩余 5s
    private val REMAIN = Regex("剩余\\s*(\\d{1,3})\\s*(?:秒|s|S)")
    // 00:05 / 0:05
    private val MMSS = Regex("(\\d{1,2})\\s*[:：]\\s*(\\d{2})")
    // 05秒（文案被拆成单独一块时的兜底）
    private val PLAIN_SEC = Regex("(\\d{1,3})\\s*(?:秒|s|S)")

    /** 命中这些语境说明不是广告倒计时（听歌时长、会员天数、第 N 日等） */
    private val NOT_COUNTDOWN = listOf(
        "免费听", "时长", "分钟", "会员", "日免费", "第", "金币", "余额", "收听", "过期"
    )

    /** 放宽搜索时必须带上的倒计时语境词 */
    private val HINT_WORDS = listOf(
        "后可领取", "后可关闭", "后可跳过", "后可领", "倒计时", "剩余", "后关闭", "自动关闭", "跳过"
    )

    /**
     * v4.2.3：倒计时语境词。OCR 把「01秒后可领取奖励」的数字吃掉、只剩
     * 「秒后可领取奖励」时，秒数解析必然失败，但页面显然还在倒计时，
     * 这类文案一旦命中就继续等待，不能按"无倒计时"提前点关闭。
     */
    private val COUNTDOWN_LIKE = listOf(
        "后可领取", "后可关闭", "后可跳过", "后可领", "后可解", "后关闭", "秒后", "倒计时", "剩余"
    )

    /** v4.2.3：倒计时消失后代表"奖励已到账 / 可领取"的就绪态文案 */
    private val READY_KEYS = listOf(
        "领取奖励", "立即领取", "点击领取", "开心收下", "立即收下",
        "恭喜获得", "已获得", "已到账", "已完成", "观看完成", "浏览完成", "领取成功"
    )

    @Volatile
    private var lastLogAt = 0L

    /**
     * 从 OCR 条目里找出右上角倒计时。
     * @return 命中时返回剩余秒数最大的那一条（宁可多等，不提前点叉）
     */
    fun detect(items: List<OcrItem>, frameHeight: Int): Info? {
        if (items.isEmpty()) return null
        val h = if (frameHeight > 0) frameHeight
        else items.maxOfOrNull { it.bottom.toInt() } ?: 0
        if (h <= 0) return null

        // v4.3.2：优先读右上角那块白色的「XX秒后可领取奖励」。
        //         同一屏右侧常另有黑/灰时间，位置 + 文案长度双重区分，避免读错对象。
        val rightTop = items.filter { it.cy <= h * TOP_RATIO && it.cx >= RIGHT_MIN_X }
        pickRightTop(rightTop)?.let { return it }

        val top = items.filter { it.cy <= h * TOP_RATIO }
        pick(top)?.let { return it }

        val upper = items.filter {
            it.cy <= h * UPPER_RATIO && HINT_WORDS.any { k -> it.text.contains(k) }
        }
        return pick(upper)
    }

    /**
     * v4.3.2：右上角候选里挑最像倒计时的一条。
     * 优先带倒计时语境词、且文案更长的那条（白色倒计时通常写满「01秒后可领取奖励」），
     * 再按秒数取大，保持「宁可多等、绝不提前点叉」的既有语义。
     */
    private fun pickRightTop(list: List<OcrItem>): Info? {
        if (list.isEmpty()) return null
        val parsed = list.mapNotNull { item ->
            val sec = parseSeconds(item.text) ?: return@mapNotNull null
            Info(sec, item.text.trim(), item.cx, item.cy)
        }
        if (parsed.isEmpty()) return null
        parsed.firstOrNull { it.remainSeconds <= 0 }?.let { return it }
        return parsed.maxWithOrNull(
            compareByDescending<Info> { COUNTDOWN_LIKE.any { k -> it.text.contains(k) } }
                .thenByDescending { it.text.length }
                .thenByDescending { it.remainSeconds }
        )
    }

    private fun pick(list: List<OcrItem>): Info? {
        val parsed = list.mapNotNull { item ->
            val sec = parseSeconds(item.text) ?: return@mapNotNull null
            Info(sec, item.text.trim(), item.cx, item.cy)
        }
        if (parsed.isEmpty()) return null
        // v4.2.3：已读到 00 秒 / 00:00（归零）时按归零处理，避免同页残留的「01秒」
        //         小字把流程一路拖到超时兜底；只有全部未归零时才取最大秒数"宁可多等"。
        parsed.firstOrNull { it.remainSeconds <= 0 }?.let { return it }
        return parsed.maxByOrNull { it.remainSeconds }
    }

    /** v4.2.3：页面上是否还残留"倒计时语境"文案（数字被遮挡时的兜底判定） */
    fun countdownLike(items: List<OcrItem>): String? =
        items.firstOrNull { item ->
            item.text.isNotBlank() &&
                COUNTDOWN_LIKE.any { k -> item.text.contains(k) } &&
                NOT_COUNTDOWN.none { k -> item.text.contains(k) }
        }?.text?.trim()

    /**
     * v4.2.3：严格阻塞判定——只要还读到 01 秒及以上的倒计时，或残留倒计时语境文案，
     * 就返回阻塞原因（非 null 表示「现在绝不能点关闭/领取」）。
     *
     * 供"结果页强制关闭"这类会跳过 allowClose 的通道使用，保证任何路径都不得提前点击。
     */
    fun blocker(items: List<OcrItem>, frameHeight: Int): String? {
        val info = detect(items, frameHeight)
        if (info != null && info.remainSeconds > 0) {
            return "「${info.text}」还剩 ${info.remainSeconds}s"
        }
        countdownLike(items)?.let { return "「$it」未读到秒数" }
        return null
    }

    /** v4.2.3：页面上是否已出现"可领取 / 已完成"就绪态文案 */
    fun readyHit(items: List<OcrItem>): String? =
        items.firstOrNull { item ->
            item.text.isNotBlank() && item.text.trim().length <= 12 &&
                READY_KEYS.any { k -> item.text.contains(k) }
        }?.text?.trim()

    /** 把一段文案解析成剩余秒数；不是倒计时返回 null */
    fun parseSeconds(raw: String): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (NOT_COUNTDOWN.any { text.contains(it) }) return null

        SECOND_AFTER.find(text)?.let { return it.groupValues[1].toIntOrNull() }
        REMAIN.find(text)?.let { return it.groupValues[1].toIntOrNull() }
        MMSS.find(text)?.let { m ->
            val mm = m.groupValues[1].toIntOrNull() ?: return@let
            val ss = m.groupValues[2].toIntOrNull() ?: return@let
            if (ss in 0..59) return mm * 60 + ss
        }
        PLAIN_SEC.find(text)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    /**
     * 广告页关闭守卫。
     *
     * @param tag 日志前缀（平台名）
     * @param items 当前帧 OCR 结果
     * @param frameHeight 采集帧高度，用于判断右上角区域
     * @param thresholdSec 剩余秒数阈值，大于该值时不点关闭
     * @param adSeenAt 本 Runner 首次见到广告页的时间戳（毫秒），无倒计时时用来算停留时长
     * @param minStayMs 无倒计时时允许关闭所需的最短停留时长（毫秒）
     * @return true = 现在允许点关闭；false = 继续等待，本轮不要点叉
     */
    fun allowClose(
        tag: String,
        items: List<OcrItem>,
        frameHeight: Int,
        thresholdSec: Int,
        adSeenAt: Long,
        minStayMs: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        val info = detect(items, frameHeight)
        if (info != null) {
            if (info.remainSeconds > thresholdSec) {
                logWait(
                    "$tag 广告页右上角倒计时「${info.text}」还剩 ${info.remainSeconds}s" +
                        "（阈值 ${thresholdSec}s），先不点关闭，继续等待"
                )
                return false
            }
            return true
        }
        // v4.2.3：倒计时文案读到了但秒数丢了（「秒后可领取奖励」）——仍视为倒计时进行中
        val pendingText = countdownLike(items)
        if (pendingText != null) {
            logWait(
                "$tag 广告页倒计时文案「$pendingText」未读到秒数，按倒计时未结束处理，先不点关闭"
            )
            return false
        }
        // v4.2.3：倒计时文案已消失时，以页面就绪态文案作为放行依据
        val ready = readyHit(items)
        if (ready != null) {
            logWait("$tag 广告页倒计时已消失且出现就绪态「$ready」，允许关闭")
            return true
        }
        // 没有倒计时文案：按广告页停留时长判定
        if (adSeenAt <= 0L) return false
        val stay = now - adSeenAt
        if (stay < minStayMs) {
            logWait(
                "$tag 广告页无倒计时文案，已停留 ${stay / 1000}s < ${minStayMs / 1000}s，" +
                    "先不点关闭"
            )
            return false
        }
        return true
    }

    private fun logWait(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastLogAt < LOG_GAP_MS) return
        lastLogAt = now
        LogBus.info(msg)
    }
}
