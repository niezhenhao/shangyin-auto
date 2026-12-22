package com.shangyin.auto.music

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ViewTopbarBinding

/**
 * v4.3.3 顶栏控制器（参照 AlgerMusicPlayer 手机版规格）：
 *  - 搜索胶囊：放大镜 + 输入框 + 竖分隔线 + 曲库类型 + 下拉箭头，聚焦态描边转 #A2D8CC
 *  - 曲库类型下拉：PopupWindow + 自定义圆角面板（#484848 / r=8dp / 项高 38dp / 文字 16sp 居中）
 *  - 右侧：登录胶囊（48x40dp）+ 图标按钮（42x40dp）
 * 本类只负责顶栏自身的 UI 与状态，不涉及播放逻辑。
 */
class TopBar(
    private val activity: AppCompatActivity,
    private val vb: ViewTopbarBinding
) {

    enum class LibraryType(val key: String) {
        SONG("tab_song"),
        ALBUM("tab_album"),
        PLAYLIST("tab_playlist"),
        MV("tab_mv"),
        BILIBILI("tab_bili");

        /** 本地化标签：由 I18n 词条实时取词，严禁再写死中文 */
        val label: String get() = I18n.t(key)
    }

    /** 点击搜索框（进入搜索态） */
    var onSearchClick: (() -> Unit)? = null

    /** 输入法回车提交搜索 */
    var onSearchSubmit: (() -> Unit)? = null

    var onSettingsClick: (() -> Unit)? = null
    var onLogin: (() -> Unit)? = null
    var onGithub: (() -> Unit)? = null
    var onGithubLong: (() -> Unit)? = null
    var onTypeChanged: ((LibraryType) -> Unit)? = null

    var libraryType: LibraryType = LibraryType.SONG
        private set

    private var popup: PopupWindow? = null

    private val prefs by lazy {
        activity.getSharedPreferences("shangyin_topbar", Context.MODE_PRIVATE)
    }

    fun bind() {
        libraryType = runCatching {
            LibraryType.valueOf(
                prefs.getString(KEY_TYPE, LibraryType.SONG.name) ?: LibraryType.SONG.name
            )
        }.getOrDefault(LibraryType.SONG)
        refreshLocale()

        // 聚焦态：搜索胶囊描边转 #A2D8CC（StateListDrawable 由 state_selected / state_focused 驱动）
        vb.etSearch.setOnFocusChangeListener { _, hasFocus ->
            vb.searchBox.isSelected = hasFocus
        }
        vb.searchBox.setOnClickListener {
            focusSearch()
        }
        // 点击输入框本体：EditText 会自行消费触摸事件，searchBox 的点击监听拿不到，
        // 这里补一条触摸回调，保证「点搜索框 → 展开最近搜索面板」在两条路径上都生效
        vb.etSearch.setOnClickListener {
            vb.searchBox.isSelected = true
            onSearchClick?.invoke()
        }
        vb.etSearch.setOnTouchListener { _, ev ->
            if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) {
                vb.searchBox.isSelected = true
                onSearchClick?.invoke()
            }
            false
        }
        vb.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                submitSearch()
                true
            } else {
                false
            }
        }

        // 曲库类型下拉（不用 Spinner / ListPopupWindow 默认样式）
        val openType = View.OnClickListener { showTypePopup() }
        vb.tvLibraryType.setOnClickListener(openType)
        vb.ivTypeArrow.setOnClickListener(openType)
        vb.vTypeDivider.setOnClickListener(openType)

        // v4.3.4：搜索框内「搜索」文字按钮 + 左侧「设置」按钮
        vb.btnSearch.setOnClickListener { submitSearch() }
        vb.btnSettings.setOnClickListener { onSettingsClick?.invoke() }
        vb.btnLogin.setOnClickListener { onLogin?.invoke() }
        vb.btnGithub.setOnClickListener { onGithub?.invoke() }
        vb.btnGithub.setOnLongClickListener {
            onGithubLong?.invoke()
            true
        }

        // 初始不聚焦：保持描边为未聚焦态 #4E545A（避免一进页面就显示聚焦绿边）
        vb.searchBox.isSelected = false
        vb.etSearch.clearFocus()
    }

    /** 点击搜索框：聚焦输入框并拉起键盘，同时回调进入搜索 */
    fun focusSearch() {
        vb.searchBox.isSelected = true
        vb.etSearch.requestFocus()
        vb.etSearch.setSelection(vb.etSearch.text?.length ?: 0)
        vb.etSearch.post {
            runCatching {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(vb.etSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        onSearchClick?.invoke()
    }

    /** v4.3.4：搜索框内「搜索」按钮与输入法回车共用同一条提交链路 */
    fun submitSearch() {
        hideKeyboard()
        vb.etSearch.clearFocus()
        vb.searchBox.isSelected = false
        onSearchSubmit?.invoke()
    }

    /** 当前搜索关键词 */
    fun query(): String = vb.etSearch.text?.toString()?.trim().orEmpty()

    fun setType(type: LibraryType, notify: Boolean = true) {
        if (libraryType == type) {
            renderType()
            return
        }
        libraryType = type
        renderType()
        prefs.edit().putString(KEY_TYPE, type.name).apply()
        if (notify) onTypeChanged?.invoke(type)
    }

    private fun renderType() {
        vb.tvLibraryType.text = libraryType.label
    }

    /** v4.3.3 第⑤段：语言切换后刷新顶栏常驻文案（曲库类型下拉、登录胶囊）；第⑥段补充搜索框提示 */
    fun refreshLocale() {
        runCatching { renderType() }
        runCatching { vb.btnSettings.text = I18n.t("topbar_settings") }
        runCatching { vb.btnSearch.text = I18n.t("search") }
        runCatching { vb.btnLogin.text = I18n.t("login") }
        // v4.3.4：搜索框内要并入类型与搜索按钮，占位文案改用短提示，避免被裁切
        runCatching { vb.etSearch.hint = I18n.t("topbar_search_hint") }
    }

    /**
     * v4.3.4：状态栏 / 导航栏与音乐页主题同色。
     *
     * [dark] 直接表示「音乐页是否为黑底白字」：底色取顶栏 bg（由音乐页主题上下文解析），
     * 图标深浅与之相反，所以亮色=白底黑字、暗色=黑底白字，不再依赖系统夜间模式。
     */
    fun applyStatusBar(dark: Boolean) {
        val window = activity.window
        runCatching {
            val barColor = ContextCompat.getColor(vb.root.context, R.color.topbar_bg)
            window.statusBarColor = barColor
            window.navigationBarColor = barColor
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }

    /**
     * v4.3.5：首页状态栏 / 导航栏复位。
     *
     * 首页配色固定为浅色（不受音乐页黑白主题与系统夜间模式影响），因此状态栏取首页顶栏白、
     * 图标固定为深色，导航栏取首页底色。用于从音乐页（可能已切暗色）切回首页时清除外溢。
     */
    fun applyHomeBars() {
        val window = activity.window
        runCatching {
            window.statusBarColor = ContextCompat.getColor(activity, R.color.ui_bg)
            window.navigationBarColor = ContextCompat.getColor(activity, R.color.bg)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = true
            controller.isAppearanceLightNavigationBars = true
        }
    }

    private fun showTypePopup() {
        hideKeyboard()
        vb.etSearch.clearFocus()
        vb.searchBox.isSelected = false

        val ctx = activity
        val panelW = dimen(R.dimen.popup_width)
        val itemH = dimen(R.dimen.popup_item_h)
        val padV = dimen(R.dimen.popup_padding_v)

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_topbar_menu)
            setPadding(0, padV, 0, padV)
        }
        LibraryType.values().forEach { type ->
            val row = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, itemH)
                gravity = Gravity.CENTER
                text = type.label
                textSize = 14f
                includeFontPadding = false
                isClickable = true
                isFocusable = true
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_topbar_item)
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (type == libraryType) R.color.topbar_field_stroke_focused else R.color.topbar_text
                    )
                )
            }
            row.setOnClickListener {
                setType(type)
                dismissPopup()
            }
            panel.addView(row)
        }

        val win = PopupWindow(
            panel,
            panelW,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            isTouchable = true
            elevation = dimen(R.dimen.popup_radius).toFloat() * 0.75f
        }
        // 面板右边缘对齐搜索框右边缘：START 锚点 + (搜索框宽 - 面板宽) 偏移
        val offsetX = (vb.searchBox.width - panelW).coerceAtLeast(0)
        val offsetY = dimen(R.dimen.popup_gap)
        runCatching {
            win.showAsDropDown(vb.searchBox, offsetX, offsetY, Gravity.TOP or Gravity.START)
        }.onFailure {
            win.showAsDropDown(vb.searchBox, offsetX, offsetY)
        }
        popup = win
    }

    fun dismissPopup() {
        runCatching { popup?.dismiss() }
        popup = null
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(vb.etSearch.windowToken, 0)
        }
    }

    private fun dimen(res: Int): Int =
        activity.resources.getDimensionPixelSize(res)

    private companion object {
        const val KEY_TYPE = "library_type"
    }
}
