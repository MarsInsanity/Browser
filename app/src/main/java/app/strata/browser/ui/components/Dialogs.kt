package app.strata.browser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import app.strata.browser.engine.PagePrompt

@Composable
fun PickerDialog(title: String, options: List<Pair<String, String>>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(options, key = { it.first }) { (id, label) ->
                    DialogRow(label) { onPick(id); onDismiss() }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirm: String = "OK",
    secondary: String? = null,
    danger: Boolean = false,
    onConfirm: () -> Unit,
    onSecondary: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) {
                Text(confirm, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            Row {
                if (secondary != null) TextButton(onClick = { onSecondary?.invoke(); onDismiss() }) { Text(secondary, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/** Asks before deleting a Space (from its menu, the Studio or Settings), then deletes it. */
@Composable
fun DeleteSpaceDialog(app: app.strata.browser.StrataApp, space: app.strata.browser.model.Space, onDeleted: () -> Unit = {}, onDismiss: () -> Unit) {
    val tabs = app.store.current.tabs.count { it.spaceId == space.id && !it.hidden }
    val shared = app.store.current.spaces.any { it.id != space.id && it.storageId == space.storageId }
    val name = space.name.ifBlank { "this Space" }
    ConfirmDialog(
        "Delete “$name”?",
        buildString {
            append(when (tabs) { 0 -> "Everything in it"; 1 -> "Its tab, pins and folders"; else -> "Its $tabs tabs, pins and folders" })
            append(" will be removed")
            append(if (shared) ". Its history and website data stay, because a Sub-Space shares them." else ", along with its history, Archive, cookies and website data.")
            append(" This can't be undone.")
        },
        confirm = "Delete Space", danger = true,
        onConfirm = { if (app.deleteSpace(space.id)) onDeleted() },
        onDismiss = onDismiss,
    )
}

@Composable
fun TextInputDialog(
    title: String,
    initial: String,
    label: String = "Name",
    confirm: String = "Save",
    onDismiss: () -> Unit,
    /** Shown under the field; replaced by the error while there is one. */
    supporting: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    /** An error message for input that can't be saved, or null. */
    validate: (String) -> String? = { null },
    onSave: (String) -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun save() {
        error = validate(value.text)
        if (error == null) { onSave(value.text); onDismiss() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value, { value = it; error = null }, label = { Text(label) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                isError = error != null,
                supportingText = (error ?: supporting)?.let { t -> { Text(t) } },
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done, autoCorrectEnabled = keyboardType == KeyboardType.Text),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { save() }),
            )
        },
        confirmButton = { TextButton(onClick = { save() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Renders whatever the page is waiting on. */
@Composable
fun PagePromptDialog(prompt: PagePrompt) {
    when (prompt) {
        is PagePrompt.Permission -> {
            var remember by remember(prompt) { mutableStateOf(true) }
            val what = prompt.resources.joinToString(" and ") {
                when (it) {
                    "camera" -> "your camera"; "microphone" -> "your microphone"; "location" -> "your location"; "midi" -> "MIDI devices"; else -> it
                }
            }
            AlertDialog(
                onDismissRequest = { prompt.onResult(false, false) },
                title = { Text("Use $what?") },
                text = {
                    Column {
                        Text("${app.strata.browser.util.Urls.displayHost(prompt.origin)} wants to use $what.")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(remember, { remember = it })
                            Text("Remember for this site")
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { prompt.onResult(true, remember) }) { Text("Allow") } },
                dismissButton = { TextButton(onClick = { prompt.onResult(false, remember) }) { Text("Don't Allow") } },
            )
        }
        is PagePrompt.SslError -> AlertDialog(
            onDismissRequest = { prompt.onResult(false) },
            icon = { Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("This connection isn't private") },
            text = {
                Text(
                    "${app.strata.browser.util.Urls.displayHost(prompt.url)} presented a certificate that can't be trusted (" +
                        when (prompt.primaryError) {
                            android.net.http.SslError.SSL_EXPIRED -> "expired"
                            android.net.http.SslError.SSL_IDMISMATCH -> "issued for a different site"
                            android.net.http.SslError.SSL_UNTRUSTED -> "untrusted authority"
                            android.net.http.SslError.SSL_NOTYETVALID -> "not yet valid"
                            android.net.http.SslError.SSL_DATE_INVALID -> "invalid date"
                            else -> "invalid"
                        } + "). Someone may be trying to steal your information.",
                )
            },
            confirmButton = { TextButton(onClick = { prompt.onResult(false) }) { Text("Go Back") } },
            dismissButton = { TextButton(onClick = { prompt.onResult(true) }) { Text("Visit Anyway", color = MaterialTheme.colorScheme.error) } },
        )
        is PagePrompt.HttpAuth -> {
            var user by remember(prompt) { mutableStateOf("") }
            var pass by remember(prompt) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { prompt.onResult(null, null) },
                title = { Text("Sign in to ${prompt.host}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (prompt.realm.isNotBlank()) Text(prompt.realm, style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true)
                        OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    }
                },
                confirmButton = { TextButton(onClick = { prompt.onResult(user, pass) }) { Text("Sign In") } },
                dismissButton = { TextButton(onClick = { prompt.onResult(null, null) }) { Text("Cancel") } },
            )
        }
        is PagePrompt.ExternalApp -> AlertDialog(
            onDismissRequest = { prompt.onResult(false) },
            title = { Text("Open in ${prompt.label}?") },
            text = { Text("This page wants to open another app.") },
            confirmButton = { TextButton(onClick = { prompt.onResult(true) }) { Text("Open") } },
            dismissButton = { TextButton(onClick = { prompt.onResult(false) }) { Text("Cancel") } },
        )
        is PagePrompt.JsDialog -> {
            var text by remember(prompt) { mutableStateOf(prompt.default ?: "") }
            AlertDialog(
                onDismissRequest = { prompt.onResult(false, null) },
                title = { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Leave this page?" else prompt.origin) },
                text = {
                    Column {
                        Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Changes you made may not be saved." else prompt.message)
                        if (prompt.kind == PagePrompt.JsDialog.Kind.PROMPT) {
                            Spacer(Modifier.size(8.dp))
                            OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { prompt.onResult(true, text) }) { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Leave" else "OK") }
                },
                dismissButton = if (prompt.kind == PagePrompt.JsDialog.Kind.ALERT) null else {
                    { TextButton(onClick = { prompt.onResult(false, null) }) { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Stay" else "Cancel") } }
                },
            )
        }
    }
}

@Composable
fun DialogRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 2.dp)
            .then(Modifier.browserClickable(onClick)).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Suppress("unused")
private val shape = RoundedCornerShape(12.dp)
