package app.strata.browser.adblock

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.strata.browser.StrataApp
import app.strata.browser.model.BlockingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** Refreshes filter lists in the background (every few days, on unmetered-or-any network). */
class FilterUpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as StrataApp
        val updated = updateLists(app)
        if (updated > 0) app.blocker.rebuild()
        Result.success()
    }

    companion object {
        private const val TAG = "FilterUpdate"
        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<FilterUpdateWorker>(3, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(6, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("filter-update", ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<FilterUpdateWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("filter-update-now", ExistingWorkPolicy.REPLACE, request)
        }

        /** Downloads every list used by any level plus enabled extras. Returns the number changed. */
        fun updateLists(app: StrataApp): Int {
            val extras = app.settings.current.extraLists
            val lists = (FilterLists.forLevel(BlockingLevel.STRICT, extras) + FilterLists.forLevel(BlockingLevel.BALANCED, extras)).distinct()
            var changed = 0
            for (list in lists) {
                val target = File(app.blocker.listDir, "${list.id}.txt")
                val etagFile = File(app.blocker.listDir, "${list.id}.etag")
                try {
                    val builder = Request.Builder().url(list.url).header("User-Agent", "Strata filter updater")
                    if (target.exists() && etagFile.exists()) builder.header("If-None-Match", etagFile.readText())
                    client.newCall(builder.build()).execute().use { resp ->
                        if (resp.code == 304) return@use
                        if (!resp.isSuccessful) { Log.w(TAG, "${list.id}: HTTP ${resp.code}"); return@use }
                        val body = resp.body.string()
                        // Sanity check: never replace a list with an error page.
                        if (body.length < 200 || body.trimStart().startsWith("<")) return@use
                        if (keep(app.blocker.listDir, list.id, body, resp.header("ETag"))) changed++
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "${list.id}: ${t.message}")
                }
            }
            app.getSharedPreferences("strata_blocker", Context.MODE_PRIVATE).edit()
                .putLong("lists_updated_at", System.currentTimeMillis()).apply()
            return changed
        }

        /**
         * Stores a downloaded list in [dir]. When the device can't (full, or the file can't be
         * replaced) the copy already there stays in force, and the list's ETag is dropped so the
         * next update downloads it again instead of hearing it hasn't changed. Never throws.
         */
        internal fun keep(dir: File, id: String, body: String, etag: String?): Boolean {
            val tmp = File(dir, "$id.tmp")
            val kept = try {
                tmp.writeText(body)
                // Unlike renameTo, Files.move replaces an existing destination on the Windows test host.
                Files.move(tmp.toPath(), File(dir, "$id.txt").toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "$id: can't store the list: ${t.message}")
                false
            } finally {
                runCatching { if (tmp.isFile) tmp.delete() }
            }
            runCatching { File(dir, "$id.etag").let { if (kept && etag != null) it.writeText(etag) else it.delete() } }
            return kept
        }
    }
}
