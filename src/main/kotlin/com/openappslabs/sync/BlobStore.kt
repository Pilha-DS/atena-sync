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

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Content-addressed store for clipboard binaries (images, files).
 *
 * The file name is the sha256 of the content, so copying the same image twice
 * costs one copy on disk and nothing on the wire. Nothing here interprets the
 * bytes: the daemon is a bag of blobs, the peers decide what they mean.
 */
class BlobStore(dataDir: Path, private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES) {

    private val log = LoggerFactory.getLogger(BlobStore::class.java)
    val dir: Path = dataDir.resolve("blobs")

    /** Extra dynamic references (pending transfers, recoverable failures). */
    private val referenceProviders = java.util.concurrent.CopyOnWriteArrayList<() -> Set<String>>()

    /** Temp files currently being written must never be removed by GC. */
    private val activeParts = ConcurrentHashMap.newKeySet<String>()

    /** Last verified stat stamp per id; avoids rehashing unchanged files. */
    private val verifiedStamps = ConcurrentHashMap<String, Stamp>()

    private data class Stamp(
        val size: Long,
        val modifiedAtNanos: Long,
        val fileKey: Any?
    )

    fun addReferenceProvider(provider: () -> Set<String>) {
        referenceProviders += provider
    }

    init {
        Files.createDirectories(dir)
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Stores [bytes] and returns its id; [expectedId] is checked when given. */
    fun put(bytes: ByteArray, expectedId: String = ""): Result<String> = runCatching {
        val id = sha256(bytes)
        if (expectedId.isNotBlank() && !expectedId.equals(id, ignoreCase = true)) {
            error("sha256 mismatch: announced $expectedId, got $id")
        }
        val target = dir.resolve(id)
        // An existing file with the right name is not proof of the right
        // content: replace it when its hash no longer matches the id.
        if (!isIntact(id)) {
            val tmp = Files.createTempFile(dir, "blob-", ".part")
            val partName = tmp.fileName.toString()
            activeParts += partName
            try {
                Files.write(tmp, bytes)
                syncFile(tmp)
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw error
            } finally {
                activeParts.remove(partName)
            }
        }
        rememberVerified(id, target)
        id
    }

    fun path(id: String): Path? {
        if (!isValidId(id)) return null
        val file = dir.resolve(id.lowercase())
        return if (Files.isRegularFile(file)) file else null
    }

    fun exists(id: String): Boolean = path(id) != null

    /** Streams the file and checks that its SHA-256 still matches its id. */
    fun verify(id: String): Boolean {
        val key = id.lowercase()
        val file = path(key) ?: run {
            verifiedStamps.remove(key)
            return false
        }
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            val matches = actual.equals(key, ignoreCase = true)
            if (matches) rememberVerified(key, file) else verifiedStamps.remove(key)
            matches
        }.onFailure { verifiedStamps.remove(key) }.getOrDefault(false)
    }

    /**
     * Checks integrity using a cached file stamp. Unchanged files verified in
     * this process are not hashed again; a different size/mtime (or a missing
     * file) forces a fresh SHA-256 check and can never inherit old trust.
     */
    fun isIntact(id: String): Boolean {
        val key = id.lowercase()
        val file = path(key) ?: run {
            verifiedStamps.remove(key)
            return false
        }
        val stamp = stampOf(file) ?: return false
        val cached = verifiedStamps[key]
        if (cached != null && cached == stamp) return true
        return verify(key)
    }

    private fun stampOf(file: Path): Stamp? = runCatching {
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java)
        Stamp(attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS), attrs.fileKey())
    }.getOrNull()

    private fun rememberVerified(id: String, file: Path) {
        val key = id.lowercase()
        val stamp = stampOf(file)
        if (stamp != null) verifiedStamps[key] = stamp else verifiedStamps.remove(key)
    }

    /**
     * Streaming insert: hashes while writing to a temporary file, checks the
     * expected id, then atomically moves the validated file into place.
     */
    fun putStream(input: java.io.InputStream, expectedId: String = ""): Result<String> = runCatching {
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "blob-", ".part")
        val partName = tmp.fileName.toString()
        activeParts += partName
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            Files.newOutputStream(tmp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
            val id = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedId.isNotBlank() && !expectedId.equals(id, ignoreCase = true)) {
                error("sha256 mismatch: announced $expectedId, got $id")
            }
            // Flush the validated bytes before the atomic rename so a VERIFIED
            // state can never point at a file whose content was not durable.
            syncFile(tmp)
            val target = dir.resolve(id)
            if (isIntact(id)) {
                Files.deleteIfExists(tmp)
            } else {
                // Replace a corrupt pre-existing file with the validated bytes.
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            rememberVerified(id, target)
            id
        } catch (error: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw error
        } finally {
            activeParts.remove(partName)
        }
    }

    private fun syncFile(file: Path) {
        runCatching {
            java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
        }.onFailure { log.warn("could not fsync blob {}: {}", file.fileName, it.message) }
    }

    /** Drops the bytes of [id]; the caller already checked no name uses it. */
    fun remove(id: String) {
        if (!isValidId(id)) return
        verifiedStamps.remove(id.lowercase())
        runCatching { Files.deleteIfExists(dir.resolve(id.lowercase())) }
            .onFailure { log.warn("could not remove blob {}: {}", id, it.message) }
    }

    fun size(id: String): Long = path(id)?.let { Files.size(it) } ?: 0L

    fun totalBytes(): Long =
        runCatching {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
            }
        }.getOrDefault(0L)

    /**
     * Drops the least recently used blobs until the store fits [maxTotalBytes],
     * and also drops payloads that no item references anymore.
     * Called at startup and after every insert; a missing blob is re-fetched
     * from the peer that still has it.
     *
     * Um blob órfão só é apagado depois de [orphanGraceMs]: o histórico tem
     * um teto curto, então o payload de um item recém-podado pode ainda estar
     * sendo puxado por um par que estava offline. A carência cobre isso sem
     * deixar o disco crescer para sempre.
     */
    fun collect(
        referenced: Set<String> = emptySet(),
        orphanGraceMs: Long = DEFAULT_ORPHAN_GRACE_MS,
        now: Long = System.currentTimeMillis()
    ) {
        runCatching {
            val protected = referenced.toMutableSet()
            for (provider in referenceProviders) {
                runCatching { provider() }.getOrNull()?.let { protected += it }
            }
            val files = Files.list(dir).use { stream -> stream.toList() }
                .filter { Files.isRegularFile(it) }
                .map { it to Files.getLastModifiedTime(it).toMillis() }
                .sortedBy { it.second }
            var total = files.sumOf { Files.size(it.first) }
            for ((file, modified) in files) {
                val id = file.fileName.toString()
                if (id in activeParts) continue
                if (id in protected || id.substringBefore(".part") in protected) continue
                val orphanTooOld = now - modified >= orphanGraceMs
                if (!orphanTooOld && total <= maxTotalBytes) continue
                val size = Files.size(file)
                Files.deleteIfExists(file)
                verifiedStamps.remove(id.lowercase())
                total -= size
            }
        }.onFailure { log.warn("blob collection failed: {}", it.message) }
    }

    private fun isValidId(id: String): Boolean =
        id.length == 64 && id.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }

    companion object {
        /** 500 MiB of clipboard binaries is plenty for a rolling history. */
        const val DEFAULT_MAX_TOTAL_BYTES = 500L * 1024 * 1024

        /** Um dia de carência para o par que estava offline ainda conseguir puxar. */
        const val DEFAULT_ORPHAN_GRACE_MS = 24L * 60 * 60 * 1000
    }
}
