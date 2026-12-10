/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import com.dot.gallery.cloud.webdav.data.api.WebDavResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavLibraryScanTest {
    @Test
    fun scansOverlappingRootsOnceAndHandlesDeepFoldersAndUnorderedResponses() {
        val roots = listOf("Pictures", "/Pictures/Twitter/")
        val paths = listOf("Pictures", "Pictures/Twitter", "Pictures/Twitter/a",
            "Pictures/Twitter/a/b", "Pictures/Twitter/a/b/c", "Pictures/Twitter/a/b/c/d")
        val wanted = "${paths.last()}/photo.jpg"
        val requests = mutableListOf<String>()
        val scan = walkWebDavLibrary(roots, { it }, { it.href.endsWith(".jpg") }) { folder ->
            requests += folder
            val child = paths.getOrNull(paths.indexOf(folder) + 1)
            listOf(
                if (child == null) WebDavResource(wanted) else WebDavResource(child, isCollection = true),
                WebDavResource(folder, isCollection = true)
            )
        }
        assertTrue(scan.complete)
        assertEquals(paths, requests)
        assertEquals(listOf(wanted), scan.files.map { it.href })
    }

    @Test
    fun returnsPartialResultsButDisablesReconciliationWhenAnyListingFails() {
        val scan = walkWebDavLibrary(listOf(""), { it }, { true }) { folder ->
            if (folder.isEmpty()) listOf(
                WebDavResource("a.jpg"), WebDavResource("broken", isCollection = true)
            ) else null
        }
        assertFalse(scan.complete)
        assertEquals(listOf("a.jpg"), scan.files.map { it.href })
    }
}
