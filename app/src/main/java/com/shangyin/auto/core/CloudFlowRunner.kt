package com.shangyin.auto.core

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * v4.1.3 正式版：网易云音乐真实业务路径自动化，支持新旧两套界面（V1 / V2）自动判定。
 *
 * 业务流程（与真机实测一致）：
 * 1. 启动网易云 → 跳过开屏广告；
 * 2. 进入免费听页（Activity: IconChangeDefaultAlias）：V1 走首页「免费听」入口，
 *    V2 走顶部「领福利」tab；两版入口互相兜底；
 * 3. 按版本分支：
 *    - V1（旧版）：优先处理「拼图得24小时免费听」→ 点「领30分钟」→ 广告卡「+30/+60 分钟」；
 *    - V2（新版）：无拼图任务 → 点「领时长」→ 广告卡「6/7/8 天免费听」；
 * 4. 广告页处理：荣耀确认框点「拒绝」、淘宝/京东连发返回不导航、华为 PPSActivity 等自动关闭、
 *    挽留弹窗点「狠心离开」、停留时长优先读「点击后停留N秒 / 点击并停留N秒」缺省 12s；
 *    「进入落地页查看详情」等导航型按钮一律不点，停留达标后点右上角关闭；
 * 5. 回免费听页用「免费听时长剩余」前后对比判定到账，未到账重试 1 次；
 * 6. 两轮完成后回到领时长入口继续，无限循环直到每日次数上限或用户停止。
 *
 * 版本判定完全依据界面文案特征（见 [CloudProfile]），不读取应用版本号；
 * 判定失败回退版本 1 并记录日志，主界面与日志均显示本轮命中的版本。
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

    // ===================== 版本识别（v4.1.3） =====================

    /** 本轮命中的网易云界面版本；null 表示尚未判定 */
    @Volatile
    private var version: CloudVersion? = null

    /** 版本是否已确认（高置信） */
    private var versionLocked = false

    /**
     * v4.1.6：本轮是否走过「继续观看」→ 第二个广告的双广告链路。
     * 走完后回到「领30分钟」页面需要再点一次领取入口继续（领取或进入下一轮）。
     */
    private var dualAdChainHit = false

    // ===================== 主流程 =====================

    suspend fun run() {
        SampleCollector.focusChannel = driver.name
        log("执行通道准备：界面选择=${ChannelPref.labelOf(ChannelPref.get(context))}，实际驱动=${driver.name}")
        if (!driver.ready()) {
            halt("${driver.name}通道不可用：请开启无障碍服务，或启动并授权 Shizuku 后重试")
            return
        }
        ok("网易云真实流程开始（启动→跳过开屏→版本判定→免费听→领取→循环）")
        log("版本自适应：旧版=V1（拼图+领30分钟），新版=V2（领福利tab+领时长+天为单位奖励），按界面特征自动判定")
        try {
            if (!ensureCloud()) {
                // v4.2.0：ensureCloud 内部已给出具体原因（未安装 / 手动启动超时），这里只在兜底时补一条
                if (RunnerState.haltNotice.isBlank()) halt("网易云启动失败：前台一直没有切到 $PKG")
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
                // 空节点多为页面切换瞬时，500ms 后重抓即可（原 700ms 固定等待）
                delay(500)
                continue
            }

            if (!freePageVisible(nodes)) {
                warn("当前不在免费听页（${driver.focus().label}），尝试返回")
                if (!backToFreePage()) enterFreePage()
                // 短轮询等页面就绪，替代固定 500ms 等待
                waitFreePage(PHASE_BACK_MS)
                continue
            }
            ensureVersion(nodes, "主循环")

            if (limitHint(nodes)) {
                halt("页面提示领取次数已达上限，今日免费听次数已用完")
                return
            }

            // 1) 拼图优先（只尝试一次，避免死循环）
            if (!puzzleHandled) {
                handlePuzzle()
                continue
            }

            // 2) 领取（V1 点「领30分钟」，V2 点「领时长」，由 claimButton 按版本选择）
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
                        log("已完成两轮，按业务要求回到「${claimLabel(version ?: CloudVersion.V1)}」入口继续无限循环")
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
            // 轮次间隔从 1200ms 缩短到 600ms：下一轮起手会重新抓节点判定，无需长等待
            delay(600)
        }
    }

    // ===================== 启动 / 开屏 =====================

    private suspend fun ensureCloud(): Boolean {
        val fg = driver.focus()
        if (isCloudForeground(fg.pkg)) {
            log("网易云已在前台（${fg.label}）")
            return true
        }
        // v4.2.0：放开式识别实际安装的包名（主包名精确 → 前缀变体 → Shizuku 兜底），兼容渠道变体包
        val app = AppFinder.resolve(context, Platform.CLOUD)
        if (app == null) {
            warn("未检测到网易云音乐（主包名 $PKG）：请先安装后再启动")
            halt("网易云音乐未安装：请安装后重试")
            return false
        }
        if (app.variant) log("识别到网易云渠道变体包名：${app.pkg}（版本 ${app.versionText}）")
        log("启动网易云（${driver.name}通道，${app.pkg} 版本 ${app.versionText}）")
        driver.launch(app.pkg)
        if (awaitCloudForeground(AUTO_LAUNCH_WAIT_MS)) {
            ok("网易云已在前台，开始跳过开屏")
            return true
        }
        // v4.2.0：自动拉起未成功（进程没起来 / 前台判定失败）→ 不再反复拉起，转手动启动引导，
        // 让用户自己打开网易云（此时开屏广告还在），脚本接管后续流程
        warn("未能自动拉起网易云（当前前台：${driver.focus().label}），转为手动启动引导")
        guideManualLaunch()
        if (awaitCloudForeground(MANUAL_LAUNCH_WAIT_MS)) {
            ok("已检测到网易云在前台，脚本接管后续流程（跳过开屏 → 免费听）")
            return true
        }
        halt("手动启动等待超时（${MANUAL_LAUNCH_WAIT_MS / 1000} 秒）：请手动打开网易云音乐后重新启动")
        return false
    }

    /** 前台包名是否属于网易云（兼容变体包名） */
    private fun isCloudForeground(pkg: String?): Boolean =
        pkg != null && AppFinder.matchPkg(Platform.CLOUD, pkg)

    /** 轮询等待网易云切到前台 */
    private suspend fun awaitCloudForeground(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val f = driver.focus()
            if (isCloudForeground(f.pkg)) {
                log("网易云已在前台：${f.label}")
                return true
            }
            delay(700)
        }
        return isCloudForeground(driver.focus().pkg)
    }

    /** 手动启动引导：日志 + Toast + 悬浮条同步提示，不消耗开屏广告 */
    private fun guideManualLaunch() {
        val msg = "请手动打开「网易云音乐」：保持开屏广告原样，脚本会自动接管跳过开屏与后续免费听流程"
        warn(msg)
        RunnerState.lastHit = "等待手动打开网易云"
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private suspend fun skipSplash() {
        val start = System.currentTimeMillis()
        var cornerTried = false
        var outOfAppSince = 0L
        // v4.2.0：是否见过开屏广告的任何特征（跳过 / 关闭广告 / 广告字样）
        var adSignal = false
        while (System.currentTimeMillis() - start < 15000 && currentCoroutineContext().isActive) {
            val fg = driver.focus()
            if (!isCloudForeground(fg.pkg)) {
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
            if (find(ns, "广告", "跳过", "Skip", "关闭广告") != null) adSignal = true
            val skip = find(ns, "跳过", "Skip", "关闭广告")
            if (skip != null) {
                ok("开屏广告 → 点「${skip.text}」")
                sampleWithShot("splash", "点跳过 ${skip.cx},${skip.cy}", "", ns)
                tapNode(skip, "跳过开屏")
                delay(1000)
                continue
            }
            if (!cornerTried && adSignal && System.currentTimeMillis() - start > 3000) {
                cornerTried = true
                tapAt(screenW - screenW / 12, screenH / 18, "开屏右上角兜底")
                delay(800)
                continue
            }
            // v4.2.0：本次没有开屏广告（既无跳过按钮、也无任何广告特征）→ 不干等，直接进免费听页流程
            if (!adSignal && System.currentTimeMillis() - start > NO_SPLASH_WAIT_MS) {
                log("未检测到开屏广告（本次无开屏），直接进入免费听页流程")
                return
            }
            delay(400)
        }
        // v4.2.0：开屏阶段没跟上也不代表流程失败，明确告知后继续，绝不因找不到开屏页卡住或退出
        if (adSignal) warn("开屏阶段到 15s 上限仍未关闭广告，继续进入免费听页流程")
        else log("开屏阶段未发现广告（无开屏场景），继续进入免费听页流程")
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
                ensureVersion(ns, "免费听页")
                ok("已进入免费听页")
                return true
            }
            ensureVersion(ns, "入口页")
            val entry = entryCandidates(ns).firstOrNull()
            if (entry != null) {
                ok("命中「${entry.text}」入口（当前判定：${(version ?: CloudVersion.V1).label}）")
                sampleWithShot(
                    "free_entry",
                    "点入口 ${entry.cx},${entry.cy}",
                    "命中版本 ${(version ?: CloudVersion.V1).shortLabel}",
                    ns
                )
                tapNode(entry, "进入免费听")
                if (waitFreePage(8000)) {
                    ensureVersion(driver.nodes(), "免费听页")
                    ok("已进入免费听页")
                    return true
                }
            }
            if (!launched) {
                warn("未找到可用领时长入口（已尝试 V1「免费听」与 V2「领福利」），直接启动免费听页 Activity")
                driver.launchComponent(PKG, FREE_ACT)
                launched = true
                if (waitFreePage(9000)) {
                    ensureVersion(driver.nodes(), "免费听页")
                    ok("已通过 Activity 直达免费听页")
                    return true
                }
                continue
            }
            delay(600)
        }
        return freePageVisible(driver.nodes())
    }

    /**
     * 入口候选：据当前判定版本决定优先顺序，两版入口互相兜底。
     * - V2（新版）：顶部导航「领福利」tab 优先，其次「领时长」，最后旧版「免费听」文案入口；
     * - V1（旧版）：首页「免费听」入口优先，其次领时长按钮；
     * - 未判定：先按两版通用顺序尝试，命中任一入口后再由 [ensureVersion] 落定版本。
     */
    private fun entryCandidates(nodes: List<UiNode>): List<UiNode> {
        val v2Tab = nodes.filter { it.text.replace(" ", "").contains("领福利") && !isDanger(it.text) }
        val v1Entry = nodes.filter {
            it.text.contains("免费听") && !it.text.contains("时长") && !it.text.contains("剩余") && !isDanger(it.text)
        }
        val claimEntry = nodes.filter {
            val t = it.text.replace(" ", "")
            (t.contains("领时长") || t.contains("领30分钟") || t.contains("领30分")) && !isDanger(it.text)
        }
        val ordered = when (version) {
            CloudVersion.V2 -> v2Tab + claimEntry + v1Entry
            CloudVersion.V1 -> v1Entry + claimEntry + v2Tab
            null -> v1Entry + v2Tab + claimEntry
        }
        return ordered.distinctBy { "${it.text}@${it.cx},${it.cy}" }
    }

    /**
     * 判定当前网易云界面版本（V1 旧版 / V2 新版）。
     *
     * - 已高置信判定 → 直接返回，不再重复判定；
     * - 之前是低置信回退结果 → 若本次命中强特征且与旧结论不同，则纠正并记录；
     * - 首次判定失败（两版特征都未命中）→ 回退版本 1 并写 warning 日志。
     */
    private fun ensureVersion(nodes: List<UiNode>, stage: String): CloudVersion {
        val cur = version
        if (cur != null && versionLocked) return cur
        val r = CloudProfile.detect(nodes)
        if (cur == null) {
            version = r.version
            versionLocked = r.confident
            RunnerState.cloudVersion = r.version.label
            if (r.confident) {
                ok("网易云版本判定：${r.version.label}｜${r.reason}（阶段：$stage）")
            } else {
                warn("网易云版本判定失败（${r.reason}，阶段：$stage）→ 回退 ${r.version.label} 继续")
            }
            return r.version
        }
        if (r.confident && r.version != cur) {
            warn("网易云版本纠正：${cur.label} → ${r.version.label}｜${r.reason}（阶段：$stage）")
            version = r.version
            versionLocked = true
            RunnerState.cloudVersion = r.version.label
        }
        return version ?: cur
    }


    private suspend fun waitFreePage(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            if (freePageVisible(driver.nodes())) return true
            delay(POLL_IDLE_MS)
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
                // 用短轮询替代固定长等待（v4.1.4 提速，页面就位即刻继续）
                if (waitFreePage(PHASE_BACK_MS)) return true
            } else if (!dryRun) {
                driver.back()
                if (waitFreePage(PHASE_BACK_MS)) return true
            } else {
                delay(300)
            }
        }
        if (freePageVisible(driver.nodes())) return true
        log("返回后仍未到免费听页，直接启动免费听 Activity")
        driver.launchComponent(PKG, FREE_ACT)
        if (waitFreePage(2500)) return true
        return freePageVisible(driver.nodes())
    }

    // ===================== 拼图（优先级最高） =====================

    private suspend fun handlePuzzle() {
        val nodes = driver.nodes()
        val ver = ensureVersion(nodes, "拼图任务")
        val entry = nodes.firstOrNull { it.text.contains("拼图") && !isDanger(it.text) }
        if (entry == null) {
            if (ver == CloudVersion.V2) {
                log("${ver.label}：无「拼图得24小时免费听」任务（新版已下线），直接进入领时长流程")
            } else {
                log("${ver.label}：免费听页无「拼图得24小时免费听」入口，跳过拼图")
            }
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
            delay(600)
        }
        driver.launchComponent(PKG, FREE_ACT)
        if (waitFreePage(2500)) return true
        return freePageVisible(driver.nodes())
    }

    private suspend fun claimRound(): RoundResult {
        var r = claimOnce()
        if (!r.ok && !r.limit) {
            warn("未到账，按规则重试 1 次")
            // 固定 1500ms 改为 600ms 起手，页面就绪由 settleToFreePage 的短轮询补足
            delay(600)
            settleToFreePage()
            r = claimOnce(minStayMs = RETRY_STAY_MS)
        }
        return r
    }

    private suspend fun claimOnce(minStayMs: Long = DEFAULT_STAY_MS): RoundResult {
        dualAdChainHit = false
        val nodes = driver.nodes()
        val ver = ensureVersion(nodes, "领取按钮")
        val btn = claimButton(nodes, ver)
        if (btn == null) {
            warn("${ver.label}：免费听页未找到「${claimLabel(ver)}」按钮")
            return RoundResult(false, "未找到「${claimLabel(ver)}」按钮")
        }
        val before = readRemain(nodes) ?: readRemainStable(tries = 3, gapMs = 500L)
        val btnName = btn.text.trim()
        sampleWithShot(
            "claim_click",
            "点「$btnName」 ${btn.cx},${btn.cy}",
            "版本=${ver.shortLabel}，领取前剩余=${fmtRemain(before)}",
            nodes
        )
        ok("${ver.label}：点「$btnName」")
        tapNode(btn, "点「$btnName」")

        if (dryRun) return RoundResult(true, "模拟：不执行真实点击")

        val tRound = System.currentTimeMillis()
        val tList = System.currentTimeMillis()
        if (!waitAdList(PHASE_AD_LIST_MS)) {
            val ns = driver.nodes()
            if (limitHint(ns)) return RoundResult(false, "页面提示领取次数已达上限", limit = true)
            warn("点击后 ${PHASE_AD_LIST_MS / 1000}s 内未进入广告列表页")
            backToFreePage()
            return RoundResult(false, "未进入广告列表页")
        }
        stageCost("① 广告列表页识别", System.currentTimeMillis() - tList)
        ok("已进入广告列表页")
        val tCard = System.currentTimeMillis()
        if (!clickAdCard()) {
            warn("广告列表页未点到广告卡")
            backToFreePage()
            return RoundResult(false, "未点到广告卡")
        }
        stageCost("② 点广告卡", System.currentTimeMillis() - tCard)
        val tAd = System.currentTimeMillis()
        val stay = handleAdPage(minStayMs)
        stageCost("③ 广告页停留与返回", System.currentTimeMillis() - tAd)
        val tBack = System.currentTimeMillis()
        if (!settleToFreePage()) warn("未能确认回到免费听页，仍尝试读取剩余时长")
        stageCost("④ 回免费听页", System.currentTimeMillis() - tBack)
        // v4.1.7：V1 两次广告都看完后会弹「恭喜获得60分钟免费听」结果页，必须先关闭它才能回到「领30分钟」页
        if (rewardResultVisible(driver.nodes())) {
            dismissRewardResult("广告结束后")
            settleToFreePage()
        }
        // v4.1.5：广告完成后的「立即解锁 / 立即领取」收尾步骤，未出现则立即放行、不空等
        val tUnlock = System.currentTimeMillis()
        val unlocked = unlockStep()
        stageCost(if (unlocked) "⑥ 解锁收尾（已点解锁）" else "⑥ 解锁收尾（弹窗未出现）", System.currentTimeMillis() - tUnlock)
        val tRead = System.currentTimeMillis()
        // 事件驱动：读到即返回，250ms 短间隔轮询（4.1.3 为 1000ms×8，最长 8s 固定等待）
        var after = readRemainStable(tries = 12, gapMs = REM_POLL_MS)
        // v4.1.6：V1 双广告链路走完后，回到「领30分钟」页面再点一次领取入口继续（领取或进入下一轮）
        if (dualAdChainHit) {
            // v4.1.7：补点前再确认一次结果页已消失，避免「恭喜获得60分钟免费听」浮层挡住「领30分钟」
            if (rewardResultVisible(driver.nodes())) dismissRewardResult("补点前兜底")
            if (tapClaimAgain(ver)) {
                after = readRemainStable(tries = 12, gapMs = REM_POLL_MS)
            }
        }
        if (!unlocked && (before == null || after == null || after - before < 15 * 60)) {
            // 到账不足且没抓到解锁文案：可能是 H5 弹窗，按已知相对坐标兜底一次
            if (tapUnlockByCoord()) {
                settleToFreePage()
                after = readRemainStable(tries = 12, gapMs = REM_POLL_MS)
            }
        }
        stageCost("⑤ 读取剩余时长", System.currentTimeMillis() - tRead)
        stageCost("本轮总计", System.currentTimeMillis() - tRound)
        val msg = "[${ver.shortLabel}] 广告停留 ${stay / 1000}s，剩余 ${fmtRemain(before)} → ${fmtRemain(after)}"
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

    /** 各版本领取按钮文案（仅用于日志/提示） */
    private fun claimLabel(ver: CloudVersion): String = when (ver) {
        CloudVersion.V2 -> "领时长"
        CloudVersion.V1 -> "领30分钟"
    }

    /**
     * 按版本挑选领取按钮。
     * - V2（新版）：主按钮为「领时长」，兼容残留的旧文案；
     * - V1（旧版）：主按钮为「领30分钟 / 领30分」，兼容新文案；
     * 两版都排除「剩余 / +30 分钟」等非按钮文本，并受危险区硬拦截约束。
     */
    private fun claimButton(nodes: List<UiNode>, ver: CloudVersion): UiNode? {
        fun v2(): UiNode? = nodes.firstOrNull {
            val t = it.text.replace(" ", "")
            (t.contains("领时长") || (t.contains("时长") && t.contains("领"))) && !isDanger(it.text)
        }
        fun v1(): UiNode? = nodes.firstOrNull {
            val t = it.text.replace(" ", "")
            (t.contains("领30分钟") || t.contains("领30分") ||
                (t.contains("30分钟") && !t.contains("剩余") && !t.contains("+30"))) && !isDanger(it.text)
        }
        return when (ver) {
            CloudVersion.V2 -> v2() ?: v1()
            CloudVersion.V1 -> v1() ?: v2()
        }
    }

    /**
     * v4.1.5：识别广告完成后的「解锁」弹窗主按钮。
     * 优先强文案（立即解锁 / 立刻解锁 / 马上解锁 / 去解锁 / 解锁领取），
     * 其次弱文案（立即领取 / 立即领取奖励 / 立即开启）；
     * 两者都要求页面处于「解锁 / 再看一个视频 / 第N天免费听」语境，避免误点拼图页的同名按钮。
     * 识别顺序：节点文案优先，取不到时由 tapUnlockByCoord 用已知相对坐标兜底。
     */
    private fun unlockButton(nodes: List<UiNode>): UiNode? {
        if (nodes.isEmpty()) return null
        val ctx = nodes.any {
            val t = it.text.replace(" ", "")
            t.contains("解锁") || t.contains("再看") || DAY_CARD_REGEX.containsMatchIn(it.text)
        }
        if (!ctx) return null
        fun pick(keys: List<String>): UiNode? = nodes.firstOrNull { n ->
            val t = n.text.replace(" ", "")
            keys.any { t.contains(it) } && !isDanger(t) && !isNeverTap(t)
        }
        return pick(UNLOCK_STRONG) ?: pick(UNLOCK_WEAK)
    }

    /**
     * v4.1.5：广告完成后的收尾步骤（拒绝跳转的内嵌路径与进第三方后返回的路径都要经过）。
     * - 命中解锁弹窗：点按钮继续，等弹窗消失/页面跳转后返回 true，由调用方核对到账；
     * - 未命中：免费听页领取按钮可见即立刻返回 false，按原逻辑继续，绝不空等；
     * - 点击后无响应：最多重试 UNLOCK_TAP_MAX 次并记录失败原因，避免死循环。
     */
    private suspend fun unlockStep(): Boolean {
        val scanEnd = System.currentTimeMillis() + UNLOCK_SCAN_MS
        var taps = 0
        while (System.currentTimeMillis() < scanEnd && currentCoroutineContext().isActive) {
            val nodes = driver.nodes()
            val btn = unlockButton(nodes)
            if (btn == null) {
                if (taps > 0) return true
                val ver = version ?: CloudVersion.V1
                if (claimButton(nodes, ver) != null && freePageVisible(nodes)) {
                    log("未出现解锁弹窗（免费听页领取按钮可见），按原逻辑继续")
                    return false
                }
                delay(POLL_IDLE_MS)
                continue
            }
            val name = btn.text.trim()
            if (taps >= UNLOCK_TAP_MAX) {
                warn("「$name」已点击 $taps 次仍未跳转，记录失败原因：按钮存在但页面无响应，停止重试避免死循环")
                sampleWithShot("unlock_stuck", "解锁按钮无响应 ${btn.cx},${btn.cy}", "前台=${driver.focus().label}", nodes)
                return false
            }
            taps++
            ok("广告已完成 → 检测到解锁弹窗，点「$name」继续（第 $taps 次）")
            sampleWithShot("unlock_click", "点「$name」 ${btn.cx},${btn.cy}", "前台=${driver.focus().label}", nodes)
            tapNode(btn, "点「$name」")
            val jumpEnd = System.currentTimeMillis() + UNLOCK_JUMP_MS
            while (System.currentTimeMillis() < jumpEnd && currentCoroutineContext().isActive) {
                delay(POLL_IDLE_MS)
                if (unlockButton(driver.nodes()) == null) {
                    ok("解锁弹窗已消失，继续等待回到免费听页并核对到账")
                    return true
                }
            }
            warn("点击后 ${UNLOCK_JUMP_MS / 1000}s 内解锁弹窗未消失，准备重试")
        }
        return taps > 0
    }

    /**
     * v4.1.5：坐标兜底。H5 弹窗在无障碍树里取不到文案时，按真机截图实测相对坐标点一次「立即解锁」。
     * 仅在「免费听页可见、但领取按钮被遮住（即确有弹窗覆盖）」时才尝试，避免在正常免费听页乱点。
     */
    private suspend fun tapUnlockByCoord(): Boolean {
        val nodes = driver.nodes()
        if (nodes.isEmpty()) return false
        val ver = version ?: CloudVersion.V1
        if (claimButton(nodes, ver) != null) return false
        if (!freePageVisible(nodes)) return false
        val x = (screenW * UNLOCK_FALLBACK_X).toInt()
        val y = (screenH * UNLOCK_FALLBACK_Y).toInt()
        warn("节点未抓到解锁文案，按已知相对坐标兜底点「立即解锁」($x,$y)")
        sampleWithShot("unlock_coord", "坐标兜底 $x,$y", "前台=${driver.focus().label}", nodes)
        tapAt(x, y, "坐标兜底点立即解锁")
        delay(600)
        return true
    }

    /**
     * v4.1.6：识别广告 H5 的「确定退出吗？」挽留确认框（V2 现场截图即命中该弹窗）。
     * 该弹窗是流程中继态：点「再看看」可留在广告页继续计任务，点「退出」会直接结束广告与整轮领取。
     */
    private fun exitConfirmVisible(nodes: List<UiNode>): Boolean {
        if (nodes.isEmpty()) return false
        val visible = nodes.filter { it.text.isNotBlank() }
        if (visible.any { n -> EXIT_DIALOG_WORDS.any { n.text.replace(" ", "").contains(it) } }) return true
        // 文案取不到时的结构兜底：同时出现「再看看」与「退出」两个按钮，同样判定为挽留确认框
        val hold = visible.any { n -> EXIT_STAY_WORDS.any { n.text.replace(" ", "").contains(it) } }
        val quit = visible.any { n -> n.text.replace(" ", "").trim() in EXIT_QUIT_WORDS }
        return hold && quit
    }

    /** v4.1.6：挽留确认框里的「留在本页」按钮（再看看 / 取消退出 / 留下），绝不返回「退出」 */
    private fun exitStayButton(nodes: List<UiNode>): UiNode? = nodes.firstOrNull { n ->
        val t = n.text.replace(" ", "")
        t.isNotBlank() && EXIT_STAY_WORDS.any { t.contains(it) } && !isDanger(t) &&
            EXIT_QUIT_WORDS.none { t.trim() == it }
    }

    /**
     * v4.1.6：V1 第一个广告看完后的「继续观看」入口按钮（第二个广告的入口）。
     * 弹层特征：「完成广告任务，畅听VIP歌曲 / 最高60分钟 / 继续观看 / 狠心离开」；
     * 只在该语境下取按钮，避免误点广告内部同名的引导按钮。
     */
    private fun continueAdButton(nodes: List<UiNode>): UiNode? {
        if (nodes.isEmpty()) return null
        val ctx = nodes.any { n -> CONTINUE_POPUP_CTX.any { n.text.contains(it) } }
        if (!ctx) return null
        return nodes.firstOrNull { n ->
            val t = n.text.replace(" ", "")
            t.isNotBlank() && CONTINUE_AD_WORDS.any { t.contains(it) } && !isDanger(t)
        }
    }

    /**
     * v4.1.6：广告页是否仍带「任务未结束」的痕迹（停留秒数 / 点击并停留 / 解锁 / 领取权益 / 继续观看）。
     * 命中时禁止向广告页发返回：反复 back 会把 H5 顶成「确定退出吗？」，最终把流程退出。
     */
    private fun adTaskAlive(nodes: List<UiNode>): Boolean {
        if (nodes.isEmpty()) return false
        if (staySecsFrom(nodes) != null) return true
        return nodes.any { n ->
            val t = n.text.replace(" ", "")
            t.isNotBlank() && AD_TASK_WORDS.any { t.contains(it) }
        }
    }

    /** v4.1.6：双广告链路走完后回到「领30分钟」页面时，再点一次领取入口（领取或进入下一轮） */
    private suspend fun tapClaimAgain(ver: CloudVersion): Boolean {
        val nodes = driver.nodes()
        if (!freePageVisible(nodes)) return false
        val btn = claimButton(nodes, ver) ?: return false
        val name = btn.text.trim()
        ok("双广告链路已走完 → 回到免费听页再点「$name」继续（领取或进入下一轮）")
        sampleWithShot("claim_again", "点「$name」 ${btn.cx},${btn.cy}", "双广告后补点一次", nodes)
        tapNode(btn, "点「$name」")
        delay(3000)
        if (waitAdList(3000)) {
            // 又进了广告列表页，说明是新一轮而非直接到账：退回免费听页，交回外层循环
            warn("补点「$name」进入的是新一轮广告列表页，先退回免费听页，交由主循环继续")
            backToFreePage()
            settleToFreePage()
            return false
        }
        settleToFreePage()
        return true
    }


    private suspend fun waitAdList(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var tick = 0
        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            tick++
            val fg = driver.focus()
            val act = fg.activity ?: ""
            // Activity 判定成本最低：命中直接返回，不必抓节点（v4.1.4 提速）
            if (fg.pkg == PKG && (act.contains("CloudMusicRNActivity") || act.contains(".rn."))) {
                sampleWithShot("ad_list", "广告列表页 ${fg.label}", "通过 Activity 判定", driver.nodes())
                return true
            }
            // 节点抓取每 2 次轮询 1 次（约 500ms 一次），避免每轮都做无障碍全量抓取
            if (tick % 2 == 1) {
                val ns = driver.nodes()
                if (ns.any { it.text.contains("+30分钟") } || ns.any { it.text.contains("+60分钟") } ||
                    ns.any { it.text.contains("点击后停留") } || ns.any { it.text.contains("点击并停留") } ||
                    ns.any { DAY_CARD_REGEX.containsMatchIn(it.text.replace(" ", "")) }
                ) {
                    sampleWithShot(
                        "ad_list",
                        "广告列表页 ${fg.label}",
                        "通过文案判定（版本 ${(version ?: CloudVersion.V1).shortLabel}）",
                        ns
                    )
                    return true
                }
            }
            delay(POLL_IDLE_MS)
        }
        return false
    }

    private suspend fun clickAdCard(): Boolean {
        val ns = driver.nodes()
        val ver = version ?: CloudVersion.V1
        // V1 广告卡标注「+30分钟 / +60分钟」，V2 广告卡标注「6天 / 7天 / 8天免费听」
        val cards = ns.filter {
            val t = it.text.replace(" ", "")
            t.contains("+30分钟") || t.contains("+60分钟") || DAY_CARD_REGEX.containsMatchIn(t)
        }
        val target = cards.maxByOrNull { it.cy }
        if (target != null) {
            sampleWithShot(
                "ad_card",
                "广告卡文案 ${target.text} @${target.cx},${target.cy}",
                "版本=${ver.shortLabel}，候选 ${cards.size} 张",
                ns
            )
            tapAt(target.cx, target.cy, "点广告卡「${target.text}」（${ver.shortLabel}）")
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
            delay(POLL_IDLE_MS)
        }
        return false
    }

    // ===================== 广告页处理 =====================

    /**
     * 广告页状态机（v4.1.4）。
     *
     * 停留要求 = maxOf(页面标注秒数, DEFAULT_STAY_MS)。页面文案「点击后停留N秒 / 点击并停留N秒 /
     * 浏览N秒」优先（[staySecsFrom]），读不到时按 [THIRD_MIN_STAY_MS]（不低于 10s）兜底。
     *
     * 关键修复（相对 4.1.3）：跳第三方后不再「一检测到第三方包名就发返回」，而是
     * 1. 进入第三方即开始计时，停留期间持续轮询前台包名与残留进度，不发返回、不点导航按钮；
     * 2. 累计停留满足要求后才逐级返回（一次一退、每步 300ms 确认是否已离开第三方，最多 6 步）；
     * 3. 第三方中途自动退出 / 被系统回收时，把已停留时长累加进累计值（thirdAccumMs），回到广告页继续
     *    补足剩余时间，本轮不判失败；
     * 4. 荣耀「想要打开」确认框一律点「拒绝」，该路径不进入第三方，按内嵌广告页停留判定。
     */
    private suspend fun handleAdPage(minStayMs: Long = DEFAULT_STAY_MS): Long {
        val start = System.currentTimeMillis()
        val ver = version ?: CloudVersion.V1
        // 未到账重试时要求更长停留（真实广告常需 30s 播完才计奖）
        val limit = start + maxOf(AD_MAX_MS, minStayMs + 30_000L)
        var requiredMs = minStayMs

        /** 第三方页要求停留：页面标注秒数优先，读不到时按 [THIRD_MIN_STAY_MS]（≥10s）兜底 */
        var thirdNeedMs = maxOf(minStayMs, THIRD_MIN_STAY_MS)

        /** 进入第三方的时刻（0 = 当前不在第三方页） */
        var thirdEnterAt = 0L

        /** 已累计的第三方停留时长（第三方中途退出时也会累计，用于补足剩余时间） */
        var thirdAccumMs = 0L
        var thirdSeen = false
        var backCount = 0
        var honorRejected = 0
        var sampled = false
        var closeTried = 0
        var pollTick = 0
        var unlockTaps = 0
        /** v4.1.6：当前广告段的计时起点（点「继续观看」进入第二个广告后重置，第二广告需重新计满停留） */
        var stageStart = start
        /** v4.1.6：本轮已点「继续观看」进入下一个广告的次数（最多 CONTINUE_AD_MAX 次，避免无限套娃） */
        var continueTaps = 0
        /** v4.1.6：命中「确定退出吗？」挽留确认框次数（仅日志与诊断用） */
        var exitDialogHits = 0
        /** v4.1.7：内置广告界面已发返回次数（看完只返回一次，绝不连环返回把流程顶出） */
        var innerBackDone = 0
        /** v4.1.7：确认类弹窗已点「拒绝」次数（防死循环） */
        var denyTaps = 0
        /** v4.1.7：「恭喜获得60分钟免费听」结果页已处理次数 */
        var rewardHandled = 0

        while (System.currentTimeMillis() < limit && currentCoroutineContext().isActive) {
            awaitResume()
            pollTick++
            val fg = driver.focus()
            val pkg = fg.pkg.orEmpty()
            val act = fg.activity.orEmpty()
            // 桌面 / 桌面启动器不是广告落地页，直接排除在「第三方停留」之外
            val isLauncher = act.contains("launcher", true) || pkg.contains("launcher", true)
            val thirdActive = !isLauncher && pkg.isNotEmpty() && pkg != PKG &&
                pkg != HONOR_PKG && pkg != HWID_PKG
            // v4.1.4 提速：节点抓取降频——第三方页与静止态每 3 次轮询抓 1 次节点，
            // 免费听页 / 荣耀确认框逐轮抓取，保证识别质量不被降级
            val grabNodes = pkg == PKG || pkg.isEmpty() || pkg == HONOR_PKG || pollTick % 3 == 1
            val nodes = if (grabNodes) driver.nodes() else emptyList()

            if (nodes.isNotEmpty()) {
                staySecsFrom(nodes)?.let { sec ->
                    val secMs = sec * 1000L
                    if (secMs > requiredMs) requiredMs = secMs
                    if (secMs > thirdNeedMs) thirdNeedMs = secMs
                }
            }

            if (!sampled && nodes.isNotEmpty()) {
                sampled = true
                sampleWithShot(
                    "ad_page",
                    "广告页 ${fg.label}",
                    "要求停留 ${requiredMs / 1000}s（第三方 ${thirdNeedMs / 1000}s），跳第三方=$thirdSeen",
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
                        delay(400)
                        continue
                    }
                    delay(POLL_IDLE_MS)
                    continue
                }

                // 第三方落地页（淘宝 / 京东及其他外部广告主页面）：
                // v4.1.4 起不再「一检测到第三方包名就发返回」，必须先在第三方页面停留满足
                // 页面标注的秒数（读不到时按 THIRD_MIN_STAY_MS ≥10s），停留期间持续轮询前台包名，
                // 满足后再逐级返回；若中途第三方自动退出/被系统回收，则回到广告页继续补足剩余时间。
                thirdActive -> {
                    val now = System.currentTimeMillis()
                    if (thirdEnterAt == 0L) {
                        thirdEnterAt = now
                        val left = (thirdNeedMs - thirdAccumMs).coerceAtLeast(0L) / 1000
                        if (!thirdSeen) {
                            thirdSeen = true
                            warn("已跳第三方 $pkg：需停留 ${thirdNeedMs / 1000}s（页面标注优先，缺省不低于 ${THIRD_MIN_STAY_MS / 1000}s），停留达标后再逐级返回，不再立即返回")
                        } else if (left > 0) {
                            log("再次进入第三方 $pkg：继续补足剩余 ${left}s 停留")
                        }
                        sampleWithShot(
                            "third_party",
                            "第三方落地页 $pkg",
                            "需停留 ${thirdNeedMs / 1000}s，已累计 ${thirdAccumMs / 1000}s",
                            nodes
                        )
                    }
                    // v4.1.7：第三方页停留期间的权限/通知/更新/跳转确认按钮同样只点「拒绝」，
                    // 点完继续留在此页计时，不影响停留达标判定
                    if (denyTaps < 3) {
                        val denyBtn = denyButton(nodes)
                        if (denyBtn != null) {
                            denyTaps++
                            ok("第三方页确认弹窗 → 只点「${denyBtn.text.trim()}」（第 $denyTaps 次），继续停留")
                            sampleWithShot("deny_third", "点「${denyBtn.text.trim()}」 ${denyBtn.cx},${denyBtn.cy}", pkg, nodes)
                            tapNode(denyBtn, "点「${denyBtn.text.trim()}」")
                            delay(300)
                            continue
                        }
                    }
                    val totalThird = thirdAccumMs + (now - thirdEnterAt)
                    if (totalThird < thirdNeedMs) {
                        // 停留期间只轮询前台包名，不点任何按钮、不发返回，避免提前退出导致领取失败
                        delay(POLL_THIRD_MS)
                        continue
                    }
                    thirdAccumMs = totalThird
                    thirdEnterAt = 0L
                    ok("第三方停留已达标（${totalThird / 1000}s / 需 ${thirdNeedMs / 1000}s）→ 逐级返回")
                    var steps = 0
                    while (steps < 6 && currentCoroutineContext().isActive) {
                        val nowPkg = driver.focus().pkg.orEmpty()
                        if (nowPkg == PKG || nowPkg.isEmpty()) break
                        steps++
                        backCount++
                        if (!dryRun) driver.back()
                        delay(300)
                    }
                    log("逐级返回完成（$steps 步），当前前台=${driver.focus().label}")
                    delay(POLL_IDLE_MS)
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

                pkg == PKG || (pkg.isEmpty() && nodes.isNotEmpty()) -> {
                    // 第三方中途自动退出 / 被系统回收：累计已停留时长，回到广告页后继续补足剩余时间，
                    // 不直接判定本轮失败（原逻辑在此处会因「停留不足」直接判失败）
                    if (thirdEnterAt != 0L) {
                        thirdAccumMs += System.currentTimeMillis() - thirdEnterAt
                        thirdEnterAt = 0L
                        val left = (thirdNeedMs - thirdAccumMs).coerceAtLeast(0L) / 1000
                        if (left > 0) {
                            warn("第三方已自动退出（累计停留 ${thirdAccumMs / 1000}s / 需 ${thirdNeedMs / 1000}s），回到广告页继续补足剩余 ${left}s，本轮不判失败")
                        } else {
                            log("第三方退出时停留已达标（${thirdAccumMs / 1000}s），继续按广告页停留判定")
                        }
                    }
                    // v4.1.7 问题①：V1 两次广告都看完后会弹「恭喜获得60分钟免费听」结果页（浮层）。
                    // 必须在文案命中的前提下点右侧白色叉叉 / 上方空白让它消失，再回「领30分钟」页继续，
                    // 否则后续点不到领取入口、也读不到剩余时长。
                    if (rewardResultVisible(nodes) && rewardHandled < REWARD_MAX_CLOSE) {
                        rewardHandled++
                        if (dismissRewardResult("广告页内第 $rewardHandled 次")) {
                            if (waitFreePage(PHASE_BACK_MS)) {
                                log("奖励结果页已关闭且已回到免费听页，结束本段广告处理")
                                return System.currentTimeMillis() - start
                            }
                        }
                        delay(POLL_IDLE_MS)
                        continue
                    }
                    // v4.1.7 问题②：广告/广告主内置页面的权限、通知、更新、跳转、推荐类确认按钮，统一只点「拒绝」
                    if (denyTaps < 3) {
                        val denyBtn = denyButton(nodes)
                        if (denyBtn != null) {
                            denyTaps++
                            ok("命中确认类弹窗 → 只点「${denyBtn.text.trim()}」（绝不点同意/允许/更新，第 $denyTaps 次）")
                            sampleWithShot("deny_popup", "点「${denyBtn.text.trim()}」 ${denyBtn.cx},${denyBtn.cy}", "统一拒绝", nodes)
                            tapNode(denyBtn, "点「${denyBtn.text.trim()}」")
                            delay(400)
                            continue
                        }
                    }
                    // v4.1.6 问题①：广告 H5 的「确定退出吗？」挽留确认框属于流程中继态，不是结束信号。
                    // 命中时只点「再看看」留在广告页继续停留，绝不点「退出」，也不再发返回去反复触发它。
                    if (exitConfirmVisible(nodes)) {
                        exitDialogHits++
                        if (exitDialogHits > EXIT_DIALOG_MAX) {
                            warn("「确定退出吗？」确认框反复出现 ${exitDialogHits - 1} 次，停止挽留点击，结束本段广告处理，交由到账判定")
                            return System.currentTimeMillis() - start
                        }
                        val holdBtn = exitStayButton(nodes)
                        if (holdBtn != null) {
                            ok("命中「确定退出吗？」确认框（流程中继态，第 $exitDialogHits 次）→ 点「${holdBtn.text.trim()}」留在广告页继续停留，不退出流程")
                            sampleWithShot("exit_dialog", "点「${holdBtn.text.trim()}」 ${holdBtn.cx},${holdBtn.cy}", "确认框不退出", nodes)
                            tapNode(holdBtn, "点「${holdBtn.text.trim()}」留在广告页")
                        } else {
                            warn("「确定退出吗？」确认框未取到「再看看」按钮，保持不动等待其消失（绝不点「退出」）")
                            sampleWithShot("exit_dialog_wait", "等待确认框消失", "前台=${fg.label}", nodes)
                        }
                        delay(POLL_IDLE_MS)
                        continue
                    }

                    // v4.1.6 问题②：V1 第一个广告看完后的弹层「完成广告任务，畅听VIP歌曲 / 继续观看」，
                    // 必须先点「继续观看」进入第二个广告；只有继续观看次数用尽后才允许点「狠心离开」。
                    val contBtn = continueAdButton(nodes)
                    if (contBtn != null) {
                        if (continueTaps < CONTINUE_AD_MAX) {
                            continueTaps++
                            dualAdChainHit = true
                            ok("双广告链路：命中「${contBtn.text.trim()}」弹层（第 $continueTaps 次）→ 点它进入下一个广告，不点「狠心离开」")
                            sampleWithShot("continue_ad", "点「${contBtn.text.trim()}」 ${contBtn.cx},${contBtn.cy}", "已点继续观看 $continueTaps 次", nodes)
                            // 「继续观看」是流程推进按钮，绕过 NEVER_TAP 通用拦截（危险区仍硬拦截）
                            if (!isDanger(contBtn.text)) {
                                tapAt(contBtn.cx, contBtn.cy, "点「${contBtn.text.trim()}」进入下一个广告")
                            }
                            // 第二段广告重新计时：等新广告页加载完再读取其标注秒数，并从此刻起算停留
                            delay(800)
                            val sec2 = staySecsFrom(driver.nodes()) ?: 0
                            requiredMs = maxOf(DEFAULT_STAY_MS, sec2 * 1000L)
                            stageStart = System.currentTimeMillis()
                            log("第二段广告开始计时：需停留 ${requiredMs / 1000}s（页面标注 ${sec2}s）")
                            delay(PHASE_BACK_MS)
                            continue
                        }
                        ok("双广告链路已走完 $continueTaps 个广告，弹层仍在 → 按「狠心离开」回到领取页")
                    }

                    val leave = nodes.firstOrNull { it.text.contains("狠心离开") }
                    if (leave != null) {
                        warn("挽留弹窗 → 点「狠心离开」结束广告页（本轮已点「继续观看」$continueTaps 次）")
                        sampleWithShot("retain_dialog", "点狠心离开 ${leave.cx},${leave.cy}", "", nodes)
                        tapNode(leave, "点「狠心离开」")
                        if (waitFreePage(PHASE_BACK_MS)) return System.currentTimeMillis() - start
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - stageStart
                    // V2 新版广告落地页：停留达标后点右上角「X」关闭（绝不点「进入落地页查看详情」）
                    if (ver == CloudVersion.V2 && elapsed >= requiredMs && closeTried < 3) {
                        val close = nodes.firstOrNull {
                            val t = it.text.trim()
                            (t == "X" || t == "x" || t == "×" || t.contains("关闭")) && it.cy < screenH * 0.22f
                        }
                        if (close != null) {
                            closeTried++
                            ok("${ver.label}：广告停留已达标（${elapsed / 1000}s）→ 点关闭「${close.text.trim()}」")
                            sampleWithShot("ad_close", "点关闭 ${close.cx},${close.cy}", "停留 ${elapsed / 1000}s", nodes)
                            tapNode(close, "关闭广告页")
                            if (waitFreePage(PHASE_BACK_MS)) return System.currentTimeMillis() - start
                            continue
                        }
                    }
                    // v4.1.5：广告看完后弹出「再看1个视频解锁 / 立即解锁」奖励卡，达标后必须先点它继续
                    if (elapsed >= requiredMs) {
                        val unlock = unlockButton(nodes)
                        if (unlock != null) {
                            val name = unlock.text.trim()
                            if (unlockTaps >= UNLOCK_TAP_MAX) {
                                warn("解锁弹窗「$name」已点击 $unlockTaps 次仍未跳转，记录失败原因：页面无响应，本轮回交由到账判定")
                            } else {
                                unlockTaps++
                                ok("广告停留已达标（${elapsed / 1000}s）→ 检测到解锁弹窗，点「$name」继续（第 $unlockTaps 次）")
                                sampleWithShot("unlock_click", "点「$name」 ${unlock.cx},${unlock.cy}", "停留 ${elapsed / 1000}s", nodes)
                                tapNode(unlock, "点「$name」")
                            }
                            return System.currentTimeMillis() - start
                        }
                    }
                    if (freePageVisible(nodes) && elapsed >= requiredMs) return System.currentTimeMillis() - start
                    if (elapsed < requiredMs) {
                        // 停留未达标：留在广告页继续计时，不发返回（提前退出是领取失败的主因）
                        delay(POLL_IDLE_MS)
                        continue
                    }
                    // v4.1.6：广告页仍带任务痕迹（停留秒数 / 点击并停留 / 解锁 / 领取权益 / 继续观看）时，
                    // 说明广告还在计任务，禁止发返回——正是反复 back 把广告页顶成「确定退出吗？」并最终退出流程的根因。
                    if (adTaskAlive(nodes) && elapsed < requiredMs * 3) {
                        log("广告页仍有任务痕迹（停留/解锁/继续观看），保持等待，不发返回退出广告（已等待 ${elapsed / 1000}s）")
                        delay(POLL_IDLE_MS)
                        continue
                    }
                    // v4.1.7：内置界面（含会显示时间的广告页）看完后只执行一次返回；
                    // 返回后不再重复返回、不连环返回，避免把 H5 顶成「确定退出吗？」甚至直接退出流程。
                    if (innerBackDone == 0 && (adPageByActivity(act) || !freePageVisible(nodes))) {
                        innerBackDone++
                        backCount++
                        if (!dryRun) driver.back()
                        log("内置广告界面停留已达标（${elapsed / 1000}s）→ 只执行一次返回，不再连环返回")
                        if (waitFreePage(PHASE_BACK_MS)) return System.currentTimeMillis() - start
                        continue
                    }
                    if (innerBackDone >= 1 && elapsed > requiredMs + 15_000L) {
                        warn("已返回一次仍未回到免费听页（已等待 ${elapsed / 1000}s），结束本段广告处理，交由 settleToFreePage 兜底")
                        return System.currentTimeMillis() - start
                    }
                    delay(POLL_IDLE_MS)
                    continue
                }

                else -> {
                    // 桌面 / 桌面启动器 / 系统页面等非广告界面：快速返回，避免空等 requiredMs（v4.1.4 提速）
                    if (backCount < 8) {
                        backCount++
                        driver.back()
                        delay(400)
                        continue
                    }
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed >= requiredMs) return elapsed
                    delay(POLL_IDLE_MS)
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
        if (isNeverTap(node.text)) {
            warn("命中「禁止导航」按钮「${node.text}」，已拦截不点击（避免跳出业务页面）")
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

    /** 明确禁止点击的导航型按钮（点了会跳出业务页或进入落地页，且不可回退） */
    private fun isNeverTap(text: String): Boolean = NEVER_TAP.any { text.contains(it) }

    // ===================== v4.1.7 新增：奖励结果页收尾 / 统一拒绝 =====================

    /**
     * 是否命中「恭喜获得60分钟免费听」奖励结果页。
     *
     * 判定要求双命中（「恭喜获得」+「60分钟」）或命中「最高60分钟」，缺一不可；
     * 只有命中时才允许点叉叉/空白坐标，杜绝在非该结果页误点。
     */
    private fun rewardResultVisible(nodes: List<UiNode>): Boolean {
        if (nodes.isEmpty()) return false
        val hasCongrats = nodes.any { it.text.contains("恭喜获得") }
        val hasSixty = nodes.any { it.text.replace(" ", "").contains("60分钟") }
        val hasMax = nodes.any { it.text.replace(" ", "").contains("最高60分钟") }
        return (hasCongrats && hasSixty) || hasMax
    }

    /**
     * 关闭「恭喜获得60分钟免费听」奖励结果页。
     *
     * 先点框内右侧白色叉叉（[REWARD_CLOSE_X]/[REWARD_CLOSE_Y]，按分辨率比例换算），
     * 叉叉无效再点页面上方空白处（[REWARD_BLANK_X]/[REWARD_BLANK_Y]）让浮层消失。
     * 每次点击前都重新校验文案命中，页面一旦消失立即停止点击。
     */
    private suspend fun dismissRewardResult(tag: String = ""): Boolean {
        var nodes = driver.nodes()
        if (!rewardResultVisible(nodes)) return false
        val cx = (screenW * REWARD_CLOSE_X).toInt()
        val cy = (screenH * REWARD_CLOSE_Y).toInt()
        val bx = (screenW * REWARD_BLANK_X).toInt()
        val by = (screenH * REWARD_BLANK_Y).toInt()
        ok("命中「恭喜获得60分钟免费听」结果页${if (tag.isNotEmpty()) "（$tag）" else ""} → 点叉叉/空白关闭后继续「领30分钟」")
        sampleWithShot("reward_result", "结果页关闭前", "叉叉 $cx,$cy / 空白 $bx,$by", nodes)
        repeat(REWARD_MAX_CLOSE) { idx ->
            if (!rewardResultVisible(nodes)) return true
            tapAt(cx, cy, "点结果页右侧白色叉叉关闭（第 ${idx + 1} 次）")
            nodes = driver.nodes()
            if (!rewardResultVisible(nodes)) {
                ok("奖励结果页已关闭（点叉叉成功）")
                return true
            }
            tapAt(bx, by, "点结果页上方空白处关闭（第 ${idx + 1} 次）")
            nodes = driver.nodes()
            if (!rewardResultVisible(nodes)) {
                ok("奖励结果页已关闭（点空白成功）")
                return true
            }
        }
        warn("奖励结果页点击 ${REWARD_MAX_CLOSE} 轮仍未消失，交由后续流程兜底")
        return false
    }

    /**
     * 从当前节点中找出应点击的「拒绝」类按钮（拒绝 / 取消 / 不允许 / 暂不 / 以后再说 / 跳过 等）。
     *
     * 前置条件：页面必须命中 [DENY_POPUP_CTX]（权限、通知、更新、跳转、推荐、协议类确认语境），
     * 避免把广告页里普通的「取消」或流程按钮误判成拒绝。同意类文案（[AGREE_WORDS]）永不点击。
     */
    private fun denyButton(nodes: List<UiNode>): UiNode? {
        if (nodes.isEmpty()) return null
        val ctxHit = nodes.any { n -> DENY_POPUP_CTX.any { n.text.contains(it) } }
        if (!ctxHit) return null
        val cands = nodes.filter { n ->
            val t = n.text.trim()
            if (t.isEmpty()) return@filter false
            if (!DENY_WORDS.any { t.contains(it) }) return@filter false
            if (isDanger(t)) return@filter false
            // 「拒绝并退出」这类文案自带「退出」，但它是拒绝按钮，允许点击
            if (t.startsWith("拒绝") || t.startsWith("不允许") || t.startsWith("不同意")) true else !isNeverTap(t)
        }
        // 文案越长越具体（「拒绝并退出」优于「拒绝」）
        return cands.maxByOrNull { it.text.trim().length }
    }

    private fun find(nodes: List<UiNode>, vararg keys: String): UiNode? =
        nodes.firstOrNull { n -> keys.any { n.text.contains(it) } && !isDanger(n.text) }

    private fun freePageVisible(nodes: List<UiNode>): Boolean {
        if (nodes.isEmpty()) return false
        if (nodes.any { it.text.contains("免费听时长剩余") }) return true
        // V1（旧版）：拼图入口 + 「领30分钟」按钮
        val claimV1 = nodes.any { it.text.replace(" ", "").contains("领30分钟") }
        val puzzle = nodes.any { it.text.contains("拼图") }
        if (claimV1 && puzzle) return true
        // V2（新版）：无拼图，页面为「领时长」按钮 / 天为单位奖励文案
        val claimV2 = nodes.any {
            val t = it.text.replace(" ", "")
            (t.contains("领时长") || (t.contains("时长") && t.contains("领"))) && !isDanger(it.text)
        }
        if (claimV2) return true
        val rewardV2 = nodes.any {
            val t = it.text.replace(" ", "")
            t.contains("再看1个视频") || DAY_CARD_REGEX.containsMatchIn(t) || t.contains("最高得30天")
        }
        return rewardV2 && nodes.any { it.text.contains("免费听") }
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
            // V2（新版）把「05天06时47分」渲染成单个文本节点，优先取锚点正下方最近的短时间文本，
            // 避免后续整页拼接把「再看1个视频，得7天免费听」误当作剩余时长。
            nodes.filter {
                it.cy > anchor.cy + 10 && it.cy <= anchor.cy + 140 && it.text.length <= 12 &&
                    (it.text.contains("天") || it.text.contains("时") || it.text.contains("分"))
            }.minByOrNull { it.cy }?.let { n ->
                parseDuration(n.text.replace(" ", ""))?.let { return it }
            }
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

    /** 连续多次尝试读取剩余时长：事件驱动，读到即返回，短间隔轮询（v4.1.4 提速，替代 1000ms 长等待） */
    private suspend fun readRemainStable(tries: Int = 8, gapMs: Long = REM_POLL_MS): Int? {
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

    // ===================== 阶段耗时统计（v4.1.4 性能对比） =====================

    /** 各阶段累计耗时样本（毫秒），按阶段名分组，用于输出平均耗时与 4.1.3 对比 */
    private val stageCostSamples = LinkedHashMap<String, MutableList<Long>>()

    /** 记录某阶段耗时并输出当前平均值，作为版本间识别速度对比的实测依据 */
    private fun stageCost(stageName: String, costMs: Long) {
        val list = stageCostSamples.getOrPut(stageName) { mutableListOf() }
        list.add(costMs)
        val avg = list.sum() / list.size
        log("阶段耗时｜$stageName ${costMs}ms（均值 ${avg}ms / ${list.size} 次）")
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

        /** v4.2.0：脚本自动拉起网易云的等待时长，超时即转手动启动引导（不再反复拉起消耗开屏） */
        const val AUTO_LAUNCH_WAIT_MS = 25000L

        /** v4.2.0：手动启动引导的最长等待时长，用户自己打开网易云后脚本立即接管 */
        const val MANUAL_LAUNCH_WAIT_MS = 120_000L

        /**
         * v4.2.0：无开屏广告判定窗口。
         * 开屏阶段超过该时长仍没看到任何「跳过 / 关闭广告 / 广告」特征，且前台一直在网易云，
         * 直接判定为「本次没有开屏广告」，进入免费听页流程，避免干等 15s 或误判卡住。
         */
        const val NO_SPLASH_WAIT_MS = 8000L

        /**
         * v4.1.4：第三方落地页最短停留。
         * 页面未标注「点击后停留N秒 / 浏览N秒」时使用；且任何情况下不低于 10s
         * （真机样例标注为「点击后停留8秒」，但检测到第三方包名后立即返回仍会领取失败）。
         */
        const val THIRD_MIN_STAY_MS = 10_000L

        /** 静止态轮询间隔（250ms）：替代 4.1.3 的 350~400ms 固定等待，提升页面切换响应速度 */
        const val POLL_IDLE_MS = 250L

        /** 第三方页停留期间的轮询间隔（只查前台包名，单次成本最低） */
        const val POLL_THIRD_MS = 300L

        /** 返回 / 回退后等待免费听页就绪的短轮询窗口 */
        const val PHASE_BACK_MS = 1200L

        /** 广告列表页识别超时（4.1.3 为 12s，改为 9s 快速失败并由外层重试兜底） */
        const val PHASE_AD_LIST_MS = 9000L

        /** 剩余时长读取轮询间隔（4.1.3 为 1000ms，改为 250ms 事件驱动、读到即返回） */
        const val REM_POLL_MS = 250L

        /** 未到账重试时要求的最短停留：真实广告多数要播满 30s 才计入奖励 */
        const val RETRY_STAY_MS = 30_000L
        const val AD_MAX_MS = 120000L
        const val PUZZLE_MS = 20000L

        /**
         * v4.1.5：广告看完后网易云会弹「再看1个视频解锁 / 第N天免费听」奖励卡，
         * 必须先点「立即解锁」才算走完这一轮，否则停留再久也不到账。
         */
        const val UNLOCK_SCAN_MS = 2500L
        const val UNLOCK_JUMP_MS = 5000L
        const val UNLOCK_TAP_MAX = 2

        /** 解锁按钮坐标兜底：真机截图 472x1024 实测红色实心按钮中心 (319,623) */
        const val UNLOCK_FALLBACK_X = 0.676f
        const val UNLOCK_FALLBACK_Y = 0.609f

        /**
         * v4.1.6：「继续观看」→ 第二个广告的链路。
         * V1 第一个广告看完后弹层为「完成广告任务，畅听VIP歌曲 / 最高60分钟 / 继续观看 / 狠心离开」，
         * 必须先点「继续观看」看完第二个广告，再回「领30分钟」页面领取；CONTINUE_AD_MAX 控制套娃次数。
         */
        const val CONTINUE_AD_MAX = 1

        /** 「继续观看」弹层语境词（仅在同时出现时才算弹层，避免误点广告内的同名引导按钮） */
        val CONTINUE_POPUP_CTX = listOf("完成广告任务", "最高60分钟", "狠心离开", "畅听VIP歌曲")

        /** 「继续观看」主按钮文案变体（长词优先匹配） */
        val CONTINUE_AD_WORDS = listOf(
            "继续观看视频", "继续观看广告", "继续观看", "继续看视频", "继续看",
            "再看一个视频", "再看一个", "再看1个视频", "再看1个", "再看一条"
        )

        /** v4.1.6：「确定退出吗？」挽留确认框文案（流程中继态，绝不点「退出」） */
        val EXIT_DIALOG_WORDS = listOf("确定退出吗", "确认退出", "确定要退出", "是否退出", "退出当前页面")

        /** 挽留确认框里的「留在本页」文案 */
        val EXIT_STAY_WORDS = listOf("再看看", "留在本页", "取消退出", "再想想", "留下")

        /** 挽留确认框里的「退出」类文案（永不点击） */
        val EXIT_QUIT_WORDS = listOf("退出", "确定退出", "退出页面")

        /** 「确定退出吗？」确认框最多挽留次数，超过则停止点击、交由到账判定，避免死循环 */
        const val EXIT_DIALOG_MAX = 6

        /** v4.1.6：广告页「任务仍在进行」的痕迹词，命中时禁止向广告页发返回 */
        val AD_TASK_WORDS = listOf("点击并停留", "点击后停留", "停留", "解锁", "领取权益", "继续观看", "观看视频")

        /** 危险区硬拦截：任何含这些词的节点永不点击 */
        val DANGER = listOf(
            "去开通", "开通黑胶", "领云贝", "赢全天畅听",
            "开通会员", "立即开通", "立即续费", "支付", "开通VIP",
            // V2 新版页面新增的付费/兑换类入口
            "换会员", "兑换黑胶", "续费", "充值", "提现到支付宝", "领现金"
        )

        /** 禁止导航型按钮：点了会跳到外部落地页/详情页，一律不点 */
        val NEVER_TAP = listOf(
            "进入落地页", "查看详情", "了解详情", "立即下载", "立即安装", "打开应用",
            "继续观看", "完成广告任务", "下载应用", "跳转",
            // v4.1.6：V2 广告 H5 的「确定退出吗？」弹窗里的「退出」一律硬拦截
            "退出"
        )

        // ===================== v4.1.7 新增常量 =====================

        /** 「恭喜获得60分钟免费听」奖励结果页判据：叉叉/空白点击必须先行命中这些文案，禁止在其它页面误点坐标 */
        val REWARD_RESULT_WORDS = listOf("恭喜获得", "60分钟免费听", "最高60分钟")

        /** 真机 1200x2652 实测：结果页右上白色叉叉中心 (932,1403) / 页面上方空白 (600,1140)，均按分辨率比例换算 */
        const val REWARD_CLOSE_X = 0.7767f
        const val REWARD_CLOSE_Y = 0.5292f
        const val REWARD_BLANK_X = 0.5f
        const val REWARD_BLANK_Y = 0.43f

        /** 结果页最多尝试关闭轮数（叉叉 + 空白各算一次） */
        const val REWARD_MAX_CLOSE = 3

        /** v4.1.7：确认类弹窗语境词——页面必须命中其一，才允许按「拒绝」处理，避免误点普通取消 */
        val DENY_POPUP_CTX = listOf(
            "想要打开", "是否允许", "申请权限", "请求权限", "开启权限", "通知权限", "开启通知",
            "允许通知", "是否同意", "隐私政策", "用户协议", "授权", "是否安装", "是否跳转",
            "发现新版本", "版本更新", "立即更新", "确定要", "是否退出", "为你推荐", "推荐给你"
        )

        /** v4.1.7：拒绝类按钮文案（只点这些，绝不点同意/允许/更新） */
        val DENY_WORDS = listOf(
            "拒绝", "不允许", "不同意", "取消", "暂不", "暂不更新", "暂不开启", "以后再说",
            "稍后再说", "下次再说", "稍后提醒", "不感兴趣", "跳过", "关闭提醒", "残忍拒绝"
        )

        /** v4.1.7：同意类文案（同屏出现时仅用于诊断日志，永不点击） */
        val AGREE_WORDS = listOf("同意", "允许", "立即更新", "去更新", "立即开启", "确定", "好的")

        /**
         * V2 新版奖励卡文案（「6天免费听 / 7天免费听 / 8天免费听」），
         * 对应 V1 旧版的「+30分钟 / +60分钟」卡片标识。
         */
        val DAY_CARD_REGEX = Regex("\\d+天免费听")

        /** 广告完成后的解锁弹窗主按钮文案变体（强文案优先命中） */
        val UNLOCK_STRONG = listOf("立即解锁", "立刻解锁", "马上解锁", "去解锁", "解锁领取", "解锁并领取")
        val UNLOCK_WEAK = listOf("立即领取", "立即领取奖励", "立即开启")

        /** 拼图已完成判据 */
        val PUZZLE_DONE = listOf("已全部点亮", "明天再来", "已完成", "今日已拼完", "已点亮")

        /** 每日次数上限判据 */
        val LIMIT_WORDS = listOf("次数已用完", "次数已达上限", "领取次数已达上限", "今日已领完", "领取次数已满", "今日次数已用完", "明日再来领取")

        /** 停留秒数：V1「点击后停留8秒」、V2「点击并停留8秒」、以及「浏览8秒 / 观看10秒」等落地页标注均命中 */
        val STAY_REGEX = Regex("(?:(?:点击\\s*[后并]?)?\\s*停留|浏览|观看)\\s*(\\d+)\\s*秒")

        /** 纯数字节点（用于「02 天 12 时 50 分」分行布局配对） */
        val NUM_ONLY = Regex("^\\d{1,3}$")

        /** 时长单位节点 */
        val UNIT_TEXTS = setOf("天", "时", "小时", "分")
        val DAY_REGEX = Regex("(\\d+)\\s*天")
        val HOUR_REGEX = Regex("(\\d+)\\s*(?:小时|时)")
        val MIN_REGEX = Regex("(\\d+)\\s*分")
    }
}
