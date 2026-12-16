package com.shangyin.auto.core

import kotlin.math.abs

/**
 * 汽水音乐（免费听歌模式）页面的文字判定（v3.8.0 新增）。
 *
 * 录屏实测特征（576x1280，采集帧归一化坐标）：
 * - 广告页顶部左侧固定为「广告」（x≈0.14, y≈0.059），中间为「反馈」，
 *   右侧为「领取成功 ×」整行（OCR 会把 × 和文字粘在一起，框中心落在 0.849，
 *   真正的 × 字形在 x≈0.908~0.927、y≈0.054~0.063，即整行右端）。
 *   旧逻辑把「领取成功」当普通目标点击框中心，等于点在「领取」二字上，
 *   广告永远关不掉——这正是「广告看完右上角 X 没被点击」的直接原因。
 * - 「领取成功」只是广告 SDK 的奖励角标，不代表奖励面板已经弹出，
 *   因此收尾必须分两步：先看有没有面板可领，再决定点 × 关闭。
 */
object QishuiText {

    /** 顶部广告条特征词 */
    private val adKeys = listOf("广告", "反馈")

    /** 广告已结束 / 奖励已到账的角标文字（不含 × 时由 closeTextHit 单独处理 ×） */
    private val adDoneKeys = listOf(
        "领取成功", "已领取", "已获得", "广告已结束", "广告结束", "观看完成", "浏览完成", "恭喜获得"
    )

    /** 关闭类文字 */
    private val closeKeys = listOf("关闭广告", "关闭", "跳过广告", "跳过", "知道了", "完成", "收下")

    /** 奖励面板可点击文案，按优先级排列 */
    private val panelClaims = listOf(
        "领取奖励", "立即领取", "点击领取", "开心收下", "立即收下", "收下", "领取"
    )

    /** 面板里表示「继续/再看一次」的次要按钮 */
    private val panelContinue = listOf("继续观看", "再看一个", "继续收听")

    /** 面板线索词（用于判定「有没有浮层」） */
    private val panelHints = listOf(
        "领取奖励", "立即领取", "点击领取", "开心收下", "收下", "继续观看",
        "再看一个", "恭喜", "已获得", "免费听歌", "免费畅听", "分钟"
    )

    /**
     * 广告播完后的「结果页 / 落地页」文案。
     * v4.1.9：命中这些文案时说明广告已播完并进入结果页，必须先点右上角 × 关闭广告页，
     * 绝不能再点「领取奖励」等按钮，否则会直接跳走而广告页一直没关。
     */
    private val resultPageKeys = listOf(
        "领取奖励", "立即领取", "点击领取", "开心收下", "立即收下",
        "立即打开", "立即下载", "恭喜获得", "免费听"
    )

    private val glyphChars = charArrayOf('×', '✕', '✖', '╳', 'x', 'X', '✗', '☓')

    /**
     * 广告落地页专属的外跳按钮文案。
     * v4.1.9：顶部广告条/角标都没认出来时，只靠这一组区分「广告落地页」与 App 自己的免费听页面，
     * 避免把 App 内的「领取奖励」入口误判成广告页而不去点。
     */
    private val landingKeys = listOf(
        "立即打开", "立即下载", "了解详情", "去逛逛", "去下载", "点击查看", "查看详情"
    )

    /** 顶部广告条区域（占屏幕高度的比例） */
    private const val TOP_RATIO = 0.12f

    fun isTop(cy: Float, frameHeight: Int): Boolean =
        frameHeight > 0 && cy <= frameHeight * TOP_RATIO

    /** 是否处于广告页（顶部出现广告条特征） */
    fun isAdPage(items: List<OcrItem>, frameHeight: Int): Boolean = items.any { item ->
        isTop(item.cy, frameHeight) && adKeys.any { k -> TextMatch.match(item.text, k) }
    }

    /** 是否出现「广告已结束 / 奖励已到账」角标 */
    fun adDoneHit(items: List<OcrItem>, frameHeight: Int): Boolean = items.any { item ->
        isTop(item.cy, frameHeight) && adDoneKeys.any { k -> TextMatch.match(item.text, k) }
    }

