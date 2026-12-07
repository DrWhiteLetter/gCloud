package com.gcloud.probe

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import java.io.IOException

/** An independent reader for the small MS1 text fixture and its temporary URI grant. */
class DownloadReaderActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val result = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(result)
        @Suppress("DEPRECATION")
        val uri = if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            else intent.data
        if (uri?.scheme != "content" || uri.authority !in downloadAuthorities) {
            result.text = "Keine gCloud-Testdatei"
            return
        }
        Thread {
            val text = try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    val buffer = CharArray(128)
                    val count = reader.read(buffer)
                    if (count < 0) "Datei ist leer" else String(buffer, 0, count).trim()
                } ?: "Datei fehlt"
            } catch (_: SecurityException) {
                "Grant fehlt"
            } catch (_: IOException) {
                "Datei fehlt"
            }
            runOnUiThread { result.text = text }
        }.start()
    }

    private companion object {
        val downloadAuthorities = setOf("com.gcloud.demo.downloads", "com.gcloud.downloads")
    }
}
