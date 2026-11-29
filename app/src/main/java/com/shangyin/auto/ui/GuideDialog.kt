package com.shangyin.auto.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import com.shangyin.auto.R
import com.shangyin.auto.databinding.DialogGuideBinding
import com.shangyin.auto.util.UpdateChecker

/**
 * 使用说明弹窗：首次启动自动弹出一次，之后可从主界面「使用说明」再次打开。
 * v4.0.0 起必须将正文完整滑到底部才可关闭（未到底时「我知道了」置灰不可点，
 * 点击外部空白区域与返回键均不生效）；关闭后追加一次软件更新检测（短时缓存，网络失败静默跳过）。
 */
object GuideDialog {
    private const val PREF = "shangyin_prefs"
    private const val KEY_AUTO_SHOWN = "guide_shown_v200"

    @Volatile
    private var showing = false

    @JvmStatic
    fun isShowing(): Boolean = showing

    @JvmStatic
    fun showIfFirstLaunch(activity: Activity) {
        val sp = activity.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_AUTO_SHOWN, false)) return
        sp.edit().putBoolean(KEY_AUTO_SHOWN, true).apply()
        show(activity)
    }

    @JvmStatic
    fun show(activity: Activity) {
        if (activity.isFinishing) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed) return
        val binding = DialogGuideBinding.inflate(activity.layoutInflater)
        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()

        // 滑到底部之前不允许通过外部点击 / 返回键关闭
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)

        binding.btnGuideClose.isEnabled = false
        binding.btnGuideClose.alpha = 0.45f
        binding.btnGuideClose.setOnClickListener {
            if (binding.btnGuideClose.isEnabled) dialog.dismiss()
        }
        binding.tvGuideHint.setText(R.string.guide_scroll_hint)
        binding.svGuide.setOnScrollChangeListener { v: View, _: Int, _: Int, _: Int, _: Int ->
            syncCloseState(binding, v)
        }

        dialog.setOnShowListener {
            binding.svGuide.post { syncCloseState(binding, binding.svGuide) }
            val window = dialog.window
            if (window != null) {
                window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val width = (activity.resources.displayMetrics.widthPixels * 0.92f).toInt()
                window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
                window.setDimAmount(0.45f)
            }
        }

        dialog.setOnDismissListener {
            showing = false
            try {
                UpdateChecker.checkAfterGuide(activity)
            } catch (e: Exception) {
                // 静默忽略：更新检测永远不能影响正常使用
            }
        }
        showing = true
        dialog.show()
    }

    /** 依据滚动位置更新「我知道了」可用状态：内容不足一屏或已滑到底部时激活。 */
    private fun syncCloseState(binding: DialogGuideBinding, scroll: View) {
        val atBottom = !scroll.canScrollVertically(1)
        if (atBottom) {
            binding.btnGuideClose.isEnabled = true
            binding.btnGuideClose.alpha = 1f
            binding.tvGuideHint.setText(R.string.guide_scroll_ready)
        } else {
            binding.btnGuideClose.isEnabled = false
            binding.btnGuideClose.alpha = 0.45f
            binding.tvGuideHint.setText(R.string.guide_scroll_hint)
        }
    }
}
