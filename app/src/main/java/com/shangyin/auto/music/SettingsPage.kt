package com.shangyin.auto.music

import android.content.Context
import android.content.Intent
import android.app.DownloadManager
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
    private val onToast: (String) -> Unit,
    /** v4.3.14：打开「歌词界面自定义」页（由 MusicHub 注入） */
    private val onOpenLyricsStyle: () -> Unit = {}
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

        // ============================ 基础设置（默认折叠，便于先预览其它分组）
        body.addView(collapsibleGroup(
            L("基础设置", "Basic settings"),
            expanded = false
        ) {
            val items = mutableListOf<View>()
            // 音源设置行：标题 + 右侧「配置音源」
            items.add(titleWithButton(
                L("音源设置", "Audio source"),
                L("配置音源", "Configure")
            ) { onOpenSourceManager() })

            switchSource = makeSwitch(MusicStore.sourceEnabled) { on ->
                MusicStore.sourceEnabled = on
                onToast(
                    if (on) L("音源已开启", "Sources on") else L("音源已关闭，仅保留本机音乐", "Sources off, local only")
                )
            }
            items.add(switchBlock(
                L("开启音源", "Enable sources"),
                L("开启后将尝试解析无法播放的音乐", "Try online sources to resolve unplayable tracks"),
                switchSource!!
            ))

            items.add(divider())

            // 自动播放行：标题 + 右侧开关
            switchAutoPlay = makeSwitch(MusicStore.autoPlayOnLaunch) { on ->
                MusicStore.autoPlayOnLaunch = on
                if (!on) MusicStore.clearLastPlayback()
            }
            items.add(singleLineSwitch(L("自动播放", "Autoplay"), switchAutoPlay!!))
            items.add(descText(L("重新打开应用时是否自动继续播放", "Continue playback when the app reopens")))
            items
        })

        body.addView(divider())

        // ============================ 主题自定义（保持可见，便于直接调背景）
        body.addView(sectionTitle(L("主题自定义", "Theme")))

        body.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pillButton(L("颜色渐变", "Gradient")) { showGradientDialog() })
            addView(pillButton(L("本地图片", "Local image")) { pickLocalImage() }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(10) })
        })

        body.addView(divider())

        // ============================ 歌词界面自定义（v4.3.14 新增入口，保持可见）
        body.addView(sectionTitle(L("歌词界面自定义", "Lyric style")))

        body.addView(titleWithButton(
            L("歌词颜色 / 渐变 / 背景图", "Color / gradient / background"),
            L("进入", "Open")
        ) { onOpenLyricsStyle() })
        body.addView(descText(
            L(
                "竖屏与横屏分别设置，进入后可恢复默认",
                "Portrait and landscape are configured separately"
            )
        ))

        body.addView(divider())

        // ============================ 应用设置（默认折叠）
        body.addView(collapsibleGroup(
            L("应用设置", "App settings"),
            expanded = false
        ) {
            val items = mutableListOf<View>()
            // 下载管理行：标题 + 右侧「下载管理」按钮（跳转本地下载目录）
            items.add(titleWithButton(
                L("下载管理", "Downloads"),
                L("下载管理", "Open folder")
            ) { openDownloadFolder() })

            switchDownload = makeSwitch(MusicStore.downloadEnabled) { on ->
                MusicStore.downloadEnabled = on
                onToast(
                    if (on) L("已开启下载", "Download enabled") else L("已关闭下载", "Download disabled")
                )
            }
            items.add(switchBlock(
                L("开启下载", "Enable download"),
                L("关闭后不再发起新的下载任务", "No new download tasks when disabled"),
                switchDownload!!
            ))
            items
        })

        return root
    }

    // ------------------------------------------------------------------ 控件工厂

    /**
     * v4.3.14：可折叠分组。点标题行（右侧箭头）收起 / 展开，默认折叠，便于先预览页面结构。
     */
    private fun collapsibleGroup(
        title: String,
        expanded: Boolean = false,
        content: () -> List<View>
    ): LinearLayout {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val arrow = TextView(activity).apply {
            textSize = 13f
            includeFontPadding = false
            setPadding(dp(10), dp(8), dp(4), dp(8))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(activity).apply {
                text = title
                textSize = 19f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color(R.color.topbar_text))
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    topMargin = dp(18)
                    bottomMargin = dp(12)
                }
            })
            addView(arrow)
        }
        val bodyBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        content().forEach { bodyBox.addView(it) }

        var isExpanded = expanded
        fun render() {
            bodyBox.visibility = if (isExpanded) View.VISIBLE else View.GONE
            arrow.text = if (isExpanded) "▴" else "▾"
            arrow.setTextColor(
                if (isExpanded) color(R.color.ui_green) else color(R.color.ui_text_caption)
            )
        }
        render()
        header.setOnClickListener {
            isExpanded = !isExpanded
            render()
        }

        container.addView(header)
        container.addView(bodyBox)
        return container
    }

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

    /**
     * 打开手机本地下载目录（公共 Music/ShangYin）。
     * v4.3.12：多方案兼容——
     *  1) Storage Access Framework（content://）定位到指定文件夹
     *  2) 直接 file:// 旧方式（小米/华为自带文件管理器）
     *  3) 系统下载管理页（DownloadManager.ACTION_VIEW_DOWNLOADS）
     *  4) 兜底 toast 路径
     */
    private fun openDownloadFolder() {
        val rel = Environment.DIRECTORY_MUSIC + "/" + DOWNLOAD_SUBDIR
        val docUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3A" +
                Uri.encode(rel).replace("/", "%2F")
        )
        val fileUri = Uri.fromFile(
            java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                DOWNLOAD_SUBDIR
            )
        )
        val candidates = mutableListOf<Intent>()
        // 1) SAF 方式
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, "resource/folder")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, "vnd.android.document/directory")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        // 2) 旧 file:// 方式（很多国产 ROM 自带文件管理器只认这个）
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(fileUri, "resource/folder")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        candidates.add(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(fileUri, "audio/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        // 3) 系统下载管理页（最稳的兜底）
        candidates.add(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        for (intent in candidates) {
            val ok = runCatching { activity.startActivity(intent); true }.getOrDefault(false)
            if (ok) return
        }
        // 4) 全部失败，至少告诉用户路径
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
            // v4.3.14：选图后先裁剪，确认后才应用（裁剪结果落在缓存目录，用 file URI 持久保存）
            val dm = ctx().resources.displayMetrics
            val aspect = dm.widthPixels.toFloat() / dm.heightPixels.toFloat()
            ImageCropDialog(activity).show(uri, aspect) { cropped ->
                if (cropped == null) {
                    onToast(L("已取消裁剪", "Crop cancelled"))
                    return@show
                }
                MusicStore.bgImageUri = cropped.toString()
                MusicStore.bgGradientOn = false
                applyBackground()
                onBackgroundChanged()
                onToast(L("已应用本地图片背景", "Local image applied"))
            }
        }
    }

    /** 把当前背景设置应用到本页与音乐页根视图（自定义优先，否则回落主题纯色） */
    fun applyBackground() {
        val custom = MusicBackground.applyTo(ctx(), page.root)
        if (!custom) page.root.setBackgroundColor(color(R.color.topbar_bg))
        // v4.3.15：顶部导航栏与整页背景同步——渐变时顶栏透明，让渐变一起铺到顶部
        MusicBackground.applyTopBar(page.rowSearch.root)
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

    private val colorDialogs by lazy {
        ColorPickerDialogs(activity, ::dp, ::color, ::L, onToast)
    }

    /** 主题自定义 - 颜色渐变：复用公共双色渐变弹窗，只是落库到主题字段 */
    private fun showGradientDialog() {
        colorDialogs.showGradient(
            title = L("颜色渐变", "Gradient"),
            start = MusicStore.bgGradientStart,
            end = MusicStore.bgGradientEnd,
            desc = L("点色块挑颜色，音乐页整页背景立即应用", "Tap a swatch to pick a color"),
            onSave = { s, e ->
                MusicStore.bgGradientStart = s
                MusicStore.bgGradientEnd = e
                MusicStore.bgGradientOn = true
                MusicStore.bgImageUri = ""
                applyBackground()
                onBackgroundChanged()
                onToast(L("已应用颜色渐变背景", "Gradient applied"))
            },
            onReset = {
                MusicStore.bgGradientOn = false
                MusicStore.bgGradientStart = 0
                MusicStore.bgGradientEnd = 0
                MusicStore.bgImageUri = ""
                applyBackground()
                onBackgroundChanged()
            }
        )
    }

    /** 调色板弹窗：同样委派给 ColorPickerDialogs，供设置页与歌词页复用 */
    private fun pickColor(current: Int, onPicked: (Int) -> Unit) =
        colorDialogs.pickColor(current, onPicked)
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

    /**
     * v4.3.15：顶部导航栏跟随整页背景。
     *
     * 渐变开启时顶栏改为透明，让整页 TOP_BOTTOM 渐变一起铺到最顶部（原来顶栏是不透明纯色，
     * 会把渐变挡在顶栏以下）；未开启渐变时恢复主题纯色顶栏，避免残留透明。
     */
    fun applyTopBar(bar: View?) {
        val v = bar ?: return
        runCatching {
            if (MusicStore.bgGradientOn) {
                v.setBackgroundColor(Color.TRANSPARENT)
            } else {
                v.setBackgroundColor(ContextCompat.getColor(v.context, R.color.topbar_bg))
            }
        }
    }

    /** 渐变生效时的顶部起始色，供状态栏取同色；未开启渐变返回 0 */
    fun gradientTopColor(): Int =
        if (MusicStore.bgGradientOn) {
            MusicStore.bgGradientStart.takeIf { it != 0 } ?: 0xFF243B55.toInt()
        } else 0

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
