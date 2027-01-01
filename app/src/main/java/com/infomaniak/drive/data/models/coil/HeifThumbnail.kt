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

import com.infomaniak.drive.data.api.ApiRoutes
import com.infomaniak.drive.data.models.File

/** Thumbnail of a HEIC picture. Most of the time the server has none, so it's read from the original file instead. */
data class HeifThumbnail(
    val serverUrl: String,
    val hasServerThumbnail: Boolean,
    val originalUrl: String,
    val originalSize: Long?,
    val lastModifiedAt: Long,
    val isPublicShared: Boolean,
) {
    val cacheKey: String get() = "heif-thumbnail:$lastModifiedAt:$originalUrl"
}

/** What to give to Coil to display the thumbnail of this file. */
fun File.getThumbnailData(): Any {
    val serverUrl = ApiRoutes.getThumbnailUrl(file = this)
    if (!canExtractThumbnail()) return serverUrl

    return HeifThumbnail(
        serverUrl = serverUrl,
        hasServerThumbnail = hasThumbnail,
        originalUrl = ApiRoutes.getDownloadFileUrl(file = this),
        originalSize = size,
        lastModifiedAt = lastModifiedAt,
        isPublicShared = isPublicShared(),
    )
}

/** If true, [getThumbnailData] gives something to display, although it can still fail. */
fun File.canHaveThumbnail(): Boolean = hasThumbnail || canExtractThumbnail()

/** The content of trashed files can't be downloaded. */
fun File.canExtractThumbnail(): Boolean = isHeif() && !isFolder() && !isFromUploads && !isTrashed()
