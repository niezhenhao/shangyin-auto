package com.shangyin.auto.music

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.shangyin.auto.util.LogBus
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * v4.3.1：洛雪音乐自定义音源（.js）执行引擎。
 *
 * v4.3.0 用的是 Rhino + 伪 Promise（把 async/await 拆成同步），遇到 axios 风格 await 链会卡死。
 * 本版改为 **WebView + 原生 Promise**：
 *  - 在 WebView 里注入与洛雪一致的 `lx` 兼容层（version/env/EVENT_NAMES/on/send/request/utils/currentScriptInfo）；
 *  - 脚本里的 `await lx.request(...)` 走真正的 Promise/Promise.all，微任务调度由浏览器内核接管；
 *  - 网络请求通过 `@JavascriptInterface` 回抛给 Kotlin，用 [HttpUtil] 在主线程外发出，结果再回灌 JS；
 *  - 支持 `lx.request(url, opts, callback)` 回调式与 `await` 两种写法，支持 lx.utils.crypto.md5。
 *
 * 调用方约定：所有公开方法都可以在**工作线程**调用（内部自动切主线程操作 WebView 并阻塞等待）。
 */
class LxSourceEngine(
    private val context: Context,
    private val rawCode: String,
    val fileName: String
) {

    private val main = Handler(Looper.getMainLooper())
    private val httpPool = Executors.newFixedThreadPool(4)
    private val callSeq = AtomicInteger(0)
    private val pendingCalls = ConcurrentHashMap<String, CallHolder>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var started = false

    @Volatile
    private var initError: String? = null

    @Volatile
    private var lastErrorInternal: String? = null

    @Volatile
    private var initedPayload: String? = null

    private var startedLatch = CountDownLatch(1)

    /** 脚本声明的名称 / 版本 / 作者（优先取 inited 上报值，缺失时回退到脚本头部注释） */
    @Volatile
    var metaName: String = parseMeta("name") ?: fileName.removeSuffix(".js")
        private set

    @Volatile
    var metaVersion: String = parseMeta("version") ?: ""
        private set

    @Volatile
    var metaAuthor: String = parseMeta("author") ?: ""
        private set

    @Volatile
    var metaDescription: String = parseMeta("description") ?: ""
        private set

    /** 脚本声明支持的平台（kw / kg / tx / wy / mg） */
    @Volatile
    var sources: List<String> = emptyList()
        private set

    /** 脚本声明支持的音质档位 */
    @Volatile
    var qualities: List<String> = emptyList()
        private set

    /** 脚本声明的动作能力（musicUrl / lyric / pic / search 等） */
    @Volatile
    var actions: List<String> = emptyList()
        private set

    val lastError: String?
        get() = lastErrorInternal

    val isStarted: Boolean
        get() = started

    // ------------------------------------------------------------------ 元信息解析

    private fun parseMeta(key: String): String? {
        val head = rawCode.take(4000)
        val m = Regex("@$key\\s+([^\\r\\n*]+)").find(head) ?: return null
        return m.groupValues[1].trim().ifBlank { null }
    }

    // ------------------------------------------------------------------ 启动

    /**
     * 启动脚本（创建 WebView → 载入兼容层 → 执行脚本 → 等待脚本上报 inited）。
     * 返回是否成功；失败原因见 [initError] / [lastError]。
     */
    @Synchronized
    fun ensureStarted(timeoutMs: Long = 30000): Boolean {
        if (started) return true
        initError?.let { return false }
        startedLatch = CountDownLatch(1)
        main.post { runCatching { createWebView() }.onFailure { fail("创建执行环境失败：${it.message}") } }
        val ok = runCatching { startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!ok) {
            val reason = initError ?: "脚本初始化超时（${timeoutMs / 1000}s），可能是脚本体积过大或需要联网校验"
            initError = reason
            lastErrorInternal = reason
            closeQuietly()
            return false
        }
        return started
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun createWebView() {
        val wv = WebView(context.applicationContext ?: context)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.settings.blockNetworkImage = true
        wv.settings.javaScriptCanOpenWindowsAutomatically = false
        wv.addJavascriptInterface(Bridge(), "__shangyin")
        webView = wv
        wv.loadDataWithBaseURL(BASE_URL, bootstrapHtml(), "text/html", "UTF-8", null)
        // loadDataWithBaseURL 不触发 onPageFinished 时用超时兜底
        main.postDelayed({
            if (webView != null && !started) {
                runCatching { wv.evaluateJavascript("typeof window.__shangyinCall === 'function'") { r ->
                    if (r == "true") execUserScript(wv)
                } }
            }
        }, 1200)
    }

    private fun execUserScript(wv: WebView) {
        val code = rawCode
            .replace("</script", "<\\/script")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        runCatching {
            wv.evaluateJavascript(code) { }
        }.onFailure { fail("执行脚本失败：${it.message}") }
    }

    private fun onBootstrapReady() {
        val wv = webView ?: return
        execUserScript(wv)
    }

    private fun fail(message: String) {
        if (initError == null) initError = message
        lastErrorInternal = message
        LogBus.warn("音源脚本 $fileName 初始化失败：$message")
        runCatching { startedLatch.countDown() }
    }

    // ------------------------------------------------------------------ 调用脚本

    /**
     * 调用脚本的 request handler。
     * @param source 平台标识（kw/kg/tx/wy/mg）
     * @param action musicUrl / lyric / pic / search
     * @param infoJson info 对象（JSON 字符串）
     * @return 脚本返回值（对象已序列化为 JSON 字符串）；失败返回 null，原因见 [lastError]
     */
    fun call(source: String, action: String, infoJson: String, timeoutMs: Long = 20000): String? {
        if (!ensureStarted()) return null
        val wv = webView
        if (wv == null) {
            lastErrorInternal = "执行环境不可用"
            return null
        }
        val id = callSeq.incrementAndGet().toString()
        val holder = CallHolder()
        pendingCalls[id] = holder
        val js = "window.__shangyinCall(${JSONObject.quote(id)}, ${JSONObject.quote(source)}, " +
            "${JSONObject.quote(action)}, ${JSONObject.quote(infoJson)});"
        main.post { runCatching { wv.evaluateJavascript(js, null) } }
        val finished = runCatching { holder.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        pendingCalls.remove(id)
        if (!finished) {
            lastErrorInternal = "脚本响应超时（${timeoutMs / 1000}s）"
            return null
        }
        if (!holder.success) {
            lastErrorInternal = holder.payload.ifBlank { "脚本执行失败" }
            return null
        }
        return holder.payload
    }

    /** 便捷方法：解析播放地址 */
    fun resolveMusicUrl(source: String, info: JSONObject, qualities: List<String>): String? {
        val quality = qualities.lastOrNull() ?: "320k"
        for (q in listOf(quality) + qualities.reversed()) {
            val infoObj = JSONObject(info.toString())
            val wrapper = JSONObject()
                .put("type", q)
                .put("musicInfo", infoObj)
            val raw = call(source, "musicUrl", wrapper.toString(), 25000) ?: continue
            val url = extractUrl(raw)
            if (!url.isNullOrBlank()) return url
        }
        return null
    }

    private fun extractUrl(raw: String): String? {
        if (raw.isBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching {
            val o = JSONObject(trimmed)
            o.optString("url").ifBlank { null }
        }.getOrNull()
    }

    // ------------------------------------------------------------------ 释放

    fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        pendingCalls.values.forEach { runCatching { it.latch.countDown() } }
        pendingCalls.clear()
        val wv = webView
        webView = null
        started = false
        if (wv != null) {
            main.post {
                runCatching {
                    wv.removeJavascriptInterface("__shangyin")
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
        }
        runCatching { httpPool.shutdownNow() }
    }

    // ------------------------------------------------------------------ JS ↔ Kotlin 桥

    inner class Bridge {

        @JavascriptInterface
        fun ready() {
            main.post { onBootstrapReady() }
        }

        @JavascriptInterface
        fun send(event: String, payload: String) {
            when (event) {
                "inited" -> {
                    initedPayload = payload
                    runCatching {
                        val o = JSONObject(payload)
                        val status = if (o.has("status")) o.optBoolean("status", true) else true
                        if (!status) {
                            fail(o.optString("message").ifBlank { "脚本自检未通过" })
                            return
                        }
                        o.optString("name").takeIf { it.isNotBlank() }?.let { metaName = it }
                        o.optString("version").takeIf { it.isNotBlank() }?.let { metaVersion = it }
                        o.optString("author").takeIf { it.isNotBlank() }?.let { metaAuthor = it }
                        o.optString("description").takeIf { it.isNotBlank() }?.let { metaDescription = it }
                        val srcObj = o.optJSONObject("sources")
                        if (srcObj != null) {
                            val keys = srcObj.keys().asSequence().toList()
                            if (keys.isNotEmpty()) sources = keys
                            val q = mutableListOf<String>()
                            val a = mutableListOf<String>()
                            keys.forEach { k ->
                                val item = srcObj.optJSONObject(k) ?: return@forEach
                                item.optJSONArray("qualitys")?.let { arr ->
                                    for (i in 0 until arr.length()) {
                                        arr.optString(i).takeIf { it.isNotBlank() && it !in q }?.let { q.add(it) }
                                    }
                                }
                                item.optJSONArray("actions")?.let { arr ->
                                    for (i in 0 until arr.length()) {
                                        arr.optString(i).takeIf { it.isNotBlank() && it !in a }?.let { a.add(it) }
                                    }
                                }
                            }
                            if (q.isNotEmpty()) qualities = q
                            if (a.isNotEmpty()) actions = a
                        }
                        if (o.optBoolean("status", false)) initedPayload = payload
                    }
                    started = true
                    runCatching { startedLatch.countDown() }
                }
                "updateAlert" -> LogBus.info("音源脚本 $fileName 提示有更新")
                else -> Unit
            }
        }

        @JavascriptInterface
        fun http(id: String, url: String, optionsJson: String) {
            runCatching {
                val opts = runCatching { JSONObject(optionsJson) }.getOrDefault(JSONObject())
                val method = opts.optString("method", "get").uppercase()
                val headers = mutableMapOf<String, String>()
                opts.optJSONObject("headers")?.let { h ->
                    h.keys().asSequence().forEach { k ->
                        headers[k] = h.optString(k)
                    }
                }
                val body = opts.optString("body").takeIf { it.isNotBlank() }
                val timeout = opts.optInt("timeout", 15000).coerceIn(3000, 30000)
                httpPool.execute {
                    val resp = runCatching {
                        if (method == "POST") {
                            if (body != null && body.trimStart().startsWith("{")) {
                                HttpUtil.postJson(url, headers, body, timeout)
                            } else {
                                val form = mutableMapOf<String, String>()
                                body?.split("&")?.forEach { pair ->
                                    val kv = pair.split("=", limit = 2)
                                    if (kv.size == 2) form[kv[0]] = kv[1]
                                }
                                HttpUtil.postForm(url, headers, form, timeout)
                            }
                        } else {
                            HttpUtil.get(url, headers, timeout)
                        }
                    }.getOrElse { HttpUtil.Response(0, "", "", url) }
                    val headersJson = JSONObject().apply {
                        put("content-type", resp.contentType)
                    }.toString()
                    main.post {
                        val wv = webView ?: return@post
                        val js = "window.__shangyinHttp(${JSONObject.quote(id)}, ${resp.statusCode in 200..299}, " +
                            "${resp.statusCode}, ${JSONObject.quote(headersJson)}, " +
                            "${JSONObject.quote(resp.body)});"
                        runCatching { wv.evaluateJavascript(js, null) }
                    }
                }
            }
        }

        @JavascriptInterface
        fun result(callId: String, success: Boolean, payload: String) {
            val holder = pendingCalls[callId] ?: return
            holder.success = success
            holder.payload = payload
            runCatching { holder.latch.countDown() }
        }

        @JavascriptInterface
        fun md5(text: String): String = runCatching {
            val md = MessageDigest.getInstance("MD5")
            md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        @JavascriptInterface
        fun sha1(text: String): String = runCatching {
            val md = MessageDigest.getInstance("SHA-1")
            md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        @JavascriptInterface
        fun randomBytes(len: Int): String {
            val n = len.coerceIn(1, 64)
            val sb = StringBuilder()
            repeat(n) { sb.append(Integer.toHexString(UUID.randomUUID().hashCode() and 0xFF).padStart(2, '0')) }
            return sb.toString()
        }

        @JavascriptInterface
        fun log(message: String) {
            LogBus.info("音源脚本[$fileName]：${message.take(300)}")
        }
    }

    private class CallHolder {
        val latch = CountDownLatch(1)
        @Volatile
        var success: Boolean = false
        @Volatile
        var payload: String = ""
    }

    // ------------------------------------------------------------------ 兼容层

    private fun bootstrapHtml(): String {
        val nameJs = JSONObject.quote(metaName)
        val versionJs = JSONObject.quote(metaVersion)
        val authorJs = JSONObject.quote(metaAuthor)
        return HTML_HEAD + """
<script>
(function () {
  var handlers = {};
  var seq = 0;
  var pending = {};

  var lx = {
    version: '2.6.0',
    env: 'mobile',
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    currentScriptInfo: {
      name: $nameJs,
      description: '',
      version: $versionJs,
      author: $authorJs,
      homepage: '',
      rawScript: ''
    },
    on: function (name, cb) { if (name === 'request') { handlers.request = cb; } },
    send: function (name, data) {
      try { window.__shangyin.send(String(name), typeof data === 'string' ? data : JSON.stringify(data || {})); } catch (e) {}
    },
    request: function (url, options, callback) {
      options = options || {};
      var id = String(++seq);
      return new Promise(function (resolve, reject) {
        pending[id] = { resolve: resolve, reject: reject, cb: (typeof callback === 'function' ? callback : null) };
        try {
          window.__shangyin.http(id, String(url), JSON.stringify({
            method: (options.method || 'get'),
            headers: options.headers || {},
            body: (options.body === undefined || options.body === null) ? null : String(options.body),
            timeout: options.timeout || 15000
          }));
        } catch (e) { reject(e); }
      });
    },
    utils: {
      crypto: {
        md5: function (str) { try { return window.__shangyin.md5(String(str)); } catch (e) { return ''; } },
        sha1: function (str) { try { return window.__shangyin.sha1(String(str)); } catch (e) { return ''; } },
        randomBytes: function (n) { try { return window.__shangyin.randomBytes(n || 16); } catch (e) { return ''; } },
        aesEncrypt: function () { return ''; },
        rsaEncrypt: function () { return ''; }
      },
      zlib: {
        inflate: function (buf) { return buf; },
        deflate: function (buf) { return buf; }
      },
      buffer: {
        from: function (v) {
          if (typeof v === 'string') {
            return { __buf: v, length: v.length, toString: function () { return v; } };
          }
          return v;
        },
        bufToString: function (buf) { return (buf && buf.__buf) ? buf.__buf : ''; }
      }
    }
  };

  window.lx = lx;
  window.request = lx.request;
  window.globalThis = window;

  window.__shangyinHttp = function (id, ok, status, headersJson, body) {
    var p = pending[id];
    if (!p) { return; }
    delete pending[id];
    var resp = { statusCode: status, headers: {}, body: body, raw: body };
    try { resp.headers = JSON.parse(headersJson || '{}'); } catch (e) {}
    if (ok) {
      try { p.cb && p.cb(null, resp, body); } catch (e) {}
      p.resolve(resp);
    } else {
      var err = new Error('请求失败（HTTP ' + status + '）');
      try { p.cb && p.cb(err, resp, body); } catch (e) {}
      p.reject(err);
    }
  };

  window.__shangyinCall = function (callId, source, action, infoJson) {
    Promise.resolve().then(function () {
      if (typeof handlers.request !== 'function') {
        throw new Error('脚本未注册 request handler');
      }
      return handlers.request({
        source: String(source),
        action: String(action),
        info: JSON.parse(infoJson || '{}')
      });
    }).then(function (res) {
      var payload;
      try { payload = (typeof res === 'string') ? res : JSON.stringify(res); } catch (e) { payload = String(res); }
      window.__shangyin.result(String(callId), true, payload || '');
    }).catch(function (err) {
      window.__shangyin.result(String(callId), false, String((err && err.message) ? err.message : err || '执行失败'));
    });
  };

  try { window.__shangyin.ready(); } catch (e) {}
})();
</script>
""".trimIndent()
    }

    companion object {
        private const val BASE_URL = "https://appassets.androidplatform.net/lx/"

        private const val HTML_HEAD = """
<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>lx</title></head><body>
"""
    }
}
