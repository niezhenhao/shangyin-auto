package com.shangyin.auto.security

/**
 * v4.3.11 进程内解锁状态。
 *
 * 状态只存在于内存，不落盘、不写 SharedPreferences：
 * 1. 进程被杀（冷启动 / 系统回收 / 强退）后必须重新输入访问口令；
 * 2. 无法通过清数据、改本地文件、读 SP 的方式跳过锁屏；
 * 3. 反编译修改本标志需要改动编译后的字节码并重新签名，签名白名单校验会拦住。
 */
object GuardSession {

    @Volatile
    private var unlocked = false

    fun markUnlocked() {
        unlocked = true
    }

    fun isUnlocked(): Boolean = unlocked

    fun revoke() {
        unlocked = false
    }
}
