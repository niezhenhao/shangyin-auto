package com.shangyin.auto.music

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ViewMusicPageBinding

/**
 * v4.3.5：音乐页独立设置页（参考图2）。
 *
 * 入口：音乐页左上角「设置」弹窗里「设置」行右侧的「进入」按钮。
 * 与弹窗版设置菜单并存：弹窗保留主题/语言快捷开关，本页面承接音源、自动播放、
 * 下载与主题自定义等完整项，作为整页铺满的独立页面呈现（覆盖在 Activity 内容层之上）。
 */
class SettingsPage(
    private val activity: AppCompatActivity,
    private val page: ViewMusicPageBinding,
    private val onOpenSourceManager: () -> Unit,
    private val onOpenDownloads: () -> Unit,
    private val onBackgroundChanged: () -> Unit,
    private val pickImage: ((Uri?) -> Unit) -> Unit,
    private val onToast: (String) -> Unit
) {

    private var rootView: FrameLayout? = null
    private var backCallback: OnBackPressedCallback? = null
    /** 开关控件引用，语言切换或外部状态变化时可刷新 */
    private var switchSource: SwitchCompat? = null
    private var switchAutoPlay: SwitchCompat? = null
    private var switchDownload: SwitchCompat? = null

    val isShowing: Boolean get() = rootView != null

    // ------------------------------------------------------------------ 基础工具

    private fun ctx(): Context = page.root.context

    private fun dp(v: Int): Int =
        (v * ctx().resources.displayMetrics.density + 0.5f).toInt()

    private fun color(resId: Int): Int = ContextCompat.getColor(ctx(), resId)

    private fun L(zh: String, en: String): String =
        if (runCatching { I18n.isEnglish() }.getOrDefault(false)) en else zh

    private fun roundedBg(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            stroke?.let { setStroke(dp(1), it) }
        }

    // ------------------------------------------------------------------ 显示 / 关闭

    fun show() {
        if (isShowing) return
        val host = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val box = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
        }
        box.addView(buildPage(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        host.addView(box)
        rootView = box
        applyBackground()
        box.alpha = 0f
        box.animate().alpha(1f).setDuration(160).start()
        // 系统返回键先关设置页，不退出音乐页
        runCatching {
            val cb = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { hide() }
            }
            activity.onBackPressedDispatcher.addCallback(activity, cb)
            backCallback = cb
        }
    }

    fun hide() {
        val box = rootView ?: return
        rootView = null
        runCatching {
            backCallback?.isEnabled = false
            backCallback?.remove()
        }
        backCallback = null
        box.animate().alpha(0f).setDuration(120).withEndAction {
            runCatching { (box.parent as? ViewGroup)?.removeView(box) }
        }.start()
    }

    /** 外部（主题/语言切换、背景变更）调用：刷新开关状态与自身底色 */
    fun refresh() {
        if (!isShowing) return
        switchSource?.isChecked = MusicStore.sourceEnabled
        switchAutoPlay?.isChecked = MusicStore.autoPlayOnLaunch
        switchDownload?.isChecked = MusicStore.downloadEnabled
        applyBackground()
    }

    // ------------------------------------------------------------------ 页面构建

    private fun buildPage(): LinearLayout {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(color(R.color.topbar_bg))
        }

        // ---------------- 顶部：返回箭头 + 标题
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(16), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_back)
                imageTintList = ColorStateList.valueOf(color(R.color.topbar_text))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = roundedBg(Color.TRANSPARENT, 20, color(R.color.ui_stroke))
                setPadding(dp(9), dp(9), dp(9), dp(9))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                isClickable = true
                setOnClickListener { hide() }
            })
            addView(TextView(activity).apply {
                text = L("设置", "Settings")
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.topbar_text))
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(12) }
            })
        })

        // ---------------- 内容区（可滚动）
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(28))
        }
        scroll.addView(body)
        root.addView(scroll)

        // ============================ 基础设置
        body.addView(sectionTitle(L("基础设置", "Basic settings")))

        // 音源设置行：标题 + 右侧「配置音源」
        body.addView(titleWithButton(
            L("音源设置", "Audio source"),
            L("配置音源", "Configure")
        ) { onOpenSourceManager() })

        switchSource = makeSwitch(MusicStore.sourceEnabled) { on ->
            MusicStore.sourceEnabled = on
            onToast(
                if (on) L("音源已开启", "Sources on") else L("音源已关闭，仅保留本机音乐", "Sources off, local only")
            )
        }
        body.addView(switchBlock(
            L("开启音源", "Enable sources"),
            L("开启后将尝试解析无法播放的音乐", "Try online sources to resolve unplayable tracks"),
            switchSource!!
        ))

        body.addView(divider())

        // 自动播放行：标题 + 右侧开关
        switchAutoPlay = makeSwitch(MusicStore.autoPlayOnLaunch) { on ->
            MusicStore.autoPlayOnLaunch = on
            if (!on) MusicStore.clearLastPlayback()
        }
        body.addView(singleLineSwitch(L("自动播放", "Autoplay"), switchAutoPlay!!))
        body.addView(descText(L("重新打开应用时是否自动继续播放", "Continue playback when the app reopens")))

        body.addView(divider())

        // ============================ 主题自定义
        body.addView(sectionTitle(L("主题自定义", "Theme")))

        body.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pillButton(L("颜色渐变", "Gradient")) { showGradientDialog() })
            addView(pillButton(L("本地图片", "Local image")) { pickLocalImage() }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10) })
        })

        body.addView(divider())

        // ============================ 应用设置
        body.addView(sectionTitle(L("应用设置", "App settings")))

        // 下载管理行：标题 + 右侧「下载管理」按钮（跳转本地下载目录）
        body.addView(titleWithButton(
            L("下载管理", "Downloads"),
            L("下载管理", "Open folder")
        ) { openDownloadFolder() })

        switchDownload = makeSwitch(MusicStore.downloadEnabled) { on ->
            MusicStore.downloadEnabled = on
            onToast(
                if (on) L("已开启下载", "Download enabled") else L("已关闭下载", "Download disabled")
            )
        }
        body.addView(switchBlock(
            L("开启下载", "Enable download"),
            L("关闭后不再发起新的下载任务", "No new download tasks when disabled"),
            switchDownload!!
        ))

        return root
    }

    // ------------------------------------------------------------------ 控件工厂

    private fun sectionTitle(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 19f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(color(R.color.topbar_text))
        includeFontPadding = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(18)
            bottomMargin = dp(12)
        }
    }

    private fun descText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12.5f
        setTextColor(color(R.color.ui_text_caption))
        includeFontPadding = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        }
    }

    private fun divider(): View = View(activity).apply {
        setBackgroundColor(color(R.color.ui_stroke))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { topMargin = dp(12) }
    }

    /** 标题左、按钮右的一行（音源设置 / 下载管理） */
    private fun titleWithButton(title: String, buttonText: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(activity).apply {
                text = title
                textSize = 16f
                setTextColor(color(R.color.topbar_text))
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            addView(TextView(activity).apply {
                text = buttonText
                textSize = 13f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(color(R.color.ui_text_primary))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = roundedBg(color(R.color.ui_row_button_bg), 16)
                isClickable = true
                setOnClickListener { onClick() }
            })
        }

    /** 胶囊按钮（颜色渐变 / 本地图片） */
    private fun pillButton(text: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(color(R.color.ui_text_primary))
        setPadding(dp(20), dp(10), dp(20), dp(10))
        background = roundedBg(color(R.color.ui_row_button_bg), 20)
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener { onClick() }
    }

    /** 绿色轨道、白色圆钮的开关（参考图2） */
    private fun makeSwitch(checked: Boolean, onChange: (Boolean) -> Unit): SwitchCompat {
        val thumb = ColorStateList.valueOf(color(R.color.lang_toggle_thumb))
        val track = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(
                ContextCompat.getColor(activity, R.color.ui_green),
                color(R.color.ui_stroke)
            )
        )
        return SwitchCompat(activity).apply {
            isChecked = checked
            thumbTintList = thumb
            trackTintList = track
            setPadding(0, 0, 0, 0)
            setOnCheckedChangeListener { _, value -> onChange(value) }
        }
    }

    /** 「左标题 + 右开关」一行 */
    private fun singleLineSwitch(title: String, sw: SwitchCompat): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(activity).apply {
                text = title
                textSize = 16f
                setTextColor(color(R.color.topbar_text))
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            isClickable = true
            setOnClickListener { sw.isChecked = !sw.isChecked }
        }

    /** 「左标题 + 右开关 + 下方描述」组合块 */
    private fun switchBlock(title: String, desc: String, sw: SwitchCompat): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            addView(singleLineSwitch(title, sw))
            addView(descText(desc))
        }

    // ------------------------------------------------------------------ 下载目录跳转

    /** 打开手机本地下载目录（公共 Music/ShangYin），先用系统文件管理器定位，失败再退回外置存储根 */
    private fun openDownloadFolder() {
        val rel = Environment.DIRECTORY_MUSIC + "/" + DOWNLOAD_SUBDIR
        val docUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3A" +
                Uri.encode(rel).replace("/", "%2F")
        )
        val candidates = mutableListOf<Intent>()
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, "resource/folder")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        candidates.add(Intent(Intent.ACTION_VIEW).apply { data = docUri })
        for (intent in candidates) {
            val ok = runCatching { activity.startActivity(intent); true }.getOrDefault(false)
            if (ok) return
        }
        // 兜底：直接进「下载」页并提示真实路径
        runCatching { onOpenDownloads() }
        onToast(L("下载目录：$rel", "Download folder: $rel"))
    }

    // ------------------------------------------------------------------ 本地图片背景

    private fun pickLocalImage() {
        pickImage { uri ->
            if (uri == null) return@pickImage
            runCatching {
                ctx().contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            MusicStore.bgImageUri = uri.toString()
            MusicStore.bgGradientOn = false
            applyBackground()
            onBackgroundChanged()
            onToast(L("已应用本地图片背景", "Local image applied"))
        }
    }

    /** 把当前背景设置应用到本页与音乐页根视图（自定义优先，否则回落主题纯色） */
    fun applyBackground() {
        val custom = MusicBackground.applyTo(ctx(), page.root)
        if (!custom) page.root.setBackgroundColor(color(R.color.topbar_bg))
        rootView?.let { box ->
            val applied = MusicBackground.applyTo(ctx(), box)
            if (!applied) box.setBackgroundColor(color(R.color.topbar_bg))
        }
    }

    // ------------------------------------------------------------------ 颜色渐变 DIY

    companion object {
        /** 下载落点子目录（与 MusicExtras.DOWNLOAD_SUBDIR 保持一致） */
        const val DOWNLOAD_SUBDIR = "ShangYin"

        /** 常用调色板：深色调为主，配渐变后不会把浅色文字冲掉 */
        val PALETTE = intArrayOf(
            0xFF0B0F1A.toInt(), 0xFF141E30.toInt(), 0xFF243B55.toInt(), 0xFF1F1C2C.toInt(),
            0xFF2C3E50.toInt(), 0xFF3A1C71.toInt(), 0xFF1D976C.toInt(), 0xFF093637.toInt(),
            0xFF41295A.toInt(), 0xFF614385.toInt(), 0xFF780206.toInt(), 0xFF16222A.toInt(),
            0xFFE0EAFE.toInt(), 0xFFF5F7FA.toInt(), 0xFFFDEFF4.toInt(), 0xFFE8F5E9.toInt(),
            0xFFFFF8E1.toInt(), 0xFFFFFFFF.toInt()
        )
    }

    private fun showGradientDialog() {
        val preview = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(90)
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    MusicStore.bgGradientStart.takeIf { it != 0 } ?: PALETTE[2],
                    MusicStore.bgGradientEnd.takeIf { it != 0 } ?: PALETTE[0]
                )
            ).apply { cornerRadius = dp(14).toFloat() }
        }

        val startSwatch = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            background = roundedBg(PALETTE[2], 12, color(R.color.ui_stroke))
            isClickable = true
        }
        val endSwatch = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(10) }
            background = roundedBg(PALETTE[0], 12, color(R.color.ui_stroke))
            isClickable = true
        }

        val startLabel = TextView(activity).apply {
            text = L("起始色", "Start")
            textSize = 13f
            setTextColor(color(R.color.ui_text_primary))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val endLabel = TextView(activity).apply {
            text = L("结束色", "End")
            textSize = 13f
            setTextColor(color(R.color.ui_text_primary))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16) }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(10))
            background = roundedBg(color(R.color.ui_surface), 18, color(R.color.ui_stroke))
        }
        root.addView(TextView(activity).apply {
            text = L("颜色渐变", "Gradient")
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.ui_text_primary))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })
        root.addView(preview)
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            addView(startLabel)
            addView(startSwatch)
            addView(endLabel)
            addView(endSwatch)
        })

        var dialogRef: AlertDialog? = null

        fun paintPreview() {
            preview.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(currentStart, currentEnd)
            ).apply { cornerRadius = dp(14).toFloat() }
        }

        startSwatch.setOnClickListener {
            pickColor(currentStart) { picked ->
                currentStart = picked
                startSwatch.background = roundedBg(picked, 12, color(R.color.ui_stroke))
                paintPreview()
            }
        }
        endSwatch.setOnClickListener {
            pickColor(currentEnd) { picked ->
                currentEnd = picked
                endSwatch.background = roundedBg(picked, 12, color(R.color.ui_stroke))
                paintPreview()
            }
        }

        root.addView(descText(L("点色块挑颜色，音乐页整页背景立即应用", "Tap a swatch to pick a color")))

        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            addView(textLink(L("恢复默认", "Reset")) {
                MusicStore.bgGradientOn = false
                MusicStore.bgGradientStart = 0
                MusicStore.bgGradientEnd = 0
                MusicStore.bgImageUri = ""
                applyBackground()
                onBackgroundChanged()
                runCatching { dialogRef?.dismiss() }
            })
            addView(textLink(L("取消", "Cancel")) { runCatching { dialogRef?.dismiss() } }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(18) })
            addView(textLink(L("保存", "Save"), strong = true) {
                MusicStore.bgGradientStart = currentStart
                MusicStore.bgGradientEnd = currentEnd
                MusicStore.bgGradientOn = true
                MusicStore.bgImageUri = ""
                applyBackground()
                onBackgroundChanged()
                runCatching { dialogRef?.dismiss() }
                onToast(L("已应用颜色渐变背景", "Gradient applied"))
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(18) })
        })

        runCatching {
            val dialog = AlertDialog.Builder(activity).setView(root).create()
            dialogRef = dialog
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val w = (ctx().resources.displayMetrics.widthPixels * 0.88f).toInt()
            dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.onFailure { onToast(it.message ?: "dialog failed") }
    }

    private var currentStart: Int =
        MusicStore.bgGradientStart.takeIf { it != 0 } ?: PALETTE[2]
    private var currentEnd: Int =
        MusicStore.bgGradientEnd.takeIf { it != 0 } ?: PALETTE[0]

    private fun textLink(text: String, strong: Boolean = false, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 14f
            includeFontPadding = false
            setTextColor(if (strong) color(R.color.ui_green) else color(R.color.ui_text_caption))
            setPadding(dp(6), dp(8), dp(6), dp(8))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }

    /** 调色板弹窗：点色块即回传颜色 */
    private fun pickColor(current: Int, onPicked: (Int) -> Unit) {
        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(color(R.color.ui_surface), 16, color(R.color.ui_stroke))
        }
        var dialogRef: AlertDialog? = null
        val cols = 6
        var row: LinearLayout? = null
        PALETTE.forEachIndexed { index, value ->
            if (index % cols == 0) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = if (index == 0) 0 else dp(10) }
                }
                grid.addView(row)
            }
            val cell = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    marginStart = if (index % cols == 0) 0 else dp(10)
                }
                background = roundedBg(
                    value, 10,
                    if (value == current) color(R.color.ui_green) else color(R.color.ui_stroke)
                )
                isClickable = true
                setOnClickListener {
                    onPicked(value)
                    runCatching { dialogRef?.dismiss() }
                }
            }
            row?.addView(cell)
        }
        runCatching {
            val dialog = AlertDialog.Builder(activity).setView(grid).create()
            dialogRef = dialog
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val w = (ctx().resources.displayMetrics.widthPixels * 0.8f).toInt()
            dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.onFailure { onToast(it.message ?: "palette failed") }
    }
}

