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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Puts an item that arrived from the PC into the Android clipboard.
 *
 * Text is trivial. Binaries are staged as a `content://` URI backed by
 * MediaStore, whose URIs any app can open; the FileProvider cache copy is only
 * the fallback. WhatsApp and similar apps reject a foreign provider URI and show
 * "algo de errado com este arquivo", which is why MediaStore comes first.
 *
 * Notifications are sent from a background service, so on Android 13+ they
 * silently vanish until the user grants POST_NOTIFICATIONS; the clip itself
 * still lands.
 */
class AndroidClipboardApplier(
    private val context: Context,
    private val blobs: BlobStore
) : ClipboardApplier {

    /** `name:size` -> exported URI, so reapplying the same item does not duplicate. */
    private val exportedUris = java.util.Collections.synchronizedMap(
        mutableMapOf<String, android.net.Uri>()
    )

    override fun applyRemote(item: ClipboardItemDto): Boolean {
        if (item.skipped) return false
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        var staged: android.net.Uri? = null
        val clip = runCatching {
            when (item.kind) {
                ClipboardService.KIND_TEXT -> ClipData.newPlainText("Atena", item.text)
                else -> {
                    val payloads = item.fileBlobs()
                    if (payloads.isEmpty()) return false
                    val uris = payloads.map { blob ->
                        val path = blob.blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) }
                            ?: return false
                        val mime = blob.mimeType.ifBlank {
                            item.mimeType.ifBlank { "application/octet-stream" }
                        }
                        stage(path, blob.fileName, mime)
                    }
                    staged = uris.first()
                    val label = payloads.first().fileName.ifBlank { "Atena" }
                    ClipData.newUri(context.contentResolver, label, uris.first()).apply {
                        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                    }
                }
            }
        }.getOrElse {
            Log.w(TAG, "could not build clipboard item ${item.itemId}: ${it.message}")
            return false
        }
        runCatching { manager.setPrimaryClip(clip) }.onFailure {
            Log.w(TAG, "setPrimaryClip refused: ${it.message}")
            return false
        }
        Log.d(TAG, "clipboard <- ${item.kind} via ${staged ?: "text"}")
        notify(item, staged)
        return true
    }

    /**
     * Copies into the cache (the original blob may be collected) and exports to
     * MediaStore when possible, so the clipboard carries a URI that survives and
     * that other apps accept.
     */
    private fun stage(
        source: java.nio.file.Path,
        name: String,
        mime: String
    ): android.net.Uri {
        val dir = java.io.File(context.cacheDir, "atena-clip").apply { mkdirs() }
        val target = java.io.File(dir, name.ifBlank { "atena-clipboard" })
        Files.copy(source, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val exported = runCatching { exportToMediaStore(target, mime) }
            .onFailure { Log.w(TAG, "could not export ${target.name}: ${it.message}") }
            .getOrNull()
        return exported ?: FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", target
        )
    }

    /** Images land in Pictures/atena-recebidos, everything else in Downloads. */
    private fun exportToMediaStore(file: java.io.File, mime: String): android.net.Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val key = "${file.name}:${file.length()}"
        exportedUris[key]?.let { return it }
        val resolver = context.contentResolver
        val images = mime.startsWith("image/")
        val collection = if (images) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        existingUri(collection, file.name, file.length())?.let {
            exportedUris[key] = it
            return it
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (images) {
                    "${Environment.DIRECTORY_PICTURES}/atena-recebidos"
                } else {
                    "${Environment.DIRECTORY_DOWNLOADS}/atena-recebidos"
                }
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { output ->
                file.inputStream().use { it.copyTo(output) }
            } ?: throw java.io.IOException("MediaStore gave no stream for ${file.name}")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
        }.getOrElse {
            Log.w(TAG, "MediaStore insert failed for ${file.name}: ${it.message}")
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        check(written > 0) { "MediaStore did not confirm ${file.name}" }
        exportedUris[key] = uri
        return uri
    }

    private fun existingUri(
        collection: android.net.Uri,
        name: String,
        size: Long
    ): android.net.Uri? = runCatching {
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}=?",
            arrayOf(name, size.toString()),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                android.content.ContentUris.withAppendedId(collection, cursor.getLong(0))
            } else {
                null
            }
        }
    }.getOrNull()

    private fun notify(item: ClipboardItemDto, uri: android.net.Uri? = null) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Clipboard", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val preview = when (item.kind) {
                ClipboardService.KIND_TEXT -> item.text.take(120)
                ClipboardService.KIND_IMAGE -> item.fileName.ifBlank { "imagem copiada" }
                else -> item.fileName.ifBlank { "arquivo copiado" }
            }
            val builder = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentTitle("Copiado do ${item.originName.ifBlank { "PC" }}")
                .setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
                .setContentIntent(open)
                .setAutoCancel(true)
            // A file cannot be pasted into every app; sharing it is the way out.
            if (uri != null) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = item.mimeType.ifBlank { "application/octet-stream" }
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(send, "Enviar arquivo").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                builder.addAction(
                    android.R.drawable.ic_menu_share,
                    "Compartilhar",
                    PendingIntent.getActivity(
                        context,
                        1,
                        chooser,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            manager.notify(CLIP_NOTIFICATION_ID, builder.build())
        }.onFailure { Log.d(TAG, "clipboard notification skipped: ${it.message}") }
    }

    companion object {
        private const val TAG = "AtenaClipboard"
        private const val CHANNEL = "atena_clipboard"
        private const val CLIP_NOTIFICATION_ID = 4711
    }
}
