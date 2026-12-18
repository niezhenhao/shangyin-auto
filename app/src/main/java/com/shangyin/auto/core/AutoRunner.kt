package com.shangyin.auto.core

import android.graphics.Bitmap
import com.shangyin.auto.a11y.A11yNode
import com.shangyin.auto.util.LogBus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.pow

/**
 * 运行状态，供主界面与悬浮窗订阅。
 */
object RunnerState {
    enum class Mode { IDLE, RUNNING, SIMULATING }

    @Volatile var mode: Mode = Mode.IDLE
    /** 当前运行的业务入口：悬浮条与主界面据此只展示对应那一项 */
    @Volatile var platform: Platform = Platform.QISHUI
    @Volatile var rounds: Int = 0
    @Volatile var clicks: Int = 0
    @Volatile var lastHit: String = "-"
    @Volatile var paused: Boolean = false
    @Volatile var message: String = "待命"

    /**
     * 停止原因提示（v3.2.0）：本轮因业务原因主动终止时写入，例如
     * 「今日免费听歌额度已用完，已停止」。停止后悬浮条状态位直接显示该文案，
     * 不再显示无信息量的「待命」。
     */
    @Volatile var haltNotice: String = ""

    /**
     * 网易云界面版本命中结果（v4.1.3）：V1=旧版（拼图+领30分钟），V2=新版（领福利+领时长）。
     * 由 CloudFlowRunner 在运行中写入，主界面与悬浮条据此显示当前命中的版本。
     */
    @Volatile var cloudVersion: String = ""

    fun reset(m: Mode, p: Platform = Platform.QISHUI) {
        mode = m
        platform = p
        rounds = 0
        clicks = 0
        lastHit = "-"
        paused = false
        haltNotice = ""
        if (p == Platform.CLOUD) cloudVersion = ""
        message = if (m == Mode.SIMULATING) "模拟中" else "运行中"
    }

    fun stop() {
        mode = Mode.IDLE
        paused = false
        message = haltNotice.ifBlank { "已停止" }
    }
}

/**
 * 自动看广告主循环：截图 → OCR → 直播间判定 → 广告期收尾状态机 → 入口匹配 → 点击 → 冷却。
 *
 * v2.0.0 行为约定：
 * - 连续 N 次未匹配到目标【只写一条日志提示】，绝不自动返回、不暂停、不关闭任何页面，循环继续跑；
 * - 日志预览按内容变化节流，空闲时自动放慢轮询，降低 CPU 与耗电；
 * - 帧缓冲由 ScreenCapture 复用，本类只负责归还，不再 recycle。
 *
 * v3.8.0 关键修复（按用户录屏逐帧校准）：
 * 1. 广告页顶部「领取成功 ×」是一个整框，OCR 只给出框中心（x≈0.849），
 *    旧逻辑点在「领取」二字上，X 永远不会被点到。现在改为
 *    文字（含 × 时取框内右端）→ 图形 ×（像素级）→ 固定坐标 三级兜底；
 * 2. 广告播完判定从「见到字样就点」改为「画面静止 + 角标 / 最短观看时长」，
 *    避免广告还在播就关掉丢奖励；
 * 3. 广告结束先看有没有奖励面板可领（领取奖励 / 收下 / 继续观看），
 *    领完再决定是否点 X 关闭；广告条消失后若既无面板也不再点 X，
 *    避免误关免费听歌页；
 * 4. 每次点击先走无障碍节点（精确命中控件本体），失败再回退坐标点击。
 */
