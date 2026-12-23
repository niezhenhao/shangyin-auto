package com.shangyin.auto.music

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ViewMusicPageBinding

/**
 * v4.3.14：歌词界面自定义独立页。
 *
 * 结构与 [SettingsPage] 保持一致（整页铺满覆盖在 Activity 内容层之上，顶部返回箭头 + 标题），
 * 页面分「竖屏」「横屏」两组，每组三项：
 *  - 歌词颜色：复用主题自定义的调色板弹窗（[ColorPickerDialogs.pickColor]）
 *  - 字体渐变色：双色渐变作用于歌词高亮行文字（[ColorPickerDialogs.showGradient]）
 *  - 背景渐变色：同一套双色渐变弹窗，作用于歌词页整屏背景，与本地图片互斥
 *  - 颜色渐变：复用主题自定义的双色渐变弹窗（[ColorPickerDialogs.showGradient]）
 *  - 本地图片：复用主题自定义的选图流程，但选图后必须先进 [ImageCropDialog] 裁剪
 *
 * 竖屏与横屏的配置分别落在 [MusicStore.lyricStyle] / [MusicStore.saveLyricStyle] 的不同键上，
 * 互不影响；每次改动都会回调 [onStyleChanged]，由音乐页刷新歌词视图样式。
 */
