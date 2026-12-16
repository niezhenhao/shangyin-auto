package com.shangyin.auto.core

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.shangyin.auto.a11y.A11yNode
import com.shangyin.auto.util.LogBus
import com.shangyin.auto.util.ShizukuUtil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.pow

/** 无障碍节点点击的落点容差（占采集画面高度比例），超出即视为非同一控件 */
private const val CLOUD_A11Y_TOLERANCE_RATIO = 0.07f

/**
 * 网易云音乐「看广告领奖励」自动流程（v3.9.2 新增），结构与 QqRunner 的多阶段状态机一致：
 *
 * IDLE（奖励弹窗 / 任务列表 / 广告落地页）→ 点「观看领奖励」或「进入落地页查看详情」→
 * JUMP_WAIT（等第三方）→ IN_THIRD（第三方停留计时）→ RETURNING（按返回回网易云）→
 * SUCCESS_WAIT（等奖励弹窗再现）→ 回到 IDLE 继续点「观看领奖励」下一轮。
 *
 * 与 QQ音乐的差异：
 * 1) 网易云没有顶上「加时长」入口，入口是屏幕中部偏下的奖励弹窗红底按钮「观看领奖励」，
 *    坐标按 1200×2652 真机截图 OCR 实测校准（CloudConfig.CLOUD_ENTRY），不可套用 QQ音乐坐标；
 * 2) 奖励到账没有横幅提示，判定依据是「回到网易云后奖励弹窗再次出现」，
 *    弹窗出现即计成功并直接点它进入下一轮，形成循环；
 * 3) 弹窗左侧「赢全天畅听」含「畅听」等付费危险词，走全局硬拦截，永不点击。
 *
 * 跳转/返回判定以「前台包名是否仍为网易云」为准，不硬编码第三方包名，兼容各家广告落地页。
 */
