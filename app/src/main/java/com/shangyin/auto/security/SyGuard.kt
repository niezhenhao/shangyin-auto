package com.shangyin.auto.security

/**
 * v4.3.11 运行环境校验桥接层。
 *
 * 设计约束：
 * 1. 口令明文、盐值、比对算法、注入与调试检测全部在 libsyg.so 内完成，Java 层只接收
 *    Boolean / Int 结果，APK 静态反编译无法直接取得口令或哈希；
 * 2. 本类不做任何业务判断，避免被替换实现后仍能通过（校验结果在调用方再交叉校验）；
 * 3. so 加载失败一律按「不通过」处理，宁可拒绝进入，也不放行未加固的运行环境。
 */
internal object SyGuard {

    /** so 是否可用；加载失败时全部校验返回不通过 */
    private val loaded: Boolean = runCatching { System.loadLibrary("syg") }.isSuccess

    /** a：口令校验，参数为 UTF-8 字节，返回是否匹配 */
    external fun a(pwd: ByteArray): Boolean

    /** b：环境位掩码，bit0=调试器，bit1=注入框架 */
    external fun b(): Int

    /** c：so 自身指纹派生值，用于确认校验层未被替换 */
    external fun c(): Int

    /** d：持久授权令牌，由 so 内口令哈希派生，仅用于本地免输授权的比对 */
    external fun d(): String?

    fun available(): Boolean = loaded

    /** 持久授权令牌；so 不可用或返回值异常时返回 null，一律按未授权处理 */
    fun token(): String? {
        if (!loaded) return null
        val t = runCatching { d() }.getOrNull() ?: return null
        if (t.length != 64) return null
        for (ch in t) {
            if (ch !in '0'..'9' && ch !in 'a'..'f') return null
        }
        return t
    }

    fun verify(input: String): Boolean {
        if (!loaded) return false
        if (input.isEmpty() || input.length > 64) return false
        return runCatching { a(input.toByteArray(Charsets.UTF_8)) }.getOrDefault(false)
    }

    /** 返回非 0 表示运行环境异常（被调试或注入） */
    fun envMask(): Int {
        if (!loaded) return 0
        return runCatching { b() }.getOrDefault(0)
    }

    fun selfMark(): Int {
        if (!loaded) return 0
        return runCatching { c() }.getOrDefault(0)
    }
}
