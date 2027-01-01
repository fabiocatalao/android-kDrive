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
package com.infomaniak.drive.utils.heif

import com.infomaniak.core.network.networking.HttpUtils
import com.infomaniak.core.network.networking.ManualAuthorizationRequired
import com.infomaniak.core.network.utils.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.IOException
import java.net.HttpURLConnection

/** Reads parts of a remote file, without ever downloading it entirely. */
class HttpByteRangeSource(
    private val url: String,
    private val okHttpClient: OkHttpClient,
) : ByteRangeSource {

    override suspend fun read(offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        okHttpClient.newCall(buildRequest(offset, length)).await().use { response ->
            when (response.code) {
                HttpURLConnection.HTTP_PARTIAL -> response.readPart(skip = 0, length)
                // The server ignored the requested range and is sending the whole file: only read what's needed, then hang up.
                HttpURLConnection.HTTP_OK -> {
                    if (offset > MAX_SKIPPED_BYTES) throw IOException("The server doesn't support range requests")
                    response.readPart(skip = offset, length)
                }
                HTTP_RANGE_NOT_SATISFIABLE -> ByteArray(0)
                else -> throw IOException("HTTP ${response.code}")
            }
        }
    }

    private fun buildRequest(offset: Long, length: Int): Request {
        @OptIn(ManualAuthorizationRequired::class)
        return Request.Builder()
            .url(url)
            .headers(HttpUtils.getHeaders(contentType = null))
            .header("Accept-Encoding", "identity") // A range of a compressed response would be unusable
            .header("Range", "bytes=$offset-${offset + length - 1}")
            .build()
    }

    private fun Response.readPart(skip: Long, length: Int): ByteArray {
        val source = body.source()
        if (!source.request(skip)) return ByteArray(0)
        source.skip(skip)
        source.request(length.toLong())
        return source.readByteArray(minOf(length.toLong(), source.buffer.size))
    }

    private companion object {
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val MAX_SKIPPED_BYTES = 256L * 1_024L
    }
}
