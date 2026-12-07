package com.gcloud.probe

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileNotFoundException

/** An independent SAF client for emulator write and close tests. */
class DriveWriteProbeActivity : Activity() {
    private lateinit var result: TextView
    private var held: ParcelFileDescriptor? = null
    private val saved by lazy { getSharedPreferences("saf-write-probe", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        result = TextView(this).apply { text = "Bereit" }
        column.addView(result)
        button(column, "Datei neu speichern") { picker(Intent.ACTION_CREATE_DOCUMENT, CREATE, "MS4-neu.txt") }
        button(column, "Offline-Test speichern") { picker(Intent.ACTION_CREATE_DOCUMENT, CREATE, "MS4-offline.txt") }
        button(column, "Vorhandene Datei bearbeiten") { picker(Intent.ACTION_OPEN_DOCUMENT, EDIT) }
        button(column, "Schreiben und offen halten") { picker(Intent.ACTION_CREATE_DOCUMENT, HOLD, "MS4-offen.txt") }
        button(column, "Offene Datei schließen") {
            held?.close()
            held = null
            result.text = "Schreibabschluss gemeldet"
        }
        button(column, "Gespeicherte URI lesen") {
            val uri = saved.getString("uri", null)?.let(Uri::parse) ?: return@button
            work { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText().trim() } ?: "Fehlt" }
        }
        setContentView(column)
    }

    private fun picker(action: String, request: Int, name: String? = null) {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(action).apply {
            type = "text/plain"
            addCategory(Intent.CATEGORY_OPENABLE)
            if (name != null) putExtra(Intent.EXTRA_TITLE, name)
        }, request)
    }

    @Deprecated("Uses the platform activity-result API in this standalone probe.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (uri.authority != "com.gcloud.demo.drive") {
            result.text = "Bitte den Demo-Speicherort auswählen"
            return
        }
        val mode = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(uri, mode) }
        saved.edit().putString("uri", uri.toString()).apply()
        work {
            when (requestCode) {
                EDIT -> {
                    val descriptor = contentResolver.openFileDescriptor(uri, "rw") ?: throw FileNotFoundException()
                    descriptor.use { fd ->
                        val initial = ByteArray(5)
                        check(Os.pread(fd.fileDescriptor, initial, 0, initial.size, 0) == initial.size)
                        check(initial.decodeToString() == "Hello")
                        val replacement = "Hallo".encodeToByteArray()
                        check(Os.pwrite(fd.fileDescriptor, replacement, 0, replacement.size, 0) == replacement.size)
                        Os.fsync(fd.fileDescriptor)
                    }
                    "Bearbeitung abgeschlossen"
                }
                HOLD -> {
                    val descriptor = contentResolver.openFileDescriptor(uri, "wt") ?: throw FileNotFoundException()
                    val bytes = "Unvollständige Testdatei".encodeToByteArray()
                    check(Os.pwrite(descriptor.fileDescriptor, bytes, 0, bytes.size, 0) == bytes.size)
                    held = descriptor
                    "Schreibdeskriptor ist offen"
                }
                else -> {
                    val stream = contentResolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
                    stream.use { it.write("MS4 SAF Testinhalt\n".encodeToByteArray()) }
                    "Schreibabschluss gemeldet"
                }
            }
        }
    }

    private fun work(action: () -> String) {
        result.text = "Prüfung läuft"
        Thread {
            val outcome = try {
                action()
            } catch (failure: Exception) {
                "Prüfung fehlgeschlagen: ${failure.javaClass.simpleName}"
            }
            runOnUiThread { result.text = outcome }
        }.start()
    }

    private fun button(layout: LinearLayout, label: String, onClick: () -> Unit) {
        layout.addView(Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        })
    }

    private companion object {
        const val CREATE = 1
        const val EDIT = 2
        const val HOLD = 3
    }
}
