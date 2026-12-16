package com.shangyin.auto.music

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v4.3.0 音乐模块：用户导入的 .js 自定义音源（洛雪音乐 lx-music-source 规范）。
 *
 * 自定义音源只负责「把搜索结果解析成可播放地址」，规范内不含搜索能力，因此 [searchable] 为 false，
 * 搜索仍由内置音源完成；播放时按启用的自定义音源依次尝试解析。
 *
 * 线程模型：Rhino 的 Context 与创建它的线程绑定，因此每个音源独占一个单线程执行器，
 * 初始化与每次解析都在同一线程串行执行，绝不占用主线程；任何异常只记入 [loadError] / [lastError]。
 */
class JsMusicSource(val file: File) : MusicSource {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lx-source").apply { isDaemon = true }
    }

    @Volatile
    private var engine: JsSourceEngine? = null

    override val id: String = file.name
    override val builtin: Boolean = false
    override val searchable: Boolean = false

    @Volatile
    var loadOk: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    override var lastError: String? = null
        private set

    val version: String get() = engine?.scriptVersion ?: ""
    val author: String get() = engine?.scriptAuthor ?: ""
    val declaredSources: List<String> get() = engine?.declaredSources ?: emptyList()

    override val displayName: String
        get() = engine?.scriptName?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension

    /** 读取脚本并初始化运行环境；返回是否加载成功（在音源专属线程执行） */
    fun load(): Boolean {
        return try {
            worker.submit(Callable { doLoad() }).get(25, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            loadError = describe(t)
            loadOk = false
            false
        }
    }

    private fun doLoad(): Boolean {
        return try {
            val code = file.readText(Charsets.UTF_8)
            if (code.isBlank()) {
                loadError = "脚本内容为空"
                loadOk = false
                return false
            }
            val e = JsSourceEngine(code, file.nameWithoutExtension)
            engine = e
            loadOk = e.init()
            loadError = e.initError
            loadOk
        } catch (t: Throwable) {
            loadError = describe(t)
            loadOk = false
            false
        }
    }

    fun close() {
        runCatching {
            worker.submit(Callable {
                runCatching { engine?.close() }
            }).get(5, TimeUnit.SECONDS)
        }
        engine = null
        runCatching { worker.shutdownNow() }
    }

    override fun search(keyword: String): List<Song> = emptyList()

    override fun resolvePlayUrl(song: Song): String? {
        val e = engine
        if (e == null || !loadOk) {
            lastError = loadError ?: "音源未加载"
            return null
        }
        return try {
            worker.submit(Callable { doResolve(e, song) }).get(35, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            lastError = "音源解析失败：${describe(t)}"
            null
        }
    }

    private fun doResolve(e: JsSourceEngine, song: Song): String? {
        val key = when {
            declaredSources.contains(song.sourceId) -> song.sourceId
            declaredSources.isNotEmpty() -> declaredSources.first()
            else -> song.sourceId
        }
        val url = e.resolveMusicUrl(key, song, "320k")
        lastError = e.lastResolveError
        return url
    }

    private fun describe(t: Throwable): String {
        val cause = t.cause ?: t
        val msg = cause.message?.take(160) ?: cause.javaClass.simpleName
        return msg.replace("\n", " ")
    }
}
