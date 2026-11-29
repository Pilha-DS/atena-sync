/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement

/**
 * Thin helpers over Android's native [SQLiteDatabase].
 * [Row] uses 1-based indexes to match the JDBC call sites shared with desktop.
 */
internal class Row(private val cursor: Cursor) {
    fun getString(index: Int): String =
        if (cursor.isNull(index - 1)) "" else cursor.getString(index - 1) ?: ""

    fun getLong(index: Int): Long = cursor.getLong(index - 1)

    fun getInt(index: Int): Int = cursor.getInt(index - 1)

    fun getString(column: String): String {
        val i = cursor.getColumnIndex(column)
        if (i < 0 || cursor.isNull(i)) return ""
        return cursor.getString(i) ?: ""
    }

    fun getLong(column: String): Long {
        val i = cursor.getColumnIndex(column)
        return if (i < 0 || cursor.isNull(i)) 0L else cursor.getLong(i)
    }

    fun getInt(column: String): Int {
        val i = cursor.getColumnIndex(column)
        return if (i < 0 || cursor.isNull(i)) 0 else cursor.getInt(i)
    }

    fun getObject(column: String): Any? {
        val i = cursor.getColumnIndex(column)
        if (i < 0 || cursor.isNull(i)) return null
        return when (cursor.getType(i)) {
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
            Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
            Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
            else -> null
        }
    }
}

internal fun SQLiteDatabase.execute(sql: String, vararg args: Any?): Int {
    compileStatement(sql).use { statement ->
        bindArgs(statement, args)
        return statement.executeUpdateDelete()
    }
}

internal fun <T> SQLiteDatabase.query(sql: String, vararg args: Any?, map: (Row) -> T): T? {
    rawQuery(sql, stringArgs(args)).use { cursor ->
        return if (cursor.moveToFirst()) map(Row(cursor)) else null
    }
}

internal fun <T> SQLiteDatabase.queryList(sql: String, vararg args: Any?, map: (Row) -> T): List<T> {
    rawQuery(sql, stringArgs(args)).use { cursor ->
        return buildList {
            while (cursor.moveToNext()) add(map(Row(cursor)))
        }
    }
}

internal fun Boolean.toInt(): Int = if (this) 1 else 0

private fun stringArgs(args: Array<out Any?>): Array<String> =
    Array(args.size) { i ->
        when (val value = args[i]) {
            null -> ""
            is Boolean -> if (value) "1" else "0"
            else -> value.toString()
        }
    }

private fun bindArgs(statement: SQLiteStatement, args: Array<out Any?>) {
    args.forEachIndexed { index, value ->
        val i = index + 1
        when (value) {
            null -> statement.bindNull(i)
            is Boolean -> statement.bindLong(i, if (value) 1L else 0L)
            is Int -> statement.bindLong(i, value.toLong())
            is Long -> statement.bindLong(i, value)
            is Float -> statement.bindDouble(i, value.toDouble())
            is Double -> statement.bindDouble(i, value)
            is ByteArray -> statement.bindBlob(i, value)
            else -> statement.bindString(i, value.toString())
        }
    }
}
