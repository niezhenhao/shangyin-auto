package com.shangyin.auto

import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.shangyin.auto.a11y.TapService
import com.shangyin.auto.core.AppFinder
import com.shangyin.auto.core.ChangeLog
import com.shangyin.auto.core.ChannelPref
import com.shangyin.auto.core.Clicker
import com.shangyin.auto.core.Platform
import com.shangyin.auto.core.RunnerState
import com.shangyin.auto.core.RunTips
import com.shangyin.auto.core.SampleCollector
import com.shangyin.auto.core.ScreenKeeper
import com.shangyin.auto.databinding.ActivityMainBinding
import com.shangyin.auto.music.MusicHub
import com.shangyin.auto.security.GuardSession
import com.shangyin.auto.security.LockActivity
import com.shangyin.auto.security.SyGuard
import com.shangyin.auto.service.AutoService
import com.shangyin.auto.ui.GuideDialog
import com.shangyin.auto.util.IntegrityGuard
import com.shangyin.auto.util.LogBus
import com.shangyin.auto.util.ShizukuUtil
import com.shangyin.auto.util.UpdateChecker
import com.tencent.bugly.crashreport.CrashReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var pendingKind = KIND_RUN
    private var pendingPlatform = Platform.QISHUI
    private var awaitingAuth = false
    private var lastRunStateText = ""
    private var lastBtnRunText = ""
    private var lastBtnQqRunText = ""
    private var lastBtnKgRunText = ""
    private var lastBtnCloudRunText = ""
    /** 网易云卡片状态行缓存（v4.1.3，含命中界面版本） */
    private var lastCloudStateText = ""
    /** 手动更新检测进行中：防止重复点击 */
    private var checkingUpdate = false
    /** v4.3.0 音乐模块控制器（底部导航 / 搜索 / 自定义音源）；初始化失败为 null，不影响主流程 */
    private var musicHub: MusicHub? = null

    companion object {
        private const val KIND_RUN = 0
        private const val KIND_SIM = 1
        private const val KIND_IDLE = 2
        private const val REQ_SHIZUKU = 3001

        /** v4.2.2 隐藏调试入口：连点版本号的触发次数与断点重置间隔 */
        private const val VERSION_TAP_TRIGGER_COUNT = 5
        private const val VERSION_TAP_RESET_MS = 1500L
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQ_SHIZUKU) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    LogBus.ok("Shizuku 已授权，点击将走 shell 通道")
                } else {
                    LogBus.warn("Shizuku 授权被拒绝，将使用无障碍通道")
                }
                refreshState()
            }
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            awaitingAuth = false
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                LogBus.warn("已取消屏幕录制授权，本次不会开始")
                Toast.makeText(this, "未获得屏幕录制授权，无法开始", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            val drive = when (pendingKind) {
                KIND_SIM -> AutoService.buildIntent(
                    this, result.resultCode, data, dryRun = true, simulate = true, platform = pendingPlatform
                )
                KIND_IDLE -> AutoService.buildIntent(
                    this, result.resultCode, data, dryRun = true, simulate = true, platform = pendingPlatform
                )
                else -> AutoService.buildIntent(
                    this, result.resultCode, data, dryRun = false, platform = pendingPlatform
                )
            }
            if (pendingKind == KIND_IDLE) {
                // 仅悬浮窗：先按待命模式起服务，再切模拟以外的一切由悬浮窗控制
                drive.action = AutoService.ACTION_IDLE
            }
            // v4.1.8：汽水音乐点启动后立刻拉起前台，不再等待脚本内前置步骤
            if (pendingKind == KIND_RUN && pendingPlatform == Platform.QISHUI) {
                launchTargetNow(pendingPlatform)
            }
            launchService(drive)
        }

    /**
     * 点平台启动后立刻把目标 App 拉回前台，不再等待 Runner 内部的前置识别步骤。
     * v4.2.0：包名识别改走 [AppFinder]（主包名精确 → 已安装列表前缀匹配 → Shizuku 兜底），
     * 不再用单点 getLaunchIntentForPackage 判断是否安装；拉起时用实际安装的包名。
     * 优先用 Shizuku 的 monkey（可跨应用直接叫到前台），没有 Shizuku 时退回系统 Intent，
     * 两条路都失败时明确在日志与 Toast 里提示，不静默。
     */
    private fun launchTargetNow(platform: Platform) {
        val label = platform.label
        val app = AppFinder.resolve(this, platform)
        if (app == null) {
            LogBus.warn("未检测到$label（主包名 ${platform.pkg}）：请先安装后再启动，脚本仍在等待识别")
            Toast.makeText(this, "未检测到$label，请先安装后再启动", Toast.LENGTH_LONG).show()
            return
        }
        val pkg = app.pkg
        val note = AppFinder.knownVersionNote(platform, app.versionName)
        LogBus.ok(
            "已识别$label：$pkg（版本 ${app.versionText}）" +
                (if (app.variant) "（渠道变体包名，已按主包名前缀匹配）" else "") + note
        )
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        lifecycleScope.launch {
            val byShell = withContext(Dispatchers.IO) {
                ShizukuUtil.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 15000)
            }
            var ok = byShell
            if (!ok && intent != null) {
                ok = runCatching {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    startActivity(intent)
                    true
                }.getOrDefault(false)
            }
            if (ok) {
                LogBus.ok("已立即拉起$label 前台（${if (byShell) "Shizuku" else "系统 Intent"} 通道）")
            } else {
                LogBus.warn("拉起$label 前台失败，请手动切到$label（识别仍会继续）")
                Toast.makeText(this@MainActivity, "未能自动拉起$label，请手动切换到$label", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // v4.3.12 加固壳：MainActivity 不是桌面入口，任何来源（旧快捷方式、adb、第三方
        // 应用）直接拉起本页时，未持有有效授权（本机未曾校验口令）一律退回锁屏。
        // 已授权则直接进入，不再要求重复输入口令。
        if (!GuardSession.isUnlocked(this)) {
            runCatching { startActivity(Intent(this, LockActivity::class.java)) }
            finish()
            return
        }
        // 二次环境校验：进程内已解锁但运行环境被注入/调试时，同样退回锁屏
        if (SyGuard.envMask() != 0) {
            GuardSession.revoke()
            runCatching { startActivity(Intent(this, LockActivity::class.java)) }
            finish()
            return
        }

        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 防盗版：签名 / 包名 / 注入痕迹校验，非官方版本直接拦截
        val verdict = IntegrityGuard.check(this)
        if (!verdict.ok) {
            blockNonOfficial(verdict.reason)
            return
        }


        showSplash()

        val verName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("4.2.0")
        // v4.1.6 为正式版：标题栏只显示版本号，不再标注「测试版」
        b.tvVersion.text = "v" + verName

        // 关于卡片：版本号与标题栏保持一致；版本更新预览默认折叠，点击标题展开 / 收起
        val aboutVersion = "v" + runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("4.2.0")
        b.tvAboutVersion.text = aboutVersion

        // v4.2.2 隐藏调试入口：关于卡片版本号连点 5 次 + 二次确认，触发一次测试崩溃验证 Bugly 上报链路
        // 断点重置 1.5 秒，正常使用不会误触；二次确认弹窗默认焦点在「取消」上
        var versionTapCount = 0
        var lastVersionTapAt = 0L
        b.tvAboutVersion.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastVersionTapAt > VERSION_TAP_RESET_MS) versionTapCount = 0
            lastVersionTapAt = now
            versionTapCount++
            if (versionTapCount >= VERSION_TAP_TRIGGER_COUNT) {
                versionTapCount = 0
                confirmTestCrash()
            }
        }
        b.tvChangelog.text = ChangeLog.CONTENT
        b.tvChangelogTitle.text = ChangeLog.TITLE_COLLAPSED
        b.tvChangelogTitle.setOnClickListener {
            val expand = b.svChangelog.visibility != View.VISIBLE
            b.tvChangelogTitle.text =
                if (expand) ChangeLog.TITLE_EXPANDED else ChangeLog.TITLE_COLLAPSED
            if (expand) {
                b.svChangelog.visibility = View.VISIBLE
                b.svChangelog.alpha = 0f
                b.svChangelog.animate().alpha(1f).setDuration(180L).start()
            } else {
                b.svChangelog.visibility = View.GONE
            }
        }

        b.tvLog.movementMethod = ScrollingMovementMethod()

        requestNotificationIfNeeded()

        // 汽水音乐入口
        b.btnRun.setOnClickListener { begin(KIND_RUN, Platform.QISHUI) }
        b.btnSimulate.setOnClickListener { begin(KIND_SIM, Platform.QISHUI) }
        b.btnFloat.setOnClickListener { begin(KIND_IDLE, Platform.QISHUI) }
        b.btnStop.setOnClickListener { stopAll() }

        // QQ音乐入口：与汽水音乐互斥，悬浮条只显示 QQ音乐
        b.btnQqRun.setOnClickListener { begin(KIND_RUN, Platform.QQ) }
        b.btnQqSimulate.setOnClickListener { begin(KIND_SIM, Platform.QQ) }
        b.btnQqFloat.setOnClickListener { begin(KIND_IDLE, Platform.QQ) }
        b.btnQqStop.setOnClickListener { stopAll() }

        // 酷狗音乐入口：与汽水音乐 / QQ音乐互斥，悬浮条只显示酷狗音乐
        b.btnKgRun.setOnClickListener { begin(KIND_RUN, Platform.KUGOU) }
        b.btnKgSimulate.setOnClickListener { begin(KIND_SIM, Platform.KUGOU) }
        b.btnKgFloat.setOnClickListener { begin(KIND_IDLE, Platform.KUGOU) }
        b.btnKgStop.setOnClickListener { stopAll() }

        // 网易云音乐入口：与汽水音乐 / QQ音乐 / 酷狗音乐互斥，悬浮条只显示网易云音乐
        b.btnCloudRun.setOnClickListener { begin(KIND_RUN, Platform.CLOUD) }
        b.btnCloudSimulate.setOnClickListener { begin(KIND_SIM, Platform.CLOUD) }
        b.btnCloudFloat.setOnClickListener { begin(KIND_IDLE, Platform.CLOUD) }
        b.btnCloudStop.setOnClickListener { stopAll() }

        // v4.1.2 测试版：执行通道切换（无障碍 / Shizuku / 自动）、样本采集开关、样本包导出
        b.btnCloudChannel.setOnClickListener { switchCloudChannel() }
        b.btnCloudSample.setOnClickListener { toggleSampleCollect() }
        b.btnCloudExport.setOnClickListener { exportSamples() }
        refreshCloudExtras()

        b.btnWireless.setOnClickListener {
            startActivity(Intent(this, WirelessDebugActivity::class.java))
        }
        b.btnClearLog.setOnClickListener { LogBus.clear() }

        // 点击通道自检：点一下通道标签即可验证 Shizuku shell 是否可用
        b.pillChannel.setOnClickListener { selfCheckChannel() }

        b.btnPermScreen.setOnClickListener { begin(KIND_RUN) }
        b.btnPermOverlay.setOnClickListener { openOverlaySettings() }
        b.btnPermA11y.setOnClickListener { openA11ySettings() }
        b.btnPermBattery.setOnClickListener { openBatterySettings() }
        b.btnPermAll.setOnClickListener { guidePermissions() }
        b.btnGuide.setOnClickListener { GuideDialog.show(this) }
        b.btnUpdate.setOnClickListener { checkUpdateManually() }

        // 首次启动自动弹出使用说明；延后到开屏动画淡出之后再弹，避免两层动画叠加
        b.root.postDelayed({
            if (isFinishing) return@postDelayed
            GuideDialog.showIfFirstLaunch(this)
        }, 1320L)

        // 每次启动自动检测一次更新（异步、失败静默、同进程只跑一次）；
        // 首次启动会弹使用说明，此时交给「说明关闭后检测」，避免两层弹窗叠加
        b.root.postDelayed({
            if (isFinishing) return@postDelayed
            if (GuideDialog.isShowing()) return@postDelayed
            UpdateChecker.checkOnLaunch(this)
        }, 1500L)

        // v4.3.0 新增层：底部导航（首页 / 音乐）、右上搜索、自定义音源。
        // 独立 try-catch，任何初始化失败只提示不影响既有四平台自动化链路。
        runCatching {
            val page = inflateMusicPage(com.shangyin.auto.music.MusicStore.isLightTheme)
            musicHub = MusicHub(this, b, page)
            // v4.3.11：优先读预设 defaultTab；主题重建时 lastTabMusic 仍强制回音乐
            val startTab = when {
                com.shangyin.auto.music.MusicStore.lastTabMusic -> "music"
                com.shangyin.auto.music.MusicStore.defaultTab == "music" -> "music"
                else -> null
            }
            musicHub?.install(startTab)
        }.onFailure {
            musicHub = null
            LogBus.warn("音乐模块初始化失败：" + (it.message ?: it.javaClass.simpleName)); android.util.Log.e("MusicTheme", "init fail", it)
        }

        // v4.3.11：首页顶栏「预设」按钮 -> 圆润弹窗选择下次打开默认页
        b.btnPreset.setOnClickListener { showPresetDialog() }

        // 日志增量渲染：只追加新增行，避免每来一条日志就整屏重建文本
        lifecycleScope.launch {
            var shown = 0
            LogBus.lines.collect { list ->
                when {
                    list.size < shown -> {
                        b.tvLog.text = list.joinToString("\n") { "${it.time}  ${it.text}" }
                        shown = list.size
                    }
                    list.size > shown -> {
                        val chunk = StringBuilder()
                        for (i in shown until list.size) {
                            chunk.append(list[i].time).append("  ").append(list[i].text).append('\n')
                        }
                        shown = list.size
                        if (b.tvLog.text.length > 24000) {
                            b.tvLog.text = list.joinToString("\n") { "${it.time}  ${it.text}" }
                        } else {
                            b.tvLog.append(chunk)
                        }
                        b.tvLog.scrollTo(0, b.tvLog.layout?.height ?: 0)
                    }
                    else -> return@collect
                }
                refreshRunState()
            }
        }
    }

    /**
     * v4.3.4：用「音乐页专属主题上下文」inflate 音乐页视图。
     *
     * 只覆盖 uiMode（night/notnight），不改 activity 自身主题与系统夜间模式，
     * 因此音乐页可独立切换黑白（白底黑字 / 黑底白字），首页配色与系统栏保持原样。
     */
    private fun inflateMusicPage(light: Boolean): com.shangyin.auto.databinding.ViewMusicPageBinding {
        val host = b.flMusicHost
        host.removeAllViews()
        val base = resources.configuration
        val cfg = android.content.res.Configuration(base)
        val nightMode = if (light) {
            android.content.res.Configuration.UI_MODE_NIGHT_NO
        } else {
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        cfg.uiMode = (base.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        val pageCtx = createConfigurationContext(cfg)
        val inflater = android.view.LayoutInflater.from(pageCtx)
        return com.shangyin.auto.databinding.ViewMusicPageBinding.inflate(inflater, host, true)
    }

    /**
     * v4.3.4：音乐页黑白主题切换后原地重建音乐页（销毁旧控制器 + 新主题重新 inflate），
     * 首页视图、首页配色、系统夜间模式均不受影响；[homeKey] 用于保持在切换前的列表页。
     */
    fun recreateMusicPage(homeKey: String? = null) {
        if (isFinishing || isDestroyed) return
        // v4.3.4：改为重建整个 Activity —— 原地 new MusicHub 会在 Activity 已 RESUMED 时
        // 重复 registerForActivityResult，抛 IllegalStateException；recreate() 走 onCreate，
        // 注册时机合法。首页配色来自固定浅色资源，重建后仍与切换前完全一致。
        com.shangyin.auto.music.MusicStore.lastTabMusic = true
        android.util.Log.i("MusicTheme", "recreate activity for theme switch")
        recreate()
    }

    override fun onStart() {
        super.onStart()
        if (ShizukuUtil.isBinderAlive()) {
            runCatching {
                Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshState()
    }

    override fun onStop() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        }
        super.onStop()
    }

    /** v4.3.5 优先让音乐模块处理物理返回键（歌词页/播放页/迷你条） */
    override fun onBackPressed() {
        if (runCatching { musicHub?.handleBack() ?: false }.getOrDefault(false)) return
        super.onBackPressed()
    }

    override fun onDestroy() {
        // v4.3.0 音乐模块释放（MediaPlayer / 音源脚本运行环境），失败不影响退出
        runCatching { musicHub?.destroy() }
        musicHub = null
        super.onDestroy()
    }

    // v4.3.8 旋转歌词页横屏布局：configChanges 拦截重建后，这个回调是旋转完成的最佳时机
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { musicHub?.onConfigurationChanged(newConfig) }
    }

    // ---------------- 状态 ----------------

    private fun refreshState() {
        val shizukuPill = b.pillShizuku
        when {
            !isShizukuInstalled() -> {
                shizukuPill.text = "Shizuku · 未安装"
                b.tvShizukuState.text = "未检测到 Shizuku。上音可直接用无障碍通道完成点击，Shizuku 为可选增强。"
            }
            !ShizukuUtil.isBinderAlive() -> {
                shizukuPill.text = "Shizuku · 未运行"
                b.tvShizukuState.text = "Shizuku 服务未运行。进入无线调试启动按步骤开启后，点击会走 shell 通道，速度更稳。"
            }
            !ShizukuUtil.hasPermission() -> {
                shizukuPill.text = "Shizuku · 待授权"
                b.tvShizukuState.text = "Shizuku 已运行，等待授权。"
                runCatching { ShizukuUtil.requestPermission(REQ_SHIZUKU) }
            }
            else -> {
                shizukuPill.text = "Shizuku · 已就绪"
                b.tvShizukuState.text = "Shizuku 已授权（v${ShizukuUtil.version()}），点击通过 shell input 执行。"
            }
        }

        val channel = Clicker.channelName()
        b.pillChannel.text = "点击通道 · $channel"

        val overlay = Settings.canDrawOverlays(this)
        b.pillOverlay.text = if (overlay) "悬浮窗 · 已开" else "悬浮窗 · 未开"

        b.tvPermOverlay.text = if (overlay) "已开启" else "未开启"
        b.tvPermA11y.text = if (TapService.instance != null) "已开启" else "未开启"
        b.tvPermBattery.text = if (isIgnoringBattery()) "已加入" else "未加入"
        b.tvPermScreen.text = if (AutoService.alive) "已授权" else "每次授权"

        refreshRunState()
    }

    // ===================== v4.1.2 测试版：通道切换 / 样本采集 =====================

    private fun refreshCloudExtras() {
        val ch = ChannelPref.get(this)
        b.btnCloudChannel.text = getString(R.string.cloud_channel_prefix) + ChannelPref.labelOf(ch)
        b.btnCloudSample.text = getString(R.string.cloud_sample_prefix) +
            getString(if (SampleCollector.enabled(this)) R.string.cloud_sample_on else R.string.cloud_sample_off)
    }

    private fun switchCloudChannel() {
        val next = ChannelPref.next(ChannelPref.get(this))
        ChannelPref.set(this, next)
        refreshCloudExtras()
        val ready = ChannelPref.create(this).ready()
        LogBus.info(
            "执行通道已切换为「${ChannelPref.labelOf(next)}」" +
                if (ready) "（就绪，下次启动立即生效）" else "（当前不可用，请开启对应权限）"
        )
        Toast.makeText(this, "执行通道：${ChannelPref.labelOf(next)}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleSampleCollect() {
        val on = !SampleCollector.enabled(this)
        SampleCollector.setEnabled(this, on)
        refreshCloudExtras()
        if (on) {
            LogBus.warn(
                "样本采集已开启：仅记录广告页截图、点击坐标、前台包名/Activity 与关键文案，" +
                    "自动脱敏（不含账号/手机号/支付信息），只保存在本机 App 私有目录，不会自动上传"
            )
            Toast.makeText(this, "样本采集已开启（仅本机留存）", Toast.LENGTH_LONG).show()
        } else {
            LogBus.info("样本采集已关闭")
        }
    }

    private fun exportSamples() {
        val zip = runCatching { SampleCollector.exportZip(this) }.getOrNull()
        if (zip == null) {
            LogBus.warn("暂无可导出的样本：请先开启样本采集并跑一轮流程")
            Toast.makeText(this, "暂无可导出的样本", Toast.LENGTH_SHORT).show()
            return
        }
        LogBus.ok("样本包已导出：${zip.absolutePath}（含 manifest，仅本机留存，请自行手动上传）")
        Toast.makeText(this, "已导出：${zip.absolutePath}", Toast.LENGTH_LONG).show()
    }

    private fun refreshRunState() {
        val mode = RunnerState.mode
        val running = mode != RunnerState.Mode.IDLE
        val cur = RunnerState.platform
        // v4.1.9 防息屏：运行期间本页也保持屏幕常亮（Service 侧的唤醒锁保证退到后台依然生效）
        runCatching {
            if (running) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val detail = when (mode) {
            RunnerState.Mode.RUNNING ->
                if (RunnerState.paused) "已暂停｜已点击 ${RunnerState.clicks} 次｜最近命中 ${RunnerState.lastHit}"
                else "运行中｜已点击 ${RunnerState.clicks} 次｜最近命中 ${RunnerState.lastHit}"
            RunnerState.Mode.SIMULATING -> "模拟中｜已跑 ${RunnerState.rounds} 轮｜命中 ${RunnerState.clicks} 次"
            RunnerState.Mode.IDLE -> "待命"
        }

        // 每条卡片只反映自己那一项，互不串台
        val qishuiText = if (running && cur == Platform.QISHUI) "状态：$detail" else "状态：待命"
        val qqText = if (running && cur == Platform.QQ) "状态：$detail" else "状态：待命"
        val kgText = if (running && cur == Platform.KUGOU) "状态：$detail" else "状态：待命"
        b.tvRunState.text = qishuiText
        b.tvQqState.text = qqText
        b.tvKgState.text = kgText
        lastRunStateText = qishuiText

        val runLabel = if (running && cur == Platform.QISHUI) "运行中…" else getString(R.string.btn_run)
        if (runLabel != lastBtnRunText) {
            lastBtnRunText = runLabel
            b.btnRun.text = runLabel
        }
        val qqLabel = if (running && cur == Platform.QQ) "运行中…" else getString(R.string.btn_qq_run)
        if (qqLabel != lastBtnQqRunText) {
            lastBtnQqRunText = qqLabel
            b.btnQqRun.text = qqLabel
        }
        val kgLabel = if (running && cur == Platform.KUGOU) "运行中…" else getString(R.string.btn_kugou_run)
        if (kgLabel != lastBtnKgRunText) {
            lastBtnKgRunText = kgLabel
            b.btnKgRun.text = kgLabel
        }
        val cloudLabel = if (running && cur == Platform.CLOUD) "运行中…" else getString(R.string.btn_cloud_run)
        if (cloudLabel != lastBtnCloudRunText) {
            lastBtnCloudRunText = cloudLabel
            b.btnCloudRun.text = cloudLabel
        }

        // 网易云卡片状态行（v4.1.3）：运行中额外显示本次自动命中的界面版本（V1 旧版 / V2 新版）
        val cloudState = when {
            running && cur == Platform.CLOUD ->
                "状态：$detail｜界面版本：" + RunnerState.cloudVersion.ifBlank { "判定中…" }
            RunnerState.cloudVersion.isNotBlank() ->
                "状态：待命｜上次命中版本：" + RunnerState.cloudVersion
            else -> "状态：待命"
        }
        if (cloudState != lastCloudStateText) {
            lastCloudStateText = cloudState
            b.tvCloudState.text = cloudState
        }
    }


    private fun requestNotificationIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        }
    }


    private fun selfCheckChannel() {
        val ch = Clicker.channel()
        if (ch == Clicker.Channel.NONE) {
            Toast.makeText(this, "没有可用通道：请开 Shizuku 或无障碍", Toast.LENGTH_LONG).show()
            return
        }
        if (ch == Clicker.Channel.SHIZUKU) {
            val shellOk = com.shangyin.auto.util.ShizukuUtil.exec("echo ok", 3000)
            val tapOk = shellOk && com.shangyin.auto.util.ShizukuUtil.exec("input tap 5 5", 3000)
            val ok = shellOk && tapOk
            val msg = when {
                ok -> "Shizuku shell 与 input tap 均可用"
                !shellOk -> "Shizuku shell 失败：${com.shangyin.auto.util.ShizukuUtil.lastError}"
                else -> "input tap 失败：${com.shangyin.auto.util.ShizukuUtil.lastError}"
            }
            LogBus.add(msg, if (ok) LogBus.LEVEL_OK else LogBus.LEVEL_ERROR)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            val ok = com.shangyin.auto.a11y.TapService.instance != null
            val msg = if (ok) "无障碍通道可用" else "无障碍未连接"
            LogBus.add(msg, if (ok) LogBus.LEVEL_OK else LogBus.LEVEL_WARN)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun isShizukuInstalled(): Boolean = runCatching {
        packageManager.getPackageInfo(ShizukuUtil.SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    private fun isIgnoringBattery(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    // ---------------- 动作 ----------------

    private fun begin(kind: Int, platform: Platform = Platform.QISHUI) {
        // v4.2.0：每次启动都先弹「小建议」（四个平台、模拟、悬浮条全部走这里），只保留「知道了」。v4.2.3：一键启动已移除
        RunTips.show(this) { beginInternal(kind, platform) }
    }

    private fun beginInternal(kind: Int, platform: Platform = Platform.QISHUI) {
        // 两项任务互斥：另一项在跑时必须先停止，避免共用采集与悬浮条
        if (RunnerState.mode != RunnerState.Mode.IDLE && RunnerState.platform != platform) {
            LogBus.warn("「${RunnerState.platform.label}自动看广告」正在运行，已拦截「${platform.label}自动看广告」启动")
            AlertDialog.Builder(this)
                .setTitle(R.string.busy_title)
                .setMessage(getString(R.string.busy_msg, RunnerState.platform.label, platform.label))
                .setPositiveButton("停止当前任务") { _, _ -> stopAll() }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        if (Clicker.channel() == Clicker.Channel.NONE) {
            AlertDialog.Builder(this)
                .setTitle("还不能执行点击")
                .setMessage(
                    "上音需要一条点击通道：\n\n" +
                        "1. Shizuku：功能最稳，通过无线调试启动后即可用；\n" +
                        "2. 无障碍点击：无需电脑、无需 Shizuku，开启后可直接使用。\n\n" +
                        "建议先开无障碍作为兜底。"
                )
                .setPositiveButton("去开无障碍") { _, _ -> openA11ySettings() }
                .setNeutralButton("看 Shizuku 教程") { _, _ ->
                    startActivity(Intent(this, WirelessDebugActivity::class.java))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        // 悬浮窗权限是运行前提：未开启时悬浮控制条无法显示，直接拦截启动
        if (!Settings.canDrawOverlays(this)) {
            LogBus.warn("未开启悬浮窗权限，已拦截启动")
            showOverlayRequiredDialog()
            return
        }

        if (awaitingAuth) {
            Toast.makeText(this, "正在等待屏幕录制授权…", Toast.LENGTH_SHORT).show()
            return
        }
        pendingKind = kind
        pendingPlatform = platform
        awaitingAuth = true
        val mpm = getSystemService(MediaProjectionManager::class.java)
        runCatching { projectionLauncher.launch(mpm.createScreenCaptureIntent()) }
            .onFailure {
                awaitingAuth = false
                LogBus.error("无法请求屏幕录制授权：${it.message}")
            }
    }

    /**
     * v4.2.2 隐藏调试入口：二次确认后触发一次测试 Java 崩溃，用于验证 Bugly 上报链路是否通。
     *
     * 安全约束：
     * - 只有关于卡片版本号连点 5 次才会进入这里，正常点击版本号不会触发；
     * - 必须再点「触发崩溃」二次确认，默认焦点在「取消」，误点取消不会崩溃；
     * - SDK 未初始化成功时不触发（避免只崩溃不上报的无效测试）。
     */
    private fun confirmTestCrash() {
        if (isFinishing) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("触发测试崩溃（调试用）")
            .setMessage(
                "将立即抛出一个未捕获的测试异常，App 会闪退退出。\n" +
                    "崩溃信息会经 Bugly 上报，用于验证崩溃收集链路是否正常。\n\n" +
                    "确认要继续吗？"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("触发崩溃") { _, _ ->
                val appId = runCatching { CrashReport.getAppID() }.getOrNull()
                if (appId.isNullOrBlank()) {
                    Toast.makeText(this, "Bugly 未初始化成功，已取消测试崩溃", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        "即将触发测试崩溃（App 会退出），请在 Bugly 后台确认上报",
                        Toast.LENGTH_LONG
                    ).show()
                    // 留出 Toast 展示时间后立即崩溃；此处不做异常捕获，否则测试崩溃不会真正发生
                    b.root.postDelayed({ CrashReport.testJavaCrash() }, 600L)
                }
            }
            .show()
    }

    /**
     * 右上角「更新」按钮：先选线路（GitHub / Gitee，记住上次选择），再执行对应更新动作。
     * - 线路一：沿用 GitHub latest 比对（强制刷新、按钮加载态、失败提示原因）；
     * - 线路二：Gitee 发行版比对，取 APK 附件直链下载，接口不可用时回退打开 Gitee 发行版页面。
     */
    private fun checkUpdateManually() {
        if (checkingUpdate) return
        UpdateChecker.showRouteChooser(this) { route ->
            when (route) {
                UpdateChecker.ROUTE_GITEE -> UpdateChecker.startGiteeUpdate(this) {
                    // Gitee 发行版页面打不开时直接走 GitHub 线路，不用再点一次「更新」
                    startGithubUpdate()
                }
                else -> startGithubUpdate()
            }
        }
    }

    /** 线路一：GitHub 仓库直链更新，强制刷新并用按钮加载态兜住重复点击 */
    private fun startGithubUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        b.btnUpdate.isEnabled = false
        b.btnUpdate.alpha = 0.5f
        b.btnUpdate.text = "检测中"
        UpdateChecker.checkManual(this) {
            checkingUpdate = false
            if (isFinishing) return@checkManual
            b.btnUpdate.isEnabled = true
            b.btnUpdate.alpha = 1f
            b.btnUpdate.text = "更新"
        }
    }

    private fun stopAll() {
        startService(AutoService.stopIntent(this).apply { setPackage(packageName) })
        RunnerState.stop()
        // v4.1.9 防息屏：停止时立即释放唤醒锁，避免屏幕一直亮着
        ScreenKeeper.release()
        refreshState()
        Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
    }

    private fun launchService(intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (t: Throwable) {
            LogBus.error("启动失败：${t.message}")
        }
    }

    /** 悬浮窗权限缺失：统一拦截提示，避免无权状态下空跑 */
    private fun showOverlayRequiredDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_required_title)
            .setMessage(R.string.overlay_required_msg)
            .setPositiveButton(R.string.overlay_required_open) { _, _ -> openOverlaySettings() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openOverlaySettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure { LogBus.error("无法打开悬浮窗设置：${it.message}") }
    }

    private fun openA11ySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure { LogBus.error("无法打开无障碍设置：${it.message}") }
    }

    private fun openBatterySettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun guidePermissions() {
        val missing = mutableListOf<String>()
        if (!Settings.canDrawOverlays(this)) missing.add("悬浮窗")
        if (TapService.instance == null && !ShizukuUtil.hasPermission()) missing.add("无障碍点击")
        if (!isIgnoringBattery()) missing.add("电池优化白名单")

        if (missing.isEmpty()) {
            Toast.makeText(this, "权限已齐，可以开始", Toast.LENGTH_SHORT).show()
            return
        }
        when (missing.first()) {
            "悬浮窗" -> openOverlaySettings()
            "无障碍点击" -> openA11ySettings()
            else -> openBatterySettings()
        }
        LogBus.warn("还需开启：${missing.joinToString("、")}")
    }

    /**
     * 开屏动画：猫咪、音符、秋叶逐层入场，约 1.2 秒后整体淡出，平滑交回主界面。
     * 纯装饰性覆盖层，不拦截业务逻辑，动画结束后自动从视图树移除。
     */
    private fun showSplash() {
        val container = b.root.parent as? ViewGroup ?: return
        val splash = layoutInflater.inflate(R.layout.view_splash, container, false)
        container.addView(
            splash,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val decelerate = DecelerateInterpolator()

        splash.findViewById<View>(R.id.ivSplashCat).apply {
            alpha = 0f
            translationY = 28f
            animate().alpha(1f).translationY(0f).setDuration(420L)
                .setInterpolator(decelerate).start()
        }
        splash.findViewById<View>(R.id.tvSplashTitle).apply {
            alpha = 0f
            translationY = 20f
            animate().alpha(1f).translationY(0f).setStartDelay(90L).setDuration(460L)
                .setInterpolator(decelerate).start()
        }
        splash.findViewById<View>(R.id.tvSplashSub).apply {
            alpha = 0f
            translationY = 16f
            animate().alpha(1f).translationY(0f).setStartDelay(200L).setDuration(420L)
                .setInterpolator(decelerate).start()
        }
        splash.findViewById<View>(R.id.llSplashChips).apply {
            alpha = 0f
            translationY = 14f
            animate().alpha(1f).translationY(0f).setStartDelay(280L).setDuration(400L)
                .setInterpolator(decelerate).start()
        }
        splash.findViewById<View>(R.id.ivSplashLeafRight).apply {
            alpha = 0f
            rotation = -28f
            translationY = -18f
            animate().alpha(1f).rotation(0f).translationY(0f).setStartDelay(140L)
                .setDuration(560L).setInterpolator(decelerate).start()
        }
        splash.findViewById<View>(R.id.ivSplashLeafLeft).apply {
            alpha = 0f
            rotation = 34f
            translationY = 14f
            animate().alpha(1f).rotation(0f).translationY(0f).setStartDelay(240L)
                .setDuration(520L).setInterpolator(decelerate).start()
        }

        splash.postDelayed({
            splash.animate().alpha(0f).setDuration(260L).withEndAction {
                (splash.parent as? ViewGroup)?.removeView(splash)
            }.start()
        }, 1180L)
    }

    private fun blockNonOfficial(reason: String) {
        runCatching {
            b.btnRun.isEnabled = false
            b.btnSimulate.isEnabled = false
            b.btnFloat.isEnabled = false
            b.btnQqRun.isEnabled = false
            b.btnQqSimulate.isEnabled = false
            b.btnQqFloat.isEnabled = false
            b.btnQqStop.isEnabled = false
            b.btnKgRun.isEnabled = false
            b.btnKgSimulate.isEnabled = false
            b.btnKgFloat.isEnabled = false
            b.btnKgStop.isEnabled = false
            b.btnCloudRun.isEnabled = false
            b.btnCloudSimulate.isEnabled = false
            b.btnCloudFloat.isEnabled = false
            b.btnCloudStop.isEnabled = false
            b.btnWireless.isEnabled = false
        }
        LogBus.error("完整性校验失败：$reason")

        AlertDialog.Builder(this)
            .setTitle(R.string.piracy_title)
            .setMessage("盗版必究")
            .setCancelable(false)
            .setPositiveButton("退出") { _, _ -> finish() }
            .show()
    }

    /** 打开官方发布页 */
    private fun openOfficialHome() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(IntegrityGuard.OFFICIAL_HOME)))
        }.onFailure {
            Toast.makeText(this, IntegrityGuard.OFFICIAL_HOME, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * v4.3.11：预设打开页面的圆润弹窗。
     * 左右滑动切换风格，绿色高亮表示选中；点击即保存并弹窗。
     */
    private fun showPresetDialog() {
        if (isFinishing) return
        val dialog = android.app.Dialog(this)
        dialog.setContentView(R.layout.dialog_preset_tab)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )

        val btnHome = dialog.findViewById<android.widget.TextView>(R.id.btnHome)
        val btnMusic = dialog.findViewById<android.widget.TextView>(R.id.btnMusic)
        val btnCancel = dialog.findViewById<android.widget.TextView>(R.id.btnCancel)

        var selected = com.shangyin.auto.music.MusicStore.defaultTab // "home" or "music"

        fun refresh() {
            if (selected == "home") {
                btnHome.setBackgroundResource(R.drawable.bg_preset_switch_active)
                btnHome.setTextColor(0xFFFFFFFF.toInt())
                btnMusic.setBackgroundResource(0)
                btnMusic.setTextColor(0xFF888888.toInt())
            } else {
                btnMusic.setBackgroundResource(R.drawable.bg_preset_switch_active)
                btnMusic.setTextColor(0xFFFFFFFF.toInt())
                btnHome.setBackgroundResource(0)
                btnHome.setTextColor(0xFF888888.toInt())
            }
        }
        refresh()

        btnHome.setOnClickListener { selected = "home"; refresh() }
        btnMusic.setOnClickListener { selected = "music"; refresh() }
        btnCancel.setOnClickListener { dialog.dismiss() }

        dialog.setOnDismissListener {
            // 只在 selected 与当前保存值不同时才存
            val cur = com.shangyin.auto.music.MusicStore.defaultTab
            if (selected != cur) {
                com.shangyin.auto.music.MusicStore.defaultTab = selected
                Toast.makeText(
                    this,
                    "已预设下次打开进入「${if (selected == "home") "首页" else "音乐"}」",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        dialog.show()
    }
}