    /** 原始文本里是否直接带 × 字形 */
    fun hasGlyphChar(text: String): Boolean = text.any { c -> glyphChars.contains(c) }

    /**
     * 顶部关闭文字命中。
     * 优先级：带 × 字形的行 > 「关闭广告 / 跳过广告」 > 「关闭 / 知道了 / 完成」。
     * 只允许顶部区域，避免误点内容区的同名字样。
     */
    fun closeTextHit(items: List<OcrItem>, frameHeight: Int): OcrItem? {
        val top = items.filter { isTop(it.cy, frameHeight) }
        if (top.isEmpty()) return null
        val byGlyph = top.filter { hasGlyphChar(it.text) }.maxByOrNull { it.score }
        if (byGlyph != null) return byGlyph
        for (key in closeKeys) {
            val hit = top.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        return null
    }

    /**
     * 计算关闭文字的点击点：含 × 的宽框取框内右端（× 字形所在处），
     * 纯文字按钮取框中心。避免「领取成功 ×」把点击点落在「领取」二字上。
     */
    fun closePointX(item: OcrItem, frameWidth: Int): Float {
        if (frameWidth <= 0) return item.cx
        if (hasGlyphChar(item.text) && item.hasBox) {
            // v4.1.9：× 字形实测在宽框右端 0.90~0.93 之间，取 0.94 更贴近 × 中心，避免点到「成功」二字
            return item.rightAnchor(0.94f)
        }
        return item.cx
    }

    /**
     * 奖励面板：中央浮层里出现领取/收下/继续观看类文案。
     * 排除倒计时类（含「秒」「后可领取」「第」）与任务行（「去浏览」「去观看」）。
     */
    fun rewardPanelHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false
        return items.any { item ->
            val cy = item.cy / frameHeight
            val cx = item.cx / frameWidth
            cy in 0.15f..0.92f && cx in 0.05f..0.95f && isPanelLine(item.text)
        }
    }