class LyricsStylePage(
    private val activity: AppCompatActivity,
    private val page: ViewMusicPageBinding,
    private val pickImage: ((Uri?) -> Unit) -> Unit,
    private val onStyleChanged: () -> Unit,
    private val onToast: (String) -> Unit
) {

    private var rootView: FrameLayout? = null
    private var backCallback: OnBackPressedCallback? = null
    private var bodyBox: LinearLayout? = null

    private val colorDialogs by lazy {
        ColorPickerDialogs(activity, ::dp, ::color, ::L, onToast)
    }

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
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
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
        // 系统返回键先关歌词自定义页，不退出音乐页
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
            onStyleChanged()
        }.start()
    }

    /** 外部（主题/语言切换）调用：重建内容 */
    fun refresh() {
        if (!isShowing) return
        rebuild()
    }

    /** 页面底色跟随主题自定义（本地图片 / 渐变），否则回落主题纯色 */
    private fun applyBackground() {
        val box = rootView ?: return
        val applied = runCatching { MusicBackground.applyTo(ctx(), box) }.getOrDefault(false)
        if (!applied) box.setBackgroundColor(color(R.color.topbar_bg))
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
                text = L("歌词界面自定义", "Lyric style")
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
        bodyBox = body
        fillBody(body)
        return root
    }

    private fun rebuild() {
        val body = bodyBox ?: return
        body.removeAllViews()
        fillBody(body)
    }

    private fun fillBody(body: LinearLayout) {
        body.addView(descText(
            L(
                "竖屏与横屏分别保存；文字颜色与背景图可同时生效，颜色与渐变互斥",
                "Portrait and landscape are saved separately; text color and image can coexist"
            )
        ))
        body.addView(group(L("竖屏", "Portrait"), landscape = false))
        body.addView(divider())
        body.addView(group(L("横屏", "Landscape"), landscape = true))
    }

    /** 一组（竖屏 / 横屏）：标题 + 三个按钮 + 当前状态 + 恢复默认 */
    private fun group(title: String, landscape: Boolean): LinearLayout {
        val style = MusicStore.lyricStyle(landscape)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(sectionTitle(title))

            // 四个胶囊按钮：一行均分宽度，窄屏也不会把「本地图片」挤出屏幕
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                fun addPill(text: String, startDp: Int, onClick: () -> Unit) {
                    val b = pillButton(text, onClick)
                    b.textSize = 13f
                    b.maxLines = 1
                    b.ellipsize = android.text.TextUtils.TruncateAt.END
                    b.setPadding(dp(6), dp(10), dp(6), dp(10))
                    b.layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { marginStart = dp(startDp) }
                    addView(b)
                }
                addPill(L("歌词颜色", "Color"), 0) { pickLyricColor(landscape) }
                addPill(L("字体渐变色", "Text gradient"), 8) { pickLyricGradient(landscape) }
                // v4.3.15：本地图片之前新增「背景渐变色」——整屏背景渐变，设计同字体渐变色
                addPill(L("背景渐变色", "Bg gradient"), 8) { pickLyricBgGradient(landscape) }
                addPill(L("本地图片", "Image"), 8) { pickLyricImage(landscape) }
            })

            // 当前状态：颜色 / 渐变 / 背景图
            addView(descText(statusText(landscape, style)))

            // 恢复默认
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
                addView(textLink(L("恢复默认", "Reset"), strong = true) {
                    MusicStore.resetLyricStyle(landscape)
                    rebuild()
                    applyBackground()
                    onStyleChanged()
                    onToast(
                        if (landscape) L("横屏歌词样式已恢复默认", "Landscape lyric style reset")
                        else L("竖屏歌词样式已恢复默认", "Portrait lyric style reset")
                    )
                })
            })
        }
    }

    private fun statusText(landscape: Boolean, style: MusicStore.LyricStyle): String {
        val colorPart = if (style.color != 0) hex(style.color) else L("默认", "Default")
        val gradPart = if (style.gradientOn) {
            hex(style.gradStart) + " → " + hex(style.gradEnd)
        } else {
            L("未开启", "Off")
        }
        val bgGradPart = if (style.bgGradOn) {
            hex(style.bgGradStart) + " → " + hex(style.bgGradEnd)
        } else {
            L("未开启", "Off")
        }
        val imgPart = if (style.imageUri.isNotBlank()) L("已设置", "Set") else L("未设置", "None")
        return L(
            "歌词颜色:$colorPart  字体渐变:$gradPart  背景渐变:$bgGradPart  背景图:$imgPart",
            "Color: $colorPart  Lyric gradient: $gradPart  Bg gradient: $bgGradPart  Image: $imgPart"
        )
    }

    private fun hex(c: Int): String = String.format("#%06X", 0xFFFFFF and c)

    // ------------------------------------------------------------------ 三项设置

    /** 歌词颜色：调色板弹窗（与主题自定义同一套），选色后关闭渐变以保证结果确定 */
    private fun pickLyricColor(landscape: Boolean) {
        val style = MusicStore.lyricStyle(landscape)
        colorDialogs.pickColor(style.color) { picked ->
            save(landscape, style.copy(color = picked, gradientOn = false))
            onToast(
                if (landscape) L("横屏歌词颜色已更新", "Landscape lyric color updated")
                else L("竖屏歌词颜色已更新", "Portrait lyric color updated")
            )
        }
    }

    /** 颜色渐变：双色渐变弹窗（与主题自定义同一套），作用于当前行文字的渐变 */
    private fun pickLyricGradient(landscape: Boolean) {
        val style = MusicStore.lyricStyle(landscape)
        colorDialogs.showGradient(
            title = L("字体渐变色", "Lyric gradient"),
            start = style.gradStart,
            end = style.gradEnd,
            desc = L(
                "渐变作用于歌词当前高亮行，逐字填充与动效保持不变",
                "Gradient applies to the active lyric line"
            ),
            onSave = { s, e ->
                save(landscape, style.copy(gradientOn = true, gradStart = s, gradEnd = e))
                onToast(
                    if (landscape) L("横屏字体渐变已应用", "Landscape lyric gradient applied")
                    else L("竖屏字体渐变已应用", "Portrait lyric gradient applied")
                )
            },
            onReset = {
                save(landscape, style.copy(gradientOn = false, gradStart = 0, gradEnd = 0))
                onToast(L("已关闭字体渐变", "Lyric gradient off"))
            }
        )
    }

    /**
     * 背景渐变色（v4.3.15）：与「字体渐变色」同一套双色渐变弹窗，作用对象是歌词页整屏背景，
     * 效果与「本地图片」一致（全屏铺满），两者互斥——设置渐变时清空已选背景图。
     */
    private fun pickLyricBgGradient(landscape: Boolean) {
        val style = MusicStore.lyricStyle(landscape)
        colorDialogs.showGradient(
            title = L("背景渐变色", "Background gradient"),
            start = style.bgGradStart,
            end = style.bgGradEnd,
            desc = L(
                "渐变铺满整个歌词页背景，横屏与竖屏各存一套；设置后会替换掉已选的本地背景图",
                "Fills the whole lyrics background; replaces the local image"
            ),
            onSave = { s, e ->
                save(
                    landscape,
                    style.copy(bgGradOn = true, bgGradStart = s, bgGradEnd = e, imageUri = "")
                )
                onToast(
                    if (landscape) L("横屏背景渐变已应用", "Landscape background gradient applied")
                    else L("竖屏背景渐变已应用", "Portrait background gradient applied")
                )
            },
            onReset = {
                save(landscape, style.copy(bgGradOn = false, bgGradStart = 0, bgGradEnd = 0))
                onToast(L("已关闭背景渐变", "Background gradient off"))
            }
        )
    }

    /** 本地图片：选图 → 裁剪 → 应用（裁剪结果写入应用缓存目录） */
    private fun pickLyricImage(landscape: Boolean) {
        pickImage { uri ->
            if (uri == null) return@pickImage
            runCatching {
                ctx().contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val dm = ctx().resources.displayMetrics
            val w = dm.widthPixels.toFloat()
            val h = dm.heightPixels.toFloat()
            // 横屏按横版比例（宽/高 取高宽比），竖屏按竖版比例
            val aspect = if (landscape) maxOf(w, h) / minOf(w, h) else minOf(w, h) / maxOf(w, h)
            ImageCropDialog(activity).show(uri, aspect) { cropped ->
                if (cropped == null) {
                    onToast(L("已取消裁剪", "Crop cancelled"))
                    return@show
                }
                val style = MusicStore.lyricStyle(landscape)
                save(
                    landscape,
                    style.copy(
                        imageUri = cropped.toString(),
                        bgGradOn = false, bgGradStart = 0, bgGradEnd = 0
                    )
                )
                applyBackground()
                onToast(
                    if (landscape) L("横屏歌词背景图已应用", "Landscape lyric background applied")
                    else L("竖屏歌词背景图已应用", "Portrait lyric background applied")
                )
            }
        }
    }

    private fun save(landscape: Boolean, style: MusicStore.LyricStyle) {
        MusicStore.saveLyricStyle(landscape, style)
        rebuild()
        onStyleChanged()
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
}
