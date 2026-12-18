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
                val buf = ByteArrayOutputStream()
                input.copyTo(buf, 8192)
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
