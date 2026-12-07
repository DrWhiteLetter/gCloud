package com.gcloud.probe

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.os.RemoteException
import android.provider.DocumentsContract
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileNotFoundException

class ProbeActivity : Activity() {
    private lateinit var result: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val savedGrant by lazy { getSharedPreferences("probe", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        result = TextView(this).apply { text = "Bereit" }
        layout.addView(result)
        button(layout, "Datei auswählen") {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
            }, PICK)
        }
        button(layout, "Gespeicherten Grant lesen") {
            val value = savedGrant.getString("uri", null)
            if (value == null) result.text = "Kein gespeicherter Grant"
            else read(Uri.parse(value))
        }
        button(layout, "Provider-Aufruf abbrechen") {
            val uri = savedGrant.getString("slow", null)?.let(Uri::parse)
            if (uri == null) result.text = "Zuerst ms0-zeitlimit.txt auswählen"
            else readSlow(uri, cancel = true)
        }
        button(layout, "Ohne Grant lesen") {
            val uri = DocumentsContract.buildDocumentUri(AUTHORITY, "fixture")
            contentResolver.persistedUriPermissions.filter { it.uri == uri }.forEach {
                contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            read(uri)
        }
        setContentView(layout)
    }

    @Deprecated("Uses the platform activity-result API in this standalone probe.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (uri.authority != AUTHORITY) {
            result.text = "Bitte die gCloud-Mockdatei auswählen"
            return
        }
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (DocumentsContract.getDocumentId(uri) == "timeout") {
            savedGrant.edit().putString("slow", uri.toString()).apply()
            readSlow(uri, cancel = false)
        } else {
            savedGrant.edit().putString("uri", uri.toString()).apply()
            read(uri)
        }
    }

    private fun read(uri: Uri) {
        result.text = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString().trim() } ?: "Datei fehlt"
        } catch (_: SecurityException) {
            "Grant fehlt"
        } catch (_: FileNotFoundException) {
            "Testsitzung fehlt"
        }
    }

    private fun readSlow(uri: Uri, cancel: Boolean) {
        result.text = "Provider-Aufruf läuft"
        val signal = CancellationSignal()
        Thread {
            val cancelRequest = Runnable { signal.cancel() }
            if (cancel) handler.postDelayed(cancelRequest, 150)
            val outcome = try {
                // ContentResolver routes read-only open through openTypedAssetFile, which can drop
                // the signal in DocumentsProvider's default implementation.
                val provider = contentResolver.acquireUnstableContentProviderClient(uri)
                    ?: throw FileNotFoundException()
                provider.use { it.openFile(uri, "r", signal)?.close() }
                "Unerwarteter Erfolg"
            } catch (_: OperationCanceledException) {
                "Provider-Aufruf abgebrochen"
            } catch (failure: FileNotFoundException) {
                if (failure.message.orEmpty().contains("MS0 fixture timeout")) "Provider-Zeitlimit" else "Testsitzung fehlt"
            } catch (_: RemoteException) {
                "Provider-Verbindung beendet"
            } finally {
                handler.removeCallbacks(cancelRequest)
            }
            handler.post { result.text = outcome }
        }.start()
    }

    private fun button(layout: LinearLayout, label: String, onClick: () -> Unit) {
        layout.addView(Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        })
    }

    private companion object {
        const val PICK = 1
        const val AUTHORITY = "com.gcloud.ms0.documents"
    }
}
