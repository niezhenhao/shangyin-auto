package com.shangyin.auto.music

import com.shangyin.auto.util.LogBus
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Random

/**
 * v4.3.0 音乐模块：洛雪音乐（lx-music）自定义音源 .js 执行引擎。
 *
 * 设计要点（对应需求「音源加载与执行必须独立 try-catch，不阻塞主线程与既有主流程，失败可见提示」）：
 * - 使用 Rhino（纯 Java 解释执行，optimizationLevel = -1），全部逻辑运行在调用方提供的工作线程；
 * - 注入与洛雪自定义源一致的 `lx` 运行环境（version / env / EVENT_NAMES / on / send / request / utils）；
 * - 由于脚本普遍使用 async/await + Promise，这里对源码做「同步化降级」（去掉 async/await，改用同步
 *   HTTP 结果 + 同步 Promise 垫片），使数据驱动型音源能够在同步栈内完成解析；
 * - 任何异常（语法不支持、脚本内部报错、接口不通）都只记入 [initError] / 返回 null，绝不向外抛出。
 */
class JsSourceEngine(private val rawCode: String, private val fallbackName: String) {

    var scriptName: String = fallbackName
        private set
    var scriptVersion: String = ""
        private set
    var scriptAuthor: String = ""
        private set
    var declaredSources: List<String> = emptyList()
        private set
    var initError: String? = null
        private set

    private var cx: Context? = null
    private var scope: Scriptable? = null
    @Volatile
    private var initedJson: String? = null

    private val rnd = Random()

    companion object {
        private val ASYNC_KEYWORD = Regex("\\basync\\s+")
        private val AWAIT_KEYWORD = Regex("\\bawait\\s+")
        private val HEADER_NAME = Regex("@name\\s+(.+)")
        private val HEADER_VERSION = Regex("@version\\s+(.+)")
        private val HEADER_AUTHOR = Regex("@author\\s+(.+)")

        /** lx 兼容层：注入到脚本作用域，行为对齐洛雪音乐自定义源的公开 API */
        private val LX_SHIM = """
            var __lxHandlers = {};
            function __mkPromise(value, error) {
              var st = { v: value, e: error };
              var p = {
                then: function (onOk, onErr) {
                  if (st.e) {
                    if (onErr) { try { return __mkPromise(onErr(st.e)); } catch (err) { return __mkPromise(null, err); } }
                    return __mkPromise(null, st.e);
                  }
                  if (!onOk) return p;
                  try { return __mkPromise(onOk(st.v)); } catch (err) { return __mkPromise(null, err); }
                },
                'catch': function (onErr) { return this.then(null, onErr); },
                finally: function (f) { try { f(); } catch (e) {} return p; }
              };
              p.promise = p;
              return p;
            }
            function Promise(executor) {
              var state = { v: undefined, e: null, done: false };
              function resolve(v) { if (!state.done) { state.done = true; state.v = v; } }
              function reject(e) { if (!state.done) { state.done = true; state.e = e; } }
              this.then = function (onOk, onErr) {
                if (state.e) {
                  if (onErr) { try { return __mkPromise(onErr(state.e)); } catch (err) { return __mkPromise(null, err); } }
                  return __mkPromise(null, state.e);
                }
                var r = onOk ? onOk(state.v) : state.v;
                return __mkPromise(r);
              };
              this['catch'] = function (onErr) { return this.then(null, onErr); };
              this.finally = function (f) { try { f(); } catch (e) {} return this; };
              this.promise = this;
              try { executor(resolve, reject); } catch (e) { reject(e); }
            }
            Promise.resolve = function (v) { return __mkPromise(v); };
            Promise.reject = function (e) { return __mkPromise(null, e); };
            Promise.all = function (list) {
              var out = [];
              for (var i = 0; i < list.length; i++) {
                var item = list[i];
                if (item && typeof item.then === 'function') {
                  var box = { v: null, e: null };
                  item.then(function (r) { box.v = r; return r; }, function (er) { box.e = er; return null; });
                  if (box.e) return __mkPromise(null, box.e);
                  out.push(box.v);
                } else {
                  out.push(item);
                }
              }
              return __mkPromise(out);
            };
            function setTimeout(fn) { try { if (typeof fn === 'function') fn(); } catch (e) {} return 0; }
            function clearTimeout(id) {}
            function setInterval(fn) { return 0; }
            function clearInterval(id) {}
            var window = this;
            var self = this;
            var globalThis = this;
            var lx = {
              version: '2.0.0',
              env: 'mobile',
              currentScriptInfo: { name: '', version: '', author: '', description: '', homepage: '' },
              EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
              on: function (event, handler) { if (event === 'request') { __lxHandlers.request = handler; } },
              send: function (event, data) { try { __nativeSend(event, JSON.stringify(data === undefined ? null : data)); } catch (e) {} },
              request: function (url, options, callback) {
                var obj = { statusCode: 0, body: '', headers: {} };
                try {
                  var resJson = __nativeHttp(url, JSON.stringify(options || {}));
                  obj = JSON.parse(resJson);
                } catch (e) {
                  obj = { statusCode: -1, body: '', headers: {}, error: String(e) };
                }
                if (typeof obj.body === 'string') {
                  var t = obj.body.replace(/^\s+/, '');
                  if (t.charAt(0) === '{' || t.charAt(0) === '[') { try { obj.body = JSON.parse(t); } catch (e) {} }
                }
                obj.promise = __mkPromise(obj);
                if (typeof callback === 'function') { try { callback(null, obj); } catch (e) {} }
                return obj;
              },
              utils: {
                buffer: {
                  from: function (v) {
                    var s = String(v); var bytes = [];
                    for (var i = 0; i < s.length; i++) bytes.push(s.charCodeAt(i) & 0xff);
                    return { __u8: bytes, length: bytes.length, toString: function () { return s; } };
                  },
                  bufToString: function (buf) {
                    if (buf && buf.__u8) {
                      var out = '';
                      for (var i = 0; i < buf.__u8.length; i++) out += String.fromCharCode(buf.__u8[i]);
                      return out;
                    }
                    return String(buf);
                  }
                },
                crypto: {
                  md5: function (v) { return __nativeMd5(String(v)); },
                  randomBytes: function (n) { return { toString: function () { return __nativeRandom(Number(n) || 8); } }; }
                }
              }
            };
        """.trimIndent()
    }

