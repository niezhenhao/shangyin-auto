package com.shangyin.auto.core

/**
 * 网易云音乐场景的文本归一化与判定（v3.9.2 新增）。
 *
 * 与 QqText 结构一致，但所有阈值/文案取自 CloudConfig（网易云真机截图校准），
 * 并新增奖励弹窗判定 rewardPanelHit：网易云看广告回来后奖励弹窗会再次出现，
 * 弹窗里的「观看领奖励」既代表本轮到账，也是下一轮的入口。
 */
object CloudText {

    private val tailNoise = Regex("[×xX✕✖·•\\|丨\\[\\]【】()（）\\d:：!！.,，。]+$")
    private val headNoise = Regex("^[×xX✕✖·•\\|丨]+")
    private val dwellRegex = Regex("(?:浏览|观看|停留|体验)\\s*(\\d{1,3})\\s*秒")
    private val countdownRegex = Regex("\\d{1,3}\\s*秒")

    // v4.1.1：「免费听时长剩余」多种写法（解析必须用原文，norm 会把尾部数字当噪声剥掉）
    private val remainDayRegex = Regex("(\\d{1,2})\\s*天\\s*(\\d{1,2})\\s*时\\s*(\\d{1,3})\\s*分")
    private val remainHourRegex = Regex("(\\d{1,2})\\s*时\\s*(\\d{1,3})\\s*分")
    private val remainMinSecRegex = Regex("(\\d{1,3})\\s*分\\s*(\\d{1,2})\\s*秒")
    private val remainClockRegex = Regex("(\\d{1,3}):(\\d{2})")
    private val remainOnlyMinRegex = Regex("(?:剩余|还剩)\\s*(\\d{1,3})\\s*分")

    fun norm(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        var s = raw.trim().replace(" ", "").replace("\u3000", "")
        s = headNoise.replace(s, "")
        s = tailNoise.replace(s, "")
        s = s.replace("领収", "领取").replace("领职", "领取").replace("领敢", "领取")
        s = s.replace("観", "观").replace("看", "看").replace("勵", "励")
        s = s.replace("関", "关").replace("閉", "闭").replace("矙", "看")
        s = s.replace("颇咼", "最高").replace("頒", "领")
        return s
    }

