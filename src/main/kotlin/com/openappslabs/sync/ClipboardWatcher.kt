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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/**
 * Mirrors the desktop clipboard into [ClipboardService] and back.
 *
 * Wayland: `wl-paste --watch` runs a small generated script that drops the
 * payload in a spool directory; the daemon consumes it. This avoids reading a
 * 20 MB image on a timer while still reacting immediately to a copy.
 * X11: plain polling of `xclip`, which has no watch mode.
 *
 * Two guards keep two daemons from volleying one entry forever:
 * [recentlyApplied] remembers the hashes this process wrote, and
 * [ClipboardService.publish] refuses content identical to the newest row.
 *
 * Headless servers never start this: no display means no clipboard.
 */
class ClipboardWatcher(
    private val dataDir: Path,
    private val clipboard: ClipboardService,
    private val blobs: BlobStore,
    private val config: Config,
    private val scope: CoroutineScope,
    private val onLocalItem: (ClipboardItemDto) -> Unit = {}
) : ClipboardApplier {
    private val log = LoggerFactory.getLogger(ClipboardWatcher::class.java)

    private val spool: Path = dataDir.resolve("clipboard-spool")
    private val runtimeDir: Path = dataDir.resolve("clipboard-out")

    /**
     * Where files pulled from a peer are written. The operator has to be able to attach or drag
     * them, and the daemon spool is hidden, so they land in `~/Downloads/atena-recebidos`.
     * Systems without `~/Downloads` keep the old spool behaviour.
     */
    private val receivedDir: Path = run {
        val downloads = Paths.get(System.getProperty("user.home"), "Downloads")
        if (Files.isDirectory(downloads)) downloads.resolve("atena-recebidos") else runtimeDir
    }
    private val applied = LinkedHashMap<String, Long>()
    private val backend: Backend

    private var captureJob: Job? = null
    private var consumeJob: Job? = null
    private var watchProcess: Process? = null
    private var lastX11Hash = ""
    private val running = AtomicBoolean(false)

    /** Opt-out for the sensitive-content filter; off by default on purpose. */
    private val allowSensitive: Boolean =
        System.getenv("ATENA_CLIPBOARD_ALLOW_SENSITIVE").orEmpty().trim() == "1"

    init {
        val wayland = !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
        val x11 = !System.getenv("DISPLAY").isNullOrBlank()
        backend = when {
            wayland && hasTool("wl-paste") && hasTool("wl-copy") -> Backend.WAYLAND
            x11 && hasTool("xclip") -> Backend.X11
            else -> Backend.NONE
        }
    }

    val available: Boolean get() = backend != Backend.NONE

    fun start() {
        if (!config.clipboardEnabled) {
            log.info("clipboard sync disabled by configuration")
            return
        }
        if (backend == Backend.NONE) {
            log.info("clipboard sync inert: no display, or wl-clipboard/xclip missing")
            return
        }
        if (!running.compareAndSet(false, true)) return
        Files.createDirectories(spool)
        Files.createDirectories(runtimeDir)
        log.info("clipboard sync via {}", backend)

        captureJob = scope.launch(Dispatchers.IO) {
            when (backend) {
                Backend.WAYLAND -> watchWayland()
                Backend.X11 -> pollX11()
                Backend.NONE -> Unit
            }
        }
        consumeJob = scope.launch(Dispatchers.IO) {
            consumeSpool()
        }
    }

    fun stop() {
        running.set(false)
        captureJob?.cancel()
        captureJob = null
        consumeJob?.cancel()
        consumeJob = null
        runCatching { watchProcess?.destroy() }
        watchProcess = null
    }

    /** Writes a remote item into the local clipboard and suppresses the echo. */
    override fun applyRemote(item: ClipboardItemDto): Boolean {
        if (backend == Backend.NONE) return false
        if (item.skipped) return false
        val mime = item.mimeType.ifBlank { defaultMime(item.kind) }
        val payload = when (item.kind) {
            ClipboardService.KIND_TEXT -> item.text.toByteArray(Charsets.UTF_8)
            else -> {
                if (item.kind == ClipboardService.KIND_FILES) {
                    null // the file list below needs the paths, not the bytes
                } else {
                    val blobId = item.fileBlobs().firstOrNull()?.blobId.orEmpty()
                    val file = blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) }
                    if (file == null) {
                        log.debug("clipboard item {} lost its blob", item.itemId)
                        return false
                    }
                    Files.readAllBytes(file)
                }
            }
        }

        var written = payload
        if (item.kind == ClipboardService.KIND_FILES) {
            if (!writeFilesClipboard(item)) return false
        } else {
            val raw = payload ?: return false
            // A screenshot is usually JPEG on the phone, and most desktop apps
            // only accept image/png when pasting. Offer what they ask for.
            val (data, type) = if (item.kind == ClipboardService.KIND_IMAGE) {
                toPng(raw, mime)
            } else raw to mime
            if (!writeClipboard(data, type)) return false
            written = data
        }

        // Suppress the echo by the bytes actually written, which for a converted
        // image differ from the received payload.
        val key = written?.let { hash(it) } ?: item.blobId
        remember(key)
        log.debug("applied remote clipboard item {} ({})", item.itemId, item.kind)
        return true
    }

    // --- capture ------------------------------------------------------------

    private suspend fun watchWayland() {
        val script = spool.resolve("capture.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            # Generated by atena-sync. $1 is the spool directory.
            dir="${'$'}1"
            mkdir -p "${'$'}dir"
            base="${'$'}dir/$(date +%s%N)-${'$'}${'$'}"
            cat > "${'$'}base.bin" || exit 0
            wl-paste --list-types 2>/dev/null > "${'$'}base.types" || true
            exit 0
            """.trimIndent()
        )
        script.toFile().setExecutable(true)

        while (scope.isActive && running.get()) {
            try {
                val process = ProcessBuilder(
                    "wl-paste", "--watch", script.toString(), spool.toString()
                )
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
                watchProcess = process
                process.waitFor()
                log.debug("wl-paste --watch exited with {}", process.exitValue())
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (error: Throwable) {
                log.warn("wl-paste --watch failed: {}", error.message)
            }
            if (!scope.isActive || !running.get()) return
            delay(3_000)
        }
    }

    private suspend fun pollX11() {
        while (scope.isActive && running.get()) {
            runCatching {
                val bytes = run("xclip", "-selection", "clipboard", "-o")
                if (bytes.isNotEmpty()) {
                    val sum = hash(bytes)
                    if (sum != lastX11Hash) {
                        lastX11Hash = sum
                        if (!isSuppressed(sum)) {
                            if (x11Sensitive()) {
                                log.debug("clipboard item skipped: marked sensitive")
                            } else {
                                publishCaptured(bytes, listOf("text/plain"), "")
                            }
                        }
                    }
                }
            }.onFailure { log.debug("xclip poll failed: {}", it.message) }
            delay(700)
        }
    }

    private suspend fun consumeSpool() {
        while (scope.isActive && running.get()) {
            runCatching { drainSpool() }
                .onFailure { log.debug("clipboard spool drain failed: {}", it.message) }
            delay(300)
        }
    }

    private fun drainSpool() {
        val files = Files.list(spool).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".bin") }
                .toList()
        }
        for (bin in files) {
            val meta = bin.resolveSibling(bin.fileName.toString().removeSuffix(".bin") + ".types")
            val types = if (Files.exists(meta)) runCatching {
                Files.readAllLines(meta).filter { it.isNotBlank() }.map { it.trim() }
            }.getOrDefault(emptyList()) else emptyList()
            val sensitive = isSensitiveTypes(types)
            val bytes = runCatching { Files.readAllBytes(bin) }.getOrNull()
            val original = originalName(bin, types)
            runCatching { Files.deleteIfExists(bin) }
            runCatching { Files.deleteIfExists(meta) }
            if (sensitive) {
                // Never store, never send: a password is not clipboard history.
                log.debug("clipboard item skipped: marked sensitive by the source app")
                continue
            }
            if (bytes == null || bytes.isEmpty()) continue
            val sum = hash(bytes)
            if (isSuppressed(sum)) continue
            publishCaptured(bytes, types, original)
        }
    }

    /**
     * Password managers flag the clipboard so no other app keeps a copy:
     * KDE/Plasma advertises `x-kde-passwordManagerHint` with the value `secret`.
     * The value is not read: an app only publishes that target for this reason,
     * and one extra `wl-paste` call inside the watch handler can stall capture.
     * `ATENA_CLIPBOARD_ALLOW_SENSITIVE=1` restores the old behaviour.
     */
    private fun isSensitiveTypes(types: List<String>): Boolean {
        if (allowSensitive) return false
        return types.any { it.lowercase() in SENSITIVE_TYPES }
    }

    /** Turns a captured payload into a stored item and shares it with peers. */
    private fun publishCaptured(bytes: ByteArray, types: List<String>, originalName: String) {
        if (clipboard.isPaused()) return
        val lower = types.map { it.lowercase() }
        val text = String(bytes, Charsets.UTF_8)
        // `wl-paste --watch` hands over the preferred MIME, which for a file
        // copy from Dolphin is the plain-text path even when the clipboard also
        // offers text/uri-list. The payload itself tells us it is a file list.
        val fileCopy = lower.any { it == "text/uri-list" } || looksLikeFileList(text)
        val kind = when {
            fileCopy -> ClipboardService.KIND_FILES
            lower.any { it.startsWith("image/") } && !lower.any { it.startsWith("text/plain") } ->
                ClipboardService.KIND_IMAGE
            else -> ClipboardService.KIND_TEXT
        }
        val mime = when (kind) {
            ClipboardService.KIND_FILES -> "text/uri-list"
            ClipboardService.KIND_IMAGE -> lower.firstOrNull { it.startsWith("image/") } ?: "image/png"
            else -> lower.firstOrNull { it.startsWith("text/") } ?: "text/plain"
        }

        if (kind == ClipboardService.KIND_TEXT) {
            remember(hash(bytes))
            val item = ClipboardItemDto(kind = kind, text = text, mimeType = mime)
            val response = clipboard.publish(item)
            if (response.stored) onLocalItem(response.item)
            return
        }

        // The uri-list only carries paths: what has to travel is the file.
        val source = if (kind == ClipboardService.KIND_FILES) firstFile(text) else null
        val payload = source?.let { path -> runCatching { Files.readAllBytes(path) }.getOrNull() } ?: bytes
        val name = source?.fileName?.toString()?.takeIf { it.isNotBlank() }
            ?: originalName.ifBlank { guessName(mime) }
        val payloadMime = source?.let { probeMime(it) } ?: mime
        val tooBig = payload.size.toLong() > config.clipboardMaxBytes

        val item = if (tooBig) {
            ClipboardItemDto(
                kind = kind,
                fileName = name,
                mimeType = payloadMime,
                sizeBytes = payload.size.toLong(),
                skipped = true
            )
        } else {
            val id = blobs.put(payload).getOrElse {
                log.warn("could not store clipboard blob: {}", it.message)
                return
            }
            ClipboardItemDto(
                kind = kind,
                blobId = id,
                fileName = name,
                mimeType = payloadMime,
                sizeBytes = payload.size.toLong()
            )
        }
        remember(hash(bytes))
        val response = clipboard.publish(item)
        if (response.stored) onLocalItem(response.item)
    }

    // --- write side ---------------------------------------------------------

    private fun writeClipboard(bytes: ByteArray, mime: String): Boolean {
        val command = when (backend) {
            Backend.WAYLAND -> listOf("wl-copy", "--type", mime)
            Backend.X11 -> listOf("xclip", "-selection", "clipboard", "-t", mime, "-i")
            Backend.NONE -> return false
        }
        return runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.outputStream.use { it.write(bytes) }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return false
            }
            process.exitValue() == 0
        }.getOrElse {
            log.warn("could not write the clipboard: {}", it.message)
            false
        }
    }

    /** A file copy arrives as a uri-list; the first readable file becomes a blob. */
    /**
     * Writes every file of the item into the received folder and offers them as
     * one `text/uri-list`, so a multi-file copy pastes together on the desktop.
     * A name repeated inside the same batch gets a ` (n)` suffix instead of
     * overwriting its sibling; across batches the same name is reused, which is
     * what pasting the same file twice should do.
     */
    private fun writeFilesClipboard(item: ClipboardItemDto): Boolean {
        Files.createDirectories(receivedDir)
        val payloads = item.fileBlobs()
        if (payloads.isEmpty()) return false
        val used = mutableSetOf<String>()
        val uris = mutableListOf<String>()
        for (blob in payloads) {
            val file = blob.blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) } ?: return false
            val name = uniqueName(blob.fileName.ifBlank { "atena-clipboard" }, used)
            used += name
            val target = receivedDir.resolve(name)
            Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            uris += target.toUri().toString()
        }
        return writeClipboard(uris.joinToString("\n").toByteArray(Charsets.UTF_8), "text/uri-list")
    }

    private fun uniqueName(name: String, used: Set<String>): String {
        val safe = name.replace('/', '_')
        if (safe !in used) return safe
        val dot = safe.lastIndexOf('.')
        val base = if (dot > 0) safe.substring(0, dot) else safe
        val extension = if (dot > 0) safe.substring(dot) else ""
        var index = 1
        while ("$base ($index)$extension" in used) ++index
        return "$base ($index)$extension"
    }

    // --- helpers ------------------------------------------------------------

    /**
     * Screenshots arrive as JPEG, but paste targets on the desktop commonly ask
     * only for `image/png`. When the conversion fails the original bytes are
     * used, so nothing is lost.
     */
    private fun toPng(bytes: ByteArray, mime: String): Pair<ByteArray, String> {
        if (!mime.startsWith("image/") || mime.equals("image/png", ignoreCase = true)) {
            return bytes to mime
        }
        val image = runCatching {
            ImageIO.read(java.io.ByteArrayInputStream(bytes))
        }.getOrNull() ?: return bytes to mime
        val out = java.io.ByteArrayOutputStream()
        val encoded = runCatching { ImageIO.write(image, "png", out) }.getOrDefault(false)
        if (!encoded || out.size() == 0) return bytes to mime
        return out.toByteArray() to "image/png"
    }

    private fun remember(hash: String) {
        applied[hash] = System.currentTimeMillis()
        val cutoff = System.currentTimeMillis() - SUPPRESS_MS
        applied.entries.removeIf { it.value < cutoff }
    }

    private fun isSuppressed(hash: String): Boolean {
        val seen = applied[hash] ?: return false
        if (System.currentTimeMillis() - seen > SUPPRESS_MS) {
            applied.remove(hash)
            return false
        }
        return true
    }

    private fun run(vararg command: String): ByteArray {
        val process = ProcessBuilder(*command).redirectErrorStream(false).start()
        val bytes = process.inputStream.readBytes()
        process.waitFor(3, TimeUnit.SECONDS)
        return bytes
    }

    /** X11 has no `--watch` companion, so targets are read once per new copy. */
    private fun x11Sensitive(): Boolean {
        if (allowSensitive) return false
        val targets = runCatching {
            run("timeout", "1", "xclip", "-selection", "clipboard", "-o", "-t", "TARGETS")
        }.getOrNull()?.toString(Charsets.UTF_8).orEmpty()
        val declared = targets.lineSequence()
            .map { it.trim().lowercase() }
            .any { it in SENSITIVE_TYPES }
        if (!declared) return false
        val value = runCatching {
            run("timeout", "1", "xclip", "-selection", "clipboard", "-o", "-t", SENSITIVE_TARGET)
        }.getOrNull()?.toString(Charsets.UTF_8)?.trim()?.lowercase().orEmpty()
        return value.isEmpty() || value == "secret"
    }

    private fun originalName(bin: Path, types: List<String>): String {
        if (types.none { it.equals("text/uri-list", ignoreCase = true) }) return ""
        val text = runCatching { Files.readString(bin) }.getOrNull().orEmpty()
        return firstFile(text)?.fileName?.toString().orEmpty()
    }

    /** True when the whole payload is a list of local file URIs. */
    private fun looksLikeFileList(text: String): Boolean {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || lines.size > MAX_FILE_LINES) return false
        return lines.all { it.startsWith("file://") }
    }

    /** First readable local file named by a uri-list payload. */
    private fun firstFile(text: String): Path? = text.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("file://") }
        .mapNotNull { runCatching { Paths.get(java.net.URI(it)) }.getOrNull() }
        .firstOrNull { Files.isRegularFile(it) && Files.isReadable(it) }

    private fun probeMime(path: Path): String =
        runCatching { Files.probeContentType(path) }.getOrNull().orEmpty()
            .ifBlank { "application/octet-stream" }

    private fun guessName(mime: String): String {
        val extension = when {
            mime.contains("png") -> "png"
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("gif") -> "gif"
            mime.contains("webp") -> "webp"
            else -> "bin"
        }
        return "clipboard.$extension"
    }

    private fun defaultMime(kind: String): String = when (kind) {
        ClipboardService.KIND_IMAGE -> "image/png"
        ClipboardService.KIND_FILES -> "text/uri-list"
        else -> "text/plain"
    }

    private fun hasTool(name: String): Boolean =
        System.getenv("PATH").orEmpty().split(':').any { dir ->
            dir.isNotBlank() && Files.isExecutable(Paths.get(dir, name))
        }

    private fun hash(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private enum class Backend { WAYLAND, X11, NONE }

    companion object {
        /** A same-machine echo arrives within milliseconds; 10s is generous. */
        const val SUPPRESS_MS = 10_000L

        /** Above this a "file list" is text that happens to mention paths. */
        private const val MAX_FILE_LINES = 50

        /**
         * Clipboard targets that mean "do not keep or forward this". KDE/Plasma
         * and KeePassXC both use the `x-kde-passwordManagerHint` name.
         */
        private const val SENSITIVE_TARGET = "x-kde-passwordManagerHint"
        private val SENSITIVE_TYPES = setOf(
            "x-kde-passwordmanagerhint",
            "application/x-kde-passwordmanagerhint"
        )
    }
}
