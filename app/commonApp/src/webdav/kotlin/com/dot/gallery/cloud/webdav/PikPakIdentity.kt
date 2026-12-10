/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import java.io.InputStream
import java.io.IOException
import java.security.MessageDigest

/** PikPak hashes the concatenation of the SHA-1 digests of its size-dependent blocks. */
internal fun pikPakGcid(
    input: InputStream,
    size: Long,
    expectedSha1: String? = null,
    checkActive: () -> Unit = {}
): String {
    require(size >= 0)
    var blockSize = 256 * 1024
    while (size > blockSize.toLong() * 512 && blockSize < 2 * 1024 * 1024) {
        blockSize *= 2
    }
    val buffer = ByteArray(64 * 1024)
    val block = MessageDigest.getInstance("SHA-1")
    val entire = MessageDigest.getInstance("SHA-1")
    val sha1 = expectedSha1?.let { MessageDigest.getInstance("SHA-1") }
    var remaining = size
    while (remaining > 0) {
        var blockRemaining = minOf(blockSize.toLong(), remaining).toInt()
        while (blockRemaining > 0) {
            checkActive()
            val count = input.read(buffer, 0, minOf(buffer.size, blockRemaining))
            if (count <= 0) throw IOException("File changed while calculating GCID")
            block.update(buffer, 0, count)
            sha1?.update(buffer, 0, count)
            blockRemaining -= count
            remaining -= count
        }
        entire.update(block.digest())
    }
    if (input.read() != -1) throw IOException("File changed while calculating GCID")
    if (sha1 != null && !sha1.digest().toHex().equals(expectedSha1, ignoreCase = true)) {
        throw IOException("File changed between SHA-1 and GCID checks")
    }
    return entire.digest().toHex()
}

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

internal data class PikPakItem(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    val size: Long?,
    val gcid: String?,
    val phase: String?,
    val thumbnailUrl: String?
) {
    fun matches(size: Long, gcid: String): Boolean =
        !isFolder && phase == "PHASE_TYPE_COMPLETE" && this.size == size &&
            this.gcid?.equals(gcid, ignoreCase = true) == true
}
