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

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends every new screenshot to the peers as an image clip.
 *
 * A screenshot never touches the clipboard, so the IME bridge cannot see it.
 * The file lands in `Pictures/Screenshots` of MediaStore instead, and Android
 * only exposes that folder with media read access: without the permission the
 * watcher stays inert instead of failing loudly.
 *
 * The last handled `_ID` is persisted, so a restart resumes where it stopped
 * without re-sending the whole gallery.
 */
class ScreenshotWatcher(
    private val context: Context,
    private val clipboard: ClipboardService,
    private val sync: ClipboardSync,
    private val blobs: BlobStore,
    private val maxBytes: Long,
    private val scope: CoroutineScope
) : AutoCloseable {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val busy = AtomicBoolean(false)
    private var registered = false

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            drainAsync()
        }
    }

    /** Registers the observer; returns false when media access was not granted. */
    fun register(): Boolean {
        if (registered) return true
        if (!hasMediaAccess()) {
            Log.i(TAG, "screenshot watcher inert: no media read permission")
            return false
        }
        return runCatching {
            if (!prefs.contains(KEY_LAST_ID)) {
                prefs.edit().putLong(KEY_LAST_ID, highestImageId()).apply()
            }
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            registered = true
            // A screenshot taken while the app was dead is still above the
            // persisted id, so catch up instead of waiting for the next one.
            drainAsync()
            true
        }.getOrElse {
            Log.w(TAG, "could not observe MediaStore: ${it.message}")
            false
        }
    }

    fun hasMediaAccess(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun drainAsync() {
        if (!busy.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                drain()
            } catch (error: Throwable) {
                Log.w(TAG, "screenshot drain failed: ${error.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    private fun drain() {
        var last = prefs.getLong(KEY_LAST_ID, 0L)
        for (image in imagesAfter(last)) {
            if (!looksLikeScreenshot(image)) continue
            last = maxOf(last, image.id)
            prefs.edit().putLong(KEY_LAST_ID, last).apply()
            publish(image)
        }
    }

    private fun publish(image: ImageRow) {
        val bytes = runCatching {
            context.contentResolver.openInputStream(image.uri)?.use { it.readBytes() }
        }.getOrNull() ?: return
        if (bytes.size.toLong() > maxBytes) {
            Log.i(TAG, "screenshot ${image.name} ignored: ${bytes.size} bytes over the ceiling")
            return
        }
        val blobId = blobs.put(bytes).getOrNull() ?: return
        val item = ClipboardItemDto(
            kind = ClipboardService.KIND_IMAGE,
            blobId = blobId,
            fileName = image.name,
            mimeType = image.mime.ifBlank { "image/png" },
            sizeBytes = bytes.size.toLong()
        )
        val response = clipboard.publish(item)
        if (response.stored) {
            sync.publishToPeers(response.item)
            Log.i(TAG, "screenshot ${image.name} published")
        }
    }

    private fun imagesAfter(lastId: Long): List<ImageRow> {
        val resolver = context.contentResolver
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.MIME_TYPE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Images.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                add(MediaStore.Images.Media.DATA)
            }
        }.toTypedArray()
        val rows = mutableListOf<ImageRow>()
        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media._ID} > ?",
                arrayOf(lastId.toString()),
                "${MediaStore.Images.Media._ID} ASC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val pathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                } else {
                    @Suppress("DEPRECATION")
                    cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    rows += ImageRow(
                        id = id,
                        name = cursor.getString(nameColumn).orEmpty(),
                        mime = cursor.getString(mimeColumn).orEmpty(),
                        folder = cursor.getString(pathColumn).orEmpty(),
                        uri = Uri.withAppendedPath(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString()
                        )
                    )
                }
            }
        }.onFailure { Log.w(TAG, "MediaStore query failed: ${it.message}") }
        return rows
    }

    private fun highestImageId(): Long {
        val resolver = context.contentResolver
        return runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                null,
                null,
                "${MediaStore.Images.Media._ID} DESC"
            )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
        }.getOrDefault(0L)
    }

    private fun looksLikeScreenshot(image: ImageRow): Boolean {
        val haystack = "${image.folder}/${image.name}".lowercase()
        return haystack.contains("screenshot") || haystack.contains("captura de tela") ||
            haystack.contains("captura_de_tela")
    }

    override fun close() {
        if (!registered) return
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        registered = false
    }

    private data class ImageRow(
        val id: Long,
        val name: String,
        val mime: String,
        val folder: String,
        val uri: Uri
    )

    private companion object {
        const val TAG = "AtenaScreenshots"
        const val PREFS = "atena_screenshots"
        const val KEY_LAST_ID = "lastId"
    }
}
