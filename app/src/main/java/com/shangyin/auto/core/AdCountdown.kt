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
 * 1. 识别到倒计时且剩余秒数 > 阈值（默认 3 秒，可配置）→ 一律不点关闭，继续等；
 * 2. 倒计时归零（剩余秒数 <= 阈值）或文案消失 → 允许点关闭；
 * 3. 页面上完全没有倒计时文案时，按"广告页停留时长"判定，未达标不点关闭。
 *
 * 只做判定与日志，不发起任何点击，调用方原有的失败兜底与逐级返回逻辑不受影响。
 */
object AdCountdown {

    /** 倒计时文案优先在这一高度比例内找（右上角区域） */
    private const val TOP_RATIO = 0.30f

    /** 右上角找不到时，放宽到上半屏并限定语境词再找一次 */
    private const val UPPER_RATIO = 0.55f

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

        val top = items.filter { it.cy <= h * TOP_RATIO }
        pick(top)?.let { return it }

        val upper = items.filter {
            it.cy <= h * UPPER_RATIO && HINT_WORDS.any { k -> it.text.contains(k) }
        }
        return pick(upper)
    }

    private fun pick(list: List<OcrItem>): Info? =
        list.mapNotNull { item ->
            val sec = parseSeconds(item.text) ?: return@mapNotNull null
            Info(sec, item.text.trim(), item.cx, item.cy)
        }.maxByOrNull { it.remainSeconds }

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
