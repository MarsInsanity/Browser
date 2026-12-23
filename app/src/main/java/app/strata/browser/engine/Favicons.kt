package app.strata.browser.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.mutableIntStateOf
import androidx.palette.graphics.Palette
import app.strata.browser.util.Urls
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Favicons keyed by host, kept in memory and on disk so pins and unloaded tabs show their icon
 * immediately. High-resolution icons (apple-touch-icon, sized <link rel=icon>) replace the
 * 16px ones WebView reports when available.
 */
class Favicons(context: Context) {
    private val dir = File(context.cacheDir, "favicons").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val sizes = ConcurrentHashMap<String, Int>()
    private val accents = ConcurrentHashMap<String, Int>()
    private val io = Executors.newFixedThreadPool(2)
    // Icons are requested the way the page's own images are: with the browser's identity, never
    // okhttp's, which bot managers treat as automation (and answer with 403s or challenges).
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", UserAgents.tablet())
                .header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
                .header("Sec-Fetch-Dest", "image")
            UserAgents.lowEntropyHints().forEach { (k, v) -> request.header(k, v) }
            chain.proceed(request.build())
        }.build()
    }
    private val inflight = ConcurrentHashMap.newKeySet<String>()
    private val seenIcons = ConcurrentHashMap.newKeySet<String>()
    /** Unit tests set this (app/build.gradle.kts): screenshots must not depend on live sites. */
    private val offline = System.getProperty("strata.offline") == "true"

    /** Bumped whenever a new icon lands, so Compose can re-read. */
    val version = mutableIntStateOf(0)

    /** Memory-only lookup, safe on the main thread. */
    fun memory(url: String?): Bitmap? = Urls.host(url)?.let { memory.get(it) }

    private val fetchedHosts = ConcurrentHashMap.newKeySet<String>()

    /**
     * Loads an icon from disk on a background thread; bumps [version] when one appears. With
     * [allowNetwork], a site with no stored icon gets its touch icon or favicon fetched once.
     */
    fun ensureLoaded(url: String?, allowNetwork: Boolean = false) {
        val host = Urls.host(url) ?: return
        if (memory.get(host) != null || !inflight.add("disk:$host")) return
        io.execute {
            try {
                if (get(url) != null) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { version.intValue++ }
                } else if (allowNetwork && !offline && Urls.isHttp(url) && fetchedHosts.add(host)) {
                    val origin = Urls.originOf(url) ?: return@execute
                    for (path in listOf("/apple-touch-icon.png", "/favicon.ico")) {
                        val bmp = runCatching {
                            client.newCall(Request.Builder().url(origin + path).build()).execute().use { resp ->
                                if (!resp.isSuccessful) null else readCapped(resp.body)?.let { decodeIcon(it) }
                            }
                        }.getOrNull()
                        if (bmp != null && bmp.width >= 16) {
                            android.os.Handler(android.os.Looper.getMainLooper()).post { put(url, bmp, persist = true) }
                            break
                        }
                    }
                }
            } finally {
                inflight.remove("disk:$host")
            }
        }
    }

    /** Cached accent color, computing it in the background when missing. */
    fun accentAsync(url: String?): Int? {
        val host = Urls.host(url) ?: return null
        accents[host]?.let { return it.takeIf { c -> c != 0 } }
        if (inflight.add("accent:$host")) io.execute {
            try {
                val c = accent(url)
                accents[host] = c ?: 0
                if (c != null) android.os.Handler(android.os.Looper.getMainLooper()).post { version.intValue++ }
            } finally {
                inflight.remove("accent:$host")
            }
        }
        return null
    }

    fun get(url: String?): Bitmap? {
        val host = Urls.host(url) ?: return null
        memory.get(host)?.let { return it }
        val f = File(dir, "$host.png")
        if (!f.exists()) return null
        val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() ?: return null
        memory.put(host, bmp)
        sizes[host] = bmp.width
        return bmp
    }

    /** Dominant color of a site's icon, used for "website colors for pins". */
    fun accent(url: String?): Int? {
        val host = Urls.host(url) ?: return null
        accents[host]?.let { return it }
        val bmp = get(url) ?: return null
        val color = runCatching {
            val p = Palette.from(bmp).maximumColorCount(8).generate()
            p.getVibrantColor(p.getDominantColor(0))
        }.getOrDefault(0)
        if (color != 0) accents[host] = color
        return color.takeIf { it != 0 }
    }

    fun put(url: String?, bitmap: Bitmap, persist: Boolean) {
        val host = Urls.host(url) ?: return
        val current = sizes[host] ?: get(url)?.width ?: 0
        if (bitmap.width < current) return
        val scaled = if (bitmap.width > KEPT_SIZE) Bitmap.createScaledBitmap(bitmap, KEPT_SIZE, (KEPT_SIZE * bitmap.height / bitmap.width.coerceAtLeast(1)).coerceAtLeast(1), true) else bitmap
        memory.put(host, scaled)
        sizes[host] = scaled.width
        accents.remove(host)
        version.intValue++
        if (persist) io.execute {
            runCatching { File(dir, "$host.png").outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
    }

    /** Downloads a high-resolution icon advertised by the page if it beats what we have. */
    fun fetchHighRes(pageUrl: String, iconUrl: String, declaredSize: Int, persist: Boolean, onDone: () -> Unit) {
        val host = Urls.host(pageUrl) ?: return
        // An icon declared larger than what is kept is as good as it gets at that size.
        if ((sizes[host] ?: 0) >= declaredSize.coerceIn(32, KEPT_SIZE)) return
        // What an address holds is seen once per run: one that is smaller than declared, or no picture
        // Android can read, isn't fetched again with every page.
        val icon = "$host $persist $iconUrl"
        if (icon in seenIcons || !inflight.add(icon)) return
        io.execute {
            try {
                client.newCall(Request.Builder().url(iconUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val bytes = readCapped(resp.body)
                    if (seenIcons.size >= MAX_SEEN) seenIcons.clear()
                    seenIcons.add(icon)
                    bytes ?: return@use
                    val bmp = decodeIcon(bytes) ?: return@use
                    android.os.Handler(android.os.Looper.getMainLooper()).post { put(pageUrl, bmp, persist); onDone() }
                }
            } catch (_: Throwable) {
            } finally {
                inflight.remove(icon)
            }
        }
    }

    fun clear() {
        memory.evictAll()
        sizes.clear()
        accents.clear()
        seenIcons.clear()
        dir.listFiles()?.forEach { it.delete() }
        version.intValue++
    }

    companion object {
        /** Icons are kept at this width at most. */
        private const val KEPT_SIZE = 192
        private const val MAX_SEEN = 1000

        /** Far beyond any real icon; the page names the address, so a huge or endless response is never read whole. */
        internal const val MAX_ICON_BYTES = 1L shl 20

        /** The body, or null when it is larger than [MAX_ICON_BYTES]. */
        internal fun readCapped(body: okhttp3.ResponseBody): ByteArray? {
            if (body.contentLength() > MAX_ICON_BYTES) return null
            val source = body.source()
            if (source.request(MAX_ICON_BYTES + 1)) return null
            return source.buffer.readByteArray()
        }

        /** Decodes at under twice the 192 px kept: a small file can still hold a huge image. */
        internal fun decodeIcon(bytes: ByteArray): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 192) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }
}
