package com.gcloud.probe

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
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
        setContentView(panel)
    }
}

class DesktopDropProbeProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String? = "text/plain".takeIf { uri == fileUri }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): MatrixCursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            if (uri == fileUri) addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> FILE_NAME
                    OpenableColumns.SIZE -> PAYLOAD.encodeToByteArray().size
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri != fileUri || mode != "r") throw FileNotFoundException()
        val file = File(requireNotNull(context).cacheDir, FILE_NAME)
        if (!file.exists()) file.writeText(PAYLOAD)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
}
