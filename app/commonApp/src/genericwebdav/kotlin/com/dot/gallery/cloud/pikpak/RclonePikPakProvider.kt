/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.cloud.pikpak

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Size
import com.dot.gallery.cloud.core.CloudLibraryScope
import com.dot.gallery.cloud.core.ThumbnailSize
import com.dot.gallery.cloud.core.capabilities.BatchedCloudIndexProvider
import com.dot.gallery.cloud.core.capabilities.CloudPreview
import com.dot.gallery.cloud.core.capabilities.SyncDelta
import com.dot.gallery.data.entity.CloudMediaEntity
import com.dot.gallery.cloud.core.cloudLibraryRoots
import com.dot.gallery.cloud.core.libraryScope
import com.dot.gallery.cloud.netfs.NetFsConnection
import com.dot.gallery.cloud.netfs.NetworkFileSystemProvider
import com.dot.gallery.cloud.offline.CloudMediaCache
import com.dot.gallery.cloud.webdav.PikPakDigestCache
import com.dot.gallery.cloud.webdav.PikPakItem
import com.dot.gallery.cloud.webdav.pikPakGcid
import com.dot.gallery.data.dao.CloudMediaDao
import com.dot.gallery.data.dao.CloudServerConfigDao
import com.dot.gallery.data.dao.CloudUploadPrefDao
import com.dot.gallery.domain.model.Media
import com.dot.gallery.domain.util.getUri
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class RclonePikPakProvider(
    private val context: Context,
    cloudMediaDao: CloudMediaDao,
    private val configDao: CloudServerConfigDao,
    private val uploadPrefDao: CloudUploadPrefDao,
    private val pikpak: RclonePikPakBackend
) : NetworkFileSystemProvider(context, cloudMediaDao, pikpak), BatchedCloudIndexProvider {
    private val digests by lazy { PikPakDigestCache(context) }
    private val cache by lazy { CloudMediaCache(context) }

    override suspend fun getBatchedSyncDelta(
        timestamp: Long,
        reconcileIndex: Boolean,
        onBatch: suspend (List<CloudMediaEntity>) -> Unit
    ): Result<SyncDelta> = getBatchedNetworkIndex(timestamp, reconcileIndex, onBatch)

    override suspend fun libraryRoots(): List<String> {
        val id = currentConfig?.id ?: return listOf("")
        val config = configDao.getById(id) ?: return listOf("")
        val scope = config.libraryScope
        if (scope == CloudLibraryScope.WholeAccount) return listOf("")
        return cloudLibraryRoots(scope, config, uploadPrefDao.getEnabledByConfigList(id), "Photos")
    }

    override suspend fun routineSyncRoots(): List<String> {
        val id = currentConfig?.id ?: return emptyList()
        val config = configDao.getById(id) ?: return emptyList()
        val selected = uploadPrefDao.getEnabledByConfigList(id)
        return if (selected.isEmpty()) emptyList()
        else cloudLibraryRoots(CloudLibraryScope.BackupFolders, config, selected, "Photos")
    }

    override fun indexPrunesOnBrowse(): Boolean = false

    override suspend fun verifyBackendContent(
        conn: NetFsConnection,
        path: String,
        localMedia: Media,
        sha1: String?
    ): Boolean {
        val item = pikpak.item(conn, path) ?: return false
        if (!item.canVerify(localMedia.size)) return false
        return item.matches(localMedia.size, localGcid(localMedia, sha1))
    }

    override suspend fun remoteExists(localMedia: Media, targetPath: String?): Boolean =
        withContext(Dispatchers.IO) {
            val path = deterministicRemoteId(localMedia, targetPath)
            pikpak.item(requireConnection(), path)?.canVerify(localMedia.size) == true
        }

    private fun PikPakItem.canVerify(expectedSize: Long): Boolean =
        !isFolder && size == expectedSize && !gcid.isNullOrBlank() && phase == "PHASE_TYPE_COMPLETE"

    private suspend fun localGcid(media: Media, sha1: String?): String {
        if (sha1 != null) digests.get(sha1, media.size)?.let { return it }
        val coroutine = currentCoroutineContext()
        val gcid = runInterruptible(Dispatchers.IO) {
            val input = context.contentResolver.openInputStream(media.getUri())
                ?: throw IOException("Cannot open local file for PikPak GCID verification")
            input.use { pikPakGcid(it, media.size, sha1) { coroutine.ensureActive() } }
        }
        if (sha1 != null) digests.put(sha1, media.size, gcid)
        return gcid
    }

    override fun beginLocalCleanupVerification() {
        // A new cleanup pass must not trust metadata retained from a previous pass.
        activeConnection?.let(pikpak::invalidate)
    }

    override suspend fun loadServerPreview(remoteId: String, size: ThumbnailSize): CloudPreview? =
        withContext(Dispatchers.IO) {
            try {
                val conn = requireConnection()
                val item = pikpak.item(conn, remoteId) ?: return@withContext null
                preview(conn, item)?.first
            } catch (_: IOException) {
                null
            }
        }

    private suspend fun preview(conn: NetFsConnection, item: PikPakItem): Pair<CloudPreview, Int>? {
        val bytes = pikpak.preview(conn, item) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return CloudPreview(bytes, bounds.outMimeType ?: "image/jpeg") to maxOf(bounds.outWidth, bounds.outHeight)
    }

    override suspend fun preservePreviewBeforeLocalRemoval(
        localMedia: Media, targetPath: String?, contentHash: String
    ): Boolean = withContext(Dispatchers.IO) {
        val configId = currentConfig?.id ?: return@withContext false
        val path = deterministicRemoteId(localMedia, targetPath)
        val conn = requireConnection()
        val item = pikpak.item(conn, path) ?: return@withContext false
        if (!item.matches(localMedia.size, localGcid(localMedia, contentHash))) return@withContext false
        val cloudPreview = try { preview(conn, item) } catch (_: IOException) { null }
        val saved = if (cloudPreview != null && cloudPreview.second >= 600) cloudPreview.first
        else localPreview(localMedia) ?: cloudPreview?.first ?: return@withContext false
        val key = cache.keyFor(providerType, configId, path, "preview")
        cache.storePinned(key, saved.bytes, saved.contentType, replace = true)
    }

    private fun localPreview(media: Media): CloudPreview? {
        val bitmap = try {
            context.contentResolver.loadThumbnail(media.getUri(), Size(640, 640), null)
        } catch (_: IOException) {
            return null
        }
        return try {
            val output = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, output)) {
                CloudPreview(output.toByteArray(), "image/webp")
            } else null
        } finally {
            bitmap.recycle()
        }
    }
}
