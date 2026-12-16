package com.shangyin.auto

import android.app.Application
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
        initBugly()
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
