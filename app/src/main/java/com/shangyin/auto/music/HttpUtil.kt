package com.shangyin.auto.music

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * v4.3.0 音乐模块：极简同步 HTTP 客户端（仅供音乐/音源使用，运行在工作线程）。
 *
 * 刻意不引入额外的网络库，避免改动既有依赖与打包结构。
 */
object HttpUtil {

    data class Response(val statusCode: Int, val body: String, val contentType: String)

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000): Response =
        request("GET", url, headers, null, timeoutMs)

    fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Int = 15000
    ): Response = request("POST", url, headers, body, timeoutMs)

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int
    ): Response {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ShangYin/4.3.0")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { input ->
                val buf = ByteArrayOutputStream()
                input.copyTo(buf)
                buf.toString("UTF-8")
            } ?: ""
            return Response(code, text, conn.contentType ?: "")
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
