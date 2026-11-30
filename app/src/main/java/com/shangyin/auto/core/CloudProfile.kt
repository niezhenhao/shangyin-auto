package com.shangyin.auto.core

/**
 * 网易云音乐界面版本画像（v4.1.3 新增）。
 *
 * 背景：网易云音乐存在两套免费听界面，业务路径与文案不同，但都可完成「看广告领免费听时长」：
 *
 * - V1（旧版）：首页「免费听」入口 → 免费听页带「拼图得24小时免费听」任务 + 「领30分钟」按钮
 *   → 广告列表页广告卡标注「+30分钟 / +60分钟」。
 * - V2（新版）：顶部导航出现「领福利」tab → 领福利页仍是「免费听时长剩余」，
 *   但主按钮改为「领时长」，任务文案为「再看1个视频，得7天免费听 / 最高得30天」，
 *   广告卡改为「6天 / 7天 / 8天免费听」；广告页弹层为「点击后停留8秒，领取权益」，
 *   落地页有「点击并停留8秒解锁」「进入落地页查看详情」。
 *
 * 判定依据全部来自**实际界面文案**，不读取应用版本号，避免 versionName 变化导致误判。
 * 判定失败（两版特征都未命中）时回退 V1 并由调用方记录日志。
 */
enum class CloudVersion(val label: String, val shortLabel: String) {
    V1("版本1（旧版）", "V1"),
    V2("版本2（新版）", "V2")
}

/** 一次版本判定的结果，便于日志打印命中依据 */
data class CloudDetectResult(
    val version: CloudVersion,
    val reason: String,
    val confident: Boolean,
    val v1Hits: List<String>,
    val v2Hits: List<String>
)

object CloudProfile {

    /** 旧版强特征（新版界面不会出现） */
    private val V1_STRONG = listOf("领30分钟", "领30分", "拼图得24小时", "拼图")

    /** 新版强特征（旧版界面不会出现） */
    private val V2_STRONG = listOf("领福利", "领时长", "再看1个视频", "天免费听", "最高得30天")

    /** 新版弱特征（单独出现不足以判定，用于加权重） */
    private val V2_WEAK = listOf("领取权益", "点击并停留", "解锁", "免费畅听中")

    /**
     * 按当前界面的节点文本判定版本。
     *
     * 规则：
     * 1. 仅命中旧版强特征 → V1；仅命中新版强特征 → V2（置信）；
     * 2. 两版特征同时出现（例如页面残留上一版文案）→ 按命中数量多的一方判定，标记为低置信；
     * 3. 强特征都没命中但新版弱特征 ≥2 条 → V2（低置信）；
     * 4. 其余情况 → 回退 V1（低置信），由调用方写入「判定失败回退版本1」日志。
     */
    fun detect(nodes: List<UiNode>): CloudDetectResult {
        val texts = nodes.map { it.text }.filter { it.isNotBlank() }
        val v1Hits = V1_STRONG.filter { m -> texts.any { it.contains(m) } }
        val v2Hits = V2_STRONG.filter { m -> texts.any { it.contains(m) } }
        val v2Weak = V2_WEAK.filter { m -> texts.any { it.contains(m) } }

        return when {
            v1Hits.isNotEmpty() && v2Hits.isNotEmpty() -> {
                val pickV2 = v2Hits.size >= v1Hits.size
                CloudDetectResult(
                    version = if (pickV2) CloudVersion.V2 else CloudVersion.V1,
                    reason = "两版特征共存（旧版：${v1Hits.joinToString("、")}；新版：${v2Hits.joinToString("、")}），" +
                        "按命中较多的一方判定",
                    confident = false,
                    v1Hits = v1Hits,
                    v2Hits = v2Hits
                )
            }
            v1Hits.isNotEmpty() -> CloudDetectResult(
                version = CloudVersion.V1,
                reason = "命中旧版特征「${v1Hits.joinToString("、")}」",
                confident = true,
                v1Hits = v1Hits,
                v2Hits = v2Hits
            )
            v2Hits.isNotEmpty() -> CloudDetectResult(
                version = CloudVersion.V2,
                reason = "命中新版特征「${v2Hits.joinToString("、")}」",
                confident = true,
                v1Hits = v1Hits,
                v2Hits = v2Hits
            )
            v2Weak.size >= 2 -> CloudDetectResult(
                version = CloudVersion.V2,
                reason = "无强特征，但命中新版辅助特征「${v2Weak.joinToString("、")}」",
                confident = false,
                v1Hits = v1Hits,
                v2Hits = v2Hits
            )
            else -> CloudDetectResult(
                version = CloudVersion.V1,
                reason = "未命中任何版本特征，回退版本1",
                confident = false,
                v1Hits = v1Hits,
                v2Hits = v2Hits
            )
        }
    }
}
