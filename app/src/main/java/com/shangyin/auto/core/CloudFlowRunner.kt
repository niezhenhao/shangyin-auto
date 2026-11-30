package com.shangyin.auto.core

import android.content.Context
import android.graphics.Bitmap
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * v4.1.2 测试版：网易云音乐真实业务路径自动化。
 *
 * 业务流程（与真机实测一致）：
 * 1. 启动网易云 → 跳过开屏广告；
 * 2. 首页进入「免费听」→ 免费听页（Activity: IconChangeDefaultAlias）；
 * 3. 优先处理「拼图得24小时免费听」（已全部点亮 / 明天再来 → 跳过）；
 * 4. 点「领30分钟」→ 广告列表页（CloudMusicRNActivity）→ 点 +30 分钟广告卡；
 * 5. 广告页处理：荣耀确认框点「拒绝」、淘宝/京东连发返回不导航、华为 PPSActivity 等自动关闭、
 *    挽留弹窗点「狠心离开」、停留时长优先读「点击后停留N秒」缺省 12s；
 * 6. 回免费听页用「免费听时长剩余」前后对比判定到账，未到账重试 1 次；
 * 7. 两轮完成后回到「领30分钟」继续，无限循环直到每日次数上限或用户停止。
 *
 * 执行层通过 [UiDriver] 抽象，无障碍 / Shizuku 两条通道共用本状态机，
 * 日志统一带「[通道名]」前缀，界面可切换后立即生效。
 */
