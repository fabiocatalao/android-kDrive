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
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ManualAuthorizationRequired::class)
class HttpByteRangeSourceTest {

    private val server = MockWebServer()
    private val content = ByteArray(1_000_000) { (it % 251).toByte() }
    private val source by lazy { HttpByteRangeSource(server.url("/file").toString(), OkHttpClient()) }

    @BeforeEach
    fun setUp() {
        mockkObject(HttpUtils)
        every { HttpUtils.getHeaders(any()) } returns headersOf("Accept-Encoding", "gzip")
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
        unmockkObject(HttpUtils)
    }

    @Test
    fun onlyTheRangeIsRequested() = runTest {
        server.enqueue(response(206, content.copyOfRange(500_000, 500_100)))

        assertArrayEquals(content.copyOfRange(500_000, 500_100), source.read(500_000, 100))
        val request = server.takeRequest()
        assertEquals("bytes=500000-500099", request.getHeader("Range"))
        assertEquals(listOf("identity"), request.headers.values("Accept-Encoding"))
    }

    @Test
    fun rangeThatGoesBeyondTheEndIsShorter() = runTest {
        server.enqueue(response(206, ByteArray(10)))

        assertEquals(10, source.read(999_990, 100).size)
    }

    @Test
    fun startOfTheFileIsReadWhenRangesAreIgnored() = runTest {
        server.enqueue(response(200, content))

        assertArrayEquals(content.copyOfRange(1_000, 1_100), source.read(1_000, 100))
    }

    @Test
    fun endOfTheFileIsNotDownloadedWhenRangesAreIgnored() = runTest {
        server.enqueue(response(200, content))

        assertTrue(runCatching { source.read(900_000, 100) }.exceptionOrNull() is IOException)
    }

    @Test
    fun errorsAreReported() = runTest {
        server.enqueue(response(403, ByteArray(0)))

        assertTrue(runCatching { source.read(0, 100) }.exceptionOrNull() is IOException)
    }

    private fun response(code: Int, body: ByteArray) = MockResponse().setResponseCode(code).setBody(Buffer().write(body))
}