    /** 载入并执行音源脚本，成功返回 true；失败把原因写入 [initError] */
    fun init(): Boolean {
        return try {
            val context = Context.enter()
            context.optimizationLevel = -1
            context.languageVersion = Context.VERSION_ES6
            cx = context
            val s = context.initStandardObjects()
            scope = s

            val nativeHttp = object : BaseFunction() {
                override fun call(
                    c: Context,
                    sc: Scriptable,
                    thisObj: Scriptable,
                    args: Array<Any?>
                ): Any {
                    val url = Context.toString(args.getOrNull(0))
                    val optionsJson = if (args.size > 1) Context.toString(args[1]) else "{}"
                    return nativeHttp(url, optionsJson)
                }
            }
            val nativeSend = object : BaseFunction() {
                override fun call(
                    c: Context,
                    sc: Scriptable,
                    thisObj: Scriptable,
                    args: Array<Any?>
                ): Any {
                    val event = Context.toString(args.getOrNull(0))
                    val payload = if (args.size > 1) Context.toString(args[1]) else "null"
                    if (event == "inited") initedJson = payload
                    return Context.getUndefinedValue()
                }
            }
            val nativeMd5 = object : BaseFunction() {
                override fun call(
                    c: Context,
                    sc: Scriptable,
                    thisObj: Scriptable,
                    args: Array<Any?>
                ): Any = md5(Context.toString(args.getOrNull(0)))
            }
            val nativeRandom = object : BaseFunction() {
                override fun call(
                    c: Context,
                    sc: Scriptable,
                    thisObj: Scriptable,
                    args: Array<Any?>
                ): Any {
                    val n = if (args.isEmpty()) 8 else (Context.toNumber(args[0]).toInt().coerceIn(1, 64))
                    val sb = StringBuilder()
                    repeat(n) { sb.append(Integer.toHexString(rnd.nextInt(16))[0]) }
                    return sb.toString()
                }
            }
            ScriptableObject.putProperty(s, "__nativeHttp", nativeHttp)
            ScriptableObject.putProperty(s, "__nativeSend", nativeSend)
            ScriptableObject.putProperty(s, "__nativeMd5", nativeMd5)
            ScriptableObject.putProperty(s, "__nativeRandom", nativeRandom)
            context.evaluateString(s, LX_SHIM, "lx-shim.js", 1, null)

            val code = preprocess(rawCode)
            context.evaluateString(s, code, "custom-source.js", 1, null)

            readHeaderMeta()
            parseInited()
            initError = null
            true
        } catch (t: Throwable) {
            initError = describe(t)
            LogBus.warn("自定义音源加载失败（$fallbackName）：$initError")
            runCatching { Context.exit() }
            cx = null
            scope = null
            false
        }
    }

    /** 用当前音源解析歌曲的播放地址；失败返回 null 并把原因写入 [lastResolveError] */
    var lastResolveError: String? = null
        private set

