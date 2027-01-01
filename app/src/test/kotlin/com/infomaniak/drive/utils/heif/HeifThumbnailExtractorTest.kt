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

import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HeifThumbnailExtractorTest {

    private val thumbnail = ByteArray(20_000) { (it % 251).toByte() }
    private val picture = ByteArray(2_000_000)

    @Test
    fun indexAtTheStartNeedsLittleData() = runTest {
        // iPhone layout
        val file = heic(indexFirst = true, items = listOf(thumbnailItem(2, thumbnail, 320)), picture = picture)
        val source = FakeSource(file)

        assertContainsOnly(thumbnail, HeifThumbnailExtractor(source).extract())
        assertTrue(source.reads.size <= 2, "${source.reads}")
        assertTrue(source.bytesRead < 64 * 1_024, "${source.bytesRead}")
    }

    @Test
    fun indexAtTheEndNeedsLittleData() = runTest {
        // Samsung layout
        val file = heic(indexFirst = false, items = listOf(thumbnailItem(2, thumbnail, 512)), picture = picture)
        val source = FakeSource(file)

        assertContainsOnly(thumbnail, HeifThumbnailExtractor(source).extract())
        assertEquals(2, source.reads.size)
        assertTrue(source.bytesRead < 160 * 1_024, "${source.bytesRead}")
    }

    @Test
    fun onlyOneReadIsNeededOnceTheLayoutIsKnown() = runTest {
        val layout = HeifLayout()
        val first = FakeSource(heic(indexFirst = false, items = listOf(thumbnailItem(2, thumbnail, 512)), picture = picture))
        HeifThumbnailExtractor(first, first.size, layout).extract()

        // Another picture from the same phone, whose thumbnail is a bit bigger
        val otherThumbnail = ByteArray(25_000) { (it % 13).toByte() }
        val items = listOf(thumbnailItem(2, otherThumbnail, 512))
        val second = FakeSource(heic(indexFirst = false, items, picture = ByteArray(3_000_000)))

        assertContainsOnly(otherThumbnail, HeifThumbnailExtractor(second, second.size, layout).extract())
        assertEquals(1, second.reads.size)
        assertTrue(second.bytesRead < 64 * 1_024, "${second.bytesRead}")
    }

    @Test
    fun aMuchBiggerThumbnailThanThePreviousOneIsStillFound() = runTest {
        val layout = HeifLayout()
        val first = FakeSource(heic(indexFirst = false, items = listOf(thumbnailItem(2, ByteArray(100), 512)), picture = picture))
        HeifThumbnailExtractor(first, first.size, layout).extract()

        val bigThumbnail = ByteArray(100_000) { (it % 13).toByte() }
        val items = listOf(thumbnailItem(2, bigThumbnail, 512))
        val second = FakeSource(heic(indexFirst = false, items, picture))

        assertContainsOnly(bigThumbnail, HeifThumbnailExtractor(second, second.size, layout).extract())
        assertEquals(2, second.reads.size)
    }

    @Test
    fun filesFromDifferentPhonesCanBeMixed() = runTest {
        val layout = HeifLayout()
        val readsCounts = listOf(false, true, true, false, false).map { indexFirst ->
            val items = listOf(thumbnailItem(2, thumbnail, 512))
            val source = FakeSource(heic(indexFirst, items, picture))
            assertContainsOnly(thumbnail, HeifThumbnailExtractor(source, source.size, layout).extract())
            source.reads.size
        }

        // The end of the second file is read for nothing, which isn't repeated for the third one
        assertTrue(readsCounts[1] <= 3 && readsCounts[2] <= 2, "$readsCounts")
        assertEquals(1, readsCounts[4], "$readsCounts")
    }

    @Test
    fun theIndexOfAVideoAtTheEndIsIgnored() = runTest {
        // Motion photo: the picture is followed by a video, that also has a "meta" box
        val videoMeta = box("meta") { writeInt(0).write(box("hdlr") { writeInt(0).writeInt(0).writeUtf8("mdir").write(ByteArray(13)) }) }
        val layout = HeifLayout()
        val items = listOf(thumbnailItem(2, thumbnail, 512))
        val first = FakeSource(heic(indexFirst = false, items, picture))
        HeifThumbnailExtractor(first, first.size, layout).extract()

        val second = FakeSource(heic(indexFirst = false, items, picture) + ByteArray(3_000_000) + videoMeta.toByteArray())
        assertContainsOnly(thumbnail, HeifThumbnailExtractor(second, second.size, layout).extract())

        // And this exception doesn't change anything for the next files
        val third = FakeSource(heic(indexFirst = false, items, picture))
        assertContainsOnly(thumbnail, HeifThumbnailExtractor(third, third.size, layout).extract())
        assertEquals(1, third.reads.size)
    }

    @Test
    fun aWrongFileSizeIsHarmless() = runTest {
        val items = listOf(thumbnailItem(2, thumbnail, 512))
        val file = heic(indexFirst = false, items, picture)
        listOf(-5_000, 5_000, 1_000_000).forEach { difference ->
            val layout = HeifLayout()
            val first = FakeSource(file)
            HeifThumbnailExtractor(first, first.size, layout).extract()
            assertContainsOnly(thumbnail, HeifThumbnailExtractor(FakeSource(file), first.size + difference, layout).extract())
        }
    }

    @Test
    fun smallestGoodEnoughThumbnailIsPicked() = runTest {
        val items = listOf(
            thumbnailItem(2, ByteArray(300) { 1 }, 1_616),
            thumbnailItem(3, ByteArray(200) { 2 }, 320),
            thumbnailItem(4, ByteArray(100) { 3 }, 160),
        )
        val extracted = HeifThumbnailExtractor(FakeSource(heic(indexFirst = true, items, picture))).extract()

        assertContainsOnly(ByteArray(200) { 2 }, extracted)
    }

    @Test
    fun rotationIsKept() = runTest {
        val items = listOf(thumbnailItem(2, thumbnail, 320, rotation = 3))
        val extracted = HeifThumbnailExtractor(FakeSource(heic(indexFirst = true, items, picture))).extract()!!.toByteString()

        assertTrue(extracted.indexOf(box("irot") { writeByte(3) }) > 0)
    }

    @Test
    fun exifThumbnailIsUsedWhenThereIsNoOther() = runTest {
        // Xiaomi layout
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(10_000) { 7 }
        val items = listOf(Item(2, "Exif", exif(jpeg), isThumbnail = false))
        val extracted = HeifThumbnailExtractor(FakeSource(heic(indexFirst = true, items, picture))).extract()

        assertArrayEquals(jpeg, extracted)
    }

    @Test
    fun exifThumbnailGetsTheRotationOfThePicture() = runTest {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(10_000) { 7 }
        val items = listOf(Item(2, "Exif", exif(jpeg), isThumbnail = false))
        val file = heic(indexFirst = true, items, picture, pictureRotation = 3)
        val extracted = HeifThumbnailExtractor(FakeSource(file)).extract()!!.toByteString()

        assertEquals("ffd8ffe1", extracted.substring(0, 4).hex())
        val orientation = extracted.indexOf(Buffer().writeShort(0x0112).writeShort(3).writeInt(1).readByteString())
        assertEquals(6, extracted[orientation + 9].toInt())
        assertTrue(extracted.endsWith(jpeg.copyOfRange(2, jpeg.size)))
    }

    @Test
    fun pictureWithoutThumbnailGivesNothing() = runTest {
        assertNull(HeifThumbnailExtractor(FakeSource(heic(indexFirst = true, emptyList(), picture))).extract())
    }

    @Test
    fun otherContentGivesNothing() = runTest {
        listOf(ByteArray(0), ByteArray(50_000), """{"result":"error"}""".toByteArray()).forEach { content ->
            assertNull(HeifThumbnailExtractor(FakeSource(content)).extract())
        }
    }

    @Test
    fun truncatedOrCorruptedFilesNeverCrash() = runTest {
        val smallThumbnail = ByteArray(50) { 9 }
        listOf(true, false).forEach { indexFirst ->
            val items = listOf(thumbnailItem(2, smallThumbnail, 320))
            val file = heic(indexFirst, items, picture = ByteArray(50))
            // As if the previous file had everything at the end
            fun layout() = HeifLayout().apply { update(fileSize = 1_000_000, firstNeededByte = 999_000) }

            file.indices.forEach { length ->
                HeifThumbnailExtractor(FakeSource(file.copyOf(length))).extract()
                HeifThumbnailExtractor(FakeSource(file.copyOf(length)), length.toLong(), layout()).extract()
            }
            file.indices.forEach { index ->
                listOf(0x00, 0x01, 0x7F, 0xFF).forEach { value ->
                    val corruptedFile = file.copyOf().also { it[index] = value.toByte() }
                    HeifThumbnailExtractor(FakeSource(corruptedFile)).extract()
                    HeifThumbnailExtractor(FakeSource(corruptedFile), file.size.toLong(), layout()).extract()
                }
            }
        }
    }

    /** Checks that [heic] is a standalone file, whose only picture is made of [data]. */
    private fun assertContainsOnly(data: ByteArray, heic: ByteArray?) {
        assertNotNull(heic)
        val content = heic!!.toByteString()
        val mdat = box("mdat") { write(data) }

        assertEquals("ftypheic", content.substring(4, 12).utf8())
        assertTrue(content.endsWith(mdat))

        // The location must point to the data
        val iloc = Buffer().write(content.substring(content.indexOf("iloc".toByteArray().toByteString()) + 4))
        iloc.skip(14) // Up to the offset of the first item
        assertEquals(content.size - data.size, iloc.readInt())
        assertEquals(data.size, iloc.readInt())
    }

    private class FakeSource(private val content: ByteArray) : ByteRangeSource {
        val reads = mutableListOf<Pair<Long, Int>>()
        var bytesRead = 0
        val size get() = content.size.toLong()

        override suspend fun read(offset: Long, length: Int): ByteArray {
            reads += offset to length
            if (offset >= content.size) return ByteArray(0)
            val end = minOf(offset + length, content.size.toLong()).toInt()
            return content.copyOfRange(offset.toInt(), end).also { bytesRead += it.size }
        }
    }

    //region Sample files
    private class Item(
        val id: Int,
        val type: String,
        val data: ByteArray,
        val isThumbnail: Boolean,
        val properties: List<ByteString> = emptyList(),
    )

    private fun thumbnailItem(id: Int, data: ByteArray, width: Int, rotation: Int = 0) = Item(
        id = id,
        type = "hvc1",
        data = data,
        isThumbnail = true,
        properties = listOf(
            box("hvcC") { write(ByteArray(100)) },
            box("ispe") { writeInt(0).writeInt(width).writeInt(width * 3 / 4) },
            box("irot") { writeByte(rotation) },
        ),
    )

    private fun heic(indexFirst: Boolean, items: List<Item>, picture: ByteArray, pictureRotation: Int = 0): ByteArray {
        val pictureItem = Item(
            id = 1,
            type = "hvc1",
            data = picture,
            isThumbnail = false,
            properties = listOf(box("irot") { writeByte(pictureRotation) }),
        )
        // Phones put the thumbnail right next to the index
        val allItems = if (indexFirst) items + pictureItem else listOf(pictureItem) + items

        val ftyp = box("ftyp") { writeUtf8("heic").writeInt(0).writeUtf8("mif1") }
        val mdat = box("mdat") { allItems.forEach { write(it.data) } }
        val metaSize = meta(allItems, 0).size
        val dataOffset = ftyp.size + 8 + if (indexFirst) metaSize else 0
        val meta = meta(allItems, dataOffset)

        return Buffer().write(ftyp).apply {
            if (indexFirst) write(meta).write(mdat) else write(mdat).write(meta).write(box("sefd") { write(ByteArray(100)) })
        }.readByteArray()
    }

    private fun meta(items: List<Item>, dataOffset: Int) = box("meta") {
        writeInt(0)
        write(box("hdlr") { writeInt(0).writeInt(0).writeUtf8("pict").write(ByteArray(13)) })
        write(box("pitm") { writeInt(0).writeShort(1) })
        write(
            box("iinf") {
                writeInt(0).writeShort(items.size)
                items.forEach { item ->
                    write(box("infe") { writeInt(2 shl 24).writeShort(item.id).writeShort(0).writeUtf8(item.type).writeByte(0) })
                }
            }
        )
        write(
            box("iref") {
                writeInt(0)
                items.filter { it.isThumbnail }.forEach { item ->
                    write(box("thmb") { writeShort(item.id).writeShort(1).writeShort(1) })
                }
            }
        )
        val properties = items.flatMap { it.properties }
        write(
            box("iprp") {
                write(box("ipco") { properties.forEach(::write) })
                write(
                    box("ipma") {
                        writeInt(0).writeInt(items.size)
                        var index = 1
                        items.forEach { item ->
                            writeShort(item.id).writeByte(item.properties.size)
                            item.properties.forEach { _ -> writeByte(index++) }
                        }
                    }
                )
            }
        )
        write(
            box("iloc") {
                writeInt(0).writeByte(0x44).writeByte(0).writeShort(items.size)
                var offset = dataOffset
                items.forEach { item ->
                    writeShort(item.id).writeShort(0).writeShort(1).writeInt(offset).writeInt(item.data.size)
                    offset += item.data.size
                }
            }
        )
    }

    private fun exif(jpeg: ByteArray): ByteArray = Buffer()
        .writeInt(6).writeUtf8("Exif").writeShort(0)
        .writeUtf8("II").writeShortLe(42).writeIntLe(8)
        .writeShortLe(1).write(ByteArray(12)).writeIntLe(26) // First directory, followed by the one of the thumbnail
        .writeShortLe(2)
        .writeShortLe(0x0201).writeShortLe(4).writeIntLe(1).writeIntLe(56)
        .writeShortLe(0x0202).writeShortLe(4).writeIntLe(1).writeIntLe(jpeg.size)
        .writeIntLe(0)
        .write(jpeg)
        .readByteArray()

    private fun box(type: String, writeContent: Buffer.() -> Unit): ByteString {
        val content = Buffer().apply(writeContent).readByteString()
        return Buffer().writeInt(8 + content.size).writeUtf8(type).write(content).readByteString()
    }
    //endregion
}
