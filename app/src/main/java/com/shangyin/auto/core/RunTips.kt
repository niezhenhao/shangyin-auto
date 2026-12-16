package com.shangyin.auto.core

import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog

/**
 * v4.1.9 「小建议」一次性弹窗。
 *
 * 点击任一平台启动（含一键启动）后先弹一次运行建议，确认后再继续走录屏授权与启动流程。
 * 勾选「不再提示」或点「不再提示」后写入本地持久化标记，之后不再打扰。
 */
object RunTips {

    private const val PREF = "run_tips"
    private const val KEY_MUTED = "dont_show_v1"

    private const val TEXT = "开始前请留意这几点，跑起来更稳：\n\n" +
        "1. 关闭手机音量或直接静音，避免广告声音干扰；\n" +
        "2. 保持充电、网络稳定，中途掉电断网会中断任务；\n" +
        "3. 运行中不要切换应用、不要锁屏，以免点击通道被打断；\n" +
        "4. 脚本运行期间屏幕会自动保持常亮，结束后自动恢复。"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 是否还需要弹出（false 表示用户已选择不再提示） */
    fun shouldShow(ctx: Context): Boolean = !prefs(ctx).getBoolean(KEY_MUTED, false)

    fun muteForever(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_MUTED, true).apply()
    }

    /**
     * 展示小建议弹窗；用户确认后调用 onProceed 继续原启动流程。
     * 弹窗不可取消，避免用户误触外部区域后流程悬空。
     */
    fun show(activity: Activity, onProceed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) {
            onProceed()
            return
        }
        val density = activity.resources.displayMetrics.density
        val cb = CheckBox(activity).apply {
            text = activity.getString(com.shangyin.auto.R.string.tips_dont_show)
            isChecked = true
            val pad = (20 * density).toInt()
            setPadding(pad, (6 * density).toInt(), pad, 0)
        }
        val wrap = FrameLayout(activity).apply {
            addView(
                cb,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(com.shangyin.auto.R.string.tips_title))
            .setMessage(TEXT)
            .setView(wrap)
            .setPositiveButton(activity.getString(com.shangyin.auto.R.string.tips_ok)) { _, _ ->
                if (cb.isChecked) muteForever(activity)
                onProceed()
            }
            .setNegativeButton(activity.getString(com.shangyin.auto.R.string.tips_never)) { _, _ ->
                muteForever(activity)
                onProceed()
            }
            .setCancelable(false)
            .show()
    }
}
