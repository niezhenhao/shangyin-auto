package com.shangyin.auto.core

import android.content.Context
import com.shangyin.auto.util.ShizukuUtil

/**
 * v4.2.0：目标应用识别（放开式）。
 *
 * 旧实现用 [android.content.pm.PackageManager.getLaunchIntentForPackage] 单点探测，
 * 在 Android 11+ 的包可见性（package visibility）限制下，只要 AndroidManifest 的
 * <queries> 没声明该包名就会直接返回 null，表现为「应用明明装好了，脚本却说没安装」。
 *
 * 现在的识别顺序：
 * 1. 主包名精确命中（[Platform.pkg]）；
 * 2. 已安装列表里按「主包名 + '.'」前缀匹配，兼容各家分发渠道改包名的变体；
 * 3. Shizuku shell `pm list packages` 兜底，绕过包可见性限制。
 *
 * 版本号只用于展示与「适配提示」，**任何情况下都不作为能否运行的判定依据**：
 * 不在已知版本清单里的版本同样正常识别、正常启动。
 */
data class InstalledApp(
    val platform: Platform,
    val pkg: String,
    val versionName: String?,
    val variant: Boolean
) {
    val versionText: String get() = versionName?.takeIf { it.isNotBlank() } ?: "未知版本"
}

object AppFinder {

    /** 汽水音乐已知版本清单：来自官网与各应用市场公开历史版本记录，仅用于展示与适配提示 */
    val QISHUI_KNOWN_VERSIONS: List<String> = listOf(
        "1.0.2", "1.0.3", "1.1.0", "1.2.0", "1.3.0", "1.4.0",
        "1.5.0", "1.5.1", "1.6.0", "1.6.1", "1.7.0", "1.7.1", "1.7.2",
        "1.8.0", "1.8.1", "1.8.2", "1.9.0", "1.9.1",
        "2.0.0", "2.1.0", "2.2.0", "2.3.0", "2.3.1", "2.4.0",
        "2.5.0", "2.6.0", "2.7.0", "2.8.0", "2.9.0",
        "3.0.0", "3.0.1", "3.1.0", "3.2.0", "3.3.0", "3.4.0",
        "3.5.0", "3.6.0", "3.7.0"
    )

    /** 汽水音乐公开记录覆盖到的主版本区间（4.x 之后补丁号零散，按主版本宽松判断，仅作提示） */
    private const val QISHUI_MAJOR_MIN = 1
    private const val QISHUI_MAJOR_MAX = 22

    private val VERSION_NAME_REGEX = Regex("versionName=([^\\s]+)")

    /** 是否属于该平台：主包名本身，或以「主包名.」为前缀的变体包 */
    fun matchPkg(platform: Platform, pkg: String): Boolean {
        val primary = platform.pkg
        return pkg.equals(primary, ignoreCase = true) ||
            pkg.startsWith("$primary.", ignoreCase = true)
    }

    /**
     * 解析目标平台实际安装的包名与版本；找不到返回 null。
     * 返回的 [InstalledApp.pkg] 是**实际安装的包名**，拉起时必须用它，不能写死主包名。
     */
    fun resolve(context: Context, platform: Platform): InstalledApp? {
        exact(context, platform)?.let { return it }
        visibleVariants(context, platform).firstOrNull()?.let { return it }
        shellVariants(platform).firstOrNull()?.let { return it }
        return null
    }

    /** 版本适配提示：只有汽水音乐有已知版本清单，其余平台返回空串 */
    fun knownVersionNote(platform: Platform, versionName: String?): String {
        if (platform != Platform.QISHUI) return ""
        val ver = versionName?.trim().orEmpty()
        if (ver.isEmpty()) return "（版本号读取失败，不影响运行）"
        if (QISHUI_KNOWN_VERSIONS.contains(ver)) return "（已知版本）"
        val major = ver.substringBefore('.').toIntOrNull()
        return if (major != null && major in QISHUI_MAJOR_MIN..QISHUI_MAJOR_MAX) {
            "（同主版本区间，适配正常）"
        } else {
            "（未收录版本，仍可正常运行）"
        }
    }

    private fun exact(context: Context, platform: Platform): InstalledApp? = runCatching {
        val info = context.packageManager.getPackageInfo(platform.pkg, 0)
        InstalledApp(platform, platform.pkg, info.versionName, variant = false)
    }.getOrNull()

    private fun visibleVariants(context: Context, platform: Platform): List<InstalledApp> = runCatching {
        context.packageManager.getInstalledPackages(0)
            .asSequence()
            .map { it.packageName }
            .filter { it != platform.pkg && matchPkg(platform, it) }
            .distinct()
            .sortedBy { it.length }
            .mapNotNull { pkg ->
                val ver = runCatching {
                    context.packageManager.getPackageInfo(pkg, 0).versionName
                }.getOrNull()
                InstalledApp(platform, pkg, ver, variant = true)
            }
            .toList()
    }.getOrDefault(emptyList())

    private fun shellVariants(platform: Platform): List<InstalledApp> = runCatching {
        if (!ShizukuUtil.hasPermission()) return emptyList()
        val out = ShizukuUtil.execWithOutput("pm list packages") ?: return emptyList()
        out.lineSequence()
            .map { it.trim().removePrefix("package:").trim() }
            .filter { it.isNotEmpty() && it != platform.pkg && matchPkg(platform, it) }
            .distinct()
            .sortedBy { it.length }
            .map { pkg ->
                val ver = ShizukuUtil.execWithOutput("dumpsys package $pkg | grep versionName")
                    ?.let { VERSION_NAME_REGEX.find(it)?.groupValues?.getOrNull(1) }
                InstalledApp(platform, pkg, ver, variant = true)
            }
            .toList()
    }.getOrDefault(emptyList())
}
