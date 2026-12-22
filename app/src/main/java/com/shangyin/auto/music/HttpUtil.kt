package com.shangyin.auto.music

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * v4.3.1 音乐模块：极简同步 HTTP 客户端（仅供音乐/音源使用，运行在工作线程）。
 *
 * 刻意不引入额外的网络库，避免改动既有依赖与打包结构。
 * 相比 v4.3.0 增加：自定义 UA、表单 POST、音频地址可用性探测（[probe]）。
 */
object HttpUtil {

    const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    data class Response(
        val statusCode: Int,
        val body: String,
        val contentType: String,
        val finalUrl: String
    ) {
        val ok: Boolean get() = statusCode in 200..299
    }

    /** 音频地址探测结果：只有 [ok] 为 true 才算真正可播放 */
    data class Probe(
        val ok: Boolean,
        val statusCode: Int,
        val contentType: String,
        val finalUrl: String,
        val bytes: Int,
        val reason: String
    )

    fun enc(text: String): String = runCatching { URLEncoder.encode(text, "UTF-8") }.getOrDefault(text)

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15000,
        ua: String = UA_MOBILE
    ): Response = request("GET", url, headers, null, null, timeoutMs, ua)

    fun postForm(
        url: String,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15000,
        ua: String = UA_MOBILE
    ): Response {
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return request("POST", url, headers, body, "application/x-www-form-urlencoded; charset=utf-8", timeoutMs, ua)
    }

    fun postJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
        json: String,
        timeoutMs: Int = 15000,
        ua: String = UA_MOBILE
    ): Response = request("POST", url, headers, json, "application/json; charset=utf-8", timeoutMs, ua)

    /**
     * 探测一个媒体地址是否真的能播放：跟随重定向后看状态码、Content-Type 与首字节。
     * 只读取不超过 2KB 数据，避免把整首歌拉下来。
     */
    fun probe(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        ua: String = UA_MOBILE
    ): Probe {
        if (url.isBlank()) return Probe(false, 0, "", "", 0, "地址为空")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "*/*")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            val ct = (conn.contentType ?: "").lowercase()
            val finalUrl = conn.url?.toString() ?: url
            var bytes = 0
            if (code in 200..299) {
                val stream = conn.inputStream
                val buf = ByteArray(2048)
                bytes = stream.read(buf).coerceAtLeast(0)
                runCatching { stream.close() }
            }
            val isAudio = ct.contains("audio") || ct.contains("video") ||
                ct.contains("octet-stream") || ct.contains("mpegurl")
            val ok = code in 200..299 && isAudio && bytes > 0
            val reason = when {
                code !in 200..299 -> "HTTP $code"
                !isAudio -> "返回的不是音频（${ct.ifBlank { "未知类型" }}）"
                bytes <= 0 -> "音频响应为空"
                else -> "可播放"
            }
            Probe(ok, code, ct, finalUrl, bytes, reason)
        } catch (t: Throwable) {
            Probe(false, 0, "", url, 0, t.message ?: "访问失败")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * v4.3.2：媒体地址宽松校验（对齐 AlgerMusicPlayer 的 verifyMediaUrl 语义）。
     *
     * 与 [probe] 的区别（[probe] 过严导致大量音源被误判失效）：
     *  - 必须带 `Range: bytes=0-2047`：网易等接口不带 Range 会 302 到下载页 HTML，误判为「不是音频」；
     *  - Content-Type 不再强制为音频：`text/plain` 的 m3u8、无类型但有字节的 CDN 响应都算可用；
     *  - 只把 HTML / 播放器页面判为失败；
     *  - 返回 JSON（接口风格 `{"url": "..."}`）时自动提取内层地址再校验一次（最多 2 层）。
     */
    data class MediaCheck(
        val ok: Boolean,
        val statusCode: Int,
        val contentType: String,
        val finalUrl: String,
        val bytes: Int,
        val reason: String
    )

    private val MEDIA_CT_KEYS = listOf(
        "audio", "video", "octet-stream", "mpegurl", "mpeg", "mp3", "mp4",
        "aac", "flac", "ogg", "wav", "x-flv", "dash+xml"
    )

    fun verifyMedia(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        depth: Int = 0
    ): MediaCheck {
        val target = url.trim()
        if (target.isBlank()) return MediaCheck(false, 0, "", "", 0, "地址为空")
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            val local = target.startsWith("content://") || target.startsWith("file://")
            return MediaCheck(local, 0, "", target, 0, if (local) "本地文件" else "协议不支持")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA_MOBILE)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Range", "bytes=0-2047")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            val ct = (conn.contentType ?: "").lowercase()
            val finalUrl = conn.url?.toString() ?: target
            val buf = ByteArray(2048)
            var bytes = 0
            if (code in 200..299) {
                runCatching {
                    val stream = conn.inputStream
                    bytes = stream.read(buf).coerceAtLeast(0)
                    runCatching { stream.close() }
                }
            }
            val head = if (bytes > 0) String(buf, 0, minOf(bytes, 512), Charsets.UTF_8).trim() else ""
            val looksHtml = head.startsWith("<") || ct.contains("text/html") || ct.contains("xml")
            val looksJson = head.startsWith("{") || head.startsWith("[")
            if (code in 200..299 && bytes > 0 && looksJson && depth < 2) {
                val inner = firstHttpUrl(head)
                if (inner != null && inner != target) {
                    val retry = verifyMedia(inner, headers, timeoutMs, depth + 1)
                    if (retry.ok) return retry
                }
                return MediaCheck(false, code, ct, finalUrl, bytes, "接口返回 JSON，未取到可播放地址")
            }
            val isMediaCt = MEDIA_CT_KEYS.any { ct.contains(it) }
            val isM3u = head.startsWith("#EXTM3U")
            val audioMagic = looksLikeAudioBytes(buf, bytes)
            val ok = code in 200..299 && bytes > 0 && !looksHtml && (isMediaCt || isM3u || audioMagic || ct.isBlank() || !looksJson)
            val reason = when {
                code !in 200..299 -> "HTTP $code"
                bytes <= 0 -> "响应为空"
                looksHtml -> "返回的是网页而不是音频"
                else -> "可播放"
            }
            MediaCheck(ok, code, ct, finalUrl, bytes, reason)
        } catch (t: Throwable) {
            MediaCheck(false, 0, "", target, 0, t.message ?: "访问失败")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun firstHttpUrl(text: String): String? {
        val m = Regex("https?://[^\"'\\\\\\s<>]+").find(text) ?: return null
        return m.value.replace("\\/", "/")
    }

    private fun looksLikeAudioBytes(buf: ByteArray, bytes: Int): Boolean {
        if (bytes < 4) return false
        val b0 = buf[0].toInt() and 0xFF
        val b1 = buf[1].toInt() and 0xFF
        if (b0 == 0x49 && b1 == 0x44) return true            // ID3
        if (b0 == 0xFF && (b1 == 0xFB || b1 == 0xF3 || b1 == 0xF2)) return true
        if (b0 == 0x66 && b1 == 0x4C) return true            // fLaC
        if (b0 == 0x4F && b1 == 0x67) return true            // OggS
        if (b0 == 0x52 && b1 == 0x49) return true            // RIFF
        if (b0 == 0x00 && b1 == 0x00) return true            // ADTS 前置零
        return false
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        contentType: String?,
        timeoutMs: Int,
        ua: String
    ): Response {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "*/*")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", contentType ?: "text/plain; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { input ->
                // v4.3.4：按 Content-Encoding 解压（gzip/deflate），避免 JSON 接口被压缩后解码成乱码
                val encoding = runCatching { conn.contentEncoding ?: "" }.getOrDefault("").lowercase()
                val src: java.io.InputStream = when {
                    encoding.contains("gzip") -> runCatching { java.util.zip.GZIPInputStream(input) }
                        .getOrDefault(input)
                    encoding.contains("deflate") -> runCatching { java.util.zip.InflaterInputStream(input) }
                        .getOrDefault(input)
                    else -> input
                }
                val buf = ByteArrayOutputStream()
                runCatching { src.copyTo(buf, 8192) }
                if (src !== input) runCatching { src.close() }
                buf.toString("UTF-8")
            } ?: ""
            Response(code, text, conn.contentType ?: "", conn.url?.toString() ?: url)
        } catch (t: Throwable) {
            Response(0, "", "", url)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
