/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.pikpak

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.SystemClock
import com.dot.gallery.cloud.core.CloudServerConfig
import com.dot.gallery.cloud.core.CredentialEncryptor
import com.dot.gallery.cloud.core.ProviderType
import com.dot.gallery.cloud.netfs.FileSystemBackend
import com.dot.gallery.cloud.netfs.NetFsConnection
import com.dot.gallery.cloud.netfs.NetFsEntry
import com.dot.gallery.cloud.netfs.NetFsStorage
import com.dot.gallery.cloud.webdav.PikPakApi
import com.dot.gallery.cloud.webdav.PikPakDirectoryIndex
import com.dot.gallery.cloud.webdav.PikPakItem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.Objects
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

@androidx.annotation.Keep
internal object RcloneNative {
    init {
        System.loadLibrary("refra_rclone")
    }

    @JvmStatic external fun request(input: ByteArray): ByteArray
    @JvmStatic external fun read(id: Long, destination: ByteArray, offset: Int, length: Int): Int
}

private fun rcloneRequest(operation: String, vararg values: Pair<String, Any>): JSONObject {
    val request = JSONObject().put("op", operation)
    values.forEach { (key, value) -> request.put(key, value) }
    val raw = try {
        RcloneNative.request(request.toString().encodeToByteArray())
    } catch (error: LinkageError) {
        throw IOException("PikPak (rclone) is unavailable in this Android build", error)
    }
    val response = JSONObject(raw.decodeToString())
    if (response.has("error")) {
        val message = response.getString("error")
        if (response.optBoolean("missing")) throw FileNotFoundException(message)
        throw IOException(message)
    }
    return response
}

