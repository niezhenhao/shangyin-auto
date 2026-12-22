package com.shangyin.auto.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * v4.3.3 封面图片加载器：内存 LRU + 磁盘缓存 + 固定 IO 线程池，主线程零 IO。
 *
 * 设计要点：
 * 1) 内存缓存按可用堆的 1/8 限额（LruCache，单位 byte）；
 * 2) 磁盘缓存落在 cacheDir/covers/<md5>.img，二次打开直接读盘，不再走网络；
 * 3) 解码阶段带 inSampleSize，最长边压到 320px，避免大图 OOM；
 * 4) ImageView.tag 记录目标 URL，复用错位时丢弃过期回调结果。
 */
object CoverLoader {
    private const val MAX_EDGE = 320
    private val mem = LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt())
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var dir: File? = null

    /** 内存命中数 / 内存未命中数 / 磁盘命中数 / 网络下载数，供性能自检展示 */
    @Volatile
    var memHit: Int = 0
        private set
    @Volatile
    var diskHit: Int = 0
        private set
    @Volatile
    var netLoad: Int = 0
        private set

    private fun cacheDir(ctx: Context): File {
        dir?.let { return it }
        val d = File(ctx.applicationContext.cacheDir, "covers")
        if (!d.exists()) d.mkdirs()
        dir = d
        return d
    }

    private fun keyOf(url: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest(url.toByteArray())
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /** 同步读内存，命中直接返回 */
    fun memory(url: String?): Bitmap? {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return null
        return mem.get(keyOf(u))
    }

    /**
     * 异步加载封面；placeholder 在加载期间显示。
     * 传入 url 为空或非 http 时直接回落 placeholder，不发任何请求。
     */
    fun load(ctx: Context, url: String?, iv: ImageView, placeholder: Int) {
        load(ctx, url, iv, placeholder, null)
    }

    /**
     * v4.3.3 沉浸歌词页：与四参 [load] 行为完全一致，额外把命中的 bitmap 回传给调用方，
     * 供模糊背景复用同一份缓存图（不额外发起请求、不重复解码）。
     */
    fun load(
        ctx: Context,
        url: String?,
        iv: ImageView,
        placeholder: Int,
        onBitmap: ((Bitmap?) -> Unit)?
    ) {
        val u = url?.trim().orEmpty()
        if (u.isEmpty() || !(u.startsWith("http://") || u.startsWith("https://"))) {
            iv.tag = null
            runCatching { iv.setImageResource(placeholder) }
            onBitmap?.invoke(null)
            return
        }
        iv.tag = u
        val key = keyOf(u)
        val cached = mem.get(key)
        if (cached != null) {
            memHit++
            iv.setImageBitmap(cached)
            onBitmap?.invoke(cached)
            return
        }
        runCatching { iv.setImageResource(placeholder) }
        pool.execute {
            var bmp = readDisk(ctx, key)
            if (bmp != null) {
                diskHit++
            } else {
                bmp = download(ctx, u, key)
                if (bmp != null) netLoad++
            }
            if (bmp != null) mem.put(key, bmp)
            val result = bmp
            main.post {
                if (iv.tag == u && result != null && !result.isRecycled) {
                    runCatching { iv.setImageBitmap(result) }
                }
                onBitmap?.invoke(result)
            }
        }
    }

    private fun readDisk(ctx: Context, key: String): Bitmap? {
        val f = File(cacheDir(ctx), "$key.img")
        if (!f.isFile || f.length() <= 0L) return null
        return runCatching { decode(f) }.getOrNull()
    }

    private fun decode(f: File): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        var sample = 1
        while (opts.outWidth / sample > MAX_EDGE * 2 || opts.outHeight / sample > MAX_EDGE * 2) sample *= 2
        val real = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(f.absolutePath, real)
    }

    private fun download(ctx: Context, url: String, key: String): Bitmap? {
        val target = File(cacheDir(ctx), "$key.img")
        val tmp = File(cacheDir(ctx), "$key.tmp")
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) ShangYin/4.3.3")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { input -> FileOutputStream(tmp).use { out -> input.copyTo(out, 8192) } }
            } finally {
                runCatching { conn.disconnect() }
            }
            if (!tmp.isFile || tmp.length() <= 0L) return@runCatching null
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            decode(target)
        }.getOrNull()
    }

    /** 清理磁盘缓存（设置页提供入口时使用） */
    fun clearDisk(ctx: Context) {
        mem.evictAll()
        runCatching { cacheDir(ctx).listFiles()?.forEach { it.delete() } }
    }

    fun diskSize(ctx: Context): Long {
        var total = 0L
        runCatching { cacheDir(ctx).listFiles()?.forEach { total += it.length() } }
        return total
    }
}
