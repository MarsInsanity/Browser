package app.strata.browser.engine

import android.app.DownloadManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.Toast
import app.strata.browser.data.HistoryDb
import java.io.File

data class DownloadItem(
    val id: Long,
    val title: String,
    val url: String,
    val status: Int,
    val downloaded: Long,
    val total: Long,
    val localUri: String?,
    val mime: String?,
    val time: Long,
)

/** Hands downloads to the system DownloadManager (resumable, notified, survives the app). */
class Downloads(private val context: Context, private val db: HistoryDb) {
    private val dm = context.getSystemService(DownloadManager::class.java)
    /** Decodes and writes data: downloads: a large one froze every window. */
    private val io by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    /** A download began (or a file was saved) for [tabId]'s page: its window shows where it went. */
    data class Started(val name: String, val mime: String?, val tabId: String?)

    private val _started = kotlinx.coroutines.flow.MutableSharedFlow<Started>(extraBufferCapacity = 16)

    /** Windows collect these and fly the file to their Archive button (WindowController.onDownloadStarted). */
    val started: kotlinx.coroutines.flow.SharedFlow<Started> = _started

    /** Tells the windows (main thread); with none listening (no window open), a toast says it instead. */
    private fun announce(name: String, mime: String?, tabId: String?, fallback: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (_started.subscriptionCount.value == 0 || !_started.tryEmit(Started(name, mime, tabId))) {
                Toast.makeText(context, fallback, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun start(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        cookies: CookieManager,
        referer: String?,
        storageId: String?,
        tabId: String? = null,
        /** The name the page's link gives the file (<a download="…">); the server's own name goes first. */
        suggestedName: String? = null,
    ): Long? {
        if (url.startsWith("data:")) {
            io.execute { runCatching { saveDataUrl(url, suggestedName, mimeType, tabId, storageId) }.onFailure { toast("Couldn't save this file", Toast.LENGTH_SHORT) } }
            return null
        }
        if (!url.startsWith("http")) return null
        val given = specific(mimeType)
        val named = namesFile(contentDisposition)
        val name = if (suggestedName != null && !named) withExtension(suggestedName, given)
        else URLUtil.guessFileName(url, contentDisposition, given ?: typeOfExtension(MimeTypeMap.getFileExtensionFromUrl(url)).takeIf { !named })
        val mime = given ?: typeFor(null, name)
        return try {
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(name)
                setMimeType(mime)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                cookies.getCookie(url)?.let { addRequestHeader("Cookie", it) }
                userAgent?.let { addRequestHeader("User-Agent", it) }
                referer?.takeIf { it.startsWith("http") }?.let { addRequestHeader("Referer", it) }
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }
            val id = dm.enqueue(req)
            db.recordDownload(id, url, name, mime, storageId)
            announce(name, mime, tabId, "Downloading $name")
            id
        } catch (t: Throwable) {
            Toast.makeText(context, "Download failed: ${t.message}", Toast.LENGTH_LONG).show()
            null
        }
    }

    private val client by lazy { okhttp3.OkHttpClient.Builder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build() }

    /**
     * Download Linked File and Save Image ([image]). A page's own download comes with what the server says it is; here
     * there is only the address, and one that doesn't tell ("…/media/Gabc?format=jpg") was saved as "Gabc.bin". So the
     * server is asked first (HEAD), as the page would ask it; without an answer the address has to do.
     */
    fun startPicked(url: String, userAgent: String?, cookies: CookieManager, referer: String?, storageId: String?, tabId: String?, image: Boolean = false) {
        val known = typeOfExtension(MimeTypeMap.getFileExtensionFromUrl(url))
        val request = if (!url.startsWith("http") || known != null && (!image || known.startsWith("image/"))) null
        else runCatching {
            okhttp3.Request.Builder().url(url).head().header("User-Agent", userAgent ?: UserAgents.tablet())
                .apply { referer?.takeIf { it.startsWith("http") }?.let { header("Referer", it) } }.build()
        }.getOrNull()
        if (request == null) { start(url, userAgent, null, null, cookies, referer, storageId, tabId); return }
        fun answered(type: String?, disposition: String?) {
            // A picture on screen that the server won't describe is most likely a JPEG.
            val mime = if (!image || type?.startsWith("image/") == true) type else "image/jpeg".takeIf { !namesFile(disposition) }
            android.os.Handler(android.os.Looper.getMainLooper()).post { start(url, userAgent, disposition, mime, cookies, referer, storageId, tabId) }
        }
        // Each address on the way gets its own site's cookies, never the first one's.
        client.newBuilder().addNetworkInterceptor { chain ->
            val next = chain.request()
            chain.proceed(runCatching { cookies.getCookie(next.url.toString())?.let { next.newBuilder().header("Cookie", it).build() } }.getOrNull() ?: next)
        }.build().newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = answered(null, null)
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.use {
                if (it.isSuccessful) answered(specific(it.header("Content-Type")), it.header("Content-Disposition")) else answered(null, null)
            }
        })
    }

