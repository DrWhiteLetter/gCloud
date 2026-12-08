package com.gcloud.probe

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import java.io.File
import java.io.FileNotFoundException

private const val AUTHORITY = "com.gcloud.probe.desktop"
private const val FILE_NAME = "MS5 Drop.txt"
private const val PAYLOAD = "gCloud MS5 — externe Testdatei\n"
private val fileUri = Uri.parse("content://$AUTHORITY/file")
private val secondUri = Uri.parse("content://$AUTHORITY/second")

class DesktopDropProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((label, flags) in listOf(
            "Datei mit Lesefreigabe ziehen" to View.DRAG_FLAG_GLOBAL_URI_READ,
            "Datei ohne Lesefreigabe ziehen" to 0,
        )) {
            panel.addView(Button(this).apply {
                text = label
                setOnLongClickListener { source ->
                    val clip = ClipData(FILE_NAME, arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST), ClipData.Item(fileUri))
                    source.startDragAndDrop(clip, View.DragShadowBuilder(source), null, View.DRAG_FLAG_GLOBAL or flags)
                }
            })
        }
        panel.addView(Button(this).apply {
            text = "Zwei Testdateien an gCloud Demo teilen"
            setOnClickListener {
                startActivity(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/plain"
                    setClassName("com.gcloud.demo", "com.gcloud.MainActivity")
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(fileUri, secondUri))
                    clipData = ClipData.newUri(contentResolver, FILE_NAME, fileUri).apply {
                        addItem(ClipData.Item(secondUri))
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        })
        setContentView(panel)
    }
}

class DesktopDropProbeProvider : ContentProvider() {
    override fun onCreate() = true

    private fun fixtureName(uri: Uri): String? = when (uri) {
        fileUri -> FILE_NAME
        secondUri -> "MS8 Share.txt"
        else -> null
    }

    override fun getType(uri: Uri): String? = "text/plain".takeIf { fixtureName(uri) != null }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): MatrixCursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            val name = fixtureName(uri)
            if (name != null) addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> name
                    OpenableColumns.SIZE -> PAYLOAD.encodeToByteArray().size
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = fixtureName(uri)
        if (name == null || mode != "r") throw FileNotFoundException()
        val file = File(requireNotNull(context).cacheDir, name)
        if (!file.exists()) file.writeText(PAYLOAD)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
}
