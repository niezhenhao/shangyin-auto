package com.shangyin.auto.core

import com.shangyin.auto.util.LogBus

/**
 * v4.3.2：广告异常态守卫（四平台共用，只做判定与提示节流，不直接点击）。
 *
 * 对应 GitHub issue #2 的三条用户反馈：
 * 1) 广告页出现「进入直播 / 立即下载」这类内容时，不能死等右上角 ×，应优先点广告里的
 *    「取消 / 暂不 / 坚持退出」把这一层终止掉，避免停留在直播页或反复弹回；
 *    同时「请手动关闭」这类提示必须去重 + 节流，用户手动关掉后不得每轮重复弹；
 * 2) 倒计时改为优先读右上角那块「XX秒后可领取奖励」的白字时间（它比右侧另一处
 *    时间更长），右侧的黑/灰时间不再作为主要依据；
 * 3) 广告在剩余约 5 秒时提前弹出新窗口 / 广告层消失 / 切到新页面时，
 *    立即中断旧倒计时的等待转入下一步；真的读不到归零时（应用商店类广告）
 *    必须有明确的超时降级与退出路径，禁止无限卡住。
 */
object LiveAdGuard {

    /** 出现这些文案说明这一层是直播类广告，继续等倒计时没有意义 */
    private val LIVE_AD_KEYS = listOf(
        "进入直播", "点击进入直播", "进入直播间", "看直播", "直播间", "正在直播",
        "直播中", "关注主播", "预约直播", "更多直播"
    )

    /** 出现这些文案说明这一层是下载/应用商店类广告 */
    private val DOWNLOAD_AD_KEYS = listOf(
        "立即下载", "立即安装", "下载安装", "去下载", "安装应用", "软件商店", "应用商店",
        "去应用商店", "安装包", "继续安装", "下载并安装"
    )

    /**
     * 终止这一层广告的按钮文案，按「语义越明确越优先」排序。
     * 「坚持退出」是部分广告把「跳过」包装后的文案，「×」放最后作为兜底。
     */
    private val CANCEL_KEYS = listOf(
        "取消", "暂不", "以后再说", "残忍拒绝", "放弃", "暂不打开", "不用了",
        "坚持退出", "退出广告", "关闭广告", "跳过广告", "跳过", "关闭", "×", "x"
    )

    /** 这些词出现在同一文案里说明是别的业务（取消订单等），不能当成关闭按钮 */
    private val CANCEL_FALSE = listOf(
        "取消订单", "取消关注", "取消收藏", "取消下载", "取消订票", "取消勾选", "取消选择"
    )

    /** 弹窗/跳转确认层特征：出现这些说明广告层已被新窗口覆盖 */
    private val POPUP_KEYS = listOf(
        "是否", "允许", "拒绝", "确定", "前往", "即将打开", "即将离开", "打开方式", "继续安装"
    )

    /** 广告条自带的角标文案 */
    private val AD_MARK_KEYS = listOf("广告", "反馈", "了解更多", "赞助")

    /** 倒计时语境（与 AdCountdown 保持一致，这里只用于判断"是否还在倒计时"） */
    private val COUNTDOWN_KEYS = listOf(
        "后可领取", "后可关闭", "后可跳过", "后可领", "后关闭", "秒后", "倒计时", "剩余"
    )

    /** 同一 key 的提示最小间隔（毫秒） */
    private const val NOTICE_GAP_MS = 30_000L

    /** 用户手动关闭后，同一 key 的静默期（毫秒） */
    private const val NOTICE_MUTE_MS = 120_000L

    private val lastNoticeAt = HashMap<String, Long>()
    private val mutedUntil = HashMap<String, Long>()

    // ------------------------------------------------------------------
    // 一、直播 / 下载类广告：优先点「取消」终止
    // ------------------------------------------------------------------

    /** 命中直播或下载类广告文案时返回命中的原文，否则 null */
    fun liveOrDownloadAd(items: List<OcrItem>): String? {
        if (items.isEmpty()) return null
        items.firstOrNull { item ->
            item.text.isNotBlank() && item.text.trim().length <= 20 &&
                (LIVE_AD_KEYS.any { k -> item.text.contains(k) } ||
                    DOWNLOAD_AD_KEYS.any { k -> item.text.contains(k) })
        }?.let { return it.text.trim() }
        return null
    }

    /** 这一层是否直播类广告 */
    fun isLiveAd(items: List<OcrItem>): Boolean =
        items.any { item -> LIVE_AD_KEYS.any { k -> item.text.contains(k) } }