/**
 * v4.3.5：音乐页自定义背景（颜色渐变 / 本地图片）统一入口。
 * 返回 true 表示已应用自定义背景，false 表示交由调用方回落到主题纯色。
 */
object MusicBackground {

    fun applyTo(context: Context, target: View): Boolean {
        val uriStr = MusicStore.bgImageUri
        if (uriStr.isNotBlank()) {
            val bmp = loadBitmap(context, uriStr)
            if (bmp != null) {
                val drawable: Drawable = BitmapDrawable(context.resources, bmp).apply {
                    gravity = Gravity.FILL
                }
                target.background = drawable
                return true
            }
        }
        if (MusicStore.bgGradientOn) {
            val start = MusicStore.bgGradientStart.takeIf { it != 0 } ?: 0xFF243B55.toInt()
            val end = MusicStore.bgGradientEnd.takeIf { it != 0 } ?: 0xFF0B0F1A.toInt()
            target.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(start, end)
            )
            return true
        }
        return false
    }

    /** 是否已配置自定义背景 */
    fun hasCustom(): Boolean = MusicStore.bgImageUri.isNotBlank() || MusicStore.bgGradientOn

    private fun loadBitmap(context: Context, uriStr: String): Bitmap? = runCatching {
        val uri = Uri.parse(uriStr)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        val maxSide = 2048
        var sample = 1
        while (opts.outWidth / sample > maxSide || opts.outHeight / sample > maxSide) sample *= 2
        val real = BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, real)
        }
    }.getOrNull()
}
