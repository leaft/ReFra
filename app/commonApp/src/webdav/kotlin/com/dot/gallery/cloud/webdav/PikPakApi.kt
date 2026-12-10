/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.webdav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException

internal fun isPikPakWebDavUrl(url: HttpUrl?): Boolean =
    url?.isHttps == true && url.host in setOf("dav.pikpak.ai", "dav.mypikpak.com")

internal class PikPakApi(
    http: OkHttpClient,
    private val token: String,
    private val endpoint: HttpUrl = "https://api-drive.mypikpak.com/drive/v1/files".toHttpUrl(),
    private val requestHeaders: Map<String, String> = emptyMap()
) {
    class HttpStatus(val status: Int, captchaRejected: Boolean) :
        IOException("PikPak directory listing returned HTTP $status" +
            if (captchaRejected) " (session verification rejected)" else "") {
        val authenticationRejected = status == 401 || status == 403 || captchaRejected
    }
    private val authenticated = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val previews = http.newBuilder().followSslRedirects(false).build()

    suspend fun list(folderId: String): List<PikPakItem> = runInterruptible(Dispatchers.IO) {
        val items = mutableListOf<PikPakItem>()
        val seenTokens = mutableSetOf<String>()
        var pageToken: String? = null
        do {
            val url = endpoint.newBuilder()
                .apply { if (folderId.isNotEmpty()) addQueryParameter("parent_id", folderId) }
                .addQueryParameter("limit", "200")
                .addQueryParameter("filters", """{"trashed":{"eq":false}}""")
                .addQueryParameter("thumbnail_size", "SIZE_MEDIUM")
                .apply { pageToken?.let { addQueryParameter("page_token", it) } }
                .build()
            val request = Request.Builder().url(url).apply {
                requestHeaders.forEach { (name, value) -> header(name, value) }
            }.header("Authorization", "Bearer $token").build()
            val page = authenticated.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.peekBody(4096).string()
                    val errorCode = runCatching {
                        (Json.parseToJsonElement(errorBody) as? JsonObject)?.text("error")
                    }.getOrNull()
                    throw HttpStatus(response.code, errorCode == "captcha_invalid")
                }
                try {
                    Json.parseToJsonElement(response.body.string()) as? JsonObject
                        ?: throw IOException("Malformed PikPak listing")
                } catch (e: SerializationException) {
                    throw IOException("Malformed PikPak listing", e)
                }
            }
            val files = page["files"] as? JsonArray ?: throw IOException("PikPak listing is missing files")
            files.forEach { element ->
                items += (element as? JsonObject)?.toItem() ?: throw IOException("Malformed PikPak file record")
            }
            pageToken = page.text("next_page_token")?.takeIf(String::isNotEmpty)
            if (pageToken != null && !seenTokens.add(pageToken)) throw IOException("PikPak repeated a page token")
        } while (pageToken != null)
        items.distinct()
    }

    /** Media links are signed independently. Never attach the PAT or WebDAV credentials. */
    suspend fun preview(url: HttpUrl): ByteArray? = runInterruptible(Dispatchers.IO) {
        require(url.isHttps)
        previews.newCall(Request.Builder().url(url).build()).execute().use previewResponse@{ response ->
            if (!response.isSuccessful || response.body.contentType()?.type != "image") return@previewResponse null
            val limit = 1_500_000
            if (response.body.contentLength() > limit) return@previewResponse null
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            response.body.byteStream().use { stream ->
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit) return@previewResponse null
                    output.write(buffer, 0, count)
                }
            }
            output.toByteArray().takeIf { it.isNotEmpty() }
        }
    }

    private fun JsonObject.toItem(): PikPakItem = PikPakItem(
        id = text("id")?.takeIf(String::isNotBlank) ?: throw IOException("PikPak file ID is missing"),
        name = text("name") ?: throw IOException("PikPak file name is missing"),
        isFolder = text("kind") == "drive#folder",
        size = (get("size") as? JsonPrimitive)?.longOrNull,
        gcid = text("hash"),
        phase = text("phase"),
        thumbnailUrl = text("thumbnail_link")
    )

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}
