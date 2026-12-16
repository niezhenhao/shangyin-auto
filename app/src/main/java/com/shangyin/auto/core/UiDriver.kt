package com.shangyin.auto.core

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.shangyin.auto.a11y.TapService
import com.shangyin.auto.util.LogBus
import com.shangyin.auto.util.ShizukuUtil
import org.xmlpull.v1.XmlPullParser
import android.util.Xml

/**
 * v4.1.2：双通道执行层。
 *
 * 同一套业务状态机（CloudFlowRunner）只依赖本接口，底层有两套实现：
 * - [A11yDriver] 无障碍通道：AccessibilityService 读节点树 + 手势点击；
 * - [ShizukuDriver] Shizuku 通道：shell uiautomator dump 读节点树 + input tap 点击。
 *
 * 通道由界面上「执行通道」按钮切换，偏好持久化在 SharedPreferences；
 * 未指定时按 Shizuku 优先、无障碍兜底自动选择。
 */
data class UiNode(
    val text: String,
    val cx: Int,
    val cy: Int,
    val clickable: Boolean
)

data class FocusInfo(
    val pkg: String?,
    val activity: String?
) {
    val label: String
        get() = when {
            pkg == null -> "未知"
            activity.isNullOrBlank() -> pkg
            else -> "$pkg/$activity"
        }
}

interface UiDriver {
    /** 通道显示名，日志前缀用 */
    val name: String

    /** 当前是否可用 */
    fun ready(): Boolean

    /** 读当前窗口全部可见文字节点 */
    fun nodes(): List<UiNode>

    /** 坐标点击 */
    fun tap(x: Int, y: Int): Boolean

    /** 系统返回 */
    fun back(): Boolean

    /** 启动指定包名的桌面入口 */
    fun launch(pkg: String): Boolean

    /** 启动指定 Activity（cls 可为相对名如 ".activity.Xxx"） */
    fun launchComponent(pkg: String, cls: String): Boolean

    /** 前台包名 / Activity */
    fun focus(): FocusInfo
}

/** 执行通道偏好 */
object ChannelPref {

    private const val SP = "shangyin_prefs"
    private const val KEY = "exec_channel"

    const val AUTO = "auto"
    const val A11Y = "a11y"
    const val SHIZUKU = "shizuku"

    fun get(context: Context): String =
        context.getSharedPreferences(SP, Context.MODE_PRIVATE).getString(KEY, AUTO) ?: AUTO

    fun set(context: Context, value: String) {
        context.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putString(KEY, value).apply()
    }

    fun next(current: String): String = when (current) {
        AUTO -> A11Y
        A11Y -> SHIZUKU
        else -> AUTO
    }

    fun labelOf(value: String): String = when (value) {
        A11Y -> "无障碍"
        SHIZUKU -> "Shizuku"
        else -> "自动"
    }

    /** 按偏好创建驱动；自动模式优先 Shizuku，不可用则退无障碍 */
    fun create(context: Context): UiDriver {
        val pref = get(context)
        val a11yOk = TapService.instance != null
        val shizukuOk = ShizukuUtil.hasPermission()
        val driver: UiDriver = when (pref) {
            A11Y -> A11yDriver(context)
            SHIZUKU -> ShizukuDriver()
            else -> if (shizukuOk) ShizukuDriver() else A11yDriver(context)
        }
        val reason = when {
            driver.ready() -> "就绪"
            pref == A11Y -> "无障碍服务未开启"
            pref == SHIZUKU -> "Shizuku 未运行或未授权"
            else -> "无障碍与 Shizuku 均不可用"
        }
        if (driver.ready()) {
            LogBus.ok("[${driver.name}通道] 已启用（$reason）")
        } else {
            LogBus.error("[${driver.name}通道] 不可用：$reason")
            if (pref == A11Y && shizukuOk) LogBus.warn("[无障碍通道] Shizuku 其实可用，可在界面切回 Shizuku")
            if (pref == SHIZUKU && a11yOk) LogBus.warn("[Shizuku通道] 无障碍其实可用，可在界面切回无障碍")
        }
        return driver
    }
}

/** 无障碍通道：读节点树 + 手势点击 */
class A11yDriver(private val appContext: Context) : UiDriver {

    override val name: String = "无障碍"

    private companion object {
        const val MAX_NODES = 600
        const val MAX_DEPTH = 20
    }

    override fun ready(): Boolean = TapService.instance != null

