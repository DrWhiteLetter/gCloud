package com.gcloud.saf

import android.content.ContentValues
import com.gcloud.R
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

internal enum class WriteState(val label: Int) {
    Draft(R.string.write_draft),
    Writing(R.string.write_editing),
    Ready(R.string.write_ready),
    Uploading(R.string.write_uploading),
    Interrupted(R.string.write_interrupted),
    Failed(R.string.write_failed),
    Uncertain(R.string.write_uncertain),
    Done(R.string.write_done),
}

internal data class PendingWrite(
    val id: String, val account: String, val parent: String, val name: String, val mime: String,
    val original: String?, val state: WriteState, val remote: String?, val size: Long, val detail: String?,
)

internal class WriteJournal(context: Context) : SQLiteOpenHelper(
    context, context.noBackupFilesDir.resolve("drive-writes.db").absolutePath, null, 1,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE writes (
            id TEXT PRIMARY KEY, account TEXT NOT NULL, parent TEXT NOT NULL,
            name TEXT NOT NULL, mime TEXT NOT NULL, original TEXT,
            state TEXT NOT NULL, remote TEXT, size INTEGER NOT NULL DEFAULT 0, detail TEXT
        )""")
        db.execSQL("CREATE INDEX writes_parent ON writes(account, parent)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown write journal version")

    @Synchronized
    fun recover() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE writes SET state = 'Interrupted' WHERE state = 'Writing'")
            db.execSQL("UPDATE writes SET state = 'Ready' WHERE state = 'Uploading' AND remote IS NULL")
            db.execSQL("UPDATE writes SET state = 'Uncertain' WHERE state = 'Uploading' AND remote IS NOT NULL")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun create(account: String, parent: String, name: String, mime: String, original: String?): PendingWrite {
        val id = "write-" + UUID.randomUUID()
        writableDatabase.insertOrThrow("writes", null, ContentValues().apply {
            put("id", id)
            put("account", account)
            put("parent", parent)
            put("name", name)
            put("mime", mime)
            put("original", original)
            put("state", WriteState.Draft.name)
        })
        return requireNotNull(get(id))
    }

    @Synchronized
    fun get(id: String): PendingWrite? = query("id = ?", arrayOf(id)).firstOrNull()

    @Synchronized
    fun list(account: String): List<PendingWrite> = query("account = ?", arrayOf(account))

    @Synchronized
    fun children(account: String, parent: String): List<PendingWrite> =
        query("account = ? AND parent = ?", arrayOf(account, parent))

    @Synchronized
    fun ready(): List<PendingWrite> = query("state IN ('Ready', 'Uncertain')", emptyArray())

    @Synchronized
    fun transition(
        id: String, from: Set<WriteState>, to: WriteState, size: Long? = null,
        detail: String? = null, clearRemote: Boolean = false,
    ): Boolean {
        val condition = from.joinToString(",", prefix = "id = ? AND state IN (", postfix = ")") { "?" }
        return writableDatabase.update("writes", ContentValues().apply {
            put("state", to.name)
            put("detail", detail)
            size?.let { put("size", it) }
            if (clearRemote) putNull("remote")
        }, condition, (listOf(id) + from.map(WriteState::name)).toTypedArray()) == 1
    }

    @Synchronized
    fun reserve(id: String, remote: String) {
        check(writableDatabase.update("writes", ContentValues().apply {
            put("remote", remote)
        }, "id = ? AND state = 'Uploading'", arrayOf(id)) == 1)
    }

    @Synchronized
    fun move(account: String, remote: String, parent: String) {
        writableDatabase.update("writes", ContentValues().apply {
            put("parent", parent)
        }, "account = ? AND remote = ? AND state = 'Done'", arrayOf(account, remote))
    }

    @Synchronized
    fun delete(id: String) {
        writableDatabase.delete("writes", "id = ?", arrayOf(id))
    }

    private fun query(where: String, arguments: Array<String>): List<PendingWrite> =
        readableDatabase.query("writes", COLUMNS, where, arguments, null, null, "rowid DESC").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.item()) }
        }

    private fun Cursor.item() = PendingWrite(
        getString(0), getString(1), getString(2), getString(3), getString(4),
        getString(5), WriteState.valueOf(getString(6)), getString(7), getLong(8), getString(9),
    )

    private companion object {
        val COLUMNS = arrayOf("id", "account", "parent", "name", "mime", "original", "state", "remote", "size", "detail")
    }
}