    /** 面板里优先点击的领取按钮 */
    fun panelClaimHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): OcrItem? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val inPanel = items.filter {
            val cy = it.cy / frameHeight
            val cx = it.cx / frameWidth
            cy in 0.15f..0.92f && cx in 0.05f..0.95f
        }
        for (key in panelClaims) {
            val hit = inPanel.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        for (key in panelContinue) {
            val hit = inPanel.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        return null
    }

    /**
     * 广告播完后进入的「结果页 / 落地页」。
     * v4.1.9：命中即说明广告已播完并切到结果页（如「第19日免费听 + 领取奖励 + 立即打开」），
     * 此时必须优先点右上角 × 关闭广告页，不允许直接领取跳走。
     * 只看上半屏到中部（0.12~0.95），顶部「领取成功 ×」角标行本身不算结果页。
     */
    fun resultPageHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false
        return items.any { item ->
            val cy = item.cy / frameHeight
            val cx = item.cx / frameWidth
            if (cy < 0.12f || cy > 0.95f || cx < 0.05f || cx > 0.95f) return@any false
            val n = TextMatch.normalize(item.text)
            if (n.isEmpty() || AutoConfig.excludeKeys.any { it in n }) return@any false
            resultPageKeys.any { it in n }
        }
    }

    /**
     * 广告落地页命中（严格判据）。
     * v4.1.9：只在页面出现「立即打开 / 立即下载 / 了解详情」这类外跳按钮时成立，
     * 用于顶部广告条未被识别、但页面其实还是广告落地页的场景，此时必须先点右上角 × 关闭。
     */
    fun landingPageHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false
        return items.any { item ->
            val cy = item.cy / frameHeight
            val cx = item.cx / frameWidth
            if (cy < 0.12f || cy > 0.95f || cx < 0.05f || cx > 0.95f) return@any false
            val n = TextMatch.normalize(item.text)
            if (n.isEmpty() || AutoConfig.excludeKeys.any { it in n }) return@any false
            landingKeys.any { it in n }
        }
    }

    private fun isPanelLine(raw: String): Boolean {
        val n = TextMatch.normalize(raw)
        if (n.isEmpty()) return false
        if (AutoConfig.excludeKeys.any { it in n }) return false
        if (n.startsWith("去浏览") || n.startsWith("去观看") || n.startsWith("去下载")) return false
        // v4.1.9：结果页文案（领取奖励/立即打开等）不再视为奖励浮层，避免抢在关闭广告前点领取
        if (resultPageKeys.any { it in n }) return false
        if (hasGlyphChar(raw) && n.length <= 2) return false
        return panelHints.any { it in n }
    }

    /** 画面签名：抽样像素，用于判定广告是否还在播放（画面在动）*/
    fun frameSignature(frame: android.graphics.Bitmap, gridX: Int = 12, gridY: Int = 20): Long {
        var sig = 0L
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0) return 0L
        var bit = 0
        for (gy in 0 until gridY) {
            for (gx in 0 until gridX) {
                val px = (w - 1).coerceAtLeast(0) * gx / gridX
                val py = (h - 1).coerceAtLeast(0) * gy / gridY
                val c = runCatching { frame.getPixel(px, py) }.getOrDefault(0)
                val lum = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                if (lum > 128) sig = sig or (1L shl bit)
                bit++
                if (bit >= 62) return sig
            }
        }
        return sig
    }

    /** 两帧签名差异度（0~1） */
    fun signatureDiff(a: Long, b: Long): Float {
        if (a == 0L && b == 0L) return 0f
        var changed = 0
        for (i in 0 until 62) {
            val x = (a shr i) and 1L
            val y = (b shr i) and 1L
            if (x != y) changed++
        }
        return changed / 62f
    }

    /** 面板文案是否「离点击点很近」（容差校验，避免跨区域误点） */
    fun near(x: Float, y: Float, targetX: Float, targetY: Float, tolerance: Float): Boolean =
        abs(x - targetX) <= tolerance && abs(y - targetY) <= tolerance

    // ------------------------------------------------------------------
    // v3.9.3 新增：会员期数到账（第 30 日畅听）识别
    // ------------------------------------------------------------------

    /**
     * 「第 30 日畅听」类到账文案关键词。
     *
     * 汽水音乐的看广告奖励是按天累计的，领到第 30 日后会弹
     * 「恭喜获得第30日畅听」（也可能写作「恭喜获得第30天畅听」「已获得 30 日畅听」）。
     * 此时账号已经拿到整月畅听，再继续点只会白白消耗广告与时间，
     * 因此命中即进入终止态，不再点击任何按钮。
     */
    val memberDaysKeys = listOf(
        "第30日畅听", "第30天畅听", "恭喜获得第30", "获得30日畅听", "获得30天畅听",
        "第 30 日畅听", "30日畅听", "30天畅听", "畅听30天", "畅听30日"
    )

    /**
     * 是否是「第 N 日畅听」到账文案。先用关键词快速命中，
     * 再用正则兜住文案微调（第30日 / 第三十日 / 第 30 天），两侧必须带「畅听」或「获得」，
     * 避免把「免费听时长30天」这种入口文案误判成到账提示。
     */
    fun memberDaysLine(raw: String): Boolean {
        val n = TextMatch.normalize(raw)
        if (n.isEmpty()) return false
        if (!n.contains("畅听") && !n.contains("获得") && !n.contains("领取")) return false
        if (memberDaysKeys.any { it in n }) return true
        if (MANY_DAYS_REGEX.containsMatchIn(n)) return true
        return false
    }

    /** OCR 全量条目中查找「第 30 日畅听」到账文案 */
    fun memberDaysHit(items: List<OcrItem>): OcrItem? =
        items.filter { memberDaysLine(it.text) }.maxByOrNull { it.score }

    private val MANY_DAYS_REGEX = Regex("第\\s*(30|三十)\\s*[日天]")

    // ------------------------------------------------------------------
    // v4.2.1 新增：入口导航（福利 → 免费听时长）与结果页「领取奖励」
    // ------------------------------------------------------------------

    /** 底部导航栏纵向起点（占屏高）：只在这一区间里找「福利」标签 */
    private const val NAV_BOTTOM_RATIO = 0.88f

    /** 底部导航「福利」标签文案 */
    private val welfareTabKeys = listOf("福利")

    /** 福利页特征词（进入福利中心后一定会出现） */
    private val welfarePageKeys =
        listOf("福利中心", "免费听时长", "免费听歌时长", "去签到", "提现", "兑换VIP")

    /** 福利页里的「免费听时长」入口文案 */
    private val freeListenKeys = listOf("免费听时长", "免费听歌时长", "免费听")

    /** 「免费听时长」入口旁的按钮（点标题没生效时改点它） */
    private val freeListenActionKeys =
        listOf("领时长", "去签到", "去领取", "立即领取", "看视频", "去观看")

    /** 底部导航栏「福利」标签命中（只在底部导航区里找，避免命中福利页标题） */
    fun welfareTabHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): OcrItem? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val bottom = items.filter { it.cy / frameHeight >= NAV_BOTTOM_RATIO }
        if (bottom.isEmpty()) return null
        return bottom
            .filter { item -> welfareTabKeys.any { it == TextMatch.normalize(item.text) } }
            .maxByOrNull { it.score }
    }

    /** 是否已在福利页（出现福利中心 / 免费听时长等特征） */
    fun welfarePageHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false
        return items.any { item ->
            val cy = item.cy / frameHeight
            if (cy < 0.03f || cy > NAV_BOTTOM_RATIO) return@any false
            val n = TextMatch.normalize(item.text)
            n.isNotEmpty() && welfarePageKeys.any { it in n }
        }
    }

    /** 「免费听时长」入口命中（只看福利页内容区，排除底部导航） */
    fun freeListenEntryHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): OcrItem? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val body = bodyItems(items, frameWidth, frameHeight)
        for (key in freeListenKeys) {
            val hit = body.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        return null
    }

    /** 「免费听时长」入口旁的按钮命中（点标题无效时改点按钮） */
    fun freeListenActionHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): OcrItem? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val body = bodyItems(items, frameWidth, frameHeight)
        for (key in freeListenActionKeys) {
            val hit = body.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        return null
    }

    /** 是否已进入看广告界面（广告条 / 领取成功角标 / 领取奖励结果页都算） */
    fun adEntryHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameHeight > 0 && (isAdPage(items, frameHeight) || adDoneHit(items, frameHeight))) return true
        return resultPageHit(items, frameWidth, frameHeight)
    }

    /**
     * v4.2.1：结果页上的「领取奖励」按钮。
     * 与奖励浮层不同，结果页按钮可能落在整屏中下部（真机截图「领取奖励」在 y≈0.53、x=0.50），
     * 这里放宽到 0.10~0.95，并排除倒计时/期数类文案与带 × 的关闭行，避免点到顶部角标。
     */
    fun resultClaimHit(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): OcrItem? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val body = items.filter {
            val cy = it.cy / frameHeight
            val cx = it.cx / frameWidth
            cy in 0.10f..0.95f && cx in 0.05f..0.95f
        }.filter { item ->
            val n = TextMatch.normalize(item.text)
            n.isNotEmpty() && !AutoConfig.excludeKeys.any { it in n } && !hasGlyphChar(item.text)
        }
        for (key in panelClaims) {
            val hit = body.filter { TextMatch.match(it.text, key) }.maxByOrNull { it.score }
            if (hit != null) return hit
        }
        return null
    }

    /** 页面内容区条目（纵向 0.05~导航栏上沿，横向 0.03~0.97） */
    private fun bodyItems(items: List<OcrItem>, frameWidth: Int, frameHeight: Int): List<OcrItem> =
        items.filter {
            val cy = it.cy / frameHeight
            val cx = it.cx / frameWidth
            cy in 0.05f..NAV_BOTTOM_RATIO && cx in 0.03f..0.97f
        }
}
