/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class PikPakSyncTest {
    @Test
    fun matchesKnownGcidVectorsAndChecksTheLocalRevision() {
        assertEquals(
            "0d3ced9bec10a777aec23ccc353a8c08a633045e",
            pikPakGcid("abc".byteInputStream(), 3, "a9993e364706816aba3e25717850c26c9cd0d89d")
        )
        val split = ByteArray(262_145) { 0xA5.toByte() }
        assertEquals("3cf476f2b02722cca96e6e703bbb286361cf2a5e", pikPakGcid(split.inputStream(), split.size.toLong()))
        assertThrows(IOException::class.java) { pikPakGcid("abc".byteInputStream(), 2) }
        assertThrows(IOException::class.java) { pikPakGcid("abc".byteInputStream(), 4) }
        assertThrows(IOException::class.java) { pikPakGcid("abc".byteInputStream(), 3, "different") }
        assertEquals(
            "da39a3ee5e6b4b0d3255bfef95601890afd80709",
            pikPakGcid(ByteArrayInputStream(byteArrayOf()), 0)
        )
    }

    @Test
    fun increasesBlockSizeAbove512BlocksWithoutBufferingAVideo() {
        val size = 134_217_729L
        val stream = object : InputStream() {
            var remaining = size
            override fun read(): Int = if (remaining == 0L) -1 else 0xa5.also { remaining-- }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0L) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                buffer.fill(0xa5.toByte(), offset, offset + count)
                remaining -= count
                return count
            }
        }
        assertEquals("d1b5e9e3488fab46300c3881d851028176f6f81d", pikPakGcid(stream, size))
    }

    @Test
    fun validatesSizePhaseAndContentAndRejectsWrongHosts() {
        val item = file("camera-a", "a.jpg")
        assertTrue(item.matches(3, "ABC"))
        assertFalse(item.matches(4, "abc"))
        assertFalse(item.matches(3, "other"))
        assertFalse(item.copy(phase = "PHASE_TYPE_RUNNING").matches(3, "abc"))
        assertFalse(item.copy(gcid = null).matches(3, "abc"))
        assertTrue(isPikPakWebDavUrl("https://dav.pikpak.ai/".toHttpUrl()))
        assertFalse(isPikPakWebDavUrl("https://dav.pikpak.ai.example/".toHttpUrl()))
        assertFalse(isPikPakWebDavUrl("http://dav.pikpak.ai/".toHttpUrl()))
    }

    @Test
    fun batchesPerFolderAndRefreshesOnlyRequestedFolder() = runBlocking {
        val requests = mutableListOf<String>()
        var time = 0L
        val index = PikPakDirectoryIndex({ id ->
            requests += id
            when (id) {
                "" -> listOf(folder("camera", "Camera"), folder("twitter", "Twitter"))
                "camera" -> listOf(file("camera-a", "a.jpg"), file("camera-b", "b.jpg"))
                "twitter" -> listOf(file("twitter-a", "a.jpg"))
                else -> error("unexpected folder")
            }
        }, { time }, 60)
        val first = async { index.atPath("Camera/a.jpg") }
        val second = async { index.atPath("Camera/b.jpg") }
        assertEquals("camera-a", first.await()?.id)
        assertEquals("camera-b", second.await()?.id)
        assertEquals(listOf("", "camera"), requests)
        assertEquals("twitter-a", index.atPath("Twitter/a.jpg")?.id)
        index.atPath("Camera/a.jpg", fresh = true)
        assertEquals(listOf("", "camera", "twitter", "camera"), requests)
        time += 61
        assertNull(index.atPath("Camera/missing.jpg"))
        assertEquals(listOf("", "camera"), requests.takeLast(2))
    }

    @Test
    fun failedListingAndDuplicateNamesNeverProduceAMatch() = runBlocking {
        var fail = true
        val index = PikPakDirectoryIndex({ id ->
            if (id == "") listOf(folder("camera", "Camera"))
            else if (fail) throw IOException("interrupted listing")
            else listOf(file("one", "duplicate.jpg"), file("two", "duplicate.jpg"))
        }, { 0L })
        assertTrue(runCatching { index.atPath("Camera/duplicate.jpg") }.exceptionOrNull() is IOException)
        fail = false
        val duplicate = runCatching { index.atPath("Camera/duplicate.jpg") }.exceptionOrNull()
        assertEquals("Ambiguous PikPak file", duplicate?.message)
    }

    @Test
    fun uploadsOnlyMissingTargetsAndRequiresACompletedPostUploadMatch() = runBlocking {
        var remote = listOf(
            file("existing", "same.jpg"),
            file("conflict", "changed.jpg").copy(gcid = "different"),
            file("pending", "waiting.jpg").copy(phase = "PHASE_TYPE_RUNNING")
        )
        val index = PikPakDirectoryIndex(
            { id -> if (id.isEmpty()) listOf(folder("camera", "Camera")) else remote },
            { 0L }
        )
        var transfers = 0
        ensurePikPakBackup(index, "Camera/same.jpg", 3, "abc") { transfers++ }
        assertEquals(0, transfers)
        for (name in listOf("changed.jpg", "waiting.jpg")) {
            assertTrue(runCatching {
                ensurePikPakBackup(index, "Camera/$name", 3, "abc") { transfers++ }
            }.exceptionOrNull() is IOException)
        }
        assertEquals(0, transfers)
        assertTrue(runCatching {
            ensurePikPakBackup(index, "Camera/new.jpg", 3, "abc") {
                transfers++
                remote += file("new", "new.jpg").copy(phase = "PHASE_TYPE_RUNNING")
            }
        }.exceptionOrNull() is IOException)
        remote = remote.map { if (it.id == "new") it.copy(phase = "PHASE_TYPE_COMPLETE") else it }
        index.invalidate()
        ensurePikPakBackup(index, "Camera/new.jpg", 3, "abc") { transfers++ }
        ensurePikPakBackup(index, "Camera/newer.jpg", 3, "abc") {
            transfers++
            remote += file("newer", "newer.jpg")
        }
        assertEquals(2, transfers)
    }

    @Test
    fun requestsPreviewSizeAndUsesEveryPageBeforeReturningMatches() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json("""{"files":[{"id":"one","name":"a.jpg","kind":"drive#file","size":"3","hash":"abc","phase":"PHASE_TYPE_COMPLETE","thumbnail_link":"https://preview.example/a"}],"next_page_token":"continue"}"""))
            server.enqueue(json("""{"files":[{"id":"two","name":"b.jpg","kind":"drive#file","size":3,"hash":"abc","phase":"PHASE_TYPE_COMPLETE"}]}"""))
            val api = PikPakApi(OkHttpClient(), "fixture", server.url("/drive/v1/files"))
            val files = api.list("camera")
            assertEquals(listOf("one", "two"), files.map { it.id })
            assertEquals("https://preview.example/a", files.first().thumbnailUrl)
            assertTrue(files.all { it.matches(3, "abc") })
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals("Bearer fixture", first.getHeader("Authorization"))
            assertEquals("SIZE_MEDIUM", first.requestUrl?.queryParameter("thumbnail_size"))
            assertEquals("continue", second.requestUrl?.queryParameter("page_token"))
        }
    }

    @Test
    fun partialApiFailureCannotReturnAnIncompleteIndex() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json("""{"files":[],"next_page_token":"continue"}"""))
            server.enqueue(MockResponse().setResponseCode(429))
            val api = PikPakApi(OkHttpClient(), "fixture", server.url("/drive/v1/files"))
            assertTrue(runCatching { api.list("camera") }.exceptionOrNull() is IOException)
        }
    }

    @Test
    fun repeatedFolderIdAndSameNameFileDoNotHideAVerifiableBackup() = runBlocking {
        val camera = folder("camera", "Camera")
        val index = PikPakDirectoryIndex({ id ->
            if (id.isEmpty()) listOf(
                camera,
                camera.copy(thumbnailUrl = "https://fixture.invalid/changed"),
                file("other-kind", "Camera"),
                folder("pending-camera", "Camera").copy(phase = "PHASE_TYPE_RUNNING")
            ) else listOf(file("backup", "a.jpg"))
        }, { 0L })

        assertEquals("backup", index.atPath("Camera/a.jpg")?.id)
    }

    @Test
    fun trulyDifferentCompletedDirectoriesAreStillAmbiguous() = runBlocking {
        val index = PikPakDirectoryIndex({ id ->
            check(id.isEmpty())
            listOf(folder("camera-1", "Camera"), folder("camera-2", "Camera"))
        }, { 0L })

        val failure = runCatching { index.atPath("Camera/a.jpg") }.exceptionOrNull()
        assertEquals("Ambiguous PikPak folder (2 distinct completed folders)", failure?.message)
    }

    @Test
    fun nativeMetadataUsesSessionProofAndSurfacesRejection() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json("""{"error":"captcha_invalid"}""").setResponseCode(400))
            val api = PikPakApi(
                OkHttpClient(), "access", server.url("/drive/v1/files"),
                requestHeaders = mapOf("X-Captcha-Token" to "proof", "X-Device-Id" to "device")
            )
            val error = runCatching { api.list("") }.exceptionOrNull() as PikPakApi.HttpStatus
            assertTrue(error.authenticationRejected)
            val request = server.takeRequest()
            assertEquals("Bearer access", request.getHeader("Authorization"))
            assertEquals("proof", request.getHeader("X-Captcha-Token"))
            assertEquals("device", request.getHeader("X-Device-Id"))
            assertEquals(null, request.requestUrl?.queryParameter("parent_id"))
        }
    }

    private fun file(id: String, name: String) =
        PikPakItem(id, name, false, 3, "abc", "PHASE_TYPE_COMPLETE", null)

    private fun folder(id: String, name: String) =
        PikPakItem(id, name, true, null, null, "PHASE_TYPE_COMPLETE", null)

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