internal class RclonePikPakBackend(
    private val context: Context,
    private val encryptor: CredentialEncryptor,
) : FileSystemBackend {
    override val providerType = ProviderType.PIKPAK_RCLONE
    override val displayName = providerType.displayName
    override val canCleanUpFailedWrite = false
    override val requiresContentVerification = true

    private val preferences by lazy { context.getSharedPreferences("rclone_pikpak_auth", Context.MODE_PRIVATE) }
    private val http = OkHttpClient()

    private inner class Connection(
        val id: Long,
        private val persistCredentials: Boolean,
        val credentialKey: String,
        initialCredentials: String?,
        private val identity: String
    ) : NetFsConnection() {
        override val rootDisplay = displayName
        val closed = AtomicBoolean()
        private var savedCredentials = initialCredentials
        val index = PikPakDirectoryIndex(::listMetadata, SystemClock::elapsedRealtime)

        override fun isAlive(): Boolean = !closed.get()

        fun call(operation: String, vararg fields: Pair<String, Any>): JSONObject =
            rcloneRequest(operation, "session" to id, *fields)

        @Synchronized
        fun credentials(): JSONObject {
            val current = call("credentials").getJSONObject("data")
            val serialized = current.toString()
            if (persistCredentials && serialized != savedCredentials) {
                val encrypted = encryptor.encrypt(JSONObject().put("identity", identity)
                    .put("credentials", current).toString())
                preferences.edit().putString(credentialKey, encrypted).apply()
                savedCredentials = serialized
            }
            return current
        }

        private suspend fun metadataApi(refresh: Boolean = false): PikPakApi = runInterruptible(Dispatchers.IO) {
            val operation = if (refresh) "refreshMetadataAuth" else "metadataAuth"
            val auth = call(operation).getJSONObject("data")
            PikPakApi(
                http, auth.getString("accessToken"), requestHeaders = mapOf(
                    "Referer" to "https://mypikpak.com/",
                    "User-Agent" to auth.getString("userAgent"),
                    "X-Client-Id" to "YUMx5nI8ZU8Ap8pm",
                    "X-Client-Version" to "2.0.0",
                    "X-Device-Id" to auth.getString("deviceId"),
                    "X-Captcha-Token" to auth.getString("captchaToken")
                )
            )
        }

        private suspend fun listMetadata(folder: String): List<PikPakItem> {
            val api = metadataApi()
            val listed = try {
                api.list(folder)
            } catch (error: PikPakApi.HttpStatus) {
                if (!error.authenticationRejected) throw error
                metadataApi(refresh = true).list(folder)
            }
            val names = call("standardNames", "names" to JSONArray(listed.map(PikPakItem::name)))
                .getJSONArray("data")
            return listed.mapIndexed { i, item -> item.copy(name = names.getString(i)) }
        }

        suspend fun preview(item: PikPakItem): ByteArray? =
            item.thumbnailUrl?.toHttpUrlOrNull()?.takeIf { it.isHttps }?.let { PikPakApi(http, "").preview(it) }
    }

    override fun connect(config: CloudServerConfig): NetFsConnection {
        val user = config.username?.trim().orEmpty()
        val password = config.password.orEmpty()
        val key = config.id.toString()
        val identity = MessageDigest.getInstance("SHA-256")
            .digest(("$user\u0000$password").encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val stored = if (config.id > 0) preferences.getString(key, null)
            ?.let(encryptor::decryptOrNull)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf { it.optString("identity") == identity }
            ?.optJSONObject("credentials") else null
        val id = rcloneRequest(
            "connect", "user" to user, "password" to password,
            "token" to stored?.optString("token").orEmpty(),
            "deviceId" to stored?.optString("deviceId").orEmpty()
        ).getJSONObject("data").getLong("id")
        return Connection(id, config.id > 0, key, stored?.toString(), identity).also { connection ->
            try {
                connection.credentials()
            } catch (error: Exception) {
                close(connection)
                throw error
            }
        }
    }

    override fun listDir(conn: NetFsConnection, path: String): List<NetFsEntry> {
        val response = (conn as Connection).call("list", "path" to path).getJSONArray("data")
        return List(response.length()) { i ->
            val entry = response.getJSONObject(i)
            val filename = entry.getString("path")
            NetFsEntry(
                name = filename.substringAfterLast('/'),
                relativePath = filename,
                isDirectory = entry.getBoolean("directory"),
                size = entry.getLong("size"),
                lastModified = entry.getLong("modified")
            )
        }
    }

    override fun openRead(conn: NetFsConnection, path: String, offset: Long): InputStream {
        val id = (conn as Connection).call("openReader", "path" to path, "offset" to offset).getLong("data")
        return object : InputStream() {
            private val closed = AtomicBoolean()
            private val single = ByteArray(1)

            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                Objects.checkFromIndexSize(offset, length, buffer.size)
                if (length == 0) return 0
                if (closed.get()) throw IOException("PikPak stream is closed")
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("PikPak read cancelled")
                var count: Int
                do {
                    count = RcloneNative.read(id, buffer, offset, length)
                } while (count == 0)
                if (count < -1) throw IOException("PikPak stream read failed")
                return count
            }

            override fun close() {
                if (closed.compareAndSet(false, true)) rcloneRequest("closeReader", "reader" to id)
            }
        }
    }

    override fun fileSize(conn: NetFsConnection, path: String): Long =
        (conn as Connection).call("stat", "path" to path).getLong("data")

    override fun exists(conn: NetFsConnection, path: String): Boolean = try {
        fileSize(conn, path)
        true
    } catch (_: FileNotFoundException) {
        false
    }

    override fun writeFile(conn: NetFsConnection, path: String, asset: AssetFileDescriptor): Boolean {
        val descriptor = asset.parcelFileDescriptor
        if (asset.startOffset != 0L || asset.length < 0 || descriptor.statSize != asset.length) return false
        val source = "/proc/self/fd/${descriptor.fd}"
        if (!File(source).canRead()) return false
        (conn as Connection).apply {
            try {
                call("write", "path" to path, "source" to source)
            } finally {
                index.invalidate()
            }
        }
        return true
    }

    override fun write(conn: NetFsConnection, path: String, data: InputStream, size: Long) {
        val connection = conn as Connection
        val staged = File.createTempFile("pikpak-upload-", ".part", context.cacheDir)
        try {
            val written = staged.outputStream().buffered().use { output ->
                val buffer = ByteArray(128 * 1024)
                var bytes = 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("PikPak upload cancelled")
                    val read = data.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    bytes += read
                }
                bytes
            }
            if (size >= 0 && written != size) throw IOException("Local file changed while preparing PikPak upload")
            connection.call("write", "path" to path, "source" to staged.absolutePath)
        } finally {
            connection.index.invalidate()
            staged.delete()
        }
    }

    override fun delete(conn: NetFsConnection, path: String) {
        (conn as Connection).apply {
            call("remove", "path" to path)
            index.invalidate()
        }
    }

    override fun mkdir(conn: NetFsConnection, path: String) {
        (conn as Connection).apply {
            call("mkdir", "path" to path)
            index.invalidate()
        }
    }

    override fun storage(conn: NetFsConnection): NetFsStorage? {
        val data = (conn as Connection).call("storage").optJSONObject("data") ?: return null
        val total = data.optLong("total", -1L).takeIf { it >= 0 } ?: return null
        val used = data.optLong("used", 0L)
        return NetFsStorage(used, total, data.optLong("free", (total - used).coerceAtLeast(0)))
    }

    override fun close(conn: NetFsConnection) {
        (conn as Connection).apply {
            if (closed.compareAndSet(false, true)) {
                try {
                    credentials()
                } finally {
                    call("close")
                }
            }
        }
    }

    suspend fun item(conn: NetFsConnection, path: String): PikPakItem? =
        (conn as Connection).index.atPath(path)

    fun invalidate(conn: NetFsConnection) = (conn as Connection).index.invalidate()

    suspend fun preview(conn: NetFsConnection, item: PikPakItem): ByteArray? =
        (conn as Connection).preview(item)
}
