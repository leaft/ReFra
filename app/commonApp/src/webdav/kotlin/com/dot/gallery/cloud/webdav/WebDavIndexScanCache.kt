/*
 * SPDX-FileCopyrightText: 2023-2026 IacobIacob01
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

/**
 * One directory-tree walk shared across the pages of a single index refresh.
 *
 * WebDAV has no server-side paging: enumerating the library is a recursive
 * PROPFIND walk that materialises every entry, so re-walking per page would
 * multiply the server load by the page count. Every refresh (prefetch, Sync
 * now, account sync) starts at page 0. Higher pages share its walk for the same
 * roots and connection. A backup-only sync can scan a different scope without
 * evicting the walk the full refresh still needs. Explicit page 0 always scans.
 * A sync triggered just after a listing can reuse the recent walk.
 */
internal class WebDavIndexScanCache<T>(
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L }
) {

    private data class Scope(val roots: List<String>, val connection: Any?)
    private data class Snapshot<T>(val result: T, val readAt: Long)

    private val cached = LinkedHashMap<Scope, Snapshot<T>>()
    private var generation = 0L

    @Synchronized
    fun invalidate() {
        generation++
        cached.clear()
    }

    /**
     * Returns the walk for [roots], scanning fresh on page 0, on a roots change,
     * or when no walk has been cached yet; otherwise reuses the cached walk.
     */
    fun scanForPage(page: Int, roots: List<String>, connection: Any? = null, scan: () -> T): T =
        getOrScan(Scope(roots.toList(), connection), if (page > 0) Long.MAX_VALUE else 0L, scan)

    fun scanForSync(roots: List<String>, connection: Any, scan: () -> T): T =
        getOrScan(Scope(roots.toList(), connection), SYNC_REUSE_MS, scan)

    private fun getOrScan(scope: Scope, maxAgeMs: Long, scan: () -> T): T {
        val initialGeneration = synchronized(this) {
            cached[scope]?.takeIf { monotonicMillis() - it.readAt < maxAgeMs }?.let { return it.result }
            generation
        }
        val fresh = scan()
        synchronized(this) {
            if (generation == initialGeneration) {
                cached.remove(scope)
                cached[scope] = Snapshot(fresh, monotonicMillis())
                if (cached.size > MAX_SCOPES) cached.remove(cached.keys.first())
            }
        }
        return fresh
    }

    private companion object {
        const val SYNC_REUSE_MS = 2_000L
        const val MAX_SCOPES = 2
    }
}
