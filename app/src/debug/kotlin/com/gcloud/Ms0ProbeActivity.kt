package com.gcloud

import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.gcloud.icloud.AppleClient
import com.gcloud.icloud.ByteRange
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.LocalTransferProbe
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.SessionState
import com.gcloud.icloud.TwoFactorChallenge
import com.gcloud.icloud.WebAccessRequired
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class Ms0ProbeActivity : ComponentActivity() {
    private val probeStore by lazy { KeystoreSessionStore(this, "probe") }
    private val apple by lazy { AppleClient(KeystoreSessionStore(this, "probe-apple")) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            MaterialTheme {
                Surface {
                    ProbeScreen()
                }
            }
        }
    }

    @Composable
    private fun ProbeScreen() {
        val scope = rememberCoroutineScope()
        var operation by remember { mutableStateOf<Job?>(null) }
        var busy by remember { mutableStateOf(false) }
        var section by remember { mutableStateOf("local") }
        var status by remember { mutableStateOf("Bereit") }
        var byteCount by remember { mutableLongStateOf(0) }
        var items by remember { mutableStateOf<List<DriveItem>>(emptyList()) }
        var account by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        var challenge by remember { mutableStateOf<TwoFactorChallenge?>(null) }
        var codeRequested by remember { mutableStateOf(false) }
        var rolledUp by remember { mutableStateOf(false) }

        fun execute(block: suspend () -> String) {
            if (busy) return
            busy = true
            byteCount = 0
            status = "Läuft"
            operation = scope.launch {
                try {
                    status = block()
                } catch (failure: CancellationException) {
                    status = "Abgebrochen"
                    throw failure
                } catch (failure: ReauthenticationRequired) {
                    items = emptyList()
                    status = "Erneute Anmeldung erforderlich"
                } catch (failure: WebAccessRequired) {
                    status = "iCloud-Webzugriff oder ADP-Freigabe erforderlich"
                } catch (failure: ProtocolFailure) {
                    status = failure.message.orEmpty()
                } catch (failure: FixtureCapacityExceeded) {
                    status = "Testlimit für freien Speicher erreicht"
                } catch (_: IOException) {
                    status = "Übertragung fehlgeschlagen (Netz, Zeitlimit oder lokaler Speicher)"
                } catch (_: Exception) {
                    status = "Prüfung fehlgeschlagen"
                } finally {
                    busy = false
                }
            }
        }

        suspend fun showFolder(id: String? = null): String {
            items = withContext(Dispatchers.IO) { if (id == null) apple.listRoot() else apple.listFolder(id) }
            return "${items.size} Einträge"
        }

        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("gCloud MS0", style = MaterialTheme.typography.headlineSmall)
            Text(status)
            if (byteCount > 0) Text("$byteCount Byte")
            if (busy) Button(onClick = { operation?.cancel() }) { Text("Abbrechen") }
            Button(enabled = !busy, onClick = {
                section = if (section == "local") "apple" else "local"
                status = "Bereit"
                password = ""
                code = ""
            }) { Text(if (section == "local") "iCloud-Test" else "Lokale Tests") }

            if (section == "local") {
                Text("Provider", style = MaterialTheme.typography.titleMedium)
                Button(enabled = !busy, onClick = {
                    execute { changeProbe("initial"); "Testsitzung gespeichert" }
                }) { Text("Testsitzung speichern") }
                Button(enabled = !busy, onClick = {
                    execute { changeProbe("rotated"); "Testsitzung rotiert" }
                }) { Text("Testsitzung rotieren") }
                Button(enabled = !busy, onClick = {
                    execute { changeProbe(null); "Testsitzung beendet" }
                }) { Text("Testsitzung beenden") }

                Text("HTTP-Transfer", style = MaterialTheme.typography.titleMedium)
                val scenarios = listOf(
                    "32 MiB" to LocalTransferProbe.Scenario.Small,
                    "1 GiB" to LocalTransferProbe.Scenario.Medium,
                    "Über 4 GiB" to LocalTransferProbe.Scenario.Large,
                    "Netzunterbrechung" to LocalTransferProbe.Scenario.Interrupted,
                    "Zeitlimit" to LocalTransferProbe.Scenario.Stalled,
                )
                for ((label, scenario) in scenarios) {
                    Button(enabled = !busy, onClick = {
                        execute {
                            fileDigest { destination ->
                                LocalTransferProbe().download(destination, scenario = scenario) { byteCount = it.bytes }
                            }
                        }
                    }) { Text(label) }
                }
                Button(enabled = !busy, onClick = {
                    execute {
                        fileDigest { destination ->
                            LocalTransferProbe().download(destination, ByteRange(4_294_967_296, 4_294_967_311))
                        }
                    }
                }) { Text("Range ab 4 GiB") }
                Button(enabled = !busy, onClick = {
                    execute {
                        fileDigest { destination ->
                            LocalTransferProbe().downloadReference(destination, LocalTransferProbe.Scenario.Medium)
                        }
                    }
                }) { Text("OkHttp-Referenz 1 GiB") }
                Button(enabled = !busy, onClick = {
                    execute {
                        fileDigest(maxBytes = 1024 * 1024) { destination ->
                            LocalTransferProbe().download(destination, scenario = LocalTransferProbe.Scenario.Small)
                        }
                    }
                }) { Text("Platzmangel simulieren") }
            } else {
                if (challenge == null) {
                    OutlinedTextField(account, { account = it }, label = { Text("Apple-Testkonto") }, singleLine = true)
                    OutlinedTextField(
                        password, { password = it }, label = { Text("Passwort") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    Button(enabled = !busy && account.isNotBlank() && password.isNotEmpty(), onClick = {
                        val secret = password.toCharArray()
                        password = ""
                        execute {
                            challenge = withContext(Dispatchers.IO) { apple.login(account.trim(), secret) }
                            if (challenge == null) "Angemeldet" else "2FA-Methode wählen"
                        }
                    }) { Text("Anmelden") }
                } else {
                    val methods = when (val current = challenge) {
                        is TwoFactorChallenge.Device -> listOf(null to "Gerätecode senden") +
                            current.phones.map { it.id to "SMS an ${it.label}" }
                        is TwoFactorChallenge.Sms -> current.phones.map { it.id to "SMS an ${it.label}" }
                        null -> emptyList()
                    }
                    for ((phone, label) in methods) {
                        Button(enabled = !busy, onClick = {
                            execute {
                                withContext(Dispatchers.IO) { apple.requestCode(phone) }
                                codeRequested = true
                                "Code angefordert"
                            }
                        }) { Text(label) }
                    }
                    if (codeRequested) {
                        OutlinedTextField(code, { code = it.take(6) }, label = { Text("2FA-Code") },
                            singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        Button(enabled = !busy && code.length == 6, onClick = {
                            val secret = code.toCharArray()
                            code = ""
                            execute {
                                withContext(Dispatchers.IO) { apple.verifyCode(secret) }
                                challenge = null
                                codeRequested = false
                                "Angemeldet"
                            }
                        }) { Text("Code bestätigen") }
                    }
                }

                Button(enabled = !busy, onClick = {
                    execute {
                        when (withContext(Dispatchers.IO) { apple.restore() }) {
                            SessionState.SignedOut -> "Keine gespeicherte Sitzung"
                            SessionState.ReauthenticationRequired -> "Erneute Anmeldung erforderlich"
                            is SessionState.Restored -> "Sitzung wiederhergestellt"
                        }
                    }
                }) { Text("Sitzung wiederherstellen") }
                Button(enabled = !busy, onClick = { execute { showFolder() } }) { Text("iCloud Drive öffnen") }
                Button(enabled = !busy, onClick = {
                    execute {
                        withContext(Dispatchers.IO) { apple.logout() }
                        challenge = null
                        codeRequested = false
                        items = emptyList()
                        "Lokal abgemeldet"
                    }
                }) { Text("Lokal abmelden") }
                Button(enabled = !busy, onClick = { rolledUp = !rolledUp }) {
                    Text(if (rolledUp) "Datei vollständig laden" else "Datei-Range prüfen")
                }
                for (item in items) {
                    Button(enabled = !busy, onClick = {
                        execute {
                            if (item.isFolder) {
                                showFolder(item.id)
                            } else {
                                val range = if (rolledUp) ByteRange(0, item.size.coerceIn(1, 16) - 1) else null
                                fileDigest { destination ->
                                    apple.download(item.id, destination, range) { byteCount = it.bytes }
                                }
                            }
                        }
                    }) { Text(item.name) }
                }
            }
        }
    }

    private suspend fun changeProbe(value: String?) = withContext(Dispatchers.IO) {
        if (value == null) probeStore.clear() else probeStore.save(value)
        val roots = DocumentsContract.buildRootsUri(ProbeDocumentsProvider.AUTHORITY)
        contentResolver.notifyChange(roots, null)
        contentResolver.notifyChange(DocumentsContract.buildDocumentUri(ProbeDocumentsProvider.AUTHORITY, "fixture"), null)
    }

    private suspend fun fileDigest(
        maxBytes: Long? = null,
        transfer: suspend (OutputStream) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val file = File.createTempFile("ms0-", ".part", cacheDir)
        try {
            val started = SystemClock.elapsedRealtime()
            val cpuStarted = android.os.Process.getElapsedCpuTime()
            val digest = MessageDigest.getInstance("SHA-256")
            val length = file.outputStream().use { fileOutput ->
                // Keep only the open descriptor, so a process kill releases the partial file.
                if (!file.delete()) throw IOException("Temporäre Datei konnte nicht freigegeben werden")
                val out = DigestOutputStream(fileOutput, digest)
                val destination = if (maxBytes == null) out else CappedOutput(out, maxBytes)
                transfer(destination)
                fileOutput.channel.position()
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val elapsed = SystemClock.elapsedRealtime() - started
            val cpu = android.os.Process.getElapsedCpuTime() - cpuStarted
            "SHA-256 $hash\n$length Byte in $elapsed ms · Prozess-CPU $cpu ms"
        } finally {
            file.delete()
        }
    }
}

private class FixtureCapacityExceeded : IOException()

private class CappedOutput(private val target: OutputStream, private var remaining: Long) : OutputStream() {
    override fun write(value: Int) {
        if (remaining < 1) throw FixtureCapacityExceeded()
        target.write(value)
        remaining--
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > remaining) throw FixtureCapacityExceeded()
        target.write(bytes, offset, length)
        remaining -= length
    }
}
