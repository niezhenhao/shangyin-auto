package com.shangyin.auto.security

import android.content.Context

/**
 * v4.3.12 授权状态：一次输入口令，长期免输。
 *
 * 实现方式与安全约束：
 * 1. 口令首次校验通过后，把 libsyg.so 派生的授权令牌写入应用私有 SharedPreferences；
 * 2. 之后冷启动、重新拉起、进程被系统回收后再进入，只比对令牌，不再要求输入口令；
 * 3. 令牌由 so 内口令哈希派生（64 位十六进制），不含口令明文；本地被改写成其它值
 *    一律比对失败，等价于未授权，无法通过改文件 / 读 SP 伪造出可用的令牌；
 * 4. 调试器或注入框架存在时，无论是否已保存令牌，一律视为未授权并要求重新校验；
 * 5. revoke() 只清进程内状态（用于按返回键退到桌面），不清除已保存的授权。
 */
object GuardSession {

    private const val PREF = "sy_guard"
    private const val KEY_TOKEN = "grant_token"

    @Volatile
    private var unlocked = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 口令校验通过：标记进程内已解锁，并持久化授权令牌 */
    fun markUnlocked(context: Context) {
        unlocked = true
        val token = SyGuard.token() ?: return
        runCatching {
            prefs(context).edit().putString(KEY_TOKEN, token).apply()
        }
    }

    /** 是否已授权：优先看进程内状态，其次比对本机保存的授权令牌 */
    fun isUnlocked(context: Context): Boolean {
        // 运行环境异常时不认可任何既有授权
        if (SyGuard.envMask() != 0) {
            unlocked = false
            return false
        }
        if (unlocked) return true
        if (!SyGuard.available()) return false
        val expect = SyGuard.token() ?: return false
        val saved = runCatching { prefs(context).getString(KEY_TOKEN, null) }.getOrNull() ?: return false
        if (saved.length == expect.length && constantTimeEquals(saved, expect)) {
            unlocked = true
            return true
        }
        return false
    }

    /** 只清进程内解锁态，保留已保存的授权 */
    fun revoke() {
        unlocked = false
    }

    /** 彻底清除已保存的授权，下次启动需要重新输入口令 */
    fun clearGrant(context: Context) {
        unlocked = false
        runCatching {
            prefs(context).edit().remove(KEY_TOKEN).apply()
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var acc = 0
        for (i in a.indices) {
            acc = acc or (a[i].code xor b[i].code)
        }
        return acc == 0
    }
}
