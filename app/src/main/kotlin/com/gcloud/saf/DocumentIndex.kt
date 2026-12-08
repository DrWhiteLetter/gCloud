package com.gcloud.saf

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.gcloud.icloud.ROOT_ID
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID

/** Stores identity separately from mutable names and locations. */
internal class DocumentIndex(context: Context) : SQLiteOpenHelper(
    context, context.noBackupFilesDir.resolve("drive-documents.db").absolutePath, null, 1,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE scope (slot INTEGER PRIMARY KEY, root TEXT NOT NULL, account TEXT)")
        db.execSQL("CREATE TABLE document (id TEXT PRIMARY KEY, remote TEXT NOT NULL UNIQUE, parent TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown index version")

    @Synchronized
    fun root(): String = scope()?.root ?: newScope(null)

    @Synchronized
    fun bind(accountId: String): String {
        val account = digestKey(accountId)
        val current = scope()
        if (current == null || current.account != null && current.account != account) return newScope(account)
        if (current.account == null) writableDatabase.update("scope", ContentValues().apply {
            put("account", account)
        }, "slot = 1", null)
        return current.root
    }

    @Synchronized
    fun records(root: String, parent: String, children: List<String>): Map<String, String> {
        requireRoot(root)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = children.associateWith { remote ->
                val candidate = UUID.randomUUID().toString()
                val inserted = db.insertWithOnConflict("document", null, ContentValues().apply {
                    put("id", candidate)
                    put("remote", remote)
                    put("parent", parent)
                }, SQLiteDatabase.CONFLICT_IGNORE)
                if (inserted != -1L) candidate
                else {
                    val existing = byRemote(remote) ?: error("Document index conflict")
                    if (existing.parent != parent) updateParent(remote, parent)
                    existing.id
                }
            }
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun document(root: String, id: String): IndexedDocument {
        requireRoot(root)
        if (id == root) return IndexedDocument(root, ROOT_ID, null)
        return lookup("id", id) ?: throw FileNotFoundException("Das Dokument gehört nicht zur aktuellen Sitzung.")
    }

    @Synchronized
    fun account(root: String): String {
        val current = scope()
        return current?.account?.takeIf { current.root == root }
            ?: throw FileNotFoundException("Die gCloud-Sitzung wurde gewechselt.")
    }

    @Synchronized
    fun parent(root: String, document: IndexedDocument): IndexedDocument? {
        requireRoot(root)
        val parent = document.parent ?: return null
        return if (parent == ROOT_ID) IndexedDocument(root, ROOT_ID, null) else byRemote(parent)
    }

    @Synchronized
    fun folderPath(root: String, remote: String): List<String>? {
        requireRoot(root)
        val children = linkedSetOf<String>()
        var current = remote
        while (current != ROOT_ID) {
            if (!children.add(current)) return null
            current = byRemote(current)?.parent ?: return null
        }
        return listOf(ROOT_ID) + children.toList().asReversed()
    }

    @Synchronized
    fun move(remote: String, parent: String) = updateParent(remote, parent)

    @Synchronized
    fun notificationIds(vararg remote: String): List<String> {
        val root = scope()?.root ?: return emptyList()
        return remote.distinct().mapNotNull { if (it == ROOT_ID) root else byRemote(it)?.id }
    }

    @Synchronized
    fun clear() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("document", null, null)
            db.delete("scope", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun updateParent(remote: String, parent: String) {
        writableDatabase.update("document", ContentValues().apply {
            put("parent", parent)
        }, "remote = ?", arrayOf(remote))
    }

    private fun requireRoot(root: String) {
        if (scope()?.root != root) throw FileNotFoundException("Die gCloud-Sitzung wurde gewechselt.")
    }

    private fun byRemote(remote: String) = lookup("remote", remote)

    private fun lookup(column: String, value: String): IndexedDocument? =
        readableDatabase.query("document", arrayOf("id", "remote", "parent"), "$column = ?", arrayOf(value),
            null, null, null).use {
            if (it.moveToFirst()) IndexedDocument(it.getString(0), it.getString(1), it.getString(2)) else null
        }

    private data class Scope(val root: String, val account: String?)

    private fun scope(): Scope? =
        readableDatabase.rawQuery("SELECT root, account FROM scope WHERE slot = 1", null).use {
            if (it.moveToFirst()) Scope(it.getString(0), it.getString(1)) else null
        }

    private fun newScope(account: String?): String {
        val root = UUID.randomUUID().toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("document", null, null)
            db.replaceOrThrow("scope", null, ContentValues().apply {
                put("slot", 1)
                put("root", root)
                put("account", account)
            })
            db.setTransactionSuccessful()
            return root
        } finally {
            db.endTransaction()
        }
    }
}

internal data class IndexedDocument(val id: String, val remote: String, val parent: String?)

internal fun digestKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
