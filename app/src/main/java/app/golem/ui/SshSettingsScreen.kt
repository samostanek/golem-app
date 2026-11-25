package app.golem.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.golem.core.live.LiveParsers
import app.golem.core.live.ReadOnlyCommands
import app.golem.core.live.SshAuthException
import app.golem.core.live.SshConnection
import app.golem.core.live.UntrustedHostKeyException
import app.golem.data.AppGraph
import app.golem.data.SshForm
import kotlinx.coroutines.launch

/**
 * SSH login for the live monitor, an optional jump host, trusted host keys, and the full list
 * of commands the app runs on tG.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SshSettingsScreen(nav: Nav) {
    val context = LocalContext.current
    val graph = remember { AppGraph.get(context) }
    val settings = graph.sshSettings
    val scope = rememberCoroutineScope()
    var form by remember { mutableStateOf<SshForm?>(null) }
    LaunchedEffect(Unit) { form = settings.current() }
    val hostKeys by settings.hostKeys.collectAsState(initial = emptyMap())
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var askTrust by remember { mutableStateOf<UntrustedHostKeyException?>(null) }

    var output by remember { mutableStateOf<Pair<String, String?>?>(null) }

    fun test() {
        val f = form ?: return
        val config = f.toConfig() ?: run { result = "Fill in host, user and password first."; return }
        testing = true
        result = null
        scope.launch {
            settings.save(f)
            result = try {
                SshConnection(config, settings.trustedSnapshot()).use { c ->
                    c.connect()
                    val s = LiveParsers.status(c.exec(ReadOnlyCommands.STATUS))
                    "Connected. " + (s.shift?.let { "Shift ${it.number}: ${it.status}" } ?: "No shift record found") +
                        (s.session?.let { ", session ${it.number}" } ?: "") + "."
                }
            } catch (e: UntrustedHostKeyException) {
                askTrust = e
                null
            } catch (e: SshAuthException) {
                e.message
            } catch (e: Exception) {
                "Failed: ${e.message ?: e::class.simpleName}"
            }
            testing = false
            graph.live.restart()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Live monitor (SSH)") },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        val f = form ?: return@Scaffold
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Text(
                "The live monitor reads Conductor's status and logs on tG over SSH, using only the read-only " +
                    "commands listed below. Without SSH it falls back to the public shift page.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            SectionHeader("tG")
            Endpoint(
                f.host, f.port, f.user, f.password,
                onChange = { h, p, u, pw -> form = f.copy(host = h, port = p, user = u, password = pw) },
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Connect through a jump host", style = MaterialTheme.typography.bodyLarge)
                    Text("Like ssh -J, when tG isn't directly reachable (no VPN).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = f.useJump, onCheckedChange = { form = f.copy(useJump = it) })
            }
            if (f.useJump) {
                SectionHeader("Jump host")
                Endpoint(
                    f.jumpHost, f.jumpPort, f.jumpUser, f.jumpPassword,
                    onChange = { h, p, u, pw -> form = f.copy(jumpHost = h, jumpPort = p, jumpUser = u, jumpPassword = pw) },
                )
            }
            Row(Modifier.padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { scope.launch { settings.save(f); graph.live.restart(); result = "Saved." } }) { Text("Save") }
                OutlinedButton(onClick = ::test, enabled = !testing) { Text(if (testing) "Testing…" else "Test connection") }
            }
            result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            SectionHeader("Trusted host keys")
            if (hostKeys.isEmpty()) {
                Text("None yet. Test the connection to see the server's key and decide whether to trust it.", style = MaterialTheme.typography.bodySmall)
            }
            hostKeys.forEach { (host, fp) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(host, style = MaterialTheme.typography.bodyMedium)
                        Text(fp, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    TextButton(onClick = { scope.launch { settings.forget(host) } }) { Text("Forget") }
                }
            }

            SectionHeader("Commands this app runs on tG")
            Text(
                "Nothing else is ever sent: the SSH layer only accepts these commands, which only read files, list " +
                    "processes and locks, or run a read-only SELECT. None of them touches hardware, takes a lock or writes anything.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReadOnlyCommands.all.forEach { cmd ->
                Column(Modifier.padding(vertical = 10.dp)) {
                    Text(cmd.title, style = MaterialTheme.typography.titleSmall)
                    Text(cmd.purpose, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        cmd.command,
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false,
                        modifier = Modifier.padding(top = 4.dp).fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(6.dp))
                            .horizontalScroll(rememberScrollState()).padding(8.dp),
                    )
                    // One-shot commands can be run from here to see exactly what tG returns.
                    if (cmd in ReadOnlyCommands.runnable) TextButton(
                        onClick = {
                            output = cmd.title to null
                            scope.launch {
                                val r = graph.live.rawOutput(cmd)
                                output = cmd.title to (r?.fold({ it.ifBlank { "(no output)" } }, { "Failed: ${it.message ?: it::class.simpleName}" })
                                    ?: "Set up and save the connection first.")
                            }
                        },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                    ) { Text("Show output") }
                }
            }
            Spacer(Modifier.padding(bottom = 32.dp))
        }
    }

    output?.let { (title, text) ->
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { output = null },
            title = { Text(title) },
            text = {
                if (text == null) Text("Running…") else Text(
                    text,
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false,
                    modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
                )
            },
            confirmButton = { TextButton(onClick = { output = null }) { Text("Close") } },
            dismissButton = {
                if (text != null) TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)) }) { Text("Copy") }
            },
        )
    }

    askTrust?.let { e ->
        AlertDialog(
            onDismissRequest = { askTrust = null },
            title = { Text(if (e.previous == null) "Trust this server?" else "Host key changed!") },
            text = {
                Column {
                    if (e.previous != null) {
                        Text(
                            "The key of ${e.hostPort} is different from the one you trusted. This can mean the server " +
                                "was reinstalled, or that someone is intercepting the connection.",
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text("Trusted: ${e.previous}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    } else {
                        Text("First connection to ${e.hostPort}. Compare the fingerprint with `ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub` on the server.")
                    }
                    Text("Server: ${e.fingerprint}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askTrust = null
                    scope.launch { settings.trust(e.hostPort, e.fingerprint); test() }
                }) { Text("Trust") }
            },
            dismissButton = { TextButton(onClick = { askTrust = null; result = "Not connected: host key not trusted." }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
}

@Composable
private fun Endpoint(host: String, port: Int, user: String, password: String, onChange: (String, Int, String, String) -> Unit) {
    var showPassword by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(host, { onChange(it.trim(), port, user, password) }, label = { Text("Host") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(
                // 0 stands for "empty while typing"; it isn't a valid port, so it can't be saved as one.
                if (port == 0) "" else port.toString(), { v -> onChange(host, v.filter(Char::isDigit).take(5).toIntOrNull() ?: 0, user, password) },
                label = { Text("Port") }, singleLine = true, modifier = Modifier.width(96.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        OutlinedTextField(user, { onChange(host, port, it.trim(), password) }, label = { Text("User") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            password, { onChange(host, port, user, it) }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (showPassword) "Hide password" else "Show password")
                }
            },
            supportingText = { Text("Stored encrypted with a key kept in the Android Keystore.") },
        )
    }
}
