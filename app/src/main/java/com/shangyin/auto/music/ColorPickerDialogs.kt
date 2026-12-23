package com.shangyin.auto.music

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.shangyin.auto.R

/**
 * v4.3.14：取色弹窗与双色渐变弹窗的公共实现。
 *
 * 同一个实现被两处复用：
 *  1) 设置页「主题自定义」的 颜色渐变 / 调色板；
 *  2) 新增「歌词界面自定义」页的 歌词颜色 / 颜色渐变（竖屏、横屏各一套）。
 * 只负责弹窗 UI，取值结果通过回调交给调用方落库，因此两处的持久化互不干扰。
 */
class ColorPickerDialogs(
    private val activity: AppCompatActivity,
    private val dp: (Int) -> Int,
    private val color: (Int) -> Int,
    private val L: (String, String) -> String,
    private val onToast: (String) -> Unit
) {

    /**
     * 调色板弹窗：左右滑动浏览 + 底部 #RRGGBB 自定义输入。
     * [current] 为当前值，用于高亮选中色块。
     */
    fun pickColor(current: Int, onPicked: (Int) -> Unit) {
        var dialogRef: AlertDialog? = null

        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val cols = 6
        var row: LinearLayout? = null
        SettingsPage.PALETTE.forEachIndexed { index, value ->
            if (index % cols == 0) {
                row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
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

        val hScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = true
            addView(grid)
        }

        val hexInput = android.widget.EditText(activity).apply {
            hint = "#RRGGBB"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setTextColor(color(R.color.ui_text_primary))
            setHintTextColor(color(R.color.ui_text_caption))
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(color(R.color.ui_bg), 10, color(R.color.ui_stroke))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val customBtn = TextView(activity).apply {
            text = L("自定义", "Custom")
            textSize = 14f
            setTextColor(color(R.color.ui_green))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            setOnClickListener {
                val hex = hexInput.text.toString().trim().removePrefix("#")
                if (hex.length == 6) {
                    runCatching { Color.parseColor("#$hex") }
                        .onSuccess {
                            onPicked(it)
                            runCatching { dialogRef?.dismiss() }
                        }
                        .onFailure { onToast(L("颜色格式错误", "Bad color")) }
                } else {
                    onToast(L("请输入6位HEX", "Enter 6-digit HEX"))
                }
            }
        }
        val customRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(4))
            addView(hexInput)
            addView(customBtn)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(color(R.color.ui_surface), 16, color(R.color.ui_stroke))
            addView(hScroll)
            addView(customRow)
        }

        runCatching {
            val dialog = AlertDialog.Builder(activity).setView(root).create()
            dialogRef = dialog
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val w = (activity.resources.displayMetrics.widthPixels * 0.85f).toInt()
            dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.onFailure { onToast(it.message ?: "palette failed") }
    }

    /**
     * 双色渐变弹窗：预览 + 起始色 / 结束色色块 + 恢复默认 / 取消 / 保存。
     * 所有取值与落库都交给调用方，弹窗本身不碰 MusicStore。
     */
    fun showGradient(
        title: String,
        start: Int,
        end: Int,
        desc: String,
        onSave: (Int, Int) -> Unit,
        onReset: () -> Unit
    ) {
        var currentStart = if (start != 0) start else SettingsPage.PALETTE[2]
        var currentEnd = if (end != 0) end else SettingsPage.PALETTE[0]

        val preview = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(90)
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(currentStart, currentEnd)
            ).apply { cornerRadius = dp(14).toFloat() }
        }

        val startSwatch = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            background = roundedBg(currentStart, 12, color(R.color.ui_stroke))
            isClickable = true
        }
        val endSwatch = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(10) }
            background = roundedBg(currentEnd, 12, color(R.color.ui_stroke))
            isClickable = true
        }

        val startLabel = TextView(activity).apply {
            text = L("起始色", "Start")
            textSize = 13f
            setTextColor(color(R.color.ui_text_primary))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        }
        val endLabel = TextView(activity).apply {
            text = L("结束色", "End")
            textSize = 13f
            setTextColor(color(R.color.ui_text_primary))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16); marginEnd = dp(10) }
        }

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

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(10))
            background = roundedBg(color(R.color.ui_surface), 18, color(R.color.ui_stroke))
        }
        root.addView(TextView(activity).apply {
            text = title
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
        root.addView(TextView(activity).apply {
            text = desc
            textSize = 12.5f
            setTextColor(color(R.color.ui_text_caption))
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })

        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            addView(link(L("恢复默认", "Reset")) {
                onReset()
                runCatching { dialogRef?.dismiss() }
            })
            addView(link(L("取消", "Cancel")) { runCatching { dialogRef?.dismiss() } }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(18) })
            addView(link(L("保存", "Save"), strong = true) {
                onSave(currentStart, currentEnd)
                runCatching { dialogRef?.dismiss() }
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(18) })
        })

        runCatching {
            val dialog = AlertDialog.Builder(activity).setView(root).create()
            dialogRef = dialog
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val w = (activity.resources.displayMetrics.widthPixels * 0.88f).toInt()
            dialog.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        }.onFailure { onToast(it.message ?: "dialog failed") }
    }

    private fun link(text: String, strong: Boolean = false, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 14f
            includeFontPadding = false
            setTextColor(
                if (strong) color(R.color.ui_green) else color(R.color.ui_text_caption)
            )
            setPadding(dp(6), dp(8), dp(6), dp(8))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }

    private fun roundedBg(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            stroke?.let { setStroke(dp(1), it) }
        }
}
