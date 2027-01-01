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

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.infomaniak.core.thumbnails.ThumbnailsUtils
import com.infomaniak.drive.utils.heif.HeifThumbnailExtractor
import com.infomaniak.drive.utils.heif.UriByteRangeSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.IOException

class LocalThumbnailFetcherTest {

    private val uri = mockk<Uri>(relaxed = true) { every { this@mockk.toString() } returns "content://media/1" }
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context>(relaxed = true) { every { contentResolver } returns resolver }
    private val options = mockk<Options> { every { context } returns this@LocalThumbnailFetcherTest.context }
    private val wholePicture = mockk<FetchResult>()
    private val components = mockk<ComponentRegistry> {
        every { newFetcher(any(), any(), any(), any()) } returns (Fetcher { wholePicture } to 0)
    }
    private val imageLoader = mockk<ImageLoader> { every { components } returns this@LocalThumbnailFetcherTest.components }

    @BeforeEach
    fun setUp() {
        mockkObject(ThumbnailsUtils)
        mockkConstructor(HeifThumbnailExtractor::class)
        systemThumbnail(null)
        embeddedThumbnail(null)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun theThumbnailOfTheSystemComesFirst() = runTest {
        systemThumbnail(mockk(relaxed = true))
        embeddedThumbnail(byteArrayOf(1))
        assertInstanceOf(ImageFetchResult::class.java, fetch(isHeif = true))
    }

    @Test
    fun theEmbeddedThumbnailIsUsedWhenTheSystemHasNone() = runTest {
        embeddedThumbnail(byteArrayOf(1, 2, 3))
        val result = assertInstanceOf(SourceFetchResult::class.java, fetch(isHeif = true))
        assertArrayEquals(byteArrayOf(1, 2, 3), result.source.source().readByteArray())
    }

    @Test
    fun theWholePictureIsTheLastResort() = runTest {
        assertSame(wholePicture, fetch(isHeif = true))
        assertSame(wholePicture, fetch(isHeif = false))

        coEvery { anyConstructed<HeifThumbnailExtractor>().extract() } throws IOException()
        assertSame(wholePicture, fetch(isHeif = true))
    }

    @Test
    fun aVideoIsNeverReadAsAPicture() {
        assertThrows(IOException::class.java) { runTest { fetch(isHeif = false, isVideo = true) } }
    }

    @Test
    fun partsOfALocalFileAreRead(@TempDir folder: File) = runTest {
        val content = ByteArray(100_000) { (it % 251).toByte() }
        val file = File(folder, "picture.heic").apply { writeBytes(content) }
        every { resolver.openFileDescriptor(uri, "r") } answers {
            val stream = FileInputStream(file)
            mockk<ParcelFileDescriptor> {
                every { fileDescriptor } returns stream.fd
                every { close() } answers { stream.close() }
            }
        }
        val source = UriByteRangeSource(uri, resolver)

        assertArrayEquals(content.copyOfRange(0, 16), source.read(0, 16))
        assertArrayEquals(content.copyOfRange(50_000, 80_000), source.read(50_000, 30_000))
        assertArrayEquals(content.copyOfRange(99_990, 100_000), source.read(99_990, 1_000))
        assertArrayEquals(ByteArray(0), source.read(200_000, 1_000))
    }

    private fun systemThumbnail(bitmap: Bitmap?) {
        every { with(ThumbnailsUtils) { any<Context>().getLocalThumbnail(any(), any(), any()) } } returns bitmap
    }

    private fun embeddedThumbnail(bytes: ByteArray?) {
        coEvery { anyConstructed<HeifThumbnailExtractor>().extract() } returns bytes
    }

    private suspend fun fetch(isHeif: Boolean, isVideo: Boolean = false): FetchResult {
        return LocalThumbnailFetcher(LocalThumbnail(uri, isVideo, isHeif), options, imageLoader).fetch()
    }
}
