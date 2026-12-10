/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.dot.gallery.domain.model.Media
import com.dot.gallery.domain.util.getUri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

/**
 * A warm backup refresh only opens originals whose MediaStore revision changed.
 * Cleanup's final check bypasses this cache and reads the currently accessible file.
 */
internal object LocalBackupDigest {
    @Volatile private var database: DigestDatabase? = null

    suspend fun sha1(context: Context, media: Media, useCache: Boolean = true): String? {
        val uri = media.getUri()
        val revision = if (useCache) revision(context, uri) else null
        val db = if (revision != null) synchronized(this) {
            database ?: DigestDatabase(context.applicationContext).also { database = it }
        } else null
        if (db != null && revision != null) {
            runCatching { db.get(uri.toString(), revision) }.getOrNull()?.let { return it }
        }
        val digest = context.contentResolver.openInputStream(uri)?.use { input ->
            val message = MessageDigest.getInstance("SHA-1")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count == -1) break
                message.update(buffer, 0, count)
            }
            message.digest().joinToString("") { "%02x".format(it) }
        } ?: return null
        if (db != null && revision != null && revision(context, uri) == revision) {
            runCatching { db.put(uri.toString(), revision, digest) }
        }
        return digest
    }

    private fun revision(context: Context, uri: Uri): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || uri.authority != MediaStore.AUTHORITY) return null
        return runCatching {
            val columns = arrayOf(
                MediaStore.MediaColumns.VOLUME_NAME,
                MediaStore.MediaColumns.GENERATION_ADDED,
                MediaStore.MediaColumns.GENERATION_MODIFIED,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED
            )
            context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst() || columns.indices.any(cursor::isNull)) return@use null
                val version = MediaStore.getVersion(context, cursor.getString(0)) ?: return@use null
                (listOf(version) + (1..4).map(cursor::getString)).joinToString("|")
            }
        }.getOrNull()
    }

    private class DigestDatabase(context: Context) :
        SQLiteOpenHelper(context, "cloud-local-backup-digests.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE digests (uri TEXT PRIMARY KEY, revision TEXT NOT NULL, sha1 TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        fun get(uri: String, revision: String): String? = readableDatabase.rawQuery(
            "SELECT sha1 FROM digests WHERE uri = ? AND revision = ?", arrayOf(uri, revision)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

        fun put(uri: String, revision: String, sha1: String) {
            val row = ContentValues().apply {
                put("uri", uri)
                put("revision", revision)
                put("sha1", sha1)
            }
            writableDatabase.insertWithOnConflict("digests", null, row, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }
}