    /**
     * 找出可点的「取消 / 暂不 / 坚持退出」按钮。
     *
     * 取文案最短、且不被业务词污染的那一条：广告里的取消按钮通常是 2~4 个字的独立文案，
     * 「×」位于右上角，两者都能终止这一层。
     */
    fun cancelButton(items: List<OcrItem>, vw: Int, vh: Int): OcrItem? {
        if (items.isEmpty()) return null
        val candidates = items.filter { item ->
            val text = item.text.trim()
            text.isNotEmpty() && text.length <= 8 &&
                CANCEL_KEYS.any { k -> text == k || text.contains(k) } &&
                CANCEL_FALSE.none { k -> text.contains(k) } &&
                item.cy >= vh * 0.05f && item.cy <= vh * 0.95f &&
                item.cx >= vw * 0.05f && item.cx <= vw * 0.98f
        }
        if (candidates.isEmpty()) return null
        return candidates.sortedWith(
            compareBy<OcrItem> { textRank(it.text) }
                .thenBy { it.text.trim().length }
                .thenByDescending { it.score }
                .thenByDescending { it.cy }
        ).firstOrNull()
    }

    private fun textRank(raw: String): Int {
        val text = raw.trim()
        CANCEL_KEYS.forEachIndexed { index, key ->
            if (text == key) return index
        }
        return CANCEL_KEYS.size + 1
    }

    /**
     * 取消按钮的点击坐标（归一化）：文案里带「×」时取框内右端，避免点到相邻的字。
     */
    fun cancelPointX(item: OcrItem, vw: Int): Float {
        val text = item.text.trim()
        val hasGlyph = text.endsWith("×") || text.endsWith("x") || text.endsWith("X")
        return if (hasGlyph && item.hasBox) item.rightAnchor(0.90f) else item.cx
    }

    // ------------------------------------------------------------------
    // 二、倒计时被提前打断 / 页面被覆盖
    // ------------------------------------------------------------------

    /**
     * 广告层是否已经不再成立（被弹窗覆盖、切到新页、广告条消失）。
     *
     * 判定条件：页面上既没有广告角标（广告/反馈）、也没有倒计时语境，
     * 但出现了弹窗/跳转确认类按钮 —— 这就是用户说的「剩余约 5 秒时直接弹出窗口」。
     * 一旦命中必须立即中断旧倒计时等待，不能再拿旧倒计时继续卡。
     */
    fun coveredByPopup(items: List<OcrItem>): String? {
        if (items.isEmpty()) return null
        val hasAdMark = items.any { item -> AD_MARK_KEYS.any { k -> item.text.contains(k) } }
        val hasCountdown = items.any { item -> COUNTDOWN_KEYS.any { k -> item.text.contains(k) } }
        if (hasAdMark || hasCountdown) return null
        return items.firstOrNull { item ->
            item.text.isNotBlank() && item.text.trim().length <= 10 &&
                POPUP_KEYS.any { k -> item.text.contains(k) }
        }?.text?.trim()
    }

    // ------------------------------------------------------------------
    // 三、倒计时长时间不归零的卡死降级
    // ------------------------------------------------------------------

    /**
     * 卡死判定。
     *
     * @param blocked AdCountdown.blocker() 的返回值（非 null 表示倒计时未归零）
     * @param adEnterAt 本次广告进入时间
     * @param limitMs 允许的最长等待（通常取 AutoConfig.adMaxWaitMs）
     * @return true = 已超过上限，调用方必须走降级路径（点取消 → 关闭 → 退出本轮）
     */
    fun stalled(blocked: String?, adEnterAt: Long, limitMs: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (blocked == null) return false
        if (adEnterAt <= 0L) return false
        return now - adEnterAt >= limitMs
    }

    // ------------------------------------------------------------------
    // 四、提示去重与节流
    // ------------------------------------------------------------------

    /**
     * 同一 key 的提示去重 + 节流。
     *
     * @return true = 本次允许输出；false = 已被去重（调用方不要重复 LogBus / Toast）
     */
    fun shouldNotice(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val mute = mutedUntil[key] ?: 0L
        if (now < mute) return false
        val last = lastNoticeAt[key] ?: 0L
        if (last > 0L && now - last < NOTICE_GAP_MS) return false
        lastNoticeAt[key] = now
        return true
    }

    /** 用户已手动处理（关掉弹窗 / 退出直播），同 key 静默一段时间，不再自动弹 */
    fun mute(key: String, now: Long = System.currentTimeMillis()) {
        mutedUntil[key] = now + NOTICE_MUTE_MS
    }

    /** 状态真正变化时清空静默，允许重新提示 */
    fun reset(key: String) {
        mutedUntil.remove(key)
        lastNoticeAt.remove(key)
    }

    /** 节流版日志：同一 key 在窗口内只输出一次 */
    fun notice(key: String, msg: String) {
        if (!shouldNotice(key)) return
        LogBus.warn(msg)
    }
}
