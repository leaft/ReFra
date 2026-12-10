/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import com.dot.gallery.cloud.webdav.data.api.WebDavResource

internal data class WebDavMediaScan(val files: List<WebDavResource>, val complete: Boolean)

/** Walk a Depth: 1 listing once per path, including overlapping configured roots. */
internal fun walkWebDavLibrary(
    roots: List<String>,
    relativePath: (String) -> String,
    isMedia: (WebDavResource) -> Boolean,
    loadFolder: (String) -> List<WebDavResource>?
): WebDavMediaScan {
    val pending = ArrayDeque(roots.map { it.trim('/') })
    val visited = mutableSetOf<String>()
    val files = linkedMapOf<String, WebDavResource>()
    var complete = true
    while (pending.isNotEmpty()) {
        val folder = pending.removeFirst()
        if (!visited.add(folder)) continue
        val resources = loadFolder(folder)
        if (resources == null) {
            complete = false
            continue
        }
        for (resource in resources) {
            val path = relativePath(resource.href).trim('/')
            if (path.isEmpty() || path == folder) continue
            // Depth: 1 should only return the collection itself and its immediate children.
            // Do not follow non-child collection links or cycle back through an ancestor.
            if (path.substringBeforeLast('/', "") != folder) {
                complete = false
                continue
            }
            if (resource.isCollection) {
                pending.addLast(path)
            } else if (isMedia(resource)) {
                files.putIfAbsent(path, resource)
            }
        }
    }
    return WebDavMediaScan(files.values.toList(), complete)
}
