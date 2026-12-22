package com.shangyin.auto

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.shangyin.auto.music.MusicStore
import com.tencent.bugly.crashreport.CrashReport

/**
 * v4.2.2：应用入口，仅负责腾讯 Bugly 崩溃监控初始化。
 *
 * 设计约束：
 * 1. 初始化全部包在独立 try-catch 内，SDK 缺失 / 初始化异常一律吞掉，绝不影响 App 主流程；
 * 2. 只使用 App ID，不涉及 AppKey；
 * 3. debug 与 release 均上报：initCrashReport 的第三参数传 false，只关闭 SDK 自身的调试日志
 *    （传 true 才是调试模式），不影响崩溃采集与上报；
 * 4. 合规：显式关闭设备唯一标识采集（enableObtainId=false），并把上报机型固定为 unknown，
 *    不主动采集设备唯一标识与真实机型。
 */
class ShangYinApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // v4.3.3：MusicStore 原先没有任何调用方执行 init，导致 SharedPreferences 始终为 null，
        // 收藏 / 历史 / 主题 / 语言 / 音质 / 倍速全部退化为默认值且不落盘，此处统一初始化。
        MusicStore.init(this)
        applyNightMode()
        initBugly()
    }

    /**
     * v4.3.4：全局固定浅色（MODE_NIGHT_NO），音乐页的黑白主题由「音乐页专属主题上下文」单独控制。
     *
     * 原来这里按 MusicStore.isLightTheme 设置全局夜间模式，会让首页跟着音乐页主题一起变黑，
     * 与「首页配色完全不变」的要求冲突，故改为固定浅色，首页配色恒定不受音乐页开关影响。
     */
    private fun applyNightMode() {
        try {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        } catch (t: Throwable) {
            // 主题不可用时按系统默认走，不影响启动
        }
    }

    /** 崩溃监控初始化：任何异常都不得向上抛出 */
    @Suppress("DEPRECATION")
    private fun initBugly() {
        try {
            val strategy = CrashReport.UserStrategy(this).apply {
                setAppChannel("official")
                // 不采集真实机型，上报时统一显示 unknown
                setDeviceModel(DEVICE_MODEL_PLACEHOLDER)
            }
            CrashReport.initCrashReport(this, BUGLY_APP_ID, false, strategy)
            // 合规：不主动获取设备唯一标识（ANDROID_ID / IMEI 等），SDK 侧改用随机标识做崩溃聚合
            CrashReport.enableObtainId(this, false)
            // 覆盖上报机型，避免采集到真实设备型号
            CrashReport.setDeviceModel(this, DEVICE_MODEL_PLACEHOLDER)
        } catch (t: Throwable) {
            // 静默失败：崩溃监控不可用时 App 照常运行
        }
    }

    companion object {
        /** 腾讯 Bugly App ID（仅此一项，不含 AppKey） */
        private const val BUGLY_APP_ID = "81d18fc678"

        /** 上报时替代真实机型的占位值 */
        private const val DEVICE_MODEL_PLACEHOLDER = "unknown"
    }
}