class CloudRunner(
    private val context: Context,
    private val capture: ScreenCapture,
    private val ocr: OcrEngine,
    private val dryRun: Boolean
) {

    private enum class State { IDLE, JUMP_WAIT, IN_THIRD, RETURNING, SUCCESS_WAIT }

    private var state = State.IDLE

    // ---- v4.1.0：冷启动开屏广告阶段（第 1 张截图） ----
    /** 开屏阶段是否已完成（开启 splashEnabled 时启动后置 false） */
    private var splashDone = !CloudConfig.splashEnabled
    private var splashStartTs = 0L
    /** 「跳过 / ×」已点击次数 */
    private var splashSkipClicks = 0
    /** 本轮开屏阶段是否已点过关闭（用于确认关闭后进入主界面） */
    private var splashClicked = false
    /** 开屏最后一次点击关闭的时间点，「关闭 → 页面就绪」等待的计时起点 */
    private var splashCloseTs = 0L

    // ---- v4.1.1：免费听入口 / 剩余时长核对 / 第二个「领30分钟」 ----
    /** 是否已点过顶部「免费听」入口（只点一次，回到免费听页后不再重复点） */
    private var freeTabDone = false
    /** 「免费听」入口已点击次数 */
    private var freeTabTries = 0
    /** 上一轮记录的免费听剩余时长（秒），-1 表示尚未记录 */
    private var lastRemainSec = -1
    /** 广告看完已回到免费听页，待核对剩余时长后点「领30分钟」 */
    private var claimPending = false
    /** 回到免费听页的时间点，用于「等时长刷新」的超时兜底 */
    private var claimTs = 0L
    /** v4.1.1：连续识别到上音自身界面的轮数，用于重新拉起网易云 */
    private var selfPageRounds = 0
    private var successCount = 0
    private var failStreak = 0
    private var failTotal = 0
    private var missCount = 0
    private var taskSwipes = 0
    private var glyphTries = 0
    private var adPageRounds = 0

    /** v4.1.8：首次见到广告页的时间戳，倒计时守卫用它算「无倒计时文案」时的页面停留时长 */
    private var adSeenAt = 0L

    private var jumpTs = 0L
    /** 刚点了任务列表/弹窗的直跳型入口，短时间内前台离开网易云即视为跳转成功 */
    private var taskJumpPending = false
    private var taskJumpTs = 0L
    private var thirdEnterTs = 0L
    private var returnTs = 0L
    private var returnTries = 0
    private var succWaitTs = 0L
    private var lastSuccessTs = 0L
    private var dwellPlanSec = CloudConfig.dwellSeconds

    /**
     * 是否正在等待「本轮到账」确认：进入第三方时置位，
     * 回到网易云后看到奖励弹窗再置回 false 并计一次成功，防止同一弹窗被反复计次。
     */
    private var pendingSuccessCheck = false

    private var lastPreview = ""
    private var sameScreenRounds = 0
    private val lastClickAt = HashMap<String, Long>()

    /** 付费墙终止态：一旦置位，本轮不再执行任何点击，主循环直接收尾退出 */
    private var quotaStopped = false

    /** 付费弹窗存在但「取消」未定位到的连续轮次，达到上限后按终止态处理，避免空转卡死 */
    private var quotaCancelMiss = 0

    private val maxRounds = if (dryRun) CloudConfig.simulateRounds else Int.MAX_VALUE
    private val startAt = System.currentTimeMillis()

    suspend fun run() {
        LogBus.ok(
            if (dryRun) "开始模拟（网易云音乐）：只识别不点击，最多 ${CloudConfig.simulateRounds} 轮"
            else "开始运行（网易云音乐）：目标 ${CloudConfig.rules.filter { it.enabled }.joinToString(" / ") { it.name }}"
        )
        LogBus.info("点击通道：${Clicker.channelName()}｜前台包名识别：${if (ForegroundApp.available()) "可用" else "受限"}")
        if (!dryRun && Clicker.channel() == Clicker.Channel.A11Y) {
            LogBus.warn("当前走无障碍通道，无法读取前台包名，跳转后停留时间将按默认 ${CloudConfig.dwellSeconds}s 计时")
        }

        // v4.1.1：每次启动重置「免费听」入口与剩余时长核对状态
        splashCloseTs = 0L
        freeTabDone = false
        freeTabTries = 0
        lastRemainSec = -1
        claimPending = false
        claimTs = 0L
        selfPageRounds = 0

        // v4.1.0（第 1 张截图）：先冷启动网易云并处理开屏广告，关闭后才进入主流程
        if (CloudConfig.splashEnabled) {
            splashDone = false
            splashClicked = false
            splashSkipClicks = 0
            splashStartTs = System.currentTimeMillis()
            LogBus.info("开屏阶段：拉起网易云音乐，先识别开屏广告「跳过 N」并点右上角关闭")
            if (!dryRun) launchCloud()
        }

        while (currentCoroutineContext().isActive) {
            if (dryRun && (RunnerState.rounds >= maxRounds ||
                        System.currentTimeMillis() - startAt > CloudConfig.simulateTimeoutMs)
            ) {
                LogBus.ok("模拟结束：共 ${RunnerState.rounds} 轮，识别到候选 ${RunnerState.clicks} 次")
                break
            }
            while (RunnerState.paused && currentCoroutineContext().isActive) delay(300)
            if (!currentCoroutineContext().isActive) break

            val frame = capture.grab()
            if (frame == null) {
                LogBus.warn("截图失败，检查屏幕录制授权后重试")
                delay(1500)
                continue
            }

            var wait = CloudConfig.pollIntervalMs
            try {
                wait = step(frame)
            } catch (t: Throwable) {
                LogBus.error("本轮异常：${t.message}")
            } finally {
                capture.releaseFrame(frame)
            }

            RunnerState.rounds++
            if (quotaStopped) {
                LogBus.warn("付费墙终止态：主循环已安全退出，本轮不再做任何操作")
                break
            }
            if (wait > 0) delay(wait)
        }
        val tail = if (quotaStopped) CloudConfig.QUOTA_STOP_TEXT else "正常结束"
        LogBus.info("网易云音乐任务已结束：成功 $successCount 条，失败 $failTotal 次（$tail）")
    }

    // ------------------------------------------------------------------
    // 单轮状态机
    // ------------------------------------------------------------------
    private suspend fun step(frame: Bitmap): Long {
        val items = ocr.recognize(frame)
        val w = frame.width
        val h = frame.height
        val now = System.currentTimeMillis()

        val fg = ForegroundApp.current()
        val inSys = fg != null && CloudConfig.SYS_DIALOG_PKGS.contains(fg)
        val inCloud = fg == null || fg == CloudConfig.PKG

        logPreview(items)

        // v4.1.1 修复（真机日志定位）：当前画面是上音自己 = 网易云还没到前台或已被切走。
        // 此时绝不做任何点击（否则会把模块说明文案当成网易云页面处理），
        // 连续超过 selfPageMaxRounds 轮则重新拉起网易云音乐。
        val selfPage = fg != CloudConfig.PKG && !CloudText.cloudPageEvidence(items) &&
            CloudText.selfAppHit(items)
        if (selfPage) {
            selfPageRounds++
            if (selfPageRounds > CloudConfig.selfPageMaxRounds) {
                selfPageRounds = 0
                LogBus.warn("连续 ${CloudConfig.selfPageMaxRounds} 轮停在上音界面，重新拉起网易云音乐")
                if (!dryRun) {
                    launchCloud()
                    if (!splashDone) splashStartTs = now
                }
            } else if (selfPageRounds == 1) {
                LogBus.info("当前画面为上音自身界面，等待网易云音乐回到前台（本轮不点击）")
            }
            return 900
        }
        selfPageRounds = 0

        // 付费墙（黑胶会员开通）：全流程最高优先级拦截。
        // 该弹窗按钮常与正常入口同区域，误点会直接跳支付页并让任务卡死，
        // 因此识别到弹窗后除「取消」外禁止任何点击，点完「取消」即安全终止本轮。
        if (!quotaStopped) {
            val quota = CloudText.quotaHit(items, w, h)
            if (quota != null) return quotaStop(items, w, h, quota)
        }

        // 系统跳转/权限弹窗：最高优先级，点「允许」放行进第三方
        if (inSys && CloudConfig.autoAllowJump && state != State.IN_THIRD) {
            val allow = findAllow(items, w, h)
            if (allow != null) {
                LogBus.ok("系统弹窗：点击「${allow.text}」放行跳转")
                tapAt(allow.cx, allow.cy, "系统允许")
                return 1500
            }
        }

        // v4.1.0（第 1 张截图）：开屏广告阶段优先，关闭前不做任何业务点击
        if (!splashDone) return splashStep(items, now, inCloud, w, h)

        return when (state) {
            State.IN_THIRD -> inThird(now, inCloud, items, w, h)
            State.RETURNING -> returning(now, inCloud, items, w, h)
            State.JUMP_WAIT -> jumpWait(now, inCloud, inSys, fg, items)
            State.SUCCESS_WAIT -> successWait(now, inCloud, inSys, items, w, h)
            State.IDLE -> idle(frame, items, now, w, h, inCloud, inSys)
        }
    }

    // ------------------------------------------------------------------
    // v4.1.0：冷启动开屏广告处理（第 1 张截图）
    // ------------------------------------------------------------------
    /**
     * 网易云冷启动会整屏弹出开屏活动页，右上角为倒计时「跳过 N」（部分版本为图形「×」）。
     * 必须先点掉再进入主界面，否则后续 OCR 会把广告页当主界面，始终找不到任务入口。
     *
     * 判定顺序（逐级兜底，不跳步）：
     * 1) OCR 文字「跳过 / 跳过 N / 关闭广告」且落在 SPLASH_SKIP 条带内 → 点文字框中心；
     * 2) 顶部右侧图形「×」（SPLASH_CLOSE 条带）且页面仍有开屏特征 → 点 × 字形；
     * 3) 有开屏特征但文字、图形都未识别 → 按校准坐标点 SPLASH_SKIP 中心。
     * 点击后等 splashConfirmWaitMs 再判断；「跳过」消失或出现主界面特征即视为已关闭。
     */
    private suspend fun splashStep(
        items: List<OcrItem>,
        now: Long,
        inCloud: Boolean,
        w: Int,
        h: Int
    ): Long {
        val waited = now - splashStartTs
        if (!inCloud) {
            if (waited >= CloudConfig.splashMaxWaitMs) {
                splashDone = true
                LogBus.warn("开屏阶段已等 ${waited / 1000}s 网易云仍未到前台，直接进入主流程")
            }
            return 800
        }

        val pageHit = CloudText.splashPageHit(items)
        val skip = CloudText.splashSkipHit(items, w, h)
        if (skip != null) {
            if (splashSkipClicks >= CloudConfig.splashSkipTries) {
                splashDone = true
                LogBus.warn("开屏广告「${skip.text}」连点 $splashSkipClicks 次仍存在，放弃并进入主流程")
                return 800
            }
            tapAt(skip.cx, skip.cy, CloudConfig.STEP_SPLASH)
            splashSkipClicks++
            splashClicked = true
            splashCloseTs = now
            LogBus.ok("开屏广告：识别到「${skip.text}」，点击右上角关闭（第 $splashSkipClicks/${CloudConfig.splashSkipTries} 次）")
            return CloudConfig.splashConfirmWaitMs
        }

        if (splashClicked) {
            // v4.1.1：关闭后必须先确认页面真的就绪（主界面特征 / 顶部「免费听」入口 / 免费听页特征），
            // 不能一点完就放行，否则会停在首页空转，始终点不到「免费听」入口
            val ready = CloudText.splashReadyHit(items, w, h)
            if (ready != null) {
                splashDone = true
                LogBus.ok("开屏广告已关闭，页面已就绪（特征「$ready」），开始按截图步骤执行")
                return 800
            }
            if (now - splashCloseTs >= CloudConfig.splashReadyWaitMs) {
                splashDone = true
                LogBus.warn("开屏广告已关闭，但 ${CloudConfig.splashReadyWaitMs / 1000}s 内未识别到主界面特征，仍进入主流程继续推进")
                return 800
            }
            LogBus.info(
                "开屏广告已点击关闭，等待页面就绪…（${(now - splashCloseTs) / 1000}s / ${CloudConfig.splashReadyWaitMs / 1000}s）"
            )
            return 700
        }

        val glyph = CloudText.splashGlyphHit(items, w, h)
        if (glyph != null && pageHit != null && splashSkipClicks < CloudConfig.splashSkipTries) {
            val gx = glyph.rightAnchor(0.85f)
            tapAt(gx, glyph.cy, CloudConfig.STEP_SPLASH)
            splashSkipClicks++
            splashClicked = true
            splashCloseTs = now
            LogBus.ok(
                "开屏广告：按图形「×」关闭 @(${(gx / w * 100).toInt()}%,${(glyph.cy / h * 100).toInt()}%)" +
                    "（开屏特征「$pageHit」）"
            )
            return CloudConfig.splashConfirmWaitMs
        }

        // 有开屏特征但文字与图形都没识别到：按第 1 张截图校准坐标兜底点一次
        if (pageHit != null && waited >= CloudConfig.splashMinWaitMs &&
            splashSkipClicks == 0 && w > 0 && h > 0
        ) {
            val rx = CloudConfig.SPLASH_SKIP.cx * w
            val ry = CloudConfig.SPLASH_SKIP.cy * h
            tapAt(rx, ry, CloudConfig.STEP_SPLASH)
            splashSkipClicks++
            splashClicked = true
            splashCloseTs = now
            LogBus.ok("开屏广告：未识别到「跳过」文字，按校准坐标 (${(rx / w * 100).toInt()}%,${(ry / h * 100).toInt()}%) 点击右上角")
            return CloudConfig.splashConfirmWaitMs
        }

        // 无开屏广告：出现主界面特征即直接进入主流程（热启动场景不必空等）
        if (pageHit == null && CloudText.hitMarker(items, CloudConfig.mainPageMarkers) != null) {
            splashDone = true
            LogBus.ok("已进入网易云主界面（无开屏广告），开始按截图步骤执行")
            return 800
        }

        if (waited >= CloudConfig.splashMaxWaitMs || waited >= CloudConfig.splashMinWaitMs) {
            splashDone = true
            LogBus.ok("开屏阶段未见开屏广告，直接进入主流程")
            return 800
        }
        return 600
    }

    /**
     * v4.1.1：无障碍通道读不到前台包名时 fg 恒为 null（inCloud 恒 true），
     * 会把「第三方落地页还没退出」误判成已回到网易云。
     * 这里用画面特征做二次确认：命中任一网易云页面特征才算真的回来了。
     */
    private fun cloudPageVisible(items: List<OcrItem>, w: Int, h: Int): Boolean {
        if (CloudText.hitMarker(items, CloudConfig.mainPageMarkers) != null) return true
        if (CloudText.freeTabPageHit(items) != null) return true
        if (CloudText.taskPageHit(items) != null) return true
        if (CloudText.successHit(items) != null) return true
        if (CloudText.claim30Hit(items, w, h) != null) return true
        if (CloudText.splashPageHit(items) != null) return true
        return false
    }

    /** 第三方广告/落地页仍在画面上的特征：广告文案强度 ≥2 或命中「点击跳转APP停留」类 CTA */
    private fun thirdPageVisible(items: List<OcrItem>): Boolean {
        if (CloudText.adStrength(items) >= 2) return true
        return items.any { CloudText.jumpCtaHit(it.text) }
    }

    /** 第三方停留计时：到点按包名直接拉起网易云音乐主 Activity（v3.9.3 起不再按返回键） */
    private suspend fun inThird(now: Long, inCloud: Boolean, items: List<OcrItem>, w: Int, h: Int): Long {
        val elapsed = (now - thirdEnterTs) / 1000f
        // v4.1.1：画面仍是第三方落地页时不算回到网易云
        val cloudReady = inCloud && (!thirdPageVisible(items) || cloudPageVisible(items, w, h))
        if (cloudReady && elapsed > 2f) {
            LogBus.info("已回到网易云音乐，等待奖励弹窗再现")
            state = State.SUCCESS_WAIT
            succWaitTs = now
            return 600
        }
        if (elapsed >= dwellPlanSec) {
            LogBus.ok("第三方已停留 ${"%.0f".format(elapsed)}s（计划 ${dwellPlanSec}s），按包名拉回网易云音乐")
            launchCloud()
            state = State.RETURNING
            returnTs = now
            returnTries = 0
            return CloudConfig.bringBackWaitMs
        }
        return 800
    }

    /** 等网易云回到前台；未回来时再次按包名拉起，连续失败才记一次失败 */
    private suspend fun returning(now: Long, inCloud: Boolean, items: List<OcrItem>, w: Int, h: Int): Long {
        // v4.1.1：无障碍通道读不到包名，画面仍是第三方落地页时先点 X 关闭/返回，再重新拉起网易云
        val stillThird = thirdPageVisible(items) && !cloudPageVisible(items, w, h)
        if (stillThird) {
            if (now - returnTs >= 1200) {
                returnTries++
                if (returnTries > CloudConfig.bringBackRetry) {
                    LogBus.warn("第三方落地页多次关闭失败，记一次失败并回到任务页")
                    state = State.IDLE
                    returnTries = 0
                    pendingSuccessCheck = false
                    fail()
                    return 3000
                }
                if (!tryCloseAd(items)) back("退出第三方落地页")
                launchCloud()
                returnTs = now
                LogBus.info("返回时画面仍是第三方落地页，已关闭并重新拉起网易云（第 $returnTries/${CloudConfig.bringBackRetry} 次）")
            }
            return 900
        }
        if (inCloud) {
            LogBus.ok("已回到网易云音乐，等待「观看领奖励」弹窗")
            state = State.SUCCESS_WAIT
            succWaitTs = now
            return 600
        }
        if (now - returnTs >= CloudConfig.bringBackWaitMs) {
            if (returnTries < CloudConfig.bringBackRetry) {
                returnTries++
                LogBus.warn("网易云音乐未回到前台，再次按包名拉起（第 $returnTries/${CloudConfig.bringBackRetry} 次）")
                launchCloud()
                returnTs = now
                return 1200
            }
            LogBus.warn("多次拉起网易云音乐仍无效，记一次失败并回到任务页")
            state = State.IDLE
            returnTries = 0
            pendingSuccessCheck = false
            fail()
            return 3000
        }
        return 800
    }

    /** 已点跳转，等前台切成第三方 */
    private suspend fun jumpWait(now: Long, inCloud: Boolean, inSys: Boolean, fg: String?, items: List<OcrItem>): Long {
        if (!inCloud && !inSys) {
            LogBus.ok("已跳到第三方 ${fg}，开始 ${dwellPlanSec}s 停留计时")
            state = State.IN_THIRD
            thirdEnterTs = now
            pendingSuccessCheck = true
            return 600
        }
        if (now - jumpTs >= CloudConfig.jumpWaitMs) {
            LogBus.warn("点跳转后 ${CloudConfig.jumpWaitMs / 1000}s 前台仍为 ${fg ?: "未知"}，未发生跳转")
            failStreak++
            failTotal++
            pendingSuccessCheck = false
            state = State.IDLE
            // 同一条广告连续点不出跳转时先退出该广告页，下一轮换一条任务
            if (failStreak >= 2) {
                if (!tryCloseAd(items)) back("离开广告页")
            }
            applyBackoff()
            return CloudConfig.backWaitMs
        }
        return 800
    }

    /**
     * 已回网易云，等奖励弹窗再现。
     * 网易云没有「已获得」横幅，判据是奖励弹窗里的「观看领奖励」再次出现；
     * 出现即计一次成功并回到 IDLE，由规则表立刻点它进入下一轮，形成自动循环。
     */
    private suspend fun successWait(
        now: Long,
        inCloud: Boolean,
        inSys: Boolean,
        items: List<OcrItem>,
        w: Int,
        h: Int
    ): Long {
        if (!inCloud && !inSys) {
            LogBus.info("用户切换到其他应用，本轮等待取消")
            state = State.IDLE
            pendingSuccessCheck = false
            return 500
        }
        // v4.1.1：新流程广告看完回到的是免费听页，没有「观看领奖励」弹窗；
        // 识别到「领30分钟」即视为本轮结束，转去核对剩余时长后再领取（优先级高于旧的奖励弹窗判据）
        val claimBtn = CloudText.claim30Hit(items, w, h)
        if (claimPending || claimBtn != null) {
            if (pendingSuccessCheck) {
                pendingSuccessCheck = false
                successCount++
                failStreak = 0
                lastSuccessTs = now
                RunnerState.message = "已成功 $successCount 轮"
                LogBus.ok("成功第 $successCount 轮：已回到免费听页，下一步核对剩余时长并领 30 分钟")
            }
            if (!claimPending) LogBus.info("已回到免费听页，准备核对剩余时长后领取 30 分钟")
            claimPending = true
            claimTs = now
            state = State.IDLE
            missCount = 0
            taskSwipes = 0
            return 900
        }
        val reward = CloudText.rewardPanelHit(items, w, h)
        if (reward != null) {
            if (pendingSuccessCheck) {
                pendingSuccessCheck = false
                successCount++
                failStreak = 0
                lastSuccessTs = now
                RunnerState.message = "已成功 $successCount 轮"
                LogBus.ok("成功第 $successCount 轮：奖励弹窗再现「${reward.text}」，继续下一轮")
            }
            state = State.IDLE
            missCount = 0
            taskSwipes = 0
            return 900
        }
        val waited = now - succWaitTs
        if (waited >= CloudConfig.successWaitMs) {
            LogBus.warn("回网易云已 ${waited / 1000}s 仍未出现奖励弹窗，记为失败")
            state = State.IDLE
            pendingSuccessCheck = false
            failStreak++
            failTotal++
            applyBackoff()
            return CloudConfig.pollIntervalMs
        }
        return CloudConfig.pollIntervalMs
    }

    /** 主工作态：找「观看领奖励」/ 广告页 CTA / 关广告页 / 任务列表滑动 */
    private suspend fun idle(
        frame: Bitmap,
        items: List<OcrItem>,
        now: Long,
        w: Int,
        h: Int,
        inCloud: Boolean,
        inSys: Boolean
    ): Long {
        // A0) 刚点过直跳型入口：若前台已离开网易云，说明入口是直跳型（中间没有过渡页），
        //     直接进入第三方停留计时，否则会卡在 IDLE 乱点
        if (taskJumpPending && !inCloud && !inSys && now - taskJumpTs <= CloudConfig.jumpWaitMs) {
            dwellPlanSec = CloudConfig.planDwell(CloudText.parseDwellSeconds(items))
            LogBus.ok("点击入口已直跳第三方，开始 ${"%.0f".format(dwellPlanSec)}s 停留计时")
            taskJumpPending = false
            state = State.IN_THIRD
            thirdEnterTs = now
            pendingSuccessCheck = true
            return 600
        }
        if (taskJumpPending && now - taskJumpTs > CloudConfig.jumpWaitMs) taskJumpPending = false

        // A1) 奖励弹窗再现 = 上一轮已到账：计成功但不清弹窗，本轮继续点它进入下一轮
        val reward = if (pendingSuccessCheck && inCloud) CloudText.rewardPanelHit(items, w, h) else null
        if (reward != null && now - lastSuccessTs > CloudConfig.successDedupMs) {
            pendingSuccessCheck = false
            lastSuccessTs = now
            successCount++
            failStreak = 0
            missCount = 0
            taskSwipes = 0
            RunnerState.message = "已成功 $successCount 轮"
            LogBus.ok("成功第 $successCount 轮：检测到「${reward.text}」，准备进入下一轮")
        }

        // B) 直播间误入：秒退
        val live = items.firstOrNull { CloudText.isLiveTop(it.text, it.cy, h) }
        if (live != null) {
            LogBus.warn("检测到顶部直播特征「${live.text}」，立即返回退出")
            back("退直播间")
            missCount = 0
            return 1500
        }

        // C) 广告落地页 CTA：点「进入落地页查看详情 / 点击跳转APP停留N秒」进第三方
        //    （只在 IDLE 点，避免重复触发跳转）
        val cta = findJumpCta(items, w, h)
        if (cta != null && inCloud) {
            val parsed = CloudText.parseDwellSeconds(items)
            dwellPlanSec = CloudConfig.planDwell(parsed)
            LogBus.ok(
                "广告落地页跳转「${cta.text}」→ 计划第三方停留 ${dwellPlanSec}s" +
                    "（页面文案 ${if (parsed > 0) "${parsed}s 优先" else "未识别，用默认 ${CloudConfig.dwellSeconds}s"}，" +
                    "允许 ${CloudConfig.dwellSecMin}~${CloudConfig.dwellSecMax}s）"
            )
            tapAt(cta.cx, cta.cy, "跳转广告")
            jumpTs = now
            state = State.JUMP_WAIT
            missCount = 0
            adPageRounds = 0
            return 2000
        }

        // D-1) v4.1.1：开屏关闭后落点是首页推荐页，必须先点顶部「免费听」入口进入免费听页。
        //      页面未就绪（既没有「免费听」入口、也没识别到免费听页内容）时只等待不做业务点击，避免空转。
        if (inCloud && !inSys && !freeTabDone && CloudText.adStrength(items) == 0) {
            val tab = CloudText.freeTabHit(items, w, h)
            val lastTabAt = lastClickAt[CloudConfig.STEP_FREE_TAB] ?: 0L
            val canTap = tab != null && freeTabTries < CloudConfig.freeTabTries &&
                now - lastTabAt >= CloudConfig.clickCooldownMs * 2
            if (canTap && tab != null) {
                tapAt(tab.cx, tab.cy, CloudConfig.STEP_FREE_TAB)
                lastClickAt[CloudConfig.STEP_FREE_TAB] = now
                freeTabTries++
                missCount = 0
                LogBus.ok(
                    "页面已就绪：点击顶部「${tab.text}」进入免费听页" +
                        "（第 $freeTabTries/${CloudConfig.freeTabTries} 次）"
                )
                return CloudConfig.clickCooldownMs
            }
            if (freeTabTries >= CloudConfig.freeTabTries) {
                freeTabDone = true
                LogBus.warn("「免费听」入口已连点 $freeTabTries 次仍未确认进入免费听页，按当前页面继续推进")
            } else if (freeTabTries > 0 && CloudText.stageTargetHit(items, w, h) != null) {
                freeTabDone = true
                LogBus.ok("已进入免费听页（识别到阶段目标），继续按截图步骤推进")
            } else {
                missCount++
                if (missCount >= CloudConfig.maxMissBeforeBack) {
                    LogBus.warn("连续 $missCount 轮未识别到「免费听」入口，按当前页面继续推进（可能是热启动已在免费听页）")
                    freeTabDone = true
                    missCount = 0
                } else {
                    LogBus.info("页面就绪中：等待顶部「免费听」入口出现（第 $missCount/${CloudConfig.maxMissBeforeBack} 轮）")
                    return CloudConfig.clickCooldownMs
                }
            }
        }

        // D-2) v4.1.1：广告看完回到免费听页后，先核对「剩余时长」是否增加，确认到账再点第二个「领30分钟」续轮
        if (inCloud && !inSys && claimPending) {
            val remain = CloudText.parseRemainSeconds(items, w, h)
            val claim = CloudText.claim30Hit(items, w, h)
            val waited = now - claimTs
            if (claim == null) {
                if (waited >= CloudConfig.claimWaitMs) {
                    LogBus.warn("回到免费听页 ${waited / 1000}s 仍未识别到「领30分钟」，放弃本次领取，回到任务循环")
                    claimPending = false
                    missCount = 0
                } else {
                    return 600
                }
            } else {
                val grew = remain >= 0 && lastRemainSec >= 0 && remain > lastRemainSec
                when {
                    grew -> {
                        lastRemainSec = remain
                        LogBus.ok(
                            "剩余时长已增加到「${CloudText.fmtRemain(remain)}」，上一轮 30 分钟已到账 → 点「${claim.text}」领取下一轮"
                        )
                    }
                    waited < CloudConfig.claimWaitMs -> {
                        LogBus.info(
                            "剩余时长「${CloudText.fmtRemain(remain)}」（上一轮「${CloudText.fmtRemain(lastRemainSec)}」），" +
                                "等时长刷新后再领（${waited / 1000}s / ${CloudConfig.claimWaitMs / 1000}s）"
                        )
                        return 900
                    }
                    else -> {
                        if (remain >= 0) lastRemainSec = remain
                        LogBus.warn(
                            "剩余时长「${CloudText.fmtRemain(remain)}」未见增加，超时兜底点「${claim.text}」继续下一轮"
                        )
                    }
                }
                tapAt(claim.cx, claim.cy, CloudConfig.STEP_CLAIM_30)
                lastClickAt[CloudConfig.STEP_CLAIM_30] = now
                claimPending = false
                missCount = 0
                taskSwipes = 0
                adPageRounds = 0
                return CloudConfig.clickCooldownMs * 2
            }
        }

        // D0) v4.1.0（第 2 / 3 张截图）：严格按截图顺序命中阶段目标，命中即点，不跳步
        //     第 2 张：免费听页「看视频，点亮拼图」→ 第 3 张：广告任务页「看广告 免费听」
        if (inCloud) {
            val stage = CloudText.stageTargetHit(items, w, h)
            if (stage != null) {
                val (stepName, target) = stage
                val lastAt = lastClickAt[stepName] ?: 0L
                if (now - lastAt >= CloudConfig.clickCooldownMs * 2) {
                    if (stepName == CloudConfig.STEP_PUZZLE) {
                        // v4.1.1：进广告前记录当前「剩余时长」，广告结束后据此核对 30 分钟是否到账
                        val remain = CloudText.parseRemainSeconds(items, w, h)
                        if (remain >= 0) {
                            lastRemainSec = remain
                            LogBus.info("记录进广告前剩余时长「${CloudText.fmtRemain(remain)}」，广告结束后据此核对是否到账")
                        }
                    }
                    LogBus.ok("按截图步骤命中「${target.text}」（阶段：$stepName），点击进入下一步")
                    tapAt(target.cx, target.cy, stepName)
                    lastClickAt[stepName] = now
                    missCount = 0
                    taskSwipes = 0
                    adPageRounds = 0
                    taskJumpPending = true
                    taskJumpTs = now
                    return CloudConfig.clickCooldownMs
                }
            }
        }

        // D) 规则表匹配点击（「观看领奖励」/「去观看」/ 领奖 / 跳过 / 关闭）
        val clicked = findAndClick(items, w, h, now)
        if (clicked != null) {
            missCount = 0
            taskSwipes = 0
            adPageRounds = 0
            glyphTries = 0
            LogBus.info("已点击「$clicked」，等待页面响应")
            // 直跳型入口：点完若直接切到第三方广告页，下一轮由 A0 接管进入停留计时
            if (clicked in CloudConfig.directJumpTargets) {
                taskJumpPending = true
                taskJumpTs = now
            }
            return CloudConfig.clickCooldownMs
        }

        // E) 广告页兜底：文字目标全未命中时，按比例点右上角「×」
        //    任务列表页严禁兜底：该页右上角是页面自身关闭钮，点中会误关任务页
        val strength = CloudText.adStrength(items)
        val onTaskList = CloudText.isTaskListPage(items)
        if (strength > 0 && !onTaskList) {
            if (adSeenAt <= 0L) adSeenAt = now
            if (strength >= 2) adPageRounds++
            if (strength >= 2 && adPageRounds >= CloudConfig.glyphFallbackRounds) {
                // v4.1.8：右上角倒计时未走完 / 停留不足时先不点叉，等倒计时归零再来
                val closeOk = AdCountdown.allowClose(
                    "网易云音乐", items, frame.height, CloudConfig.adCountdownMinSec,
                    adSeenAt, CloudConfig.adNoCountdownMinStayMs, now
                )
                if (!closeOk) {
                    adPageRounds = CloudConfig.glyphFallbackRounds
                    return 1500
                }
                if (glyphTries >= 2) {
                    LogBus.warn("图形×已连点 $glyphTries 次仍无效，改用返回键退出")
                    back("离开广告页")
                    glyphTries = 0
                    adPageRounds = 0
                    missCount = 0
                    return 2000
                }
                if (tapCloseGlyph(frame, items)) {
                    glyphTries++
                    adPageRounds = 0
                    missCount = 0
                    LogBus.info("广告页无文字目标，已点右上角「×」兜底（第 $glyphTries 次）")
                    return 2000
                }
            }
        } else {
            adPageRounds = 0
            glyphTries = 0
            adSeenAt = 0L
        }

        // F) 任务列表页暂无可点任务：上滑找下一条（禁止按返回，会退出任务页）
        val taskHit = if (strength == 0) CloudText.taskPageHit(items) else null
        if (taskHit != null && inCloud && !inSys) {
            taskSwipes++
            if (taskSwipes > CloudConfig.taskSwipeMax) {
                LogBus.warn(
                    "任务列表已连续上滑 ${CloudConfig.taskSwipeMax} 次仍无可做任务（特征「$taskHit」），" +
                        "等 ${CloudConfig.taskIdleWaitMs / 1000}s 后重试（可能任务冷却中或今日已做完）"
                )
                taskSwipes = 0
                failStreak++
                applyBackoff()
                return CloudConfig.taskIdleWaitMs
            }
            LogBus.info("任务列表暂无可点任务（特征「$taskHit」），上滑找下一条（第 $taskSwipes/${CloudConfig.taskSwipeMax} 次）")
            swipeUp(frame)
            missCount = 0
            return CloudConfig.pollIntervalMs
        }

        // G) 未命中
        missCount++
        if (missCount >= CloudConfig.maxMissBeforeBack) {
            LogBus.warn("连续 $missCount 轮未匹配到目标，执行返回离开当前页")
            back("返回")
            missCount = 0
            return CloudConfig.backWaitMs
        }
        return if (sameScreenRounds >= 3) CloudConfig.idlePollIntervalMs else CloudConfig.pollIntervalMs
    }

    /**
     * 付费墙终止态处理：
     * 1) 只在弹窗取消热区里找「取消」类按钮，黑胶开通/付费按钮在任何环节都不会被点击；
     * 2) 点「取消」关闭弹窗后立即置位终止标记，主循环不再执行任何点击；
     * 3) 日志 + 悬浮条状态位同步提示，停留数秒后安全收尾退出。
     */
    private suspend fun quotaStop(
        items: List<OcrItem>,
        w: Int,
        h: Int,
        quota: OcrItem
    ): Long {
        val cancel = CloudText.quotaCancelHit(items, w, h)
        if (cancel == null) {
            quotaCancelMiss++
            if (quotaCancelMiss < CloudConfig.quotaCancelMissLimit) {
                LogBus.warn("检测到「${quota.text}」弹窗，但未定位到「取消」按钮：本轮不做任何点击（第 $quotaCancelMiss 次）")
                return 1500
            }
            quotaStopped = true
            taskJumpPending = false
            pendingSuccessCheck = false
            LogBus.error(CloudConfig.QUOTA_STOP_TEXT + "：弹窗存在但未识别到「取消」，已放弃点击并安全终止本轮")
            RunnerState.haltNotice = CloudConfig.QUOTA_STOP_TEXT
            RunnerState.message = CloudConfig.QUOTA_STOP_TEXT
            RunnerState.mode = RunnerState.Mode.IDLE
            delay(CloudConfig.quotaNoticeMs)
            return 0
        }
        quotaCancelMiss = 0

        LogBus.warn("检测到「${quota.text}」弹窗：严禁点击任何黑胶开通/付费按钮，仅点「${cancel.text}」关闭")
        tapAt(cancel.cx, cancel.cy, "关闭付费弹窗")
        lastClickAt["取消"] = System.currentTimeMillis()
        RunnerState.lastHit = "取消"

        quotaStopped = true
        missCount = 0
        taskJumpPending = false
        pendingSuccessCheck = false

        LogBus.error(CloudConfig.QUOTA_STOP_TEXT + "：已点「取消」关闭弹窗，本轮任务安全终止")
        RunnerState.haltNotice = CloudConfig.QUOTA_STOP_TEXT
        RunnerState.message = CloudConfig.QUOTA_STOP_TEXT
        RunnerState.mode = RunnerState.Mode.IDLE

        delay(CloudConfig.quotaNoticeMs)
        return 0
    }

    // ------------------------------------------------------------------
    // 匹配与点击
    // ------------------------------------------------------------------

    /** 按规则表顺序找可点目标，命中即点击并返回目标名 */
    private suspend fun findAndClick(items: List<OcrItem>, w: Int, h: Int, now: Long): String? {
        // 付费弹窗期间：除「取消」外一律不点（由 quotaStop 统一处理，这里只做兜底拦截）
        if (quotaStopped || CloudText.quotaHit(items, w, h) != null) return null
        // 任务列表页禁止关闭类目标：该页右上角是页面自身关闭钮
        val onTaskList = CloudText.isTaskListPage(items)
        for (rule in CloudConfig.rules) {
            if (!rule.enabled) continue
            if (onTaskList && rule.name in CloudConfig.closeRuleNames) {
                if (rule.name == "关闭" || rule.name == "关闭广告") {
                    LogBus.info("当前为任务列表页，跳过关闭类目标「${rule.name}」")
                }
                continue
            }
            val cd = lastClickAt[rule.name] ?: 0L
            if (now - cd < rule.cooldownMs) continue

            val cands = items.filter {
                CloudText.match(it.text, rule.name) && rule.roi.contains(it.cx, it.cy, w, h) &&
                    // 付费/黑胶开通类按钮永不点击（含「黑胶、会员、开通、畅听、元、VIP、￥」），
                    // 仅当识别文本与目标词完全一致时放行
                    !(CloudText.isPayDanger(it.text) && CloudText.norm(it.text) != CloudText.norm(rule.name)) &&
                    // 关闭类目标绝不接受「确认关闭」这类危险确认按钮
                    !(rule.name in CloudConfig.closeRuleNames &&
                        ("确认" in it.text || "清零" in it.text || "失去" in it.text))
            }
            if (cands.isEmpty()) continue

            val roiCx = rule.roi.cx * w
            val roiCy = rule.roi.cy * h
            val best = if (rule.corner) {
                cands.sortedWith(
                    compareByDescending<OcrItem> { it.score }
                        .thenByDescending { it.cx + (h - it.cy) }   // 偏右上
                ).first()
            } else {
                cands.sortedWith(
                    compareByDescending<OcrItem> { it.score }
                        .thenBy { (it.cx - roiCx).pow(2) + (it.cy - roiCy).pow(2) }
                ).first()
            }

            // 落点换算 + 点击前二次校验：普通目标绝不允许落入右上角关闭热区
            val x = safePointX(best, rule, w)
            if (!verifyPoint(x, best.cy, rule, w, h)) {
                LogBus.warn("命中「${rule.name}」但落点 (${(x / w * 100).toInt()}%,${(best.cy / h * 100).toInt()}%) 触及右上角关闭热区，已放弃本次点击")
                continue
            }
            tapAt(x, best.cy, rule.name)
            lastClickAt[rule.name] = now
            RunnerState.lastHit = rule.name
            return rule.name
        }
        return null
    }

    /**
     * 落点 X 坐标（采集帧像素）：
     * - 关闭类目标且文本带「×」（如「广告丨×」）时取框内右侧 × 字形位置，否则点框中心会落在「广告」二字上；
     * - 其余目标取文字框中心，并把落点水平限制在规则 ROI 内，避免贴近右侧关闭热区。
     */
    private fun safePointX(item: OcrItem, rule: CloudConfig.Rule, w: Int = 0): Float {
        if (rule.name in CloudConfig.closeRuleNames && CloudText.hasGlyphChar(item.text)) {
            return item.rightAnchor(0.80f)
        }
        if (w <= 0) return item.cx
        val left = rule.roi.x0 * w
        val right = rule.roi.x1 * w
        return item.cx.coerceIn(minOf(left, right), maxOf(left, right))
    }

    /** 点击前二次校验：普通目标落点不得进入右上角关闭热区，且必须仍在规则 ROI 内 */
    private fun verifyPoint(x: Float, y: Float, rule: CloudConfig.Rule, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return true
        val rX = x / w
        val rY = y / h
        if (rule.name !in CloudConfig.closeRuleNames && CloudConfig.CLOSE_HOTSPOT.containsRatio(rX, rY)) return false
        return rule.roi.contains(x, y, w, h)
    }

    /** 广告落地页底部 CTA */
    private fun findJumpCta(items: List<OcrItem>, w: Int, h: Int): OcrItem? =
        items.filter { CloudText.jumpCtaHit(it.text) && CloudConfig.CTA_JUMP.contains(it.cx, it.cy, w, h) }
            .sortedByDescending { it.score }
            .firstOrNull()
            ?: items.filter { CloudText.jumpCtaHit(it.text) && CloudConfig.AD_CTA.contains(it.cx, it.cy, w, h) }
                .sortedByDescending { it.score }
                .firstOrNull()

    /** 系统弹窗「允许」按钮 */
    private fun findAllow(items: List<OcrItem>, w: Int, h: Int): OcrItem? {
        for (target in CloudConfig.allowTargets) {
            val hit = items.filter { CloudText.match(it.text, target) }
                .filter { CloudConfig.SYS_ALLOW.contains(it.cx, it.cy, w, h) }
                .sortedByDescending { it.score }
                .firstOrNull()
            if (hit != null) return hit
        }
        return null
    }

    /** 关闭广告页：先按规则表文字目标，再按比例点右上角；返回是否发生了点击 */
    private suspend fun tryCloseAd(items: List<OcrItem>, w: Int = 0, h: Int = 0): Boolean {
        if (quotaStopped || CloudText.quotaHit(items, w, h) != null) {
            LogBus.info("付费弹窗期间禁用关闭类兜底，仅允许点「取消」")
            return false
        }
        if (CloudText.isTaskListPage(items)) {
            LogBus.info("任务列表页不做关闭类点击，跳过关闭动作")
            return false
        }
        val vw = if (w > 0) w else capture.frameWidth
        val vh = if (h > 0) h else capture.frameHeight
        // v4.1.8：右上角倒计时还没走完（或页面停留不足）时一律不点关闭，
        // 返回 true 表示「本次不关闭但无需再退页」，避免调用方误判为失败后直接按返回键跳出广告
        if (adSeenAt > 0L && !AdCountdown.allowClose(
                "网易云音乐", items, vh, CloudConfig.adCountdownMinSec,
                adSeenAt, CloudConfig.adNoCountdownMinStayMs, System.currentTimeMillis()
            )
        ) {
            LogBus.info("右上角倒计时未结束，暂不点关闭叉")
            return true
        }
        val names = listOf("×", "关闭广告", "关闭", "知道了", "完成", "收下")
        for (name in names) {
            val rule = CloudConfig.rules.firstOrNull { it.name == name } ?: continue
            val hit = items.filter { CloudText.match(it.text, name) && rule.roi.contains(it.cx, it.cy, vw, vh) }
                .sortedByDescending { it.score }
                .firstOrNull()
            if (hit != null) {
                tapAt(safePointX(hit, rule, vw), hit.cy, "关闭")
                return true
            }
        }
        return if (vw > 0 && vh > 0) {
            val frame = capture.grab() ?: return false
            try {
                tapCloseGlyph(frame, items)
            } finally {
                capture.releaseFrame(frame)
            }
        } else false
    }

    /**
     * 关闭钮兜底：
     * 1) 优先用 OCR 识别到的「×」条目（原始文本带 × 且位于顶部），点击点取框内右侧 × 字形；
     * 2) 无识别结果时才退回固定比例（0.92, 0.093）；
     * 3) 任务列表页直接拒绝，防止误关闭任务页。
     */
    private suspend fun tapCloseGlyph(frame: Bitmap, items: List<OcrItem> = emptyList()): Boolean {
        if (CloudText.isTaskListPage(items)) {
            LogBus.warn("任务列表页禁止图形「×」兜底（右上角为页面关闭钮）")
            return false
        }
        val glyph = CloudText.closeGlyphHit(items, frame.height)
        val x = glyph?.rightAnchor(0.85f) ?: (frame.width * 0.92f)
        val y = glyph?.cy ?: (frame.height * 0.093f)
        if (glyph != null) {
            LogBus.info("按 OCR 定位关闭×：文字框右端 (${(x / frame.width * 100).toInt()}%,${(y / frame.height * 100).toInt()}%)")
        }
        return tapAt(x, y, "关闭×")
    }

    // ------------------------------------------------------------------
    // 基础动作
    // ------------------------------------------------------------------
    private suspend fun tapAt(cx: Float, cy: Float, label: String): Boolean {
        val x = (cx * capture.scaleX).toInt()
        val y = (cy * capture.scaleY).toInt()
        if (dryRun) {
            RunnerState.clicks++
            RunnerState.lastHit = label
            LogBus.ok("模拟命中「$label」@($x,$y)（未点击）")
            delay(400)
            return true
        }
        if (A11yNode.available() && tapAtNode(cx, cy, label)) return true
        val ok = Clicker.tap(x, y)
        if (!ok) {
            LogBus.error("点击未生效：${Clicker.lastError()}")
            return false
        }
        RunnerState.clicks++
        RunnerState.lastHit = label
        return true
    }

    /** 无障碍优先点击：节点命中的是控件本体，比坐标更稳；不可用时回退坐标点击 */
    private suspend fun tapAtNode(cx: Float, cy: Float, label: String): Boolean {
        val x = (cx * capture.scaleX).toInt()
        val y = (cy * capture.scaleY).toInt()
        val tolerance = capture.scaleY * CLOUD_A11Y_TOLERANCE_RATIO * capture.frameHeight
        val viaNode = runCatching {
            A11yNode.clickByKeys(a11yKeysFor(label), x.toFloat(), y.toFloat(), tolerance)
        }.getOrDefault(false)
        if (viaNode) {
            RunnerState.clicks++
            RunnerState.lastHit = label
            LogBus.ok("无障碍节点命中「$label」@($x,$y)")
            return true
        }
        return false
    }

    /** 标签 → 无障碍节点文案（命中不到即回退坐标点击） */
    private fun a11yKeysFor(label: String): List<String> = when {
        label.contains("关闭") -> listOf("关闭", "知道了", "完成", "收下", "跳过")
        label.contains("允许") -> listOf("允许", "始终允许", "仅在使用中允许", "确定")
        label.contains("观看领奖励") -> listOf("观看领奖励", "观看", "领取奖励")
        label.contains("跳转") -> listOf("跳转", "去看看", "去观看", "立即查看", "点击查看", "查看详情")
        label.contains("领取") -> listOf("领取", "立即领取", "领取奖励", "收下")
        else -> listOf(label)
    }

    private fun back(label: String) {
        if (!dryRun) Clicker.back()
        RunnerState.lastHit = label
    }

    private fun swipeUp(frame: Bitmap) {
        if (dryRun) return
        val x = (frame.width / 2f * capture.scaleX).toInt()
        val y1 = (frame.height * 0.75f * capture.scaleY).toInt()
        val y2 = (frame.height * 0.35f * capture.scaleY).toInt()
        Clicker.swipe(x, y1, x, y2, 400)
    }

    private suspend fun applyBackoff() {
        if (failStreak <= 0) return
        val idx = (failStreak - 1).coerceIn(0, CloudConfig.failBackoffMs.size - 1)
        val ms = CloudConfig.failBackoffMs[idx]
        LogBus.info("连续失败 $failStreak 次，退避 ${ms / 1000}s 后继续")
        delay(ms)
    }

    private fun fail() {
        failStreak++
        failTotal++
    }

    /** 拉起网易云音乐（优先 shell am，其次 startActivity） */
    private fun launchCloud(): Boolean {
        // v4.2.0：先解析实际安装包名（兼容渠道变体包 / 包可见性受限场景）
        val pkg = AppFinder.resolve(context, Platform.CLOUD)?.pkg ?: CloudConfig.PKG
        if (Clicker.channel() == Clicker.Channel.SHIZUKU) {
            if (ShizukuUtil.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 5000)) {
                return true
            }
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /** 识别预览按内容变化节流，避免刷屏 */
    private fun logPreview(items: List<OcrItem>) {
        if (items.isEmpty()) return
        val preview = items.take(10).joinToString(" | ") { "${it.text}@(${it.cx.toInt()},${it.cy.toInt()})" }
        if (preview != lastPreview) {
            lastPreview = preview
            sameScreenRounds = 0
            LogBus.info("· 识别: $preview")
        } else {
            sameScreenRounds++
        }
    }
}