class AutoRunner(
    private val capture: ScreenCapture,
    private val ocr: OcrEngine,
    private val dryRun: Boolean
) {

    /** 广告期收尾阶段 */
    private enum class Phase { SEEK, IN_AD, AD_END, CLAIM, CLOSE }

    private var missCount = 0
    private var missNoticed = false
    private var lastPreview = ""
    private var sameScreenRounds = 0
    private val maxRounds = if (dryRun) AutoConfig.simulateRounds else Int.MAX_VALUE
    private val startAt = System.currentTimeMillis()

    // ---- v3.8.0 收尾状态 ----
    private var phase = Phase.SEEK
    private var adEnterAt = 0L
    private var endSince = 0L
    private var closeTries = 0
    private var claimTries = 0
    private var backTried = false
    private var panelWaitRounds = 0
    private var lastSig = 0L
    private var staticRounds = 0
    private var lastSkipAt = 0L
    private var lastAdWarnAt = 0L
    private var grabFailStreak = 0

    /** v4.1.8：首次见到广告页的时间戳，倒计时守卫用它算「无倒计时文案」时的页面停留时长 */
    private var adSeenAt = 0L

    /** v4.1.9：结果页（领取奖励/恭喜获得）日志节流，避免每轮刷屏 */
    private var lastResultPageLogAt = 0L

    /**
     * v4.2.1：最后一次成功点击右上角 × 的时间戳。
     * 用于区分两种「领取奖励」页：
     * - 从未点过 ×（广告页仍在场）→ 走 v4.1.9 规则，先关闭不领取；
     * - 已经点过 ×、页面仍停在该结果页 → 必须点「领取奖励」推进，继续下一个广告。
     */
    private var adClosedAt = 0L

    /** v4.3.2：本轮已尝试「取消 / 暂不 / 坚持退出」终止直播·下载类广告的次数 */
    private var cancelTries = 0

    /** v4.3.2：倒计时长时间不归零的降级逃生次数，超过上限直接结束本轮（禁止无限卡住） */
    private var stallEscapes = 0

    /** v4.2.1：汽水音乐入口导航进度 0=待点底部「福利」 1=待点「免费听时长」 2=已完成/已放弃 */
    private var entryStep = 0
    private var entryTries = 0
    private var entryLastAt = 0L

    // ---- v3.9.3 会员期数到账终止态 ----
    /** 命中「第 30 日畅听」等会员期数到账文案后置 true，主循环下一轮直接退出 */
    private var halted = false

    /**
     * 业务终止：写入终止提示、把运行状态切回待命，并让主循环下一轮退出。
     * 终止态下不再点击任何按钮（后续 step 不会被调用）。
     */
    private fun finishRun(notice: String) {
        halted = true
        RunnerState.haltNotice = notice
        RunnerState.lastHit = "第30日畅听"
        RunnerState.stop()
    }

    suspend fun run() {
        // v4.2.1：每次启动都从入口导航第①步开始，并清空「已点过关闭」的时间戳
        entryStep = 0
        entryTries = 0
        entryLastAt = 0L
        adClosedAt = 0L
        LogBus.ok(
            if (dryRun) "开始模拟：只识别不点击，最多 ${AutoConfig.simulateRounds} 轮"
            else "开始运行：目标 ${AutoConfig.targets.joinToString(" / ")}"
        )
        LogBus.info("点击通道：${Clicker.channelName()}｜轮询 ${AutoConfig.pollIntervalMs}ms")

        while (!halted && currentCoroutineContext().isActive) {
            if (dryRun && (RunnerState.rounds >= maxRounds ||
                        System.currentTimeMillis() - startAt > AutoConfig.simulateTimeoutMs)
            ) {
                LogBus.ok("模拟结束：共 ${RunnerState.rounds} 轮，识别到候选 ${RunnerState.clicks} 次")
                break
            }
            // 用户主动暂停（悬浮条/主界面）时才等待
            while (RunnerState.paused && currentCoroutineContext().isActive) delay(300)
            if (!currentCoroutineContext().isActive) break

            val frame = capture.grab()
            if (frame == null) {
                grabFailStreak++
                if (grabFailStreak == 1 || grabFailStreak % 5 == 0) {
                    LogBus.warn("截图失败，检查屏幕录制授权后重试（连续 ${grabFailStreak} 次）")
                }
                if (grabFailStreak >= 20) {
                    RunnerState.haltNotice = "连续 $grabFailStreak 次截图失败：请检查屏幕录制授权"
                    LogBus.error(RunnerState.haltNotice)
                    grabFailStreak = 0
                }
                delay(1500)
                continue
            }
            grabFailStreak = 0

            var consumed = false
            try {
                consumed = step(frame)
            } catch (t: Throwable) {
                LogBus.error("本轮异常：${t.message}")
            } finally {
                capture.releaseFrame(frame)
            }

            RunnerState.rounds++
            val wait = when {
                consumed -> 0L
                sameScreenRounds >= 3 -> AutoConfig.idlePollIntervalMs
                else -> AutoConfig.pollIntervalMs
            }
            if (wait > 0) delay(wait)
        }
    }

    /** 返回 true 表示本轮已处理（并自带等待），false 表示需要外部等待 */
    private suspend fun step(frame: Bitmap): Boolean {
        val items = ocr.recognize(frame)
        if (items.isEmpty()) {
            onMiss("OCR 无结果")
            return false
        }

        // 0. 会员期数到账（第 30 日畅听）：账号已到顶，命中即暂停运行并退出，不再点击任何按钮
        val memberLine = QishuiText.memberDaysHit(items)
        if (memberLine != null) {
            val notice = "已到第30日畅听，已自动停止运行"
            LogBus.ok("⚑ 识别到「${memberLine.text}」→ $notice")
            finishRun(notice)
            return true
        }

        // 识别预览只在内容变化时输出，避免刷屏与字符串分配
        val preview = items.take(10)
            .joinToString(" | ") { "${it.text}@(${it.cx.toInt()},${it.cy.toInt()})" }
        if (preview != lastPreview) {
            lastPreview = preview
            sameScreenRounds = 0
            LogBus.info("· 识别: $preview")
        } else {
            sameScreenRounds++
        }

        val vw = frame.width
        val vh = frame.height

        // 1. 直播间误入判定
        val live = items.any { TextMatch.isLiveTop(it.text, it.cy, vh) }
        if (live) {
            // v4.3.2：同一条提示做节流，用户手动退出直播后不再每轮刷「退直播间」
            LiveAdGuard.notice("live-top", "⚡ 检测到顶部[关注/更多直播]，退直播间")
            if (!dryRun) Clicker.back()
            RunnerState.lastHit = "退直播间"
            // 已退过一次直播，说明用户的手动关闭被广告弹回，短时间内不再弹「找不到取消」提示
            LiveAdGuard.mute("live-ad-no-cancel")
            delay(1500)
            return true
        }

        // 2. 画面动/静判定（用于广告播完识别）
        val sig = QishuiText.frameSignature(frame)
        if (QishuiText.signatureDiff(sig, lastSig) > AutoConfig.adStaticDiff) {
            staticRounds = 0
        } else {
            staticRounds++
        }
        lastSig = sig

        // 3. 广告期识别
        val adPage = QishuiText.isAdPage(items, vh)
        val adDone = QishuiText.adDoneHit(items, vh)
        // 奖励面板只在「已进入广告流程」时才认，避免把免费听歌页的入口当成面板
        val panel = (adPage || adDone || phase != Phase.SEEK) &&
            QishuiText.rewardPanelHit(items, vw, vh)

        if (adPage || adDone || phase != Phase.SEEK) {
            return handleAdFlow(items, frame, adPage, adDone, panel)
        }

        // 3.5 v4.2.1：先按截图顺序走入口导航（底部①福利 → ②免费听时长），
        //     真正进入看广告界面后，再交回既有看广告流程（seek → 广告期收尾）。
        if (entryStep < 2) {
            val navigating = navigateQishuiEntry(items, frame)
            if (navigating) return true
        }

        // 4. 普通页：找入口
        return seek(items, frame)
    }

    // ------------------------------------------------------------------
    // 广告期：先领奖励面板，再关闭广告
    // ------------------------------------------------------------------
    private suspend fun handleAdFlow(
        items: List<OcrItem>,
        frame: Bitmap,
        adPage: Boolean,
        adDone: Boolean,
        panel: Boolean
    ): Boolean {
        val now = System.currentTimeMillis()
        val vw = frame.width
        val vh = frame.height
        val adPresent = adPage || adDone

        // ---------- A. 广告条已消失：可能已自动关闭并回落到免费听歌页 ----------
        if (!adPresent) {
            // A0-pre. v4.2.1 修复：右上角 × 已经点过（广告页已被要求关闭），但页面仍停在
            //     「第19日免费听 + 领取奖励」这类结果页时，必须点「领取奖励」推进、领完继续下一个广告；
            //     只有从未点过 ×（广告页还在场）时，才走下面 v4.1.9「先关闭、不领取」的规则。
            val resultHitNow = QishuiText.resultPageHit(items, vw, vh)
            val justClosed = adClosedAt > 0L && now - adClosedAt <= AutoConfig.closedResultWindowMs
            if (claimClosedResultPage(items, frame, now)) return true
            // A0. v4.1.9 修复：顶部「广告 / 领取成功」角标没被 OCR 认出来时，只要页面同时出现
            //     「立即打开 / 立即下载 / 了解详情」这类外跳按钮和「领取奖励 / 恭喜获得」等结果文案，
            //     就说明这层还是广告落地页，必须先点右上角 × 关闭，绝不能把「领取奖励」当浮层点掉而跳走。
            //     只有外跳按钮命中才算，避免误伤 App 自己的免费听页面（那里的「领取奖励」要正常点）。
            //     v4.2.1：已经点过 × 的页面不再重复关闭（否则会一直关不掉并最终报「无法关闭」）。
            if (!justClosed && QishuiText.landingPageHit(items, vw, vh) && resultHitNow) {
                if (now - lastResultPageLogAt > 5_000L) {
                    lastResultPageLogAt = now
                    LogBus.info("广告已播完并出现领取结果页，先点右上角 × 关闭该页（不领取、不跳转）")
                }
                return closeAd(items, frame, force = true)
            }
            val claim = if (panel) QishuiText.panelClaimHit(items, vw, vh) else null
            if (claim != null && claimTries < AutoConfig.maxClaimTries) {
                return tryClaim(claim, "奖励面板")
            }
            if (phase == Phase.IN_AD || phase == Phase.CLAIM || phase == Phase.AD_END) {
                panelWaitRounds++
                if (panelWaitRounds <= 4 && now - adEnterAt < 30_000L) {
                    if (panelWaitRounds == 1) {
                        LogBus.info("广告已结束，正在等待「领取奖励」面板出现")
                    }
                    return false
                }
                LogBus.warn("广告结束后未发现可领取的奖励面板，按普通页继续（不会再点右上角 X）")
            } else {
                LogBus.ok("广告已关闭，继续寻找下一个入口")
            }
            resetFlow()
            return false
        }

        // ---------- B. 广告页在场：进入收尾流程 ----------
        if (phase == Phase.SEEK) {
            phase = Phase.IN_AD
            adEnterAt = now
            adSeenAt = now
            LogBus.info(
                "进入广告页：顶部${if (adDone) "已出现「领取成功」角标" else "为广告条"}，开始等待广告播完"
            )
        }
        if (adEnterAt == 0L) adEnterAt = now

        // B0-live. v4.3.2（GitHub issue 反馈）：广告页出现「进入直播 / 立即下载 / 软件商店」这类内容时，
        //     倒计时读得再准也拿不到奖励——这类广告会把页面一直挂在直播页，用户手动关掉后还会被
        //     自动弹回直播。改为优先点广告内的「取消 / 暂不 / 坚持退出」把这一层终止掉；
        //     真的找不到取消按钮时才退回原有关闭 × 流程，保证不回归既有正常广告链路。
        val liveAd = LiveAdGuard.liveOrDownloadAd(items)
        if (liveAd != null) {
            val cancel = LiveAdGuard.cancelButton(items, vw, vh)
            if (cancel != null && cancelTries < AutoConfig.maxCancelTries) {
                return cancelLiveAd(cancel, liveAd, vw)
            }
            if (cancel == null) {
                LiveAdGuard.notice(
                    "live-ad-no-cancel",
                    "广告页出现「$liveAd」但没有可点的「取消」，先按关闭 × 流程处理"
                )
            }
        }

        // B0-pre. v4.2.1 修复：× 已经点过、页面却仍回到「第19日免费听 + 领取奖励」结果页时
        //     （广告条还挂在顶部，属于广告 SDK 的回流页），必须点「领取奖励」推进下一个广告，
        //     不能继续重复点 ×——那样只会把关闭次数耗完并最终报「无法关闭」。
        if (claimClosedResultPage(items, frame, now)) return true

        // B0. v4.1.9 修复：广告已播完（出现「领取成功」角标，或倒计时已归零/消失）且页面主体出现
        //     「领取奖励 / 恭喜获得 / 立即打开」等结果页文案时，说明广告已切到领奖结果页。
        //     此时必须优先点右上角 × 关闭广告页，绝不能再把结果页当成奖励浮层去点「领取奖励」，
        //     否则会直接跳走、广告页一直没关。广告还在播时不做此判定，避免误关。
        val adOver = adDone || AdCountdown.allowClose(
            "汽水音乐", items, vh, AutoConfig.adCountdownMinSec,
            adSeenAt, AutoConfig.adNoCountdownMinStayMs, now
        )
        if (adOver && QishuiText.resultPageHit(items, vw, vh)) {
            if (now - lastResultPageLogAt > 5_000L) {
                lastResultPageLogAt = now
                LogBus.info("倒计时结束并出现领取结果页，先点右上角 × 关闭广告页（不领取、不跳转）")
            }
            return closeAd(items, frame, force = true)
        }

        // B1. 面板优先：仅在广告页已消失（回到 App 内浮层）时才领取，广告页在场一律先关
        if (panel && !adPresent) {
            val claim = QishuiText.panelClaimHit(items, vw, vh)
            if (claim != null && claimTries < AutoConfig.maxClaimTries) {
                return tryClaim(claim, "奖励面板")
            }
            if (claim == null && claimTries < AutoConfig.maxClaimTries) {
                // 面板在但这一帧没认出按钮：原地有限等待，别急着关，更别退回上一页
                panelWaitRounds++
                if (panelWaitRounds <= 6) {
                    if (panelWaitRounds == 1) LogBus.info("奖励面板已出现，正在等待「领取」按钮识别")
                    return false
                }
                LogBus.warn("奖励面板停留超过 6 轮仍无可点按钮，转为关闭广告")
            } else if (claimTries >= AutoConfig.maxClaimTries) {
                LogBus.warn("领取奖励已尝试 $claimTries 次仍未消失，转为关闭广告")
            }
        }

        // B2. 广告是否播完
        val timeoutEnd = now - adEnterAt >= AutoConfig.adMaxWaitMs
        val staticEnd = staticRounds >= AutoConfig.adStaticRounds &&
            (adDone || now - adEnterAt >= AutoConfig.adMinWatchMs)
        val ended = adDone || (adPage && (staticEnd || timeoutEnd))

        if (!ended) {
            phase = Phase.IN_AD

            // B2-a. v4.3.2：倒计时还没读完，但广告层已被新弹窗覆盖 / 页面已切走
            //       （issue 反馈「广告在剩余约 5 秒时直接弹出窗口，程序还在判断结束时间，
            //       弹窗不能算时，导致一直卡住」）→ 立即中断旧倒计时判定，转入收尾。
            val covered = LiveAdGuard.coveredByPopup(items)
            if (covered != null) {
                return popupInterrupt(items, frame, covered)
            }

            // B2-b. v4.3.2：倒计时长时间读不到归零（应用商店类广告「倒计时未归零」）
            //       → 超时降级：点取消 / 返回键 / 结束本轮，绝不无限等。
            val blockedNow = AdCountdown.blocker(items, vh)
            if (LiveAdGuard.stalled(blockedNow, adEnterAt, AutoConfig.adMaxWaitMs, now)) {
                return stallEscape(items, frame, blockedNow ?: "倒计时未归零")
            }

            trySkip(items, frame)
            if (now - lastAdWarnAt > 10_000L) {
                lastAdWarnAt = now
                LogBus.info(
                    "广告播放中：已等 ${(now - adEnterAt) / 1000}s，画面" +
                        if (staticRounds > 0) "静止 $staticRounds 轮" else "在变化"
                )
            }
            return false
        }

        // B3. 结束确认：稳定观察一小段，避免角标刚弹出时误点
        if (phase != Phase.AD_END) {
            phase = Phase.AD_END
            endSince = now
            LogBus.info(
                "判定广告已播完（" +
                    when {
                        adDone -> "已出现「领取成功」角标"
                        timeoutEnd -> "超时收尾"
                        else -> "画面静止"
                    } + "），准备收尾"
            )
        }
        if (now - endSince < AutoConfig.adEndWaitMs) return false

        // B4. v4.1.9：广告页仍在场时不再补点「领取奖励」面板，直接进入关闭流程，
        //     避免把结果页的领取按钮当成浮层按钮点掉而跳离广告页。
        // if (panel && claimTries < AutoConfig.maxClaimTries) {
        //     val late = QishuiText.panelClaimHit(items, vw, vh)
        //     if (late != null) return tryClaim(late, "奖励面板")
        // }

        // B5. 关闭广告
        return closeAd(items, frame)
    }

    /** 领取奖励面板按钮；成功返回 true（自带等待） */
    private suspend fun tryClaim(claim: OcrItem, from: String): Boolean {
        phase = Phase.CLAIM
        val x = (claim.cx * capture.scaleX).toInt()
        val y = (claim.cy * capture.scaleY).toInt()
        LogBus.add(
            "—— $from 命中「${claim.text}」 置信度 ${"%.2f".format(claim.score)}",
            LogBus.LEVEL_OK
        )
        val ok = tapSmart(x, y, listOf(claim.text, "领取", "收下", "继续观看"), "领取奖励")
        claimTries++
        if (ok) {
            missCount = 0
            missNoticed = false
            delay(AutoConfig.claimWaitMs)
        } else {
            delay(600)
        }
        return true
    }

    /** 广告播放中：命中「跳过」文案时点击，加速进入收尾 */
    private suspend fun trySkip(items: List<OcrItem>, frame: Bitmap) {
        val now = System.currentTimeMillis()
        if (now - lastSkipAt < 4_000L) return
        val skip = items.firstOrNull { it.text.contains("跳过") && it.score >= AutoConfig.ocrScore }
            ?: return
        if (skip.cx < 0.55f * frame.width || skip.cy > 0.35f * frame.height) return
        // v4.1.8：右上角倒计时还没走完时不点「跳过」，避免奖励没到账就跳出广告
        if (adSeenAt > 0L && !AdCountdown.allowClose(
                "汽水音乐", items, frame.height, AutoConfig.adCountdownMinSec,
                adSeenAt, AutoConfig.adNoCountdownMinStayMs, now
            )
        ) {
            return
        }
        lastSkipAt = now
        if (dryRun) {
            LogBus.ok("模拟命中「跳过广告」@(${skip.cx.toInt()},${skip.cy.toInt()})")
            return
        }
        val x = (skip.cx * capture.scaleX).toInt()
        val y = (skip.cy * capture.scaleY).toInt()
        if (tapSmart(x, y, listOf("跳过广告", "跳过"), "跳过广告")) {
            LogBus.ok("已点击「跳过广告」，加速收尾")
            delay(800)
        }
    }

    // ------------------------------------------------------------------
    // v4.3.2：直播 / 下载类广告的「取消」终止（issue 反馈主诉）
    // ------------------------------------------------------------------

    /**
     * 点广告内的「取消 / 暂不 / 坚持退出」终止这一层。
     *
     * 与 closeAd 的分工：closeAd 是等倒计时归零后点右上角 ×（拿奖励的正路）；
     * 这里是在广告已经把页面挂成直播页 / 下载页时**主动放弃奖励**，只求把这一层干掉，
     * 避免「反复弹窗 + 自动跳回直播」。因此不受倒计时守卫限制。
     */
    private suspend fun cancelLiveAd(cancel: OcrItem, from: String, vw: Int): Boolean {
        phase = Phase.CLOSE
        cancelTries++
        val nx = LiveAdGuard.cancelPointX(cancel, vw)
        val x = (nx * capture.scaleX).toInt()
        val y = (cancel.cy * capture.scaleY).toInt()
        val text = cancel.text.trim()
        val label = "取消广告(「$text」)"
        LogBus.info("· 广告页出现「$from」，按 issue 反馈优先点「$text」终止该层 → ($x,$y)")
        val done = tapSmart(x, y, listOf(text, "取消", "关闭", "跳过"), label)
        if (!done) {
            LogBus.error("点「$text」未生效：${Clicker.lastError()}")
            delay(600)
            return true
        }
        adClosedAt = System.currentTimeMillis()
        LiveAdGuard.reset("close-fail")
        delay(AutoConfig.cancelWaitMs)
        // 这一层已放弃，回入口重新推进下一个广告
        resetForNextAd()
        return true
    }

    /**
     * v4.3.2：广告中途弹出新窗口 / 页面被覆盖时的中断处理。
     *
     * 用户反馈「广告在剩余约 5 秒时直接弹出窗口，此时还在判断结束时间，弹窗不能算时，
     * 导致一直卡住」。处理顺序：点弹窗里的取消类按钮 → 没有就返回键 → 清广告态回入口，
     * 绝不再拿旧倒计时继续等。
     */
    private suspend fun popupInterrupt(items: List<OcrItem>, frame: Bitmap, popup: String): Boolean {
        phase = Phase.CLOSE
        LogBus.info("倒计时等待中检测到弹窗「$popup」覆盖广告页，立即中断倒计时判定并转入收尾")
        adSeenAt = 0L
        val vw = frame.width
        val vh = frame.height
        val cancel = LiveAdGuard.cancelButton(items, vw, vh)
        if (cancel != null) {
            val text = cancel.text.trim()
            val x = (LiveAdGuard.cancelPointX(cancel, vw) * capture.scaleX).toInt()
            val y = (cancel.cy * capture.scaleY).toInt()
            val ok = tapSmart(x, y, listOf(text, "取消", "关闭"), "中断弹窗(「$text」)")
            if (ok) {
                adClosedAt = System.currentTimeMillis()
                delay(AutoConfig.cancelWaitMs)
                resetForNextAd()
                return true
            }
        }
        if (!dryRun) Clicker.back()
        RunnerState.lastHit = "弹窗中断"
        delay(1200)
        resetForNextAd()
        return true
    }

    /**
     * v4.3.2：倒计时长时间读不到归零（应用商店类广告）的降级逃生。
     *
     * 顺序：先点取消 / 关闭一次 → 没有按钮就按返回键 → 次数用尽则记录原因并结束本轮。
     * 目的：把「一直卡住」变成「有上限、有日志、可恢复的退出」。
     */
    private suspend fun stallEscape(items: List<OcrItem>, frame: Bitmap, blocked: String): Boolean {
        stallEscapes++
        val waited = (System.currentTimeMillis() - adEnterAt) / 1000
        LogBus.warn("倒计时等待已 ${waited}s 仍未归零（$blocked），第 $stallEscapes 次超时降级")
        if (stallEscapes > AutoConfig.maxStallEscapes) {
            val notice = "倒计时长时间未归零（$blocked），已结束本轮；请手动关闭广告后重新开始"
            LogBus.error(notice)
            finishRun(notice)
            return false
        }
        val vw = frame.width
        val vh = frame.height
        val cancel = LiveAdGuard.cancelButton(items, vw, vh)
        if (cancel != null) {
            val text = cancel.text.trim()
            val x = (LiveAdGuard.cancelPointX(cancel, vw) * capture.scaleX).toInt()
            val y = (cancel.cy * capture.scaleY).toInt()
            if (tapSmart(x, y, listOf(text, "取消", "关闭"), "超时降级(「$text」)")) {
                adClosedAt = System.currentTimeMillis()
                delay(AutoConfig.cancelWaitMs)
            }
        } else if (!dryRun) {
            Clicker.back()
            delay(1000)
        }
        // 重新开始一轮广告判定，次数受 maxStallEscapes 限制
        resetFlow()
        return true
    }

    // ------------------------------------------------------------------
    // 关闭广告 X：文字 → 图形 × → 固定坐标
    // ------------------------------------------------------------------
    private suspend fun closeAd(
        items: List<OcrItem>,
        frame: Bitmap,
        force: Boolean = false
    ): Boolean {
        val vw = frame.width
        val vh = frame.height

        // v4.1.8：右上角倒计时未走完一律不点叉；停留超过上限则强制放行，避免卡死
        val closeNow = System.currentTimeMillis()
        if (adSeenAt <= 0L) adSeenAt = closeNow
        val waitedMs = closeNow - adSeenAt
        // v4.1.9：来自「领取奖励 / 恭喜获得」结果页的关闭请求直接放行，
        // 结果页上已没有倒计时文案，不能再用停留时长去等
        val forceClose = force || waitedMs > AutoConfig.adMaxWaitMs + 30_000L
        if (force) {
            // v4.2.3：结果页强制关闭也必须先确认倒计时已归零。真机上「01秒后可领取奖励」时
            //         页面同样带「立即下载 / 免费听」等结果页文案，直接 force 会在 01 秒就点 ×，
            //         奖励没到账且广告页没真关，后续识别全部失败。未归零一律退回等待。
            val blocked = AdCountdown.blocker(items, vh)
            if (blocked != null) {
                // v4.3.2：倒计时长时间读不到归零（应用商店类广告）→ 超时降级，不再无限等
                if (LiveAdGuard.stalled(blocked, adEnterAt, AutoConfig.adMaxWaitMs)) {
                    return stallEscape(items, frame, blocked)
                }
                LogBus.info("倒计时未归零（$blocked），不点 ×，继续等待归零")
                return false
            }
            LogBus.info("倒计时已归零，直接点右上角 × 关闭，不再等倒计时")
        } else if (forceClose) {
            LogBus.warn("广告页已停留 ${waitedMs / 1000}s，超过倒计时等待上限，按兜底流程尝试关闭")
        } else if (!AdCountdown.allowClose(
                "汽水音乐", items, vh, AutoConfig.adCountdownMinSec,
                adSeenAt, AutoConfig.adNoCountdownMinStayMs, closeNow
            )
        ) {
            return false
        }

        if (closeTries >= AutoConfig.maxCloseTries) {
            if (!backTried) {
                backTried = true
                LogBus.warn("关闭 X 已尝试 $closeTries 次仍未生效，退回键兜底")
                if (!dryRun) Clicker.back()
                adClosedAt = System.currentTimeMillis()
                RunnerState.lastHit = "返回键收尾"
                delay(AutoConfig.closeWaitMs)
                return true
            }
            stallEscapes++
            if (stallEscapes > AutoConfig.maxStallEscapes) {
                val notice = "广告页反复关闭失败（$closeTries 次），已结束本轮；请手动关闭广告后重新开始"
                LogBus.error(notice)
                finishRun(notice)
                return false
            }
            // v4.3.2：这条提示改为去重 + 节流，用户手动关掉后 2 分钟内不再重复弹
            LiveAdGuard.notice(
                "close-fail",
                "广告页无法关闭，请手动点一次右上角 ×（已停止重试，避免误操作）"
            )
            // 重置阶段并重新计时，避免死循环空转
            phase = Phase.IN_AD
            adEnterAt = System.currentTimeMillis()
            closeTries = 0
            backTried = false
            delay(AutoConfig.clickCooldownMs)
            return false
        }

        phase = Phase.CLOSE

        // ---- 一级：文字（含 × 时取框内右端，即 × 所在处）----
        val textHit = QishuiText.closeTextHit(items, vh)
        if (textHit != null) {
            val nx = QishuiText.closePointX(textHit, vw)
            val x = (nx * capture.scaleX).toInt()
            val y = (textHit.cy * capture.scaleY).toInt()
            val label = "关闭X(文字「${textHit.text}」)"
            LogBus.info("· 关闭一级兜底：$label → ($x,$y)")
            if (tapSmart(x, y, listOf(textHit.text, "关闭", "×", "知道了", "完成"), label)) {
                closeTries++
                // v4.2.1：记录「已点过关闭」，后续若页面停在领取结果页就必须改成点领取推进
                adClosedAt = System.currentTimeMillis()
                delay(AutoConfig.closeWaitMs)
                return true
            }
        }

        // ---- 二级：图形 ×（像素级定位，OCR 认不出时兜底）----
        val spot = CloseGlyphFinder.find(
            frame,
            AutoConfig.closeGlyphRoiX0,
            AutoConfig.closeGlyphRoiX1,
            AutoConfig.closeGlyphRoiY0,
            AutoConfig.closeGlyphRoiY1
        )
        if (spot != null) {
            val x = (spot.cx * capture.scaleX).toInt()
            val y = (spot.cy * capture.scaleY).toInt()
            val label = "关闭X(图形 置信度 ${"%.2f".format(spot.score)})"
            LogBus.info("· 关闭二级兜底：$label → ($x,$y) 极性 ${spot.polarity}")
            if (tapSmart(x, y, listOf("关闭", "×"), label)) {
                closeTries++
                // v4.2.1：记录「已点过关闭」，后续若页面停在领取结果页就必须改成点领取推进
                adClosedAt = System.currentTimeMillis()
                delay(AutoConfig.closeWaitMs)
                return true
            }
        }

        // ---- 三级：固定坐标（录屏校准：× 中心约 0.918, 0.058）----
        val fx = (AutoConfig.closeFixedX * vw * capture.scaleX).toInt()
        val fy = (AutoConfig.closeFixedY * vh * capture.scaleY).toInt()
        LogBus.info("· 关闭三级兜底：固定坐标 → ($fx,$fy)")
        if (tapSmart(fx, fy, listOf("关闭", "×"), "关闭X(固定坐标)")) {
            closeTries++
            adClosedAt = System.currentTimeMillis()
            delay(AutoConfig.closeWaitMs)
            return true
        }

        closeTries++
        LogBus.error("三级关闭兜底均未点击成功：${Clicker.lastError()}")
        delay(600)
        return true
    }

    // ------------------------------------------------------------------
    // v4.2.1：汽水音乐入口导航（按真机截图顺序：底部①福利 → ②免费听时长）
    // ------------------------------------------------------------------

    /**
     * 按截图顺序走入口：底部导航「福利」→ 福利页「免费听时长」。
     * 返回 true 表示本轮已处理（点了或在等待校验），false 表示导航已结束，交回原流程。
     * 每一步点击后都重新截图校验页面是否切换，未切换则重试；超过上限明确提示并回退原入口查找。
     */
    private suspend fun navigateQishuiEntry(items: List<OcrItem>, frame: Bitmap): Boolean {
        val now = System.currentTimeMillis()
        val vw = frame.width
        val vh = frame.height

        // 已经在看广告界面（广告条 / 领取成功角标 / 领取奖励结果页）→ 导航结束，交回既有广告流程
        if (QishuiText.adEntryHit(items, vw, vh)) {
            entryStep = 2
            entryTries = 0
            RunnerState.lastHit = "已进入看广告界面"
            LogBus.ok("已进入汽水音乐看广告界面，开始既有看广告流程")
            return false
        }
        if (now - entryLastAt < AutoConfig.clickCooldownMs) return false

        // ---- 第①步：底部导航「福利」----
        if (entryStep == 0) {
            if (QishuiText.welfarePageHit(items, vw, vh)) {
                entryStep = 1
                entryTries = 0
                entryLastAt = now
                LogBus.info("入口导航①：当前已在福利页，直接进入第②步「免费听时长」")
                return true
            }
            val tab = QishuiText.welfareTabHit(items, vw, vh)
            val px = if (tab != null) {
                (tab.cx * capture.scaleX).toInt()
            } else {
                (AutoConfig.qishuiWelfareTabX * vw * capture.scaleX).toInt()
            }
            val py = if (tab != null) {
                (tab.cy * capture.scaleY).toInt()
            } else {
                (AutoConfig.qishuiWelfareTabY * vh * capture.scaleY).toInt()
            }
            entryTries++
            entryLastAt = now
            val tabLabel = tab?.text ?: "固定坐标"
            LogBus.add(
                "—— 入口导航①：点击底部「福利」←「$tabLabel」 " +
                    "第 $entryTries/${AutoConfig.entryNavMaxTries} 次 @($px,$py)",
                LogBus.LEVEL_OK
            )
            RunnerState.lastHit = "入口①福利"
            if (!dryRun) tapSmart(px, py, listOf("福利"), "福利")
            delay(AutoConfig.entryNavWaitMs)

            val after = readScreenItems()
            if (after != null && QishuiText.welfarePageHit(after, vw, vh)) {
                entryStep = 1
                entryTries = 0
                LogBus.ok("入口导航①完成：已进入福利页")
            } else if (entryTries >= AutoConfig.entryNavMaxTries) {
                giveUpEntry("连续 $entryTries 次点击底部「福利」后页面仍未切换")
            } else {
                LogBus.warn(
                    "点击底部「福利」后页面未切换，重试（$entryTries/${AutoConfig.entryNavMaxTries}）"
                )
            }
            return true
        }

        // ---- 第②步：福利页「免费听时长」----
        var pick = QishuiText.freeListenEntryHit(items, vw, vh)
        if (entryTries >= 1) {
            // 上一轮点标题没生效：改点同区域的「领时长 / 去签到」按钮
            pick = QishuiText.freeListenActionHit(items, vw, vh) ?: pick
        }
        val px = if (pick != null) {
            (pick.cx * capture.scaleX).toInt()
        } else {
            (AutoConfig.qishuiFreeListenX * vw * capture.scaleX).toInt()
        }
        val py = if (pick != null) {
            (pick.cy * capture.scaleY).toInt()
        } else {
            (AutoConfig.qishuiFreeListenY * vh * capture.scaleY).toInt()
        }
        entryTries++
        entryLastAt = now
        val pickLabel = pick?.text ?: "免费听时长(固定坐标)"
        LogBus.add(
            "—— 入口导航②：点击「$pickLabel」 " +
                "第 $entryTries/${AutoConfig.entryNavMaxTries} 次 @($px,$py)",
            LogBus.LEVEL_OK
        )
        RunnerState.lastHit = "入口②免费听时长"
        if (!dryRun) {
            tapSmart(
                px, py,
                listOf(pick?.text ?: "免费听时长", "免费听", "领时长", "去签到"),
                "免费听时长"
            )
        }
        delay(AutoConfig.entryNavWaitMs)

        val after = readScreenItems()
        if (after != null && QishuiText.adEntryHit(after, vw, vh)) {
            entryStep = 2
            entryTries = 0
            LogBus.ok("入口导航②完成：已进入看广告界面")
        } else if (entryTries >= AutoConfig.entryNavMaxTries) {
            giveUpEntry("连续 $entryTries 次点击「免费听时长」后仍未进入看广告界面")
        } else {
            LogBus.warn(
                "点击「免费听时长」后页面未切换，重试（$entryTries/${AutoConfig.entryNavMaxTries}）"
            )
        }
        return true
    }

    /** 入口导航失败：明确提示用户，并回退到原有入口查找方式，不静默卡住 */
    private fun giveUpEntry(reason: String) {
        entryStep = 2
        entryTries = 0
        RunnerState.lastHit = "入口导航失败"
        LogBus.error(
            "入口导航失败：$reason。请手动依次点击底部「福利」→「免费听时长」；" +
                "已回退按原方式查找入口，不退出、不关页面"
        )
    }

    /** 重新截一帧做识别（入口导航校验用，帧用完立即归还） */
    private suspend fun readScreenItems(): List<OcrItem>? {
        val f = capture.grab() ?: return null
        return try {
            ocr.recognize(f)
        } catch (t: Throwable) {
            LogBus.warn("入口导航校验截图识别失败：${t.message}")
            null
        } finally {
            capture.releaseFrame(f)
        }
    }

    /**
     * v4.2.1：领取完成后续接下一个广告。
     * 清广告态但保留 adClosedAt 与领取计数，下一轮回 SEEK 找「继续观看 / 再看一个」推进下一个广告，
     * 领取计数保证同一个结果页不会被无限连点。
     */
    private fun resetForNextAd() {
        phase = Phase.SEEK
        adEnterAt = 0L
        adSeenAt = 0L
        endSince = 0L
        closeTries = 0
        // v4.3.2：取消次数按「单层广告」计，进入下一个广告后重新给满额度
        cancelTries = 0
        backTried = false
        panelWaitRounds = 0
        staticRounds = 0
        lastSig = 0L
        lastSkipAt = 0L
        lastAdWarnAt = 0L
    }

    /**
     * v4.2.1：广告已点过右上角 × 关闭、页面仍停在「第 N 日免费听 + 领取奖励」结果页时，
     * 点「领取奖励」推进，领完继续下一个广告。
     * 返回 true 表示本轮已处理（已点击并重置广告态，下一轮重新找入口推进下一个广告）。
     *
     * 只在 [AutoConfig.closedResultWindowMs] 窗口内生效：从未点过 × 的页面仍走 v4.1.9
     * 「先关闭、不领取」规则，保证「未点叉直接跳到领取页」的场景不回归。
     */
    private suspend fun claimClosedResultPage(
        items: List<OcrItem>,
        frame: Bitmap,
        now: Long
    ): Boolean {
        if (adClosedAt <= 0L || now - adClosedAt > AutoConfig.closedResultWindowMs) return false
        val vw = frame.width
        val vh = frame.height
        if (!QishuiText.resultPageHit(items, vw, vh)) return false

        // v4.2.3：领取前同样先确认倒计时已归零。页面上只要还残留 01 秒及以上倒计时
        //         或「秒后可领取奖励」这类没读到秒数的文案，就一律不点领取，继续等。
        val claimBlocked = AdCountdown.blocker(items, vh)
        if (claimBlocked != null) {
            if (now - lastResultPageLogAt > 3_000L) {
                lastResultPageLogAt = now
                LogBus.info("结果页倒计时未归零（$claimBlocked），先不点领取，继续等待")
            }
            return false
        }

        val pageClaim = QishuiText.resultClaimHit(items, vw, vh)
        if (pageClaim == null || claimTries >= AutoConfig.maxClaimTries) {
            if (now - lastResultPageLogAt > 5_000L) {
                lastResultPageLogAt = now
                LogBus.info("结果页暂无可点的「领取奖励」，等待「继续观看 / 再看一个」推进下一个广告")
            }
            if (claimTries >= AutoConfig.maxClaimTries) {
                // 已经连续领取多次仍未切页：交回 v4.1.9 的关闭规则，避免同一页被无限连点
                LogBus.warn("结果页已领取 $claimTries 次仍未切走，转为常规关闭处理")
                adClosedAt = 0L
                claimTries = 0
            }
            return false
        }
        if (now - lastResultPageLogAt > 3_000L) {
            lastResultPageLogAt = now
            LogBus.info(
                "已点右上角 × 关闭广告，页面停在「${pageClaim.text}」结果页，点击领取并继续下一个广告"
            )
        }
        tryClaim(pageClaim, "领取奖励结果页")
        delay(AutoConfig.claimPageWaitMs)
        resetForNextAd()
        return true
    }

    // ------------------------------------------------------------------
    // 普通页：按优先级找业务入口
    // ------------------------------------------------------------------
    private suspend fun seek(items: List<OcrItem>, frame: Bitmap): Boolean {
        val vw = frame.width
        val vh = frame.height

        for (target in AutoConfig.targets) {
            val roi = AutoConfig.roiFor(target)
            val candidates = items.filter { TextMatch.match(it.text, target) }
                .filter {
                    it.cx >= roi.x0 * vw && it.cx <= roi.x1 * vw &&
                        it.cy >= roi.y0 * vh && it.cy <= roi.y1 * vh
                }

            if (candidates.isEmpty()) continue

            val sorted = if (target in AutoConfig.centerTargets) {
                val midX = vw * 0.5
                val midY = vh * 0.5
                candidates.sortedWith(
                    compareByDescending<OcrItem> { it.score }
                        .thenBy { (it.cx - midX).pow(2) + (it.cy - midY).pow(2) }
                )
            } else {
                candidates.sortedWith(
                    compareByDescending<OcrItem> { it.score }
                        .thenBy { it.cy }
                        .thenByDescending { it.cx }
                )
            }

            val best = sorted.first()
            // v3.8.0：「领取成功 ×」若出现在顶部广告条，说明是广告角标而非入口，
            // 必须点它右端的 ×，绝不能点框中心（旧逻辑正卡在这里）。
            val isTopBadge = QishuiText.isTop(best.cy, vh) && QishuiText.hasGlyphChar(best.text)
            val nx = if (isTopBadge) QishuiText.closePointX(best, vw) else best.cx
            val x = (nx * capture.scaleX).toInt()
            val y = (best.cy * capture.scaleY).toInt()

            if (isTopBadge) {
                LogBus.info("识别到「${best.text}」属广告角标，按关闭 X 处理")
                phase = Phase.CLOSE
                adEnterAt = System.currentTimeMillis()
            }

            if (dryRun) {
                RunnerState.clicks++
                RunnerState.lastHit = target
                LogBus.ok(
                    "模拟命中「$target」←「${best.text}」 @($x,$y) 候选 ${sorted.size}（未点击）"
                )
                delay(400)
                return false
            }

            LogBus.add(
                "—— 点击「$target」←「${best.text}」 置信度 ${"%.2f".format(best.score)}",
                LogBus.LEVEL_OK
            )
            val done = tapSmart(x, y, listOf(target, best.text), target)
            if (!done) {
                LogBus.error("点击未生效：${Clicker.lastError()}")
                delay(600)
                return true
            }

            missCount = 0
            missNoticed = false

            if (target in AutoConfig.noCooldownTargets) {
                delay(AutoConfig.clickCooldownMs / 2)
                return true
            }
            delay(AutoConfig.clickCooldownMs)
            return true
        }

        onMiss("未找到目标 ${AutoConfig.targets.joinToString(" / ")}")
        return false
    }

    /**
     * 统一点击：先走无障碍节点（精确命中控件本体，宽框更可靠），
     * 节点不可用或未命中时回退到坐标点击（Shizuku → 无障碍同步手势）。
     */
    private suspend fun tapSmart(x: Int, y: Int, keys: List<String>, label: String): Boolean {
        if (dryRun) {
            RunnerState.clicks++
            RunnerState.lastHit = label
            LogBus.ok("模拟命中「$label」@($x,$y)（未点击）")
            delay(300)
            return false
        }

        if (A11yNode.available()) {
            val tolerance = capture.scaleY * AutoConfig.nodeClickToleranceRatio * capture.frameHeight
            val ok = runCatching {
                A11yNode.clickByKeys(keys, x.toFloat(), y.toFloat(), tolerance)
            }.getOrDefault(false)
            if (ok) {
                RunnerState.clicks++
                RunnerState.lastHit = label
                LogBus.ok("无障碍节点命中「$label」→ 已点击控件 @($x,$y)")
                return true
            }
        }

        val done = Clicker.tap(x, y)
        if (!done) {
            LogBus.error("点击未生效：${Clicker.lastError()}")
            return false
        }
        RunnerState.clicks++
        RunnerState.lastHit = label
        LogBus.ok("坐标点击「$label」@($x,$y)")
        return true
    }

    private fun resetFlow() {
        phase = Phase.SEEK
        adEnterAt = 0L
        adSeenAt = 0L
        endSince = 0L
        closeTries = 0
        cancelTries = 0
        claimTries = 0
        backTried = false
        panelWaitRounds = 0
        staticRounds = 0
        lastSig = 0L
        lastSkipAt = 0L
        lastAdWarnAt = 0L
    }

    /**
     * 连续未命中的处理：只提示一次，随后清零继续。
     * 不返回、不暂停、不关闭任何页面——避免把用户自己的界面顶掉。
     */
    private fun onMiss(reason: String) {
        missCount++
        if (missCount >= AutoConfig.maxMisses) {
            if (!missNoticed) {
                LogBus.warn(
                    "连续 ${AutoConfig.maxMisses} 次未识别到目标（$reason），继续保持在当前页面轮询，不会退出"
                )
                missNoticed = true
            }
            missCount = 0
        }
    }
}
