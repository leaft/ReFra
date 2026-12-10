/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A complete, short-lived listing per directory. An incomplete listing never supplies matches. */
internal class PikPakDirectoryIndex(
    private val fetch: suspend (String) -> List<PikPakItem>,
    private val nowMs: () -> Long,
    private val maxAgeMs: Long = 60_000L
) {
    private data class Snapshot(
        val items: Map<String, List<PikPakItem>>,
        val atMs: Long,
        val generation: Long
    )

    private val generation = AtomicLong()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    private suspend fun listing(id: String, force: Boolean): Snapshot =
        locks.getOrPut(id) { Mutex() }.withLock {
            val currentGeneration = generation.get()
            if (!force) {
                snapshots[id]?.takeIf {
                    it.generation == currentGeneration && nowMs() - it.atMs < maxAgeMs
                }?.let { return@withLock it }
            }
            snapshots.remove(id)
            Snapshot(fetch(id).groupBy(PikPakItem::name), nowMs(), currentGeneration).also {
                if (generation.get() != currentGeneration) {
                    throw IOException("PikPak listing was invalidated while refreshing")
                }
                snapshots[id] = it
            }
        }

    suspend fun atPath(path: String, fresh: Boolean = false): PikPakItem? {
        val parts = path.trim('/').split('/')
        require(parts.all { it.isNotEmpty() && it != "." && it != ".." })
        var parent = ""
        for (part in parts.dropLast(1)) {
            val cached = listing(parent, false).items[part].orEmpty()
            val entries = if (cached.isEmpty() && fresh) {
                listing(parent, true).items[part].orEmpty()
            } else cached
            if (entries.isEmpty()) return null
            // Match rclone's completed-directory lookup. A repeated record (for
            // example with a different preview URL) is still the same directory ID.
            val folders = entries.filter { it.isFolder && it.phase == "PHASE_TYPE_COMPLETE" }
                .distinctBy(PikPakItem::id)
            if (folders.isEmpty()) throw IOException("PikPak target path is not a completed folder")
            if (folders.size > 1) throw IOException("Ambiguous PikPak folder (${folders.size} distinct completed folders)")
            parent = folders.single().id
        }
        val files = listing(parent, fresh).items[parts.last()].orEmpty()
        if (files.size > 1) throw IOException("Ambiguous PikPak file")
        return files.singleOrNull()
    }

    fun invalidate() {
        generation.incrementAndGet()
        snapshots.clear()
    }
}


/** A successful transfer is not a backup until the destination lists the same completed bytes. */
internal suspend fun ensurePikPakBackup(
    index: PikPakDirectoryIndex,
    path: String,
    size: Long,
    gcid: String,
    uploadWithoutOverwrite: suspend () -> Unit
) {
    val existing = index.atPath(path)
    if (existing != null) {
        if (!existing.matches(size, gcid)) {
            throw IOException("PikPak target already has a conflicting or unfinished file")
        }
        return
    }
    uploadWithoutOverwrite()
    val confirmed = index.atPath(path, fresh = true)
    if (confirmed?.matches(size, gcid) != true) {
        throw IOException("PikPak has not confirmed the uploaded GCID")
    }
}
