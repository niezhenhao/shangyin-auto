package com.shangyin.auto.core

import android.app.Activity
import androidx.appcompat.app.AlertDialog

/**
 * v4.2.0 「小建议」弹窗。
 *
 * 每次点击启动（四个平台、模拟、悬浮条全部入口）都要先弹一次运行建议，
 * 确认后才继续走录屏授权与启动流程。不再提供「不再提示」，每次启动都提醒一遍。
 * v4.2.3：一键顺序启动已移除，本弹窗仅服务于四平台单独启动。
 */
object RunTips {

    private const val TEXT = "开始前请留意这几点，跑起来更稳：\n\n" +
        "1. 关闭手机音量或直接静音，避免广告声音干扰；\n" +
        "2. 保持充电、网络稳定，中途掉电断网会中断任务；\n" +
        "3. 运行中不要切换应用、不要锁屏，以免点击通道被打断；\n" +
        "4. 脚本运行期间屏幕会自动保持常亮，结束后自动恢复。"

    /**
     * 展示小建议弹窗；用户点「知道了」后调用 onProceed 继续原启动流程。
     * 弹窗不可取消，避免用户误触外部区域后流程悬空。
     */
    fun show(activity: Activity, onProceed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) {
            onProceed()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(com.shangyin.auto.R.string.tips_title))
            .setMessage(TEXT)
            .setPositiveButton(activity.getString(com.shangyin.auto.R.string.tips_ok)) { _, _ -> onProceed() }
            .setCancelable(false)
            .show()
    }
}
