package com.shangyin.auto.music

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer

/**
 * v4.3.3：EQ 均衡器（基于系统 [Equalizer]，作用于当前 MediaPlayer 的 audioSession）。
 *
 * 设计：
 *  - 挂接点由 [MusicPlayer.onAudioSession] 在播放器准备完成时回调，切歌自动重挂，不需要用户手动重开；
 *  - 频段数量与增益范围取自设备真实能力（各机型 5 段 / 10 段不同），不硬编码频段；
 *  - 预设按比例映射到设备允许的增益区间，避免超范围被系统拒绝；
 *  - 配置持久化在独立 SharedPreferences，重启后自动恢复。
 */
object MusicEq {

    private const val SP_NAME = "shangyin_music_eq"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PRESET = "preset"
    private const val KEY_BANDS = "bands"
    private const val KEY_BASS = "bass"
    /** 手动（自定义）模式标记：true 表示频段滑杆被手动调整过，恢复时按 KEY_BANDS 回填 */
    private const val KEY_MANUAL = "manual"

    /** 预设：名称 + 归一化增益（-1..1），按设备频段数自动插值取用 */
    data class Preset(val name: String, val gains: FloatArray)

    val PRESETS: List<Preset> = listOf(
        Preset("关闭", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
        Preset("流行", floatArrayOf(-0.1f, 0.25f, 0.4f, 0.35f, 0.1f, 0f, 0.1f, 0.25f, 0.3f, 0.2f)),
        Preset("摇滚", floatArrayOf(0.5f, 0.35f, 0.15f, -0.05f, -0.15f, 0f, 0.2f, 0.35f, 0.45f, 0.5f)),
        Preset("古典", floatArrayOf(0.35f, 0.25f, 0.1f, 0.05f, 0f, 0f, -0.05f, -0.1f, -0.15f, -0.2f)),
        Preset("重低音", floatArrayOf(0.9f, 0.75f, 0.5f, 0.25f, 0.1f, 0f, 0f, 0f, 0f, 0f)),
        Preset("人声", floatArrayOf(-0.3f, -0.2f, 0f, 0.25f, 0.5f, 0.55f, 0.4f, 0.1f, -0.1f, -0.2f)),
        Preset("电子", floatArrayOf(0.6f, 0.4f, 0.1f, 0f, -0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f))
    )

    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var session: Int = -1
    private var prefs: android.content.SharedPreferences? = null

    /** 手动调过的频段增益（millibel，按频段序号），未手动调整时为空 */
    private var customBands: IntArray = IntArray(0)

    /** 是否已成功挂接到活跃音频会话（退出播放后 Equalizer 无法创建，此时为 false） */
    val attached: Boolean get() = eq != null

    var enabled: Boolean = false
        private set

    /** 自定义（手动）模式：为 true 时频段值取自 [customBands]，预设名显示为「自定义」 */
    var manual: Boolean = false
        private set

    var presetIndex: Int = 0
        private set

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            enabled = prefs?.getBoolean(KEY_ENABLED, false) ?: false
            presetIndex = prefs?.getInt(KEY_PRESET, 0) ?: 0
            manual = prefs?.getBoolean(KEY_MANUAL, false) ?: false
            customBands = parseBands(prefs?.getString(KEY_BANDS, null))
        }
    }

    /** 把持久化的 "l0,l1,..." 还原成频段增益数组 */
    private fun parseBands(raw: String?): IntArray {
        if (raw.isNullOrBlank()) return IntArray(0)
        return raw.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .toIntArray()
    }

    /** 当前设备允许的增益区间（millibel，[0] 最小、[1] 最大），未挂接时回退 ±1500 */
    fun bandRange(): IntArray {
        val e = eq ?: return intArrayOf(-1500, 1500)
        return runCatching {
            val r = e.bandLevelRange
            intArrayOf(r[0].toInt().coerceAtMost(0), r[1].toInt().coerceAtLeast(0))
        }.getOrDefault(intArrayOf(-1500, 1500))
    }

    /** 当前设备的频段数量（未挂接时回退手动曲线长度或 10，仅用于 UI 占位） */
    fun bandCount(): Int = runCatching { eq?.numberOfBands?.toInt() }.getOrNull()
        ?: customBands.size.takeIf { it > 0 }
        ?: 10

    /** 频段中心频率（Hz），用于 UI 展示 */
    fun bandFreq(index: Int): Int {
        val e = eq ?: return 0
        return runCatching { (e.getCenterFreq(index.toShort()) / 1000).toInt() }.getOrDefault(0)
    }

    fun bandLevel(index: Int): Int {
        val fallback = if (manual) customBands.getOrElse(index) { presetGain(index) } else presetGain(index)
        val e = eq ?: return fallback
        return runCatching { e.getBandLevel(index.toShort()).toInt() }.getOrDefault(fallback)
    }

    /** 归一化增益（-1..1）映射到设备 millibel 区间 */
    private fun presetGain(index: Int): Int {
        val e = eq
        val range = runCatching { e?.bandLevelRange }.getOrNull() ?: shortArrayOf(-1500, 1500)
        val gains = PRESETS[presetIndex.coerceIn(0, PRESETS.size - 1)].gains
        val ratio = if (gains.isEmpty()) 0f else gains[index % gains.size]
        return if (ratio >= 0) (range[1] * ratio).toInt() else (range[0] * -ratio).toInt()
    }

    /** 播放器准备完成后挂接；重复 session 直接复用 */
    fun attach(sessionId: Int) {
        if (sessionId <= 0 || sessionId == session) return
        release()
        session = sessionId
        runCatching {
            eq = Equalizer(0, sessionId).apply { this.enabled = MusicEq.enabled }
            bass = BassBoost(0, sessionId).apply { this.enabled = MusicEq.enabled && presetIndex == 4 }
            applyPresetInternal()
        }.onFailure {
            eq = null
            bass = null
        }
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
        runCatching { eq?.enabled = value }
        runCatching { bass?.enabled = value && presetIndex == 4 }
    }

    fun applyPreset(index: Int) {
        presetIndex = index.coerceIn(0, PRESETS.size - 1)
        manual = false
        prefs?.edit()?.putInt(KEY_PRESET, presetIndex)?.apply()
        prefs?.edit()?.putBoolean(KEY_MANUAL, false)?.apply()
        applyPresetInternal()
        runCatching { bass?.enabled = enabled && presetIndex == 4 }
    }

    private fun applyPresetInternal() {
        val e = eq ?: return
        val count = runCatching { e.numberOfBands.toInt() }.getOrDefault(0)
        val range = bandRange()
        for (i in 0 until count) {
            val target = if (manual) customBands.getOrElse(i) { presetGain(i) } else presetGain(i)
            runCatching { e.setBandLevel(i.toShort(), target.coerceIn(range[0], range[1]).toShort()) }
        }
    }

    /** 手动调整单个频段：立即生效并切到「自定义」状态（预设高亮随之取消） */
    fun setBandLevel(index: Int, millibel: Int) {
        if (index < 0) return
        val range = bandRange()
        val level = millibel.coerceIn(range[0], range[1])
        rememberBand(index, level)
        manual = true
        prefs?.edit()?.putBoolean(KEY_MANUAL, true)?.apply()
        persistBands()
        val e = eq ?: return
        runCatching { e.setBandLevel(index.toShort(), level.toShort()) }
    }

    /** 记录某频段的手动增益（未挂接时也记录，下次挂接后自动回填） */
    private fun rememberBand(index: Int, level: Int) {
        if (index < 0) return
        if (customBands.size <= index) {
            val old = customBands
            customBands = IntArray(index + 1) { if (it < old.size) old[it] else 0 }
        }
        customBands[index] = level
    }

    private fun persistBands() {
        if (customBands.isEmpty()) return
        prefs?.edit()?.putString(KEY_BANDS, customBands.joinToString(","))?.apply()
    }

    fun presetName(): String =
        if (manual) (if (I18n.isEnglish()) "Custom" else "自定义")
        else PRESETS[presetIndex.coerceIn(0, PRESETS.size - 1)].name

    fun release() {
        runCatching { eq?.release() }
        runCatching { bass?.release() }
        eq = null
        bass = null
        session = -1
    }
}
