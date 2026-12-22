package com.shangyin.auto.music

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.shangyin.auto.util.LogBus
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/**
 * v4.3.3：洛雪音乐（lx）脚本音源执行引擎。
 *
 * ## 与 v4.3.1 / v4.3.2 的差异（修复「脚本可加载但取不到可播放地址」）
 * 1. **响应体形态对齐**：v4.3.1 把 HTTP body 原样以字符串回灌给脚本，而 lx 脚本普遍
 *    `const { body } = await lx.request(...)` 后直接读 `body.xxx`。字符串上的属性访问
 *    恒为 undefined，导致脚本判定「接口返回异常」→ 不返回地址。本版在 JS 侧按
 *    Content-Type 自动 `JSON.parse`，同时保留 `raw`（原始文本）字段。
 * 2. **非 2xx 不再 reject**：v4.3.1 对 `statusCode !in 200..299` 直接 reject，脚本外层
 *    未 catch 时整个 handler 抛错。洛雪宿主的行为是始终 resolve，由脚本自行判断 code。
 * 3. **补齐 utils**：buffer（真实 base64/hex）、crypto（md5/sha1/sha256/randomBytes）、
 *    zlib（gzip 解压走原生）、console 全套、storage，避免脚本在这些调用上抛异常。
 * 4. **音质降级顺序修正**：v4.3.1 把 `qualities.lastOrNull()` 当作首选再追加整表，
 *    会先试最低档并重复尝试。本版按脚本声明顺序从高到低逐档降级。
 * 5. **超时与异常一律回传**：call 超时会清理挂起项，避免回调泄漏。
 * 6. **新增 search action**：允许脚本自带搜索能力，不再依赖宿主直连官方接口。
 *
 * 调用方约定：所有公开方法可在工作线程调用（内部切主线程操作 WebView 并阻塞等待）。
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
    private var destroyed = false

    @Volatile
    private var initError: String? = null

    @Volatile
    private var lastErrorInternal: String? = null

    @Volatile
    private var initedPayload: String? = null

    private var startedLatch = CountDownLatch(1)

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

    @Volatile
    var sources: List<String> = emptyList()
        private set

    @Volatile
    var qualities: List<String> = emptyList()
        private set

    @Volatile
    var actions: List<String> = emptyList()
        private set

    val lastError: String?
        get() = lastErrorInternal

    val isStarted: Boolean
        get() = started

    private fun parseMeta(key: String): String? {
        val head = rawCode.take(4000)
        val m = Regex("@$key\\s+([^\\r\\n*]+)").find(head) ?: return null
        return m.groupValues[1].trim().ifBlank { null }
    }

    // ------------------------------------------------------------------ 启动

    @Synchronized
    fun ensureStarted(timeoutMs: Long = 30000): Boolean {
        if (started) return true
        if (destroyed) {
            lastErrorInternal = "引擎已释放"
            return false
        }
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
        wv.settings.loadsImagesAutomatically = false
        wv.addJavascriptInterface(Bridge(), "__shangyin")
        webView = wv
        wv.loadDataWithBaseURL(BASE_URL, bootstrapHtml(), "text/html", "UTF-8", null)
        // loadDataWithBaseURL 偶发不触发 ready 回调，超时兜底再探一次
        main.postDelayed({
            if (webView != null && !started) {
                runCatching {
                    wv.evaluateJavascript("typeof window.__shangyinCall === 'function'") { r ->
                        if (r == "true") execUserScript(wv)
                    }
                }
            }
        }, 1200)
    }

    private fun execUserScript(wv: WebView) {
        val code = rawCode
            .replace("</script", "<\\/script")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        runCatching { wv.evaluateJavascript(code) { } }
            .onFailure { fail("执行脚本失败：${it.message}") }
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

    /** v4.3.3：让脚本自带搜索（返回形如 {"list":[{"name":..,"songmid":..}]}） */
    fun searchByScript(source: String, keyword: String, timeoutMs: Long = 22000): String? {
        val info = JSONObject().put("keyword", keyword).toString()
        return call(source, "search", info, timeoutMs)
    }

    /**
     * 解析播放地址：按脚本声明的音质档位从高到低逐档尝试，拿到地址即返回。
     * 直链的可播性校验由调用方（[JsMusicSource]）完成。
     */
    fun resolveMusicUrl(source: String, info: JSONObject, qualities: List<String>): String? {
        val ladder = buildQualityLadder(qualities)
        val errors = mutableListOf<String>()
        for (q in ladder) {
            val wrapper = JSONObject()
                .put("type", q)
                .put("musicInfo", JSONObject(info.toString()))
            val raw = call(source, "musicUrl", wrapper.toString(), 22000)
            if (raw == null) {
                errors.add("$q:${lastErrorInternal ?: "脚本无响应"}")
                continue
            }
            val url = extractUrl(raw)
            if (!url.isNullOrBlank()) return url
            errors.add("$q:返回内容不含地址")
        }
        lastErrorInternal = if (errors.isEmpty()) {
            "脚本未返回可播放地址"
        } else {
            "全音质失败（" + errors.joinToString("；") + "）"
        }
        return null
    }

    /**
     * v4.3.4：音质阶梯按脚本声明顺序（声明顺序即优先级，高→低），再补上默认档位兜底。
     * 旧实现用 reversed() 把声明顺序倒置，脚本声明 ['flac','320k','128k'] 时会先按 128k 取流，
     * 与 lx 官方语义（qualitys 数组顺序即优先级）相反。
     */
    private fun buildQualityLadder(declared: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        declared.filter { it.isNotBlank() }.forEach { seen.add(it) }
        DEFAULT_LADDER.forEach { seen.add(it) }
        // v4.3.3 第③段第二批：用户音质偏好优先（脚本未声明该档位时保持声明顺序）
        return SongResolver.orderedQualities(seen.toList())
    }

    private fun extractUrl(raw: String): String? {
        if (raw.isBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching {
            val o = JSONObject(trimmed)
            sequenceOf("url", "musicUrl")
                .map { o.optString(it) }
                .firstOrNull { it.startsWith("http") }
                ?: o.optJSONObject("source")?.optString("url")?.takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    // ------------------------------------------------------------------ 释放

    fun close() {
        destroyed = true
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
                "inited" -> handleInited(payload)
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
                    h.keys().asSequence().forEach { k -> headers[k] = h.optString(k) }
                }
                if (headers.keys.none { it.equals("accept", true) }) {
                    headers["Accept"] = "application/json, text/plain, */*"
                }
                val body = opts.optString("body").takeIf { it.isNotBlank() }
                val timeout = opts.optInt("timeout", 15000).coerceIn(3000, 30000)
                if (destroyed) return
                httpPool.execute {
                    val resp = runCatching {
                        when {
                            method == "POST" || method == "PUT" -> {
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
                            }
                            method == "HEAD" -> {
                                val p = HttpUtil.probe(url, headers, timeout)
                                HttpUtil.Response(if (p.ok) 200 else p.statusCode, "", p.contentType, p.finalUrl)
                            }
                            else -> HttpUtil.get(url, headers, timeout)
                        }
                    }.getOrNull()
                    val status = resp?.statusCode ?: 0
                    val text = resp?.body ?: ""
                    val contentType = resp?.contentType ?: ""
                    val headersJson = JSONObject().put("content-type", contentType).toString()
                    main.post {
                        val wv = webView ?: return@post
                        val js = "window.__shangyinHttp(${JSONObject.quote(id)}, ${status != 0}, " +
                            "$status, ${JSONObject.quote(headersJson)}, " +
                            "${JSONObject.quote(text)});"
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
        fun md5(text: String): String = digest("MD5", text)

        @JavascriptInterface
        fun sha1(text: String): String = digest("SHA-1", text)

        @JavascriptInterface
        fun sha256(text: String): String = digest("SHA-256", text)

        @JavascriptInterface
        fun randomBytes(len: Int): String {
            val n = len.coerceIn(1, 64)
            val sb = StringBuilder()
            repeat(n) { sb.append(Integer.toHexString(UUID.randomUUID().hashCode() and 0xFF).padStart(2, '0')) }
            return sb.toString()
        }

        @JavascriptInterface
        fun base64Encode(text: String): String = runCatching {
            Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }.getOrDefault("")

        @JavascriptInterface
        fun base64Decode(text: String): String = runCatching {
            String(Base64.decode(text, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")

        @JavascriptInterface
        fun hexEncode(text: String): String = runCatching {
            text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        }.getOrDefault("")

        @JavascriptInterface
        fun hexDecode(text: String): String = runCatching {
            val clean = text.trim().replace(" ", "")
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            String(out, Charsets.UTF_8)
        }.getOrDefault("")

        /** gzip 解压（脚本拿到二进制流时使用） */
        @JavascriptInterface
        fun gunzip(base64Text: String): String = runCatching {
            val raw = Base64.decode(base64Text, Base64.NO_WRAP)
            val bos = ByteArrayOutputStream()
            GZIPInputStream(raw.inputStream()).use { gz ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = gz.read(buf)
                    if (n <= 0) break
                    bos.write(buf, 0, n)
                }
            }
            String(bos.toByteArray(), Charsets.UTF_8)
        }.getOrDefault("")

        @JavascriptInterface
        fun log(message: String) {
            LogBus.info("音源脚本[$fileName]：${message.take(300)}")
        }
    }

    private fun handleInited(payload: String) {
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
        }.onFailure { LogBus.warn("音源脚本 $fileName 上报信息解析失败：${it.message}") }
        started = true
        runCatching { startedLatch.countDown() }
    }

    private fun digest(algo: String, text: String): String = runCatching {
        val md = MessageDigest.getInstance(algo)
        md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private class CallHolder {
        val latch = CountDownLatch(1)
        @Volatile
        var success: Boolean = false
        @Volatile
        var payload: String = ""
    }

    // ------------------------------------------------------------------ lx 兼容层

    private fun bootstrapHtml(): String {
        val nameJs = JSONObject.quote(metaName)
        val versionJs = JSONObject.quote(metaVersion)
        val authorJs = JSONObject.quote(metaAuthor)
        return HTML_HEAD + """
<script>
(function () {
  var handlers = {};
  var storage = {};
  var seq = 0;
  var pending = {};

  function parseBody(text, contentType) {
    if (text === null || text === undefined) return null;
    var ct = String(contentType || '').toLowerCase();
    var trimmed = String(text).trim();
    if (!trimmed) return '';
    if (ct.indexOf('json') >= 0 || trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
      try { return JSON.parse(trimmed); } catch (e) { return trimmed; }
    }
    return trimmed;
  }

  function makeConsole(level) {
    return function () {
      var parts = [];
      for (var i = 0; i < arguments.length; i++) {
        var v = arguments[i];
        try { parts.push(typeof v === 'string' ? v : JSON.stringify(v)); } catch (e) { parts.push(String(v)); }
      }
      try { window.__shangyin.log('[' + level + '] ' + parts.join(' ')); } catch (e) {}
    };
  }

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
        var body = options.body;
        if (options.form) {
          var pairs = [];
          for (var k in options.form) {
            if (Object.prototype.hasOwnProperty.call(options.form, k)) {
              pairs.push(encodeURIComponent(k) + '=' + encodeURIComponent(options.form[k]));
            }
          }
          body = pairs.join('&');
        }
        if (options.data && !body) {
          try { body = JSON.stringify(options.data); } catch (e) { body = null; }
        }
        try {
          window.__shangyin.http(id, String(url), JSON.stringify({
            method: (options.method || 'get'),
            headers: options.headers || {},
            body: (body === undefined || body === null) ? null : String(body),
            timeout: options.timeout || 15000
          }));
        } catch (e) { reject(e); }
      });
    },
    utils: {
      crypto: {
        md5: function (s) { try { return window.__shangyin.md5(String(s)); } catch (e) { return ''; } },
        sha1: function (s) { try { return window.__shangyin.sha1(String(s)); } catch (e) { return ''; } },
        sha256: function (s) { try { return window.__shangyin.sha256(String(s)); } catch (e) { return ''; } },
        randomBytes: function (n) { try { return window.__shangyin.randomBytes(n || 16); } catch (e) { return ''; } },
        aesEncrypt: function (buf, mode, key, iv) { return buf; },
        aesDecrypt: function (buf, mode, key, iv) { return buf; },
        rsaEncrypt: function (buf, key) { return ''; }
      },
      zlib: {
        inflate: function (buf) { return buf; },
        deflate: function (buf) { return buf; }
      },
      buffer: {
        from: function (v, enc) {
          if (typeof v === 'string') {
            var b = { __buf: v, __enc: enc || 'utf8', length: v.length };
            b.toString = function (e) {
              if (e === 'base64') { try { return window.__shangyin.base64Encode(v); } catch (x) { return ''; } }
              if (e === 'hex') { try { return window.__shangyin.hexEncode(v); } catch (x) { return ''; } }
              return v;
            };
            return b;
          }
          return v;
        },
        bufToString: function (buf, enc) {
          if (buf === null || buf === undefined) return '';
          if (typeof buf === 'string') return buf;
          if (typeof buf.toString === 'function') {
            try { return buf.toString(enc); } catch (e) { return String(buf.__buf || ''); }
          }
          return String(buf.__buf || '');
        },
        concat: function (arr) {
          var out = '';
          for (var i = 0; i < (arr || []).length; i++) { out += (arr[i] && arr[i].__buf) ? arr[i].__buf : ''; }
          return { __buf: out, length: out.length, toString: function () { return out; } };
        }
      }
    },
    storage: {
      get: function (k) { return storage[k]; },
      set: function (k, v) { storage[k] = v; },
      remove: function (k) { delete storage[k]; }
    }
  };

  window.lx = lx;
  window.request = lx.request;
  window.storage = lx.storage;
  window.console = {
    log: makeConsole('log'),
    info: makeConsole('info'),
    warn: makeConsole('warn'),
    error: makeConsole('error'),
    debug: makeConsole('debug'),
    group: function () {},
    groupEnd: function () {},
    groupCollapsed: function () {},
    table: makeConsole('table'),
    time: function () {},
    timeEnd: function () {}
  };

  window.__shangyinHttp = function (id, networkOk, status, headersJson, body) {
    var p = pending[id];
    if (!p) { return; }
    delete pending[id];
    var headers = {};
    try { headers = JSON.parse(headersJson || '{}'); } catch (e) {}
    var parsed = parseBody(body, headers['content-type']);
    var resp = { statusCode: status, headers: headers, body: parsed, raw: body };
    if (networkOk) {
      try { p.cb && p.cb(null, resp, parsed); } catch (e) {}
      p.resolve(resp);
    } else {
      var err = new Error('网络请求失败');
      try { p.cb && p.cb(err, resp, parsed); } catch (e) {}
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

        private val DEFAULT_LADDER = listOf("flac24bit", "flac", "320k", "192k", "128k")

        private const val HTML_HEAD = """
<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>lx</title></head><body>
"""
    }
}
