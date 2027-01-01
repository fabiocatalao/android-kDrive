/*
 * Infomaniak kDrive - Android
 * Copyright (C) 2026 Infomaniak Network SA
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.infomaniak.drive.data.models.coil

import android.util.LruCache
import coil3.Extras
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.getExtra
import coil3.network.HttpException
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.toUri
import com.infomaniak.core.auth.networking.AuthHttpClientProvider
import com.infomaniak.core.network.networking.DefaultHttpClientProvider
import com.infomaniak.drive.utils.AccountUtils
import com.infomaniak.drive.utils.heif.HeifLayout
import com.infomaniak.drive.utils.heif.HeifThumbnailExtractor
import com.infomaniak.drive.utils.heif.HttpByteRangeSource
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okio.Buffer
import okio.FileSystem
import okio.IOException

/** Loads a [HeifThumbnail] from the cache, the server, or the small picture that is embedded in the original file. */
class HeifThumbnailFetcher(
    private val thumbnail: HeifThumbnail,
    private val options: Options,
    private val imageLoader: ImageLoader,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        imageLoader.diskCache?.openSnapshot(thumbnail.cacheKey)?.let { return it.toFetchResult(DataSource.DISK) }

        return if (thumbnail.hasServerThumbnail) {
            fetchFromServer() ?: fetchFromOriginal()
        } else {
            fetchFromOriginal() ?: fetchFromServer()
        } ?: throw IOException("No thumbnail available")
    }

    private suspend fun fetchFromServer(): FetchResult? = try {
        imageLoader.components.newFetcher(thumbnail.serverUrl.toUri(), options, imageLoader)?.first?.fetch()
    } catch (_: HttpException) {
        null
    }

    private suspend fun fetchFromOriginal(): FetchResult? {
        if (filesWithoutThumbnail.get(thumbnail.cacheKey) != null) return null

        val bytes = thumbnail.extractFromOriginal(getHttpClient())
        if (bytes == null) {
            filesWithoutThumbnail.put(thumbnail.cacheKey, Unit)
            return null
        }

        return saveToDiskCache(bytes)?.toFetchResult(DataSource.NETWORK) ?: SourceFetchResult(
            source = ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.NETWORK,
        )
    }

    private suspend fun getHttpClient(): OkHttpClient {
        val userId = options.getExtra(userIdKey)
        return when {
            thumbnail.isPublicShared -> DefaultHttpClientProvider.okHttpClient
            userId != null -> AccountUtils.getHttpClient(userId)
            else -> AuthHttpClientProvider.authOkHttpClient
        }
    }

    private fun saveToDiskCache(bytes: ByteArray): DiskCache.Snapshot? {
        val diskCache = imageLoader.diskCache ?: return null
        val editor = diskCache.openEditor(thumbnail.cacheKey) ?: return null
        return try {
            diskCache.fileSystem.write(editor.data) { write(bytes) }
            editor.commitAndOpenSnapshot()
        } catch (_: IOException) {
            runCatching { editor.abort() }
            null
        }
    }

    private fun DiskCache.Snapshot.toFetchResult(dataSource: DataSource) = SourceFetchResult(
        source = ImageSource(
            file = data,
            fileSystem = imageLoader.diskCache!!.fileSystem,
            diskCacheKey = thumbnail.cacheKey,
            closeable = this,
        ),
        mimeType = null,
        dataSource = dataSource,
    )

    object Factory : Fetcher.Factory<HeifThumbnail> {
        override fun create(data: HeifThumbnail, options: Options, imageLoader: ImageLoader): Fetcher {
            return HeifThumbnailFetcher(data, options, imageLoader)
        }
    }

    companion object {
        private const val MAX_PARALLEL_EXTRACTIONS = 8
        private const val MAX_REMEMBERED_FILES = 1_000

        /** The user whose files are displayed by an [ImageLoader], when it isn't the current one. */
        val userIdKey = Extras.Key<Int?>(default = null)

        private val extractionsLimiter = Semaphore(MAX_PARALLEL_EXTRACTIONS)

        /** OkHttp only allows 5 requests at a time by default. Having our own queue also leaves room for the other requests. */
        private val extractionsDispatcher = Dispatcher().apply { maxRequestsPerHost = MAX_PARALLEL_EXTRACTIONS }

        private val lastLayout = HeifLayout()

        /** Avoids looking again for a thumbnail that doesn't exist each time the file is scrolled into view. */
        private val filesWithoutThumbnail = LruCache<String, Unit>(MAX_REMEMBERED_FILES)

        /** Returns a small HEIC or JPEG file, or null if there's no thumbnail in the original file. */
        suspend fun HeifThumbnail.extractFromOriginal(okHttpClient: OkHttpClient): ByteArray? = extractionsLimiter.withPermit {
            val source = HttpByteRangeSource(originalUrl, okHttpClient.newBuilder().dispatcher(extractionsDispatcher).build())
            HeifThumbnailExtractor(source, originalSize, lastLayout).extract()
        }
    }
}

/** Same as [ImageRequest.Builder.data], for something that comes from [getThumbnailData]. */
fun ImageRequest.Builder.thumbnailData(data: Any?): ImageRequest.Builder = apply {
    data(data)
    when (data) {
        is HeifThumbnail -> {
            fetcherFactory(HeifThumbnailFetcher.Factory)
            memoryCacheKey(data.cacheKey)
        }
        is LocalThumbnail -> {
            fetcherFactory(LocalThumbnailFetcher.Factory)
            memoryCacheKey(data.cacheKey)
        }
    }
}
