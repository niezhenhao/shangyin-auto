package com.shangyin.auto.core

import android.content.Context
import android.graphics.Bitmap
import com.shangyin.auto.util.LogBus
import com.shangyin.auto.util.ShizukuUtil
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * v4.1.2 测试版内置样本采集（默认关闭，界面可开关）。
 *
 * 采集内容：广告页截图、点击坐标与命中文字、前台包名/Activity、页面关键文案、阶段标签。
 * 落盘位置：App 外部私有目录 /sdcard/Android/data/<pkg>/files/samples/session_<时间戳>/
 * - events.jsonl  一行一条事件
 * - shots/        截图（jpg）
 * - manifest.md   人读汇总
 *
 * 脱敏：手机号 / 邮箱 / 身份证 / 长数字串统一打码；含「余额、支付、账号、密码、订单号」的文案直接丢弃。
 * 采集数据只留在本机，不做任何自动上传，是否上传由用户自行决定。
 */
object SampleCollector {

    private const val SP = "shangyin_prefs"
    private const val KEY_ENABLED = "sample_collect_enabled"

    private val dateFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA)

    private val phone = Regex("1[3-9]\\d{9}")
    private val email = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+")
    private val idCard = Regex("\\d{17}[\\dXx]")
    private val longDigits = Regex("\\d{11,}")
    private val denyWords = listOf("余额", "支付", "账号", "密码", "订单号", "银行卡", "身份证")

    @Volatile
    private var sessionDir: File? = null
    private var seq = 0
    private val events = ArrayList<String>()

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(SP, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun sessionPath(): String = sessionDir?.absolutePath ?: "-"

    private fun ensureSession(context: Context): File? {
        sessionDir?.let { return it }
        if (!enabled(context)) return null
        val base = context.getExternalFilesDir(null) ?: return null
        val dir = File(File(base, "samples"), "session_" + dateFmt.format(Date()))
        if (!dir.exists() && !dir.mkdirs()) return null
        File(dir, "shots").mkdirs()
        sessionDir = dir
        LogBus.info("样本采集已开启，落盘目录：${dir.absolutePath}")
        return dir
    }

    /** 记录一条事件；[shot] 非空时同时保存一张截图 */
    fun record(
        context: Context,
        stage: String,
        action: String,
        focus: FocusInfo?,
        texts: List<String>,
        tapX: Int = -1,
        tapY: Int = -1,
        note: String = "",
        frame: Bitmap? = null
    ) {
        if (!enabled(context)) return
        val dir = ensureSession(context) ?: return
        seq++
        val now = System.currentTimeMillis()
        val keyTexts = texts.map { sanitize(it) }
            .filter { it.isNotBlank() && !containsSensitive(it) }
            .distinct()
            .take(24)
        val line = buildString {
            append("{\"seq\":").append(seq)
            append(",\"ts\":\"").append(dateFmt.format(Date(now))).append('_').append(timeFmt.format(Date(now))).append('"')
            append(",\"stage\":\"").append(escape(stage)).append('"')
            append(",\"action\":\"").append(escape(action)).append('"')
            append(",\"channel\":\"").append(escape(focusChannel)).append('"')
            append(",\"pkg\":\"").append(escape(focus?.pkg ?: "")).append('"')
            append(",\"activity\":\"").append(escape(focus?.activity ?: "")).append('"')
            if (tapX >= 0) append(",\"tap\":[").append(tapX).append(',').append(tapY).append(']')
            if (note.isNotBlank()) append(",\"note\":\"").append(escape(note)).append('"')
            append(",\"texts\":[").append(keyTexts.joinToString(",") { "\"" + escape(it) + "\"" }).append(']')
            append('}')
        }
        events.add(line)
        runCatching { File(dir, "events.jsonl").appendText(line + "\n") }

        if (frame != null) {
            val name = "shots/" + String.format(Locale.CHINA, "%03d", seq) + "_" + stage + ".jpg"
            runCatching {
                FileOutputStream(File(dir, name)).use { out ->
                    frame.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
            }
        }
        if (seq % 20 == 0) writeManifest(dir)
    }

    /** 采集时用于区分通道的字段 */
    @Volatile
    var focusChannel: String = "-"

    fun finish(context: Context): File? {
        val dir = sessionDir ?: return null
        writeManifest(dir)
        LogBus.ok("样本采集结束：${events.size} 条事件 → ${dir.absolutePath}")
        return dir
    }

    private fun writeManifest(dir: File) {
        val shots = File(dir, "shots").listFiles()?.size ?: 0
        val text = buildString {
            appendLine("# 上音样本采集包（网易云广告页）")
            appendLine()
            appendLine("- 生成时间：" + dateFmt.format(Date()))
            appendLine("- 事件条数：" + events.size)
            appendLine("- 截图张数：" + shots)
            appendLine("- 数据说明：本采集包含前台包名/Activity、点击坐标、页面关键文案与阶段标签；已对手机号、邮箱、身份证、长数字串打码，含余额/支付/账号/密码类文案直接丢弃。")
            appendLine("- 隐私声明：数据仅保存在本机 App 外部私有目录，不上传任何服务器，是否上传由用户自行决定。")
            appendLine()
            appendLine("## 事件（events.jsonl）")
            appendLine()
            appendLine("```")
            events.takeLast(400).forEach { appendLine(it) }
            appendLine("```")
        }
        runCatching { File(dir, "manifest.md").writeText(text) }
    }

    /** 一键导出：打包成带 manifest 的 zip；Shizuku 可用时顺带复制到 /sdcard/Download */
    fun exportZip(context: Context): File? {
        val dir = sessionDir ?: ensureSession(context) ?: return null
        writeManifest(dir)
        val base = context.getExternalFilesDir(null) ?: return null
        val exportDir = File(base, "export").apply { mkdirs() }
        val zip = File(exportDir, "shangyin_samples_" + dateFmt.format(Date()) + ".zip")
        runCatching {
            ZipOutputStream(FileOutputStream(zip)).use { zos ->
                dir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(dir).path.replace('\\', '/')
                    zos.putNextEntry(ZipEntry(rel))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }.onFailure {
            LogBus.error("导出失败：${it.message}")
            return null
        }
        LogBus.ok("样本包已导出：${zip.absolutePath}（${zip.length() / 1024} KB）")
        if (ShizukuUtil.hasPermission()) {
            val ok = ShizukuUtil.exec("cp \"${zip.absolutePath}\" /sdcard/Download/", 15000)
            if (ok) LogBus.ok("已复制到 /sdcard/Download/，可直接用 USB 取走")
            else LogBus.warn("复制到 Download 失败，可从上述 App 私有目录取走")
        }
        return zip
    }

    private fun sanitize(raw: String): String {
        var s = raw.trim().replace("\n", " ")
        s = phone.replace(s, "1**********")
        s = email.replace(s, "***@***")
        s = idCard.replace(s, "******************")
        s = longDigits.replace(s, "***")
        return s
    }

    private fun containsSensitive(text: String): Boolean = denyWords.any { text.contains(it) }

    private fun escape(raw: String): String = raw.replace("\\", "\\\\").replace("\"", "\\\"")
}