    fun resolveMusicUrl(sourceId: String, song: Song, quality: String): String? {
        lastResolveError = null
        val context = cx ?: run {
            lastResolveError = initError ?: "音源未成功加载"
            return null
        }
        val s = scope ?: run {
            lastResolveError = "音源作用域已释放"
            return null
        }
        return try {
            val info = JSONObject()
            info.put("songmid", song.extra["songmid"] ?: song.id)
            info.put("hash", song.extra["hash"] ?: "")
            info.put("rid", song.extra["rid"] ?: "")
            info.put("songId", song.extra["songId"] ?: song.id)
            info.put("id", song.id)
            info.put("name", song.title)
            info.put("singer", song.artist)
            info.put("source", song.sourceId)
            info.put("album", song.extra["album"] ?: "")
            song.extra.forEach { (k, v) -> if (!info.has(k)) info.put(k, v) }

            ScriptableObject.putProperty(s, "__songInfo", Context.javaToJS(info.toString(), s))
            ScriptableObject.putProperty(s, "__reqSource", Context.javaToJS(sourceId, s))
            ScriptableObject.putProperty(s, "__reqQuality", Context.javaToJS(quality, s))

            val probe = context.evaluateString(
                s,
                """
                (function () {
                  var out = { done: false, url: null, err: null };
                  var h = __lxHandlers.request;
                  if (!h || typeof h !== 'function') { out.err = '该音源未注册 request 处理器'; out.done = true; return JSON.stringify(out); }
                  try {
                    var info = JSON.parse(__songInfo);
                    var p = h({ source: __reqSource, action: 'musicUrl', info: { musicInfo: info, type: __reqQuality, quality: __reqQuality } });
                    if (p && typeof p.then === 'function') {
                      p.then(function (v) { out.url = (v === undefined || v === null) ? null : String(v); out.done = true; return v; },
                             function (e) { out.err = String(e); out.done = true; });
                    } else {
                      out.url = p; out.done = true;
                    }
                  } catch (e) { out.err = String(e); out.done = true; }
                  return JSON.stringify(out);
                })()
                """.trimIndent(),
                "resolve.js", 1, null
            ).toString()

            val obj = JSONObject(probe)
            val url = obj.optString("url")
            val err = obj.optString("err")
            if (url.isNotBlank() && url != "null") {
                url
            } else {
                lastResolveError = if (err.isNotBlank()) "音源解析失败：$err" else "音源未返回播放地址"
                null
            }
        } catch (t: Throwable) {
            lastResolveError = describe(t)
            LogBus.warn("自定义音源解析失败（$scriptName）：$lastResolveError")
            null
        }
    }

    fun close() {
        runCatching { Context.exit() }
        cx = null
        scope = null
    }

    // ---------------------------------------------------------------- 内部实现

    private fun nativeHttp(url: String, optionsJson: String): String {
        val result = JSONObject()
        runCatching {
            val options = if (optionsJson.isBlank()) JSONObject() else JSONObject(optionsJson)
            val headers = LinkedHashMap<String, String>()
            val headerObj = options.optJSONObject("headers")
            headerObj?.keys()?.forEach { k -> headers[k] = headerObj.optString(k) }
            val method = options.optString("method", "GET").uppercase()
            val body = when (val b = options.opt("body")) {
                null, JSONObject.NULL -> null
                is String -> b
                else -> b.toString()
            }
            val timeout = options.optInt("timeout", 15000).coerceIn(3000, 30000)
            val resp = if (method == "POST") {
                HttpUtil.post(url, headers, body, timeout)
            } else {
                HttpUtil.get(url, headers, timeout)
            }
            val headerJson = JSONObject()
            result.put("statusCode", resp.statusCode)
            result.put("body", resp.body)
            result.put("headers", headerJson)
        }.onFailure {
            result.put("statusCode", -1)
            result.put("body", "")
            result.put("headers", JSONObject())
            result.put("error", it.message ?: "网络请求失败")
        }
        return result.toString()
    }

    private fun readHeaderMeta() {
        HEADER_NAME.find(rawCode)?.let { scriptName = it.groupValues[1].trim() }
        HEADER_VERSION.find(rawCode)?.let { scriptVersion = it.groupValues[1].trim() }
        HEADER_AUTHOR.find(rawCode)?.let { scriptAuthor = it.groupValues[1].trim() }
        if (scriptName.isBlank()) scriptName = fallbackName
    }

    private fun parseInited() {
        val json = initedJson ?: return
        runCatching {
            val obj = JSONObject(json)
            val sources = obj.optJSONObject("sources") ?: return
            val ids = mutableListOf<String>()
            sources.keys().forEach { ids.add(it) }
            declaredSources = ids
        }
    }

    /** 去掉 async/await 与可选链，让脚本能在同步栈内完成求值 */
    private fun preprocess(code: String): String {
        var s = code
        s = ASYNC_KEYWORD.replace(s, "")
        s = AWAIT_KEYWORD.replace(s, "")
        s = s.replace("?.", ".")
        return s
    }

    private fun md5(text: String): String = runCatching {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        bytes.joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private fun describe(t: Throwable): String {
        val msg = t.message?.take(180) ?: t.javaClass.simpleName
        return msg.replace("\n", " ")
    }
}
