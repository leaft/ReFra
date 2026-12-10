/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** The cache is keyed by a content SHA-1, not by a mutable filename or an album. */
internal class PikPakDigestCache(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "pikpak-digests.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE digests (sha1 TEXT NOT NULL, size INTEGER NOT NULL, gcid TEXT NOT NULL, PRIMARY KEY (sha1, size))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun get(sha1: String, size: Long): String? = readableDatabase.rawQuery(
        "SELECT gcid FROM digests WHERE sha1 = ? AND size = ?",
        arrayOf(sha1, size.toString())
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    fun put(sha1: String, size: Long, gcid: String) {
        val row = ContentValues().apply {
            put("sha1", sha1)
            put("size", size)
            put("gcid", gcid)
        }
        writableDatabase.insertWithOnConflict("digests", null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
