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

import android.net.Uri
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.toCoilUri
import com.infomaniak.core.thumbnails.ThumbnailsUtils.getLocalThumbnail
import com.infomaniak.drive.utils.heif.HeifThumbnailExtractor
import com.infomaniak.drive.utils.heif.UriByteRangeSource
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.Buffer
import okio.FileSystem
import okio.IOException

/** Thumbnail of a picture or a video that is only on the phone, because it hasn't been uploaded yet. */
data class LocalThumbnail(val uri: Uri, val isVideo: Boolean, val isHeif: Boolean) {
    val cacheKey: String get() = "local-thumbnail:$uri"
}

/** Loads a [LocalThumbnail] from the system, or from the file itself when the system has none. */
class LocalThumbnailFetcher(
    private val thumbnail: LocalThumbnail,
    private val options: Options,
    private val imageLoader: ImageLoader,
) : Fetcher {

    override suspend fun fetch(): FetchResult = loadsLimiter.withPermit {
        fetchFromSystem()
            ?: fetchEmbeddedThumbnail()
            ?: fetchWholePicture()
            ?: throw IOException("No thumbnail available")
    }

    private fun fetchFromSystem(): FetchResult? {
        val bitmap = options.context.getLocalThumbnail(thumbnail.uri, thumbnail.isVideo, THUMBNAIL_SIZE) ?: return null
        // There's no bigger version of this thumbnail, so let the memory cache use it whatever the size of the view
        return ImageFetchResult(image = bitmap.asImage(), isSampled = false, dataSource = DataSource.DISK)
    }

    private suspend fun fetchEmbeddedThumbnail(): FetchResult? {
        if (!thumbnail.isHeif) return null

        val bytes = try {
            HeifThumbnailExtractor(UriByteRangeSource(thumbnail.uri, options.context.contentResolver)).extract()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return null

        return SourceFetchResult(
            source = ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    private suspend fun fetchWholePicture(): FetchResult? {
        if (thumbnail.isVideo) return null
        return imageLoader.components.newFetcher(thumbnail.uri.toCoilUri(), options, imageLoader)?.first?.fetch()
    }

    object Factory : Fetcher.Factory<LocalThumbnail> {
        override fun create(data: LocalThumbnail, options: Options, imageLoader: ImageLoader): Fetcher {
            return LocalThumbnailFetcher(data, options, imageLoader)
        }
    }

    private companion object {
        const val THUMBNAIL_SIZE = 200 // In pixels
        const val MAX_PARALLEL_LOADS = 4

        /** Creating a thumbnail can require to decode the whole picture, which needs a lot of memory. */
        val loadsLimiter = Semaphore(MAX_PARALLEL_LOADS)
    }
}