    override fun nodes(): List<UiNode> {
        val service = TapService.instance ?: return emptyList()
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return emptyList()
        val out = ArrayList<UiNode>(48)
        val seen = HashSet<String>()
        val rect = Rect()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            val rawText = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = rawText.ifBlank { desc }
            if (text.isNotEmpty() && node.isVisibleToUser) {
                runCatching { node.getBoundsInScreen(rect) }
                if (rect.width() > 0 && rect.height() > 0) {
                    val cx = rect.exactCenterX().toInt()
                    val cy = rect.exactCenterY().toInt()
                    if (seen.add("$text@$cx,$cy")) {
                        out.add(UiNode(text, cx, cy, node.isClickable))
                    }
                }
            }
            if (depth < MAX_DEPTH) {
                for (i in 0 until node.childCount) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    queue.addLast(child to depth + 1)
                }
            }
        }
        return out
    }

    override fun tap(x: Int, y: Int): Boolean {
        val service = TapService.instance ?: return false
        if (service.tapSync(x, y)) return true
        return service.tapSync(x, y, 900L)
    }

    override fun back(): Boolean = TapService.instance?.back() ?: false

    override fun launch(pkg: String): Boolean {
        val intent = runCatching {
            appContext.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull()
        if (intent == null) {
            // v4.2.0：包可见性受限时 getLaunchIntentForPackage 可能返回 null，改用 Shizuku monkey 兜底拉起
            return ShizukuUtil.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 8000)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { appContext.startActivity(intent) }.isSuccess
    }

    override fun launchComponent(pkg: String, cls: String): Boolean {
        val full = if (cls.startsWith(".")) pkg + cls else cls
        val intent = Intent().apply {
            setClassName(pkg, full)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        return runCatching { appContext.startActivity(intent) }.isSuccess
    }

    override fun focus(): FocusInfo {
        val service = TapService.instance ?: return FocusInfo(TapService.lastPackage, null)
        val pkg = runCatching { service.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            ?: TapService.lastPackage
        return FocusInfo(pkg, null)
    }
}
/** Shizuku 通道：uiautomator dump 读节点树 + shell input 点击 */
class ShizukuDriver : UiDriver {

    override val name: String = "Shizuku"

    private var cache: List<UiNode> = emptyList()
    private var cacheAt = 0L

    override fun ready(): Boolean = ShizukuUtil.hasPermission()

    override fun nodes(): List<UiNode> {
        if (!ready()) return emptyList()
        val now = System.currentTimeMillis()
        if (cache.isNotEmpty() && now - cacheAt < 400) return cache
        val raw = ShizukuUtil.execWithOutput(
            "uiautomator dump /sdcard/sy_ui.xml >/dev/null 2>&1; cat /sdcard/sy_ui.xml"
        )
        if (raw.isNullOrBlank() || !raw.contains("<hierarchy")) return emptyList()
        cache = parse(raw)
        cacheAt = System.currentTimeMillis()
        return cache
    }

    private fun invalidate() {
        cacheAt = 0L
        cache = emptyList()
    }

    private fun parse(xml: String): List<UiNode> {
        val out = ArrayList<UiNode>(48)
        runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(xml.reader())
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "node") {
                    val text = (attr(parser, "text").ifBlank { attr(parser, "content-desc") }).trim()
                    val bounds = attr(parser, "bounds")
                    if (text.isNotEmpty() && bounds.isNotEmpty()) {
                        val m = BOUNDS.find(bounds)
                        if (m != null) {
                            val x1 = m.groupValues[1].toInt()
                            val y1 = m.groupValues[2].toInt()
                            val x2 = m.groupValues[3].toInt()
                            val y2 = m.groupValues[4].toInt()
                            if (x2 > x1 && y2 > y1) {
                                out.add(UiNode(text, (x1 + x2) / 2, (y1 + y2) / 2, false))
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return out
    }

    private fun attr(parser: XmlPullParser, key: String): String =
        runCatching { parser.getAttributeValue(null, key) }.getOrNull().orEmpty()

    override fun tap(x: Int, y: Int): Boolean {
        invalidate()
        return ShizukuUtil.exec("input tap $x $y", 3000)
    }

    override fun back(): Boolean {
        invalidate()
        return ShizukuUtil.exec("input keyevent 4", 3000)
    }

    override fun launch(pkg: String): Boolean {
        invalidate()
        return ShizukuUtil.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 15000)
    }

    override fun launchComponent(pkg: String, cls: String): Boolean {
        invalidate()
        val full = if (cls.startsWith(".")) pkg + cls else cls
        return ShizukuUtil.exec("am start -n $pkg/$full", 15000)
    }

    override fun focus(): FocusInfo {
        if (!ready()) return FocusInfo(null, null)
        val raw = ShizukuUtil.execWithOutput(
            "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp'"
        )
        if (raw.isNullOrBlank()) return FocusInfo(null, null)
        for (line in raw.lineSequence()) {
            val m = FOCUS.find(line) ?: continue
            return FocusInfo(m.groupValues[1], m.groupValues[2])
        }
        return FocusInfo(null, null)
    }

    private companion object {
        val BOUNDS = Regex("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]")
        val FOCUS = Regex("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/([A-Za-z0-9_.$]+)")
    }
}
