package com.shangyin.auto.core

import android.content.Context
import android.os.PowerManager
import com.shangyin.auto.util.LogBus

/**
 * v4.1.9 防息屏守卫。
 *
 * 脚本启动后同时持有两把系统锁：
 * 1. SCREEN_BRIGHT_WAKE_LOCK（附 ACQUIRE_CAUSES_WAKEUP）：让屏幕保持点亮，避免自动锁屏；
 * 2. PARTIAL_WAKE_LOCK：让 CPU 在屏幕熄灭的极端情况下也不休眠，保证 OCR 主循环、无障碍与
 *    Shizuku 通道不断开，不需要重新授权。
 *
 * 约定：acquire() 只在真正开始运行后调用；停止、正常结束、运行异常三条路径都必须走 release()，
 * 由 AutoService 的流程收尾（finally）与 onDestroy 兜底调用，避免锁泄漏导致屏幕一直亮着耗电。
 */
object ScreenKeeper {

    private const val TAG = "ShangYin:screen"
    private const val TAG_CPU = "ShangYin:cpu"

    private var screenLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null

    /** 当前是否已持有防息屏锁（供界面显示状态） */
    val isHeld: Boolean
        @Synchronized get() = screenLock?.isHeld == true || cpuLock?.isHeld == true

    @Synchronized
    fun acquire(ctx: Context) {
        if (screenLock?.isHeld == true) return
        val pm = runCatching {
            ctx.applicationContext.getSystemService(PowerManager::class.java)
        }.getOrNull()
        if (pm == null) {
            LogBus.warn("防息屏未开启：取不到 PowerManager")
            return
        }
        // 屏幕常亮锁（deprecated，但主流 ROM 仍生效）；个别机型拒绝时退回 CPU 锁，至少保证通道不断
        val screenOk = runCatching {
            val s = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                TAG
            )
            s.setReferenceCounted(false)
            s.acquire()
            screenLock = s
            true
        }.getOrElse {
            LogBus.warn("屏幕常亮锁开启失败，改为仅保持 CPU 唤醒：${it.message}")
            false
        }
        val cpuOk = runCatching {
            val c = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG_CPU)
            c.setReferenceCounted(false)
            c.acquire()
            cpuLock = c
            true
        }.getOrElse {
            LogBus.warn("CPU 唤醒锁开启失败：${it.message}")
            false
        }
        if (screenOk || cpuOk) {
            LogBus.ok(
                if (screenOk) "已开启防息屏：运行期间屏幕保持常亮，停止后自动释放"
                else "已开启防息屏（仅 CPU 唤醒）：运行时不会被系统深度休眠，停止后自动释放"
            )
        } else {
            LogBus.warn("防息屏未生效：系统拒绝了常亮锁申请")
        }
    }

    @Synchronized
    fun release() {
        runCatching {
            screenLock?.let { if (it.isHeld) it.release() }
        }.onFailure { LogBus.warn("释放屏幕常亮锁失败：${it.message}") }
        runCatching {
            cpuLock?.let { if (it.isHeld) it.release() }
        }.onFailure { LogBus.warn("释放 CPU 唤醒锁失败：${it.message}") }
        val wasHeld = screenLock != null || cpuLock != null
        screenLock = null
        cpuLock = null
        if (wasHeld) LogBus.info("已释放防息屏，屏幕可正常熄灭")
    }
}