    /** 模糊匹配：完全相等 / 目标被包含（长度相近）/ 目标每个字都出现 */
    fun match(recognized: String, target: String): Boolean {
        val a = norm(recognized)
        val b = norm(target)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a.length > 12) return false
        // 付费 / 黑胶开通类按钮永远不能成为点击目标（防止误点扣费按钮导致卡死）；
        // 例外：识别文本与目标词完全一致时放行
        if (a != b && isPayDanger(a)) return false
        if (CloudConfig.excludeKeys.any { it in a && it !in b }) return false
        if (a == b) return true
        if (b in a && a.length <= b.length + 2) return true
        val hit = b.count { it in a }
        return hit >= b.length && kotlin.math.abs(a.length - b.length) <= 2
    }

    /** 返回命中的特征词，没有返回 null */
    fun hitMarker(text: String, markers: List<String>): String? {
        val n = norm(text)
        if (n.isEmpty()) return null
        for (m in markers) {
            if (norm(m) in n) return m
        }
        return null
    }

    fun hitMarker(items: List<OcrItem>, markers: List<String>): String? {
        for (it in items) {
            val hit = hitMarker(it.text, markers)
            if (hit != null) return hit
        }
        return null
    }

    /** 从「点击跳转APP停留8秒」里解析出需要停留的秒数，解析不到返回 0 */
    fun parseDwellSeconds(items: List<OcrItem>): Int {
        var best = 0
        for (it in items) {
            val s = norm(it.text)
            val m = dwellRegex.find(s)
            if (m != null) {
                val v = m.groupValues[1].toIntOrNull() ?: continue
                if (v in 1..180 && v > best) best = v
            }
        }
        return best
    }

    /** 广告页强度：2=强特征（跳转 CTA / 跳过 / 倒计时），1=弱特征，0=不是广告页 */
    fun adStrength(items: List<OcrItem>): Int {
        var weak = 0
        for (it in items) {
            val s = norm(it.text)
            if (s.isEmpty()) continue
            if (jumpCtaHit(s)) return 2
            if ("广告" in s && ("跳过" in s || "↓" in s || "▽" in s)) return 2
            if (countdownRegex.containsMatchIn(s) || "跳过广告" in s) return 2
            if ("广告" in s || "赞助" in s || "推广" in s) weak = 1
        }
        return weak
    }

    fun isAdPage(items: List<OcrItem>): Boolean = adStrength(items) > 0

    /** 任务列表页特征命中 */
    fun taskPageHit(items: List<OcrItem>): String? = hitMarker(items, CloudConfig.taskPageMarkers)

    /** 任务列表页特征计分：命中「观看领奖励 / 去观看 / 看视频」等 ≥2 次即判定为任务页 */
    fun taskListScore(items: List<OcrItem>): Int {
        var score = 0
        for (it in items) {
            val s = norm(it.text)
            if (s.isEmpty() || s.length > 24) continue
            if (CloudConfig.taskListKeys.any { it in s }) {
                score++
            } else if (countdownRegex.containsMatchIn(s) && ("浏览" in s || "观看" in s)) {
                score++
            }
            if (score >= 3) return score
        }
        return score
    }

    fun isTaskListPage(items: List<OcrItem>): Boolean = taskListScore(items) >= 2

    /**
     * 找广告/已获得页右上角图形「×」：只认原始文本里带 × 符号且位于屏幕顶部 22% 的条目，
     * 因为这些行常被识别成「广告丨×」这种宽框，点击必须落在框内右侧的 × 字形上。
     */
    fun closeGlyphHit(items: List<OcrItem>, screenHeight: Int): OcrItem? {
        if (screenHeight <= 0) return null
        return items.filter { it.cy <= screenHeight * 0.22f && it.text.any { c -> c in CloudConfig.closeGlyphChars } }
            .filter { it.hasBox }
            .maxByOrNull { it.right }
    }

    /** OCR 原文含 × 符号（norm 会把尾部 × 当噪声剥掉，故此处用原文判定） */
    fun hasGlyphChar(text: String?): Boolean =
        !text.isNullOrEmpty() && text.any { c -> c in CloudConfig.closeGlyphChars }

    /** 奖励到账 / 可继续领奖特征命中（任意位置） */
    fun successHit(items: List<OcrItem>): OcrItem? {
        for (it in items) {
            if (hitMarker(it.text, CloudConfig.successMarkers) != null) return it
        }
        return null
    }

    /**
     * 网易云奖励弹窗判定：命中 successMarkers 且落在奖励弹窗区域内、且不含付费危险词。
     * 该弹窗出现即代表「上一轮看广告已到账，可以继续领下一轮」。
     * 左侧「赢全天畅听」含付费危险词，会被 isPayDanger 直接排除，绝不会被当作到账信号。
     */
    fun rewardPanelHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items.asSequence()
            .filter { CloudConfig.REWARD_CARD.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item -> hitMarker(item.text, CloudConfig.successMarkers) != null }
            .maxByOrNull { it.cy }
    }

    /** 系统跳转弹窗文案特征 */
    fun sysDialogHit(items: List<OcrItem>): String? = hitMarker(items, CloudConfig.sysDialogMarkers)

    /** 广告页「进入落地页查看详情 / 点击跳转APP停留N秒」CTA */
    fun jumpCtaHit(text: String): Boolean {
        val s = norm(text)
        if (s.isEmpty()) return false
        for (m in CloudConfig.jumpCtaMarkers) {
            if (norm(m) in s) return true
        }
        return false
    }

    /** 直播间误入判定：顶部区域出现「关注 / 更多直播」 */
    fun isLiveTop(text: String, cy: Float, screenHeight: Int): Boolean {
        if (screenHeight <= 0) return false
        if (cy > screenHeight * CloudConfig.LIVE_TOP_RATIO) return false
        val n = norm(text)
        return CloudConfig.liveKeys.any { it in n }
    }

    // ------------------------------------------------------------------
    // v4.1.0：开屏广告 + 三张截图阶段识别
    // ------------------------------------------------------------------

    /** 开屏广告页特征命中（第 1 张截图：「跳过 4」「滑动或点击」） */
    fun splashPageHit(items: List<OcrItem>): String? = hitMarker(items, CloudConfig.splashMarkers)

    /**
     * 开屏广告右上角「跳过 N」按钮（第 1 张截图）。
     * 文案归一化后倒计时数字被当作尾部噪声剥掉，剩「跳过」；
     * 必须落在 SPLASH_SKIP 条带内，且不含任何付费危险词。
     */
    fun splashSkipHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items.asSequence()
            .filter { CloudConfig.SPLASH_SKIP.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item ->
                val n = norm(item.text)
                n.isNotEmpty() && n.length <= 8 &&
                    ("跳过" in n || "关闭广告" in n || "点击跳过" in n)
            }
            .maxByOrNull { it.cx }
    }

    /** 开屏广告右上角图形「×」：原始文本带 × 且落在 SPLASH_CLOSE 条带内 */
    fun splashGlyphHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items
            .filter { it.hasBox && hasGlyphChar(it.text) }
            .filter { CloudConfig.SPLASH_CLOSE.contains(it.cx, it.cy, w, h) }
            .maxByOrNull { it.right }
    }

    /**
     * 第 2 / 3 张截图的阶段目标，严格按截图顺序返回，避免跳步：
     * ① 免费听页「看视频，点亮拼图」（FREE_LISTEN_CARD 内）
     * ② 广告任务页「看广告 免费听」主按钮（AD_WATCH_BTN 内）
     * 用子串包含判定，兼容 OCR 把「看视频，点亮拼图」识别成带标点的长句。
     */
    fun stageTargetHit(items: List<OcrItem>, w: Int, h: Int): Pair<String, OcrItem>? {
        if (w <= 0 || h <= 0) return null
        val puzzle = items.asSequence()
            .filter { CloudConfig.FREE_LISTEN_CARD.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item ->
                val n = norm(item.text)
                n.isNotEmpty() && ("点亮拼图" in n || "看视频" in n)
            }
            .maxByOrNull { it.score }
        if (puzzle != null) return CloudConfig.STEP_PUZZLE to puzzle

        val watch = items.asSequence()
            .filter { CloudConfig.AD_WATCH_BTN.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item ->
                val n = norm(item.text)
                n.isNotEmpty() && ("看广告" in n || "看视频" in n) && ("免费" in n || "听" in n)
            }
            .maxByOrNull { it.score }
        if (watch != null) return CloudConfig.STEP_WATCH_AD to watch
        return null
    }

    // ------------------------------------------------------------------
    // v4.1.1：免费听入口、剩余时长核对、第二个「领30分钟」
    // ------------------------------------------------------------------

    /**
     * 首页顶部「免费听」tab（第 1 张截图 / 录屏实测中心约 0.65,0.09）。
     * 只认短文案（≤5 字）且含「免费听」，并排除「免费听时长剩余」「免费听歌还剩 26:25」
     * 「拼图得24小时免费听」等长句，避免把卡片标题当成 tab 点击。
     */
    fun freeTabHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items.asSequence()
            .filter { CloudConfig.FREE_TAB.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item ->
                val raw = item.text.replace(" ", "").replace("\u3000", "")
                val n = norm(item.text)
                n.isNotEmpty() && n.length <= 5 && "免费听" in n &&
                    CloudConfig.freeTabExcludeKeys.none { it in raw }
            }
            .maxByOrNull { it.score }
    }

    /**
     * 免费听页「领30分钟」领取按钮（第 4 张截图：0.80,0.25）。
     * 必须同时满足：落在 CLAIM_30 热区、文案含「领」且含「30」、不含付费危险词。
     * 首页「领90分钟」因数字不同被排除，广告任务页「+30分钟」因落在 AD_TASK_CLAIM 列外被排除。
     */
    fun claim30Hit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items.asSequence()
            .filter { CloudConfig.CLAIM_30.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item ->
                val n = norm(item.text)
                if (n.isEmpty() || n.length > 10) return@filter false
                if ("领30分钟" in n) return@filter true
                "领" in n && "30" in n && "分钟" in n
            }
            .maxByOrNull { it.score }
    }

    /** 免费听页特征命中（剩余时长 / 领30分钟 / 点亮拼图） */
    fun freeTabPageHit(items: List<OcrItem>): String? = hitMarker(items, CloudConfig.freeTabPageKeys)

    /**
     * 开屏关闭后的「就绪」判定：主界面特征词、顶部「免费听」tab、或免费听页特征任一命中，
     * 才算真正脱离开屏页，避免关闭瞬间就进入业务点击而空转。
     */
    fun splashReadyHit(items: List<OcrItem>, w: Int, h: Int): String? {
        hitMarker(items, CloudConfig.mainPageMarkers)?.let { return it }
        freeTabHit(items, w, h)?.let { return it.text }
        freeTabPageHit(items)?.let { return it }
        return null
    }

    /**
     * 「免费听时长剩余」解析：返回剩余总秒数，解析不到返回 -1。
     * 支持「00天01时43分」「1时43分」「43分20秒」「免费听歌还剩26:25」「剩余30分」。
     */
    fun parseRemainSeconds(items: List<OcrItem>, w: Int, h: Int): Int {
        var best = -1
        for (it in items) {
            if (w > 0 && h > 0 && !CloudConfig.REMAIN_TIME.contains(it.cx, it.cy, w, h)) continue
            val s = it.text.replace(" ", "").replace("\u3000", "").replace("\n", "")
            if (s.isEmpty()) continue
            var sec = -1
            remainDayRegex.find(s)?.let { m ->
                val d = m.groupValues[1].toIntOrNull() ?: 0
                val hr = m.groupValues[2].toIntOrNull() ?: 0
                val mi = m.groupValues[3].toIntOrNull() ?: 0
                sec = d * 86400 + hr * 3600 + mi * 60
            }
            if (sec < 0) remainHourRegex.find(s)?.let { m ->
                val hr = m.groupValues[1].toIntOrNull() ?: 0
                val mi = m.groupValues[2].toIntOrNull() ?: 0
                sec = hr * 3600 + mi * 60
            }
            if (sec < 0) remainMinSecRegex.find(s)?.let { m ->
                val mi = m.groupValues[1].toIntOrNull() ?: 0
                val sc = m.groupValues[2].toIntOrNull() ?: 0
                sec = mi * 60 + sc
            }
            if (sec < 0) remainClockRegex.find(s)?.let { m ->
                val mi = m.groupValues[1].toIntOrNull() ?: 0
                val sc = m.groupValues[2].toIntOrNull() ?: 0
                sec = mi * 60 + sc
            }
            if (sec < 0) remainOnlyMinRegex.find(s)?.let { m ->
                val mi = m.groupValues[1].toIntOrNull() ?: 0
                sec = mi * 60
            }
            if (sec > best) best = sec
        }
        return best
    }

    /** 剩余秒数 → 「X天X时X分」可读文案（日志用） */
    fun fmtRemain(sec: Int): String {
        if (sec < 0) return "未识别"
        val d = sec / 86400
        val hr = (sec % 86400) / 3600
        val mi = (sec % 3600) / 60
        val sc = sec % 60
        return if (d > 0) "${d}天${hr}时${mi}分" else if (hr > 0) "${hr}时${mi}分" else "${mi}分${sc}秒"
    }

    // ------------------------------------------------------------------
    // 付费墙终止态：只点「取消」，绝不点任何黑胶开通/付费按钮
    // ------------------------------------------------------------------

    /** 付费 / 黑胶开通类文案：命中即视为危险目标，任何规则都不得点击 */
    fun isPayDanger(raw: String?): Boolean {
        val n = norm(raw)
        if (n.isEmpty()) return false
        return CloudConfig.payDangerKeys.any { it in n }
    }

    /**
     * v4.1.1：上音自身界面识别。
     * 启动瞬间 / 网易云被切走后，采集画面仍是上音主界面，
     * 其中的模块说明文案（含「开通黑胶」「开通会员」）会被 quotaHit 误判成付费弹窗。
     * 命中 ≥2 条特征词才判定，避免网易云页面里偶发出现单个同名词造成误杀。
     */
        /**
     * v4.1.1 修复：判断画面里是否有网易云自身的页面证据。
     * 上音的悬浮窗会叠在网易云之上，OCR 同时读到两边文字，
     * 因此只有「上音文案命中」而「无任何网易云页面证据」时才认定停在上音界面。
     */
    fun cloudPageEvidence(items: List<OcrItem>): Boolean {
        val keys = CloudConfig.mainPageMarkers + CloudConfig.freeListenMarkers +
            CloudConfig.adWatchMarkers + CloudConfig.freeTabPageKeys + CloudConfig.taskPageMarkers
        for (it in items) {
            val n = norm(it.text)
            if (n.isEmpty()) continue
            if (keys.any { it in n }) return true
            if (CLOUD_EXTRA_KEYS.any { it in n }) return true
        }
        return false
    }

    private val CLOUD_EXTRA_KEYS = listOf("心动", "云贝", "播客", "推荐", "我的", "搜索", "关注", "畅听", "歌单", "播放")

    fun selfAppHit(items: List<OcrItem>): Boolean {
        var hits = 0
        for (it in items) {
            val n = norm(it.text)
            if (n.isEmpty()) continue
            if (CloudConfig.selfAppKeys.any { k -> k in n }) {
                hits++
                if (hits >= 2) return true
            }
        }
        return false
    }

    /** 黑胶会员付费弹窗命中：文案命中 quotaMarkers 且位于弹窗区域内 */
    fun quotaHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        // v4.1.1：上音自身界面的说明文案不算付费弹窗
        if (selfAppHit(items)) return null
        for (it in items) {
            val n = norm(it.text)
            if (n.isEmpty()) continue
            if (CloudConfig.quotaMarkers.none { it in n }) continue
            if (!CloudConfig.QUOTA_DIALOG.contains(it.cx, it.cy, w, h)) continue
            return it
        }
        return null
    }

    /**
     * 付费弹窗里唯一允许点击的「取消」按钮：
     * 必须落在 [CloudConfig.QUOTA_CANCEL] 热区内、文案匹配取消类目标、且不含任何付费文案。
     */
    fun quotaCancelHit(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        if (w <= 0 || h <= 0) return null
        return items.asSequence()
            .filter { CloudConfig.QUOTA_CANCEL.contains(it.cx, it.cy, w, h) }
            .filter { !isPayDanger(it.text) }
            .filter { item -> CloudConfig.quotaCancelTargets.any { t -> match(item.text, t) } }
            .maxByOrNull { it.cy }
    }
}
