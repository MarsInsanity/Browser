package app.strata.browser.data

import android.net.Uri
import android.util.Log
import android.widget.Toast
import app.strata.browser.StrataApp
import app.strata.browser.model.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Settings > Advanced > Import and export: the Spaces and tabs as a JSON file the user picked. The file can be in
 * the cloud, so it is read and written off the main thread, and in the app's scope: closing Settings doesn't stop it.
 */
object SessionFile {
    private val json = Json { prettyPrint = true; encodeDefaults = false; ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun export(app: StrataApp, uri: Uri): Job = scope.launch {
        val session = app.store.exportable()
        val written = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = json.encodeToString(SessionState.serializer(), session).toByteArray()
                openEmptied(app, uri).use { it.write(bytes) }
            }.onFailure { Log.w(TAG, "Export failed", it) }.isSuccess
        }
        say(app, if (written) "Exported ${count(session.spaces.count { !it.isPrivate }, session.tabs.size)}" else "Couldn't write the file. Nothing was exported.")
    }

    fun import(app: StrataApp, uri: Uri): Job = scope.launch {
        val text = withContext(Dispatchers.IO) {
            runCatching { app.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } }
                .onFailure { Log.w(TAG, "Import failed", it) }.getOrNull()
        } ?: run { say(app, "Couldn't read the file"); return@launch }
        val session = withContext(Dispatchers.Default) {
            // Any JSON object reads as a session (unknown keys are skipped): an export always has Spaces.
            runCatching { json.decodeFromString(SessionState.serializer(), text) }.getOrNull()?.takeIf { it.spaces.isNotEmpty() }
        } ?: run { say(app, "This file isn't a Strata export"); return@launch }
        val added = app.store.importSession(session)
        say(app, if (added.spaces + added.tabs == 0) "Everything in this file is already here" else "Imported ${count(added.spaces, added.tabs)}")
    }

    /** Opens the file to replace what is in it: with plain "w", the end of a longer old file stays behind the new text. */
    private fun openEmptied(app: StrataApp, uri: Uri): OutputStream {
        for (mode in listOf("wt", "rwt")) {
            runCatching { app.contentResolver.openOutputStream(uri, mode) }.getOrNull()?.let { return it }
        }
        // A provider that takes neither: empty it here (one that streams to the cloud has nothing to empty).
        val out = app.contentResolver.openOutputStream(uri, "w") ?: throw IOException("no stream for the file")
        runCatching { (out as? FileOutputStream)?.channel?.truncate(0) }
        return out
    }

    private fun count(spaces: Int, tabs: Int) =
        "$spaces ${if (spaces == 1) "Space" else "Spaces"} and $tabs ${if (tabs == 1) "tab" else "tabs"}"

    private fun say(app: StrataApp, text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    private const val TAG = "SessionFile"
}
