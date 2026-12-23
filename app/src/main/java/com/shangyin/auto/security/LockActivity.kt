package com.shangyin.auto.security

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.shangyin.auto.MainActivity
import com.shangyin.auto.R

/**
 * v4.3.11 启动口令锁（加固壳的可见层）。
 *
 * 职责与约束：
 * 1. 本 Activity 是唯一 LAUNCHER 入口，MainActivity 不再是启动入口；
 * 2. 口令为中文短语（v4.3.16 起由 8 位数字改为中文短句，单行文本框输入），
 *    比对在 libsyg.so 内进行，明文与哈希均不在 APK 中；
 * 3. 设置 FLAG_SECURE，禁止截屏 / 录屏抓取口令界面；
 * 4. 连续输错按指数退避延时（0/2/5/10/30/60 秒），压制脚本化暴力尝试；
 * 5. 解锁成功后把派生授权令牌写入私有存储，之后冷启动直接进入主界面、不再要求输入，
 *    仅当从未授权、清除数据或运行环境异常时才要求重新输入；
 * 6. 检测到调试器或注入框架时直接拒绝解锁。
 */
class LockActivity : AppCompatActivity() {

    private lateinit var etPassword: EditText
    private lateinit var btnUnlock: Button
    private lateinit var tvTip: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var fails = 0
    private var cooling = false
    private var finishing = false

    private val ticker = object : Runnable {
        override fun run() {
            cooling = false
            btnUnlock.isEnabled = true
            btnUnlock.text = "解锁"
            tvTip.text = if (fails > 0) "口令不正确，请重新输入" else ""
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 防截屏 / 录屏：口令界面不留任何可被采集的画面
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_lock)

        etPassword = findViewById(R.id.etPassword)
        btnUnlock = findViewById(R.id.btnUnlock)
        tvTip = findViewById(R.id.tvTip)

        // 校验组件缺失时不给任何进入机会
        if (!SyGuard.available()) {
            btnUnlock.isEnabled = false
            tvTip.text = "校验组件加载失败，无法启动"
            return
        }

        // 已授权（本机曾成功校验过口令）时直接放行，不再要求重复输入
        if (GuardSession.isUnlocked(this)) {
            enterMain()
            return
        }

        btnUnlock.setOnClickListener { attempt() }
        etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                attempt()
                true
            } else {
                false
            }
        }
        etPassword.requestFocus()
    }

    private fun attempt() {
        if (cooling || finishing) return
        val input = etPassword.text?.toString()?.trim().orEmpty()
        if (input.isEmpty()) {
            tvTip.text = "请输入访问口令"
            return
        }

        // 环境检查：调试器 / 注入框架存在时不接受任何口令
        if (SyGuard.envMask() != 0) {
            etPassword.setText("")
            tvTip.text = "运行环境异常（调试或注入），已拒绝解锁"
            return
        }

        if (SyGuard.verify(input)) {
            finishing = true
            GuardSession.markUnlocked(this)
            etPassword.setText("")
            enterMain()
        } else {
            fails++
            etPassword.setText("")
            val delaySec = when (fails) {
                1 -> 0L
                2 -> 2L
                3 -> 5L
                4 -> 10L
                5 -> 30L
                else -> 60L
            }
            if (delaySec > 0L) {
                startCooldown(delaySec)
            } else {
                tvTip.text = "口令不正确，请重新输入"
            }
        }
    }

    private fun startCooldown(sec: Long) {
        cooling = true
        btnUnlock.isEnabled = false
        ui.removeCallbacks(ticker)
        val until = System.currentTimeMillis() + sec * 1000L
        val counter = object : Runnable {
            override fun run() {
                val left = (until - System.currentTimeMillis()) / 1000L
                if (left > 0L) {
                    btnUnlock.text = "请稍候 ${left}s"
                    tvTip.text = "口令不正确，请稍后重试"
                    ui.postDelayed(this, 250L)
                } else {
                    ui.post(ticker)
                }
            }
        }
        ui.post(counter)
    }

    private fun enterMain() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    /** 返回键不退出锁屏后进入主界面：直接退到桌面并结束进程内的解锁态 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        GuardSession.revoke()
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
