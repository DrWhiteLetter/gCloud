package com.gcloud.probe

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.FileNotFoundException
import java.security.MessageDigest

/** Exercises the real DocumentsProvider from a separate Android app. */
class DriveSafProbeActivity : Activity() {
    private lateinit var result: TextView
    private val saved by lazy { getSharedPreferences("drive-saf-probe", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        result = TextView(this).apply { text = "Bereit" }
        column.addView(result)
        button(column, "Datei in Android auswählen") {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, PICK)
        }
        button(column, "Gespeicherten Zugriff lesen") { probe { uri -> read(uri) } }
        button(column, "Über 4 GiB springen") { probe { uri -> seek(uri, 4L * 1024 * 1024 * 1024 + 17) } }
        button(column, "In kleiner Datei springen") { probe { uri -> seek(uri, 128 * 1024L + 17) } }
        button(column, "Datei als Pipe lesen") { probe { uri -> stream(uri) } }
        button(column, "Öffnen abbrechen") { probe { uri -> cancel(uri) } }
        button(column, "Schreibzugriff prüfen") {
            probe { uri ->
                contentResolver.openFileDescriptor(uri, "rw")?.use { "Unerwarteter Schreibzugriff" }
                    ?: "Zugriff verweigert"
            }
        }
        button(column, "Ohne Freigabe lesen") {
            work {
                val uri = DocumentsContract.buildDocumentUri("com.gcloud.demo.drive", "unbekannt")
                contentResolver.openFileDescriptor(uri, "r")?.use { "Unerwarteter Lesezugriff" }
                    ?: "Zugriff verweigert"
            }
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    @Deprecated("Uses the platform activity-result API in this standalone probe.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (!uri.authority.orEmpty().matches(Regex("com\\.gcloud(\\.demo)?\\.drive"))) {
            result.text = "Bitte einen gCloud-Dateianbieter auswählen"
            return
        }
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        saved.edit().putString("uri", uri.toString()).apply()
        work { "Ausgewählt: ${fileName(uri)}" }
    }

    private fun fileName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: throw FileNotFoundException()

    private fun read(uri: Uri): String {
        val name = fileName(uri)
        val stream = contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
        return stream.use { "$name · SHA-256 ${it.sha256()}" }
    }

    private fun seek(uri: Uri, offset: Long): String {
        val pfd = contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        return pfd.use {
            val bytes = ByteArray(4096)
            check(Os.pread(it.fileDescriptor, bytes, 0, bytes.size, offset) == bytes.size)
            check(bytes.indices.all { i -> bytes[i] == ((offset + i) % 251).toByte() })
            "Direktzugriff bei $offset Byte bestanden"
        }
    }

    private fun stream(uri: Uri): String {
        val descriptor = contentResolver.openTypedAssetFileDescriptor(uri, "application/vnd.gcloud.stream", null)
            ?: throw FileNotFoundException()
        return descriptor.use { pipe ->
            check(pipe.parcelFileDescriptor.statSize == -1L)
            pipe.createInputStream().use { "Pipe · SHA-256 ${it.sha256()}" }
        }
    }

    private fun cancel(uri: Uri): String {
        val signal = CancellationSignal()
        val stop = Runnable { signal.cancel() }
        main.postDelayed(stop, 200)
        try {
            val client = contentResolver.acquireUnstableContentProviderClient(uri) ?: throw FileNotFoundException()
            client.use { it.openFile(uri, "r", signal)?.close() }
            return "Unerwarteter Erfolg"
        } finally {
            main.removeCallbacks(stop)
        }
    }

    private fun java.io.InputStream.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val amount = read(buffer)
            if (amount < 0) break
            digest.update(buffer, 0, amount)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun probe(action: (Uri) -> String) {
        val uri = saved.getString("uri", null)?.let(Uri::parse)
        if (uri == null) result.text = "Kein gespeicherter Zugriff" else work { action(uri) }
    }

    private fun work(action: () -> String) {
        result.text = "Prüfung läuft"
        Thread {
            val outcome = try {
                action()
            } catch (_: OperationCanceledException) {
                "Öffnen abgebrochen"
            } catch (_: SecurityException) {
                "Zugriff verweigert"
            } catch (_: FileNotFoundException) {
                "Dokument nicht verfügbar"
            } catch (failure: Exception) {
                "Prüfung fehlgeschlagen: ${failure.javaClass.simpleName}"
            }
            main.post { result.text = outcome }
        }.start()
    }

    private fun button(layout: LinearLayout, label: String, onClick: () -> Unit) {
        layout.addView(Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        })
    }

    private companion object {
        const val PICK = 42
    }
}