class CloudFlowRunner(
    private val context: Context,
    private val capture: ScreenCapture?,
    @Suppress("unused") private val ocr: OcrEngine?,
    private val dryRun: Boolean
) {

    private val driver: UiDriver = ChannelPref.create(context)

    private val screenW: Int = context.resources.displayMetrics.widthPixels
    private val screenH: Int = context.resources.displayMetrics.heightPixels

    private var puzzleHandled = false
    private val shotStages = HashSet<String>()

    // ===================== 主流程 =====================

    suspend fun run() {
        SampleCollector.focusChannel = driver.name
        log("执行通道准备：界面选择=${ChannelPref.labelOf(ChannelPref.get(context))}，实际驱动=${driver.name}")
        if (!driver.ready()) {
            halt("${driver.name}通道不可用：请开启无障碍服务，或启动并授权 Shizuku 后重试")
            return
        }
        ok("网易云真实流程开始（启动→跳过开屏→免费听→拼图优先→领30分钟→循环）")
        try {
            if (!ensureCloud()) {
                halt("网易云启动失败：前台一直没有切到 $PKG")
                return
            }
            skipSplash()
            if (!enterFreePage()) {
                halt("未能进入「免费听」页，已停止（可切换通道后重试）")
                return
            }
            mainLoop()
        } catch (t: Throwable) {
            err("运行异常：${t.message}")
        } finally {
            SampleCollector.finish(context)
            RunnerState.stop()
        }
    }

    private suspend fun mainLoop() {
        val maxRounds = if (dryRun) 3 else Int.MAX_VALUE
        val maxClaims = if (dryRun) 4 else 40
        var claims = 0
        var failStreak = 0

        while (currentCoroutineContext().isActive) {
            awaitResume()
            if (RunnerState.rounds >= maxRounds) {
                ok("模拟模式已完成 $maxRounds 轮，结束")
                return
            }
            val nodes = driver.nodes()
            if (nodes.isEmpty()) {
                delay(700)
                continue
            }

            if (!freePageVisible(nodes)) {
                warn("当前不在免费听页（${driver.focus().label}），尝试返回")
                if (!backToFreePage()) enterFreePage()
                delay(500)
                continue
            }

            if (limitHint(nodes)) {
                halt("页面提示领取次数已达上限，今日免费听次数已用完")
                return
            }

            // 1) 拼图优先（只尝试一次，避免死循环）
            if (!puzzleHandled) {
                handlePuzzle()
                continue
            }

            // 2) 领30分钟
            if (claims >= maxClaims) {
                halt("已连续尝试 $maxClaims 次领取仍未成功，停止（可能已达每日上限或页面改版）")
                return
            }
            claims++
            val r = claimRound()
            when {
                r.ok -> {
                    failStreak = 0
                    RunnerState.rounds++
                    ok("第 ${RunnerState.rounds} 轮完成：${r.msg}")
                    if (RunnerState.rounds == 2) {
                        log("已完成两轮，按业务要求回到「领30分钟」入口继续无限循环")
                    }
                }
                r.limit -> {
                    halt("领取被拒：${r.msg}，判定今日次数已用完")
                    return
                }
                else -> {
                    failStreak++
                    warn("本轮未成功（${r.msg}），连续失败 $failStreak 次")
                    if (failStreak >= 3) {
                        halt("连续 3 轮未成功：${r.msg}，停止")
                        return
                    }
                }
            }
            delay(1200)
        }
    }

    // ===================== 启动 / 开屏 =====================

    private suspend fun ensureCloud(): Boolean {
        val fg = driver.focus()
        if (fg.pkg == PKG) {
            log("网易云已在前台（${fg.label}）")
            return true
        }
        log("启动网易云（${driver.name}通道）")
        driver.launch(PKG)
        val deadline = System.currentTimeMillis() + 25000
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val f = driver.focus()
            if (f.pkg == PKG) {
                ok("网易云已在前台：${f.label}")
                return true
            }
            delay(700)
        }
        return driver.focus().pkg == PKG
    }

    private suspend fun skipSplash() {
        val start = System.currentTimeMillis()
        var cornerTried = false
        var outOfAppSince = 0L
        while (System.currentTimeMillis() - start < 15000 && currentCoroutineContext().isActive) {
            val fg = driver.focus()
            if (fg.pkg != PKG) {
                // 开屏可能被第三方广告页接管
                if (outOfAppSince == 0L) outOfAppSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - outOfAppSince > 5000) {
                    warn("开屏被 ${fg.label} 接管，发返回")
                    driver.back()
                    outOfAppSince = 0L
                }
                delay(400)
                continue
            }
            outOfAppSince = 0L
            val ns = driver.nodes()
            if (ns.isEmpty()) {
                delay(400)
                continue
            }
            if (freePageVisible(ns) || homeVisible(ns)) {
                log("开屏结束（${(System.currentTimeMillis() - start) / 1000}s）")
                return
            }
            val skip = find(ns, "跳过", "Skip", "关闭广告")
            if (skip != null) {
                ok("开屏广告 → 点「${skip.text}」")
                sampleWithShot("splash", "点跳过 ${skip.cx},${skip.cy}", "", ns)
                tapNode(skip, "跳过开屏")
                delay(1000)
                continue
            }
            if (!cornerTried && System.currentTimeMillis() - start > 3000) {
                cornerTried = true
                tapAt(screenW - screenW / 12, screenH / 18, "开屏右上角兜底")
                delay(800)
                continue
            }
            delay(400)
        }
        warn("开屏阶段超时 15s，继续后续流程")
    }

    // ===================== 免费听页 =====================

    private suspend fun enterFreePage(): Boolean {
        val deadline = System.currentTimeMillis() + 45000
        var launched = false
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            awaitResume()
            val ns = driver.nodes()
            if (ns.isEmpty()) {
                delay(500)
                continue
            }
            if (freePageVisible(ns)) {
                ok("已进入免费听页")
                return true
            }
            val entry = ns.firstOrNull {
                it.text.contains("免费听") && !it.text.contains("时长") && !it.text.contains("剩余") && !isDanger(it.text)
            }
            if (entry != null) {
                ok("首页命中「${entry.text}」入口")
                sampleWithShot("free_entry", "点免费听入口 ${entry.cx},${entry.cy}", "", ns)
                tapNode(entry, "进入免费听")
                if (waitFreePage(8000)) {
                    ok("已进入免费听页")
                    return true
                }
            }
            if (!launched) {
                warn("首页未找到「免费听」入口，直接启动免费听页 Activity")
                driver.launchComponent(PKG, FREE_ACT)
                launched = true
                if (waitFreePage(9000)) {
                    ok("已通过 Activity 直达免费听页")
                    return true
                }
                continue
            }
            delay(600)
        }
        return freePageVisible(driver.nodes())
    }

    private suspend fun waitFreePage(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            if (freePageVisible(driver.nodes())) return true
            delay(400)
        }
        return false
    }

    private suspend fun backToFreePage(): Boolean {
        repeat(5) {
            val ns = driver.nodes()
            if (freePageVisible(ns)) return true
            val leave = ns.firstOrNull { it.text.contains("狠心离开") }
            if (leave != null) {
                tapNode(leave, "点「狠心离开」")
                delay(900)
            } else if (!dryRun) {
                driver.back()
                delay(700)
            } else {
                delay(300)
            }
        }
        if (freePageVisible(driver.nodes())) return true
        log("返回后仍未到免费听页，直接启动免费听 Activity")
        driver.launchComponent(PKG, FREE_ACT)
        delay(2500)
        return freePageVisible(driver.nodes())
    }

    // ===================== 拼图（优先级最高） =====================

    private suspend fun handlePuzzle() {
        val nodes = driver.nodes()
        val entry = nodes.firstOrNull { it.text.contains("拼图") && !isDanger(it.text) }
        if (entry == null) {
            log("免费听页无「拼图得24小时免费听」入口，跳过拼图")
            puzzleHandled = true
            return
        }
        val done = nodes.any { n -> PUZZLE_DONE.any { n.text.contains(it) } }
        if (done) {
            log("拼图任务已点亮 / 已完成（${PUZZLE_DONE.first { d -> nodes.any { it.text.contains(d) } }}），按优先级跳过")
            puzzleHandled = true
            return
        }
        warn("拼图未完成，优先处理「${entry.text}」")
        sampleWithShot("puzzle_entry", "进入拼图 ${entry.cx},${entry.cy}", "拼图优先级最高", nodes)
        tapNode(entry, "进入拼图")
        delay(2500)

        val deadline = System.currentTimeMillis() + PUZZLE_MS
        var taps = 0
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            awaitResume()
            val ns = driver.nodes()
            if (freePageVisible(ns)) break
            val action = find(ns, "立即领取", "一键拼图", "开始拼图", "立即拼图", "领取奖励", "收下")
            if (action != null && taps < 6) {
                taps++
                tapNode(action, "拼图页操作")
                delay(1500)
                continue
            }
            delay(700)
        }
        puzzleHandled = true
        sampleWithShot("puzzle_done", "拼图阶段结束", "操作 $taps 次", driver.nodes())
        if (taps == 0) {
            warn("拼图页未识别到可点按钮（玩法可能为手动拼图），本次跳过，不影响后续领时长")
        }
        if (!backToFreePage()) enterFreePage()
    }

    // ===================== 领30分钟 =====================

    private data class RoundResult(val ok: Boolean, val msg: String, val limit: Boolean = false)


    /** 反复确认回到免费听页（广告列表页/广告页残留时多退几次） */
    private suspend fun settleToFreePage(): Boolean {
        repeat(3) {
            if (backToFreePage() && freePageVisible(driver.nodes())) return true
            delay(800)
        }
        driver.launchComponent(PKG, FREE_ACT)
        delay(2500)
        return freePageVisible(driver.nodes())
    }

    private suspend fun claimRound(): RoundResult {
        var r = claim30()
        if (!r.ok && !r.limit) {
            warn("未到账，按规则重试 1 次")
            delay(1500)
            settleToFreePage()
            r = claim30(minStayMs = RETRY_STAY_MS)
        }
        return r
    }

    private suspend fun claim30(minStayMs: Long = DEFAULT_STAY_MS): RoundResult {
        val nodes = driver.nodes()
        val btn = nodes.firstOrNull {
            val t = it.text.replace(" ", "")
            (t.contains("领30分钟") || t.contains("领30分") || (t.contains("30分钟") && !t.contains("剩余") && !t.contains("+30"))) &&
                !isDanger(it.text)
        }
        if (btn == null) {
            warn("免费听页未找到「领30分钟」按钮")
            return RoundResult(false, "未找到「领30分钟」按钮")
        }
        val before = readRemain(nodes) ?: readRemainStable(tries = 3, gapMs = 500L)
        sampleWithShot("claim_click", "点「领30分钟」 ${btn.cx},${btn.cy}", "领取前剩余=${fmtRemain(before)}", nodes)
        tapNode(btn, "点「领30分钟」")

        if (dryRun) return RoundResult(true, "模拟：不执行真实点击")

        if (!waitAdList(12000)) {
            val ns = driver.nodes()
            if (limitHint(ns)) return RoundResult(false, "页面提示领取次数已达上限", limit = true)
            warn("点击后 12s 内未进入广告列表页")
            backToFreePage()
            return RoundResult(false, "未进入广告列表页")
        }
        ok("已进入广告列表页")
        if (!clickAdCard()) {
            warn("广告列表页未点到广告卡")
            backToFreePage()
            return RoundResult(false, "未点到广告卡")
        }
        val stay = handleAdPage(minStayMs)
        if (!settleToFreePage()) warn("未能确认回到免费听页，仍尝试读取剩余时长")
        val after = readRemainStable(tries = 8, gapMs = 1000L)
        val msg = "广告停留 ${stay / 1000}s，剩余 ${fmtRemain(before)} → ${fmtRemain(after)}"
        if (before != null && after != null && after - before >= 15 * 60) {
            ok("领取成功：$msg（净增 ${(after - before) / 60} 分钟）")
            sampleWithShot("claim_done", "领取成功", msg, driver.nodes())
            return RoundResult(true, msg)
        }
        if (before == null || after == null) {
            // 时长读不到时以「回到免费听页 + 广告停留达标」作为弱判据，且不触发重试
            if (stay >= DEFAULT_STAY_MS) {
                warn("未能读取剩余时长，按停留达标判定本轮完成：$msg")
                return RoundResult(true, "${msg}（时长文案未读到，按停留判定）")
            }
        }
        if (after != null && before != null && after - before < 15 * 60 && stay >= DEFAULT_STAY_MS) {
            return RoundResult(false, "$msg（停留达标但时长未增加）")
        }
        return RoundResult(false, msg)
    }

    private suspend fun waitAdList(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val fg = driver.focus()
            val act = fg.activity ?: ""
            if (fg.pkg == PKG && (act.contains("CloudMusicRNActivity") || act.contains(".rn."))) {
                sampleWithShot("ad_list", "广告列表页 ${fg.label}", "通过 Activity 判定", driver.nodes())
                return true
            }
            val ns = driver.nodes()
            if (ns.any { it.text.contains("+30分钟") } || ns.any { it.text.contains("+60分钟") } ||
                ns.any { it.text.contains("点击后停留") }
            ) {
                sampleWithShot("ad_list", "广告列表页 ${fg.label}", "通过文案判定", ns)
                return true
            }
            delay(400)
        }
        return false
    }

    private suspend fun clickAdCard(): Boolean {
        val ns = driver.nodes()
        val cards = ns.filter { it.text.contains("+30分钟") || it.text.contains("+60分钟") }
        val target = cards.maxByOrNull { it.cy }
        if (target != null) {
            sampleWithShot("ad_card", "广告卡文案 ${target.text} @${target.cx},${target.cy}", "", ns)
            tapAt(target.cx, target.cy, "点广告卡「${target.text}」")
            if (waitAdPage(6000)) return true
            tapAt(target.cx, target.cy - screenH / 16, "广告卡上移重试")
            if (waitAdPage(6000)) return true
        }
        // 真机实测固定落点（1200x2652 → 0.532h / 0.894h）
        for (ratio in listOf(0.532f, 0.894f)) {
            tapAt((screenW * 0.5f).toInt(), (screenH * ratio).toInt(), "广告卡兜底落点 ${(ratio * 100).toInt()}%")
            if (waitAdPage(6000)) return true
        }
        return false
    }

    private suspend fun waitAdPage(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val fg = driver.focus()
            val pkg = fg.pkg
            val act = fg.activity ?: ""
            if (pkg != null && pkg != PKG) return true
            if (pkg == PKG && adPageByActivity(act)) return true
            delay(350)
        }
        return false
    }

    // ===================== 广告页处理 =====================

    private suspend fun handleAdPage(minStayMs: Long = DEFAULT_STAY_MS): Long {
        val start = System.currentTimeMillis()
        // 未到账重试时要求更长停留（真实广告常需 30s 播完才计奖）
        val limit = start + maxOf(AD_MAX_MS, minStayMs + 30_000L)
        var requiredMs = minStayMs
        var thirdSeen = false
        var backCount = 0
        var honorRejected = 0
        var sampled = false

        while (System.currentTimeMillis() < limit && currentCoroutineContext().isActive) {
            awaitResume()
            val fg = driver.focus()
            val pkg = fg.pkg.orEmpty()
            val act = fg.activity.orEmpty()
            val nodes = driver.nodes()

            staySecsFrom(nodes)?.let { sec ->
                if (sec * 1000L > requiredMs) requiredMs = sec * 1000L
            }

            if (!sampled && nodes.isNotEmpty()) {
                sampled = true
                sampleWithShot(
                    "ad_page",
                    "广告页 ${fg.label}",
                    "要求停留 ${requiredMs / 1000}s，跳第三方=$thirdSeen",
                    nodes
                )
            }

            when {
                pkg == HONOR_PKG -> {
                    val deny = nodes.firstOrNull { it.text.trim() == "拒绝" } ?: nodes.firstOrNull { it.text.contains("拒绝") }
                    if (nodes.any { it.text.contains("想要打开") } && deny != null && honorRejected < 3) {
                        honorRejected++
                        ok("荣耀「想要打开」确认框 → 点「拒绝」（不跳第三方）")
                        sampleWithShot("honor_confirm", "点拒绝 ${deny.cx},${deny.cy}", "", nodes)
                        tapNode(deny, "点「拒绝」")
                        delay(500)
                        continue
                    }
                    delay(350)
                    continue
                }

                pkg == TAOBAO_PKG || pkg == JD_PKG -> {
                    if (!thirdSeen) {
                        thirdSeen = true
                        warn("已跳第三方 $pkg：不导航，连发返回（0.3s 间隔，最多 5 次）")
                        sampleWithShot("third_party", "第三方落地页 $pkg", act, nodes)
                    }
                    if (backCount < 5) {
                        backCount++
                        driver.back()
                        delay(300)
                    }
                    delay(200)
                    continue
                }

                pkg == HWID_PKG && act.contains("PPSActivity") -> {
                    if (!thirdSeen) {
                        thirdSeen = true
                        log("华为 PPSActivity 广告页：等待其自动关闭，不做任何操作")
                        sampleWithShot("huawei_pps", "PPSActivity", act, nodes)
                    }
                    delay(500)
                    continue
                }

                pkg == PKG -> {
                    val leave = nodes.firstOrNull { it.text.contains("狠心离开") }
                    if (leave != null) {
                        warn("挽留弹窗 → 点「狠心离开」（绝不点「继续观看 / 完成广告任务」）")
                        sampleWithShot("retain_dialog", "点狠心离开 ${leave.cx},${leave.cy}", "", nodes)
                        tapNode(leave, "点「狠心离开」")
                        delay(900)
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - start
                    if (freePageVisible(nodes) && elapsed >= requiredMs) return elapsed
                    if (adPageByActivity(act) && elapsed >= requiredMs && backCount < 7) {
                        backCount++
                        driver.back()
                        delay(600)
                        continue
                    }
                    if (elapsed >= requiredMs + 3000 && backCount < 8 && !freePageVisible(nodes)) {
                        backCount++
                        driver.back()
                        delay(700)
                        continue
                    }
                    delay(350)
                    continue
                }

                else -> {
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed >= requiredMs + 4000 && backCount < 6) {
                        backCount++
                        driver.back()
                        delay(500)
                        continue
                    }
                    delay(400)
                    continue
                }
            }
        }
        val stay = System.currentTimeMillis() - start
        if (stay >= AD_MAX_MS) warn("广告页处理超过 ${AD_MAX_MS / 1000}s，强制结束本轮回")
        return stay
    }

    // ===================== 工具方法 =====================

    private suspend fun awaitResume() {
        while (RunnerState.paused && currentCoroutineContext().isActive) delay(300)
    }

    private suspend fun tapNode(node: UiNode, tag: String) {
        if (isDanger(node.text)) {
            warn("命中危险区「${node.text}」，已拦截不点击")
            return
        }
        tapAt(node.cx, node.cy, "$tag「${node.text}」")
    }

    private suspend fun tapAt(x: Int, y: Int, tag: String) {
        if (x <= 0 || y <= 0 || x > screenW || y > screenH) {
            warn("坐标越界，跳过点击：$tag ($x,$y)")
            return
        }
        if (dryRun) {
            log("模拟点击：$tag ($x,$y)")
            return
        }
        val done = driver.tap(x, y)
        RunnerState.clicks++
        RunnerState.lastHit = tag
        if (done) log("点击：$tag ($x,$y)") else warn("点击失败：$tag ($x,$y)")
        delay(600)
    }

    private fun isDanger(text: String): Boolean = DANGER.any { text.contains(it) }

    private fun find(nodes: List<UiNode>, vararg keys: String): UiNode? =
        nodes.firstOrNull { n -> keys.any { n.text.contains(it) } && !isDanger(n.text) }

    private fun freePageVisible(nodes: List<UiNode>): Boolean {
        if (nodes.isEmpty()) return false
        if (nodes.any { it.text.contains("免费听时长剩余") }) return true
        val claim = nodes.any { it.text.replace(" ", "").contains("领30分钟") }
        val puzzle = nodes.any { it.text.contains("拼图") }
        return claim && puzzle
    }

    private fun homeVisible(nodes: List<UiNode>): Boolean {
        val tab = nodes.count { it.cy > screenH * 0.9f }
        if (tab < 2) return false
        val hasHome = nodes.any { it.text.trim() == "首页" }
        val hasMine = nodes.any { it.text.trim() == "我的" }
        return hasHome && hasMine
    }

    private fun limitHint(nodes: List<UiNode>): Boolean =
        nodes.any { n -> LIMIT_WORDS.any { n.text.contains(it) } }

    private fun adPageByActivity(act: String): Boolean =
        act.contains("AdEmbedBrowser") || act.contains("PPSActivity") || act.contains("AdActivity")

    private fun staySecsFrom(nodes: List<UiNode>): Int? {
        for (n in nodes) {
            val m = STAY_REGEX.find(n.text) ?: continue
            val s = m.groupValues[1].toIntOrNull() ?: continue
            if (s in 3..120) return s
        }
        return null
    }

    /**
     * 读取「免费听时长剩余」。
     *
     * 真机实测（1200x2652）该区域是分行布局：文案「免费听时长剩余」下方一行，
     * 数字节点（02 / 12 / 50）与单位节点（天 / 时 / 分）各自独立，y 有轻微错位。
     * 因此按 y 分带取数字与单位、各自按 x 排序后逐个配对，
     * 避免把整页文本拼在一起误命中「拼图得24小时免费听」「0天」等无关文案。
     */
    private fun readRemain(nodes: List<UiNode>): Int? {
        if (nodes.isEmpty()) return null
        // 1) 底部播放条浮层单文本「免费听剩余2天12小时」优先（最干净）
        nodes.firstOrNull { it.text.contains("免费听剩余") }?.let { n ->
            parseDuration(n.text.replace(" ", ""))?.let { return it }
        }
        val anchor = nodes.firstOrNull { it.text.contains("免费听时长") }
        if (anchor != null) {
            val below = nodes.filter { it.text.isNotBlank() && it.cy > anchor.cy + 20 && it.cy <= anchor.cy + 260 }
            val nums = below.filter { NUM_ONLY.matches(it.text.trim()) }.sortedBy { it.cx }
            val units = below.filter { it.text.trim() in UNIT_TEXTS }.sortedBy { it.cx }
            if (nums.isNotEmpty() && nums.size == units.size) {
                var total = 0
                nums.zip(units).forEach { (n, u) ->
                    val v = n.text.trim().toIntOrNull() ?: 0
                    total += when (u.text.trim()) {
                        "天" -> v * 86400
                        "时", "小时" -> v * 3600
                        else -> v * 60
                    }
                }
                if (total in 1..(60 * 86400)) return total
            }
            // 2) 锚点下方区域按坐标拼接后再解析
            parseDuration(below.sortedWith(compareBy({ it.cy }, { it.cx })).joinToString(" ") { it.text })?.let { return it }
        }
        // 3) 兜底：只取短文本且含时间单位的节点，避免整页拼接误判
        val cand = nodes.filter {
            it.text.length <= 12 && (it.text.contains("天") || it.text.contains("时") || it.text.contains("分"))
        }
        return parseDuration(cand.sortedWith(compareBy({ it.cy }, { it.cx })).joinToString(" ") { it.text })
    }

    /** 连续多次尝试读取剩余时长，直到读到或超时 */
    private suspend fun readRemainStable(tries: Int = 6, gapMs: Long = 800L): Int? {
        repeat(tries) {
            readRemain(driver.nodes())?.let { return it }
            delay(gapMs)
        }
        return null
    }

    private fun parseDuration(text: String): Int? {
        if (text.isBlank()) return null
        var total = 0
        var found = false
        DAY_REGEX.find(text)?.let {
            total += it.groupValues[1].toInt() * 86400
            found = true
        }
        HOUR_REGEX.find(text)?.let {
            total += it.groupValues[1].toInt() * 3600
            found = true
        }
        MIN_REGEX.find(text)?.let {
            total += it.groupValues[1].toInt() * 60
            found = true
        }
        if (!found) return null
        if (total <= 0 || total > 60 * 86400) return null
        return total
    }

    private fun fmtRemain(sec: Int?): String {
        if (sec == null) return "未读到"
        val d = sec / 86400
        val h = (sec % 86400) / 3600
        val m = (sec % 3600) / 60
        return buildString {
            if (d > 0) append("${d}天")
            if (h > 0) append("${h}小时")
            append("${m}分")
        }
    }

    private fun textsOf(nodes: List<UiNode>): List<String> = nodes.map { it.text }

    private fun sampleWithShot(stage: String, action: String, note: String, nodes: List<UiNode>) {
        if (!SampleCollector.enabled(context)) return
        val bmp: Bitmap? = if (shotStages.add(stage)) runCatching { capture?.grab() }.getOrNull() else null
        SampleCollector.record(
            context = context,
            stage = stage,
            action = action,
            focus = driver.focus(),
            texts = textsOf(nodes),
            note = note,
            frame = bmp
        )
        if (bmp != null) runCatching { capture?.releaseFrame(bmp) }
    }

    private fun halt(message: String) {
        err(message)
        RunnerState.haltNotice = message
        RunnerState.message = message
        RunnerState.mode = RunnerState.Mode.IDLE
    }

    private fun tag(): String = "[${driver.name}通道] "
    private fun log(msg: String) = LogBus.info(tag() + msg)
    private fun ok(msg: String) = LogBus.ok(tag() + msg)
    private fun warn(msg: String) = LogBus.warn(tag() + msg)
    private fun err(msg: String) = LogBus.error(tag() + msg)

    private companion object {
        const val PKG = "com.netease.cloudmusic"
        const val FREE_ACT = ".activity.IconChangeDefaultAlias"
        const val HONOR_PKG = "com.hihonor.systemmanager"
        const val TAOBAO_PKG = "com.taobao.taobao"
        const val JD_PKG = "com.jingdong.app.mall"
        const val HWID_PKG = "com.huawei.hwid"

        const val DEFAULT_STAY_MS = 12000L

        /** 未到账重试时要求的最短停留：真实广告多数要播满 30s 才计入奖励 */
        const val RETRY_STAY_MS = 30_000L
        const val AD_MAX_MS = 120000L
        const val PUZZLE_MS = 20000L

        /** 危险区硬拦截：任何含这些词的节点永不点击 */
        val DANGER = listOf(
            "去开通", "开通黑胶", "领云贝", "赢全天畅听",
            "开通会员", "立即开通", "立即续费", "支付", "开通VIP"
        )

        /** 拼图已完成判据 */
        val PUZZLE_DONE = listOf("已全部点亮", "明天再来", "已完成", "今日已拼完", "已点亮")

        /** 每日次数上限判据 */
        val LIMIT_WORDS = listOf("次数已用完", "次数已达上限", "领取次数已达上限", "今日已领完", "领取次数已满", "今日次数已用完", "明日再来领取")

        val STAY_REGEX = Regex("点击后停留\\s*(\\d+)\\s*秒")

        /** 纯数字节点（用于「02 天 12 时 50 分」分行布局配对） */
        val NUM_ONLY = Regex("^\\d{1,3}$")

        /** 时长单位节点 */
        val UNIT_TEXTS = setOf("天", "时", "小时", "分")
        val DAY_REGEX = Regex("(\\d+)\\s*天")
        val HOUR_REGEX = Regex("(\\d+)\\s*(?:小时|时)")
        val MIN_REGEX = Regex("(\\d+)\\s*分")
    }
}