    /** Saves base64 payloads (data: URLs, blobs converted by the page script), listed with [storageId]'s downloads. */
    fun saveBytes(bytes: ByteArray, fileName: String, mime: String, tabId: String? = null, storageId: String? = null): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            // Without a Space the record would show in every one, private tabs' files too.
            if (storageId != null) db.recordDownload(-ContentUris.parseId(uri), uri.toString(), fileName, mime, storageId)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
            val (stem, ending) = File(fileName).let { it.nameWithoutExtension to it.extension.let { e -> if (e.isEmpty()) "" else ".$e" } }
            val file = generateSequence(0) { it + 1 }.map { n -> File(dir, if (n == 0) fileName else "$stem ($n)$ending") }.first { !it.exists() }
            file.writeBytes(bytes)
            // DownloadManager lists it then, here and in the Downloads app.
            @Suppress("DEPRECATION")
            val id = dm.addCompletedDownload(file.name, file.name, true, mime, file.path, bytes.size.toLong().coerceAtLeast(1), false)
            if (storageId != null) db.recordDownload(id, "", file.name, mime, storageId)
        }
        announce(fileName, mime, tabId, "Saved $fileName to Downloads")
        true
    }.getOrElse {
        toast("Couldn't save $fileName", Toast.LENGTH_LONG)
        false
    }

    /** saveBytes runs off the main thread too (blob downloads): toasts go to the main thread. */
    private fun toast(text: String, length: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(context, text, length).show() }
    }

    private fun saveDataUrl(url: String, suggestedName: String?, mimeType: String?, tabId: String?, storageId: String?) {
        val header = url.substringBefore(',')
        val payload = url.substringAfter(',')
        val mime = header.removePrefix("data:").substringBefore(';').ifBlank { mimeType ?: "application/octet-stream" }
        val bytes = if (header.endsWith(";base64")) Base64.decode(Uri.decode(payload), Base64.DEFAULT) else Uri.decode(payload).toByteArray()
        val name = suggestedName?.let { withExtension(it, mime) } ?: "download.${MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"}"
        saveBytes(bytes, name, mime, tabId, storageId)
    }

    /**
     * Downloads to list; [includePrivate] adds this private session's (private windows only), and
     * [storageId] keeps a Space's own (see [HistoryDb.downloadIds]).
     */
    fun list(includePrivate: Boolean = false, storageId: String? = null): List<DownloadItem> {
        val (saved, ids) = db.downloadIds(includePrivate, storageId).partition { it < 0 }
        val out = savedFiles(saved).toMutableList()
        if (ids.isNotEmpty()) runCatching {
            dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
                val iId = c.getColumnIndex(DownloadManager.COLUMN_ID)
                val iTitle = c.getColumnIndex(DownloadManager.COLUMN_TITLE)
                val iUri = c.getColumnIndex(DownloadManager.COLUMN_URI)
                val iStatus = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val iDone = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val iTotal = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val iLocal = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                val iMime = c.getColumnIndex(DownloadManager.COLUMN_MEDIA_TYPE)
                val iTime = c.getColumnIndex(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)
                while (c.moveToNext()) {
                    val title = c.getString(iTitle) ?: ""
                    out += DownloadItem(
                        c.getLong(iId), title, c.getString(iUri) ?: "", c.getInt(iStatus),
                        c.getLong(iDone), c.getLong(iTotal), c.getString(iLocal), typeFor(c.getString(iMime), title), c.getLong(iTime),
                    )
                }
            }
        }
        return out.sortedByDescending { it.time }
    }

    /**
     * Files Strata wrote itself (blob: and data: downloads, web archives). DownloadManager doesn't know them: they are
     * recorded under MediaStore's id, negated. A file deleted since is no longer listed.
     */
    private fun savedFiles(ids: List<Long>): List<DownloadItem> = if (ids.isEmpty() || Build.VERSION.SDK_INT < 29) emptyList() else runCatching {
        val columns = arrayOf(
            MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_ADDED,
        )
        val where = "${MediaStore.Downloads._ID} IN (${ids.joinToString(",") { "${-it}" }})"
        context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, columns, where, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val uri = uriFor(-c.getLong(0)).toString()
                    val name = c.getString(1) ?: ""
                    add(DownloadItem(-c.getLong(0), name, uri, DownloadManager.STATUS_SUCCESSFUL, c.getLong(3), c.getLong(3), uri, typeFor(c.getString(2), name), c.getLong(4) * 1000))
                }
            }
        }
    }.getOrNull().orEmpty()

    fun remove(id: Long, deleteFile: Boolean) {
        if (deleteFile && id > 0) runCatching { dm.remove(id) }
        db.removeDownload(id)
    }

    fun uriFor(id: Long): Uri? =
        if (id < 0 && Build.VERSION.SDK_INT >= 29) ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, -id)
        else runCatching { dm.getUriForDownloadedFile(id) }.getOrNull()

    companion object {
        /** What servers send for "a file to save", whatever it is: Android finds no app for these. */
        private val ANY_FILE = setOf(
            "application/octet-stream", "binary/octet-stream", "application/force-download", "application/x-force-download",
            "application/x-download", "application/download",
        )

        /** [mime] when it says what the file is. */
        private fun specific(mime: String?): String? = mime?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in ANY_FILE }

        private fun typeOfExtension(extension: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())

        /** A file's type: what the server said, or what [name] says when the server didn't. */
        internal fun typeFor(mime: String?, name: String): String? = specific(mime) ?: typeOfExtension(name.substringAfterLast('.', "")) ?: mime

        /** [name] with the ending [type] calls for, when it has none ("Invoice No. 5"). */
        private fun withExtension(name: String, type: String?): String {
            val ending = name.substringAfterLast('.', "")
            if (Regex("[A-Za-z][A-Za-z0-9]{0,9}").matches(ending) || typeOfExtension(ending) != null) return name
            return MimeTypeMap.getSingleton().getExtensionFromMimeType(type)?.let { "$name.$it" } ?: name
        }

        /** The server names the file (Content-Disposition: attachment; filename="…"). */
        private fun namesFile(disposition: String?): Boolean = disposition != null && Regex("filename\\*?\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(disposition)
    }
}
