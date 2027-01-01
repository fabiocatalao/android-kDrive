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

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8

/**
 * Extracts the small picture that cameras embed in their HEIC files, by reading as little of the file as possible.
 *
 * A HEIC file is a list of boxes. The `meta` box is the index: it tells where each picture (an "item") is stored, and which one
 * is the thumbnail of the main picture. Its location depends on the device:
 * - iPhones store it at the beginning of the file, directly followed by the thumbnail.
 * - Samsung phones store it at the end of the file, directly preceded by the thumbnail.
 * - Xiaomi phones have no thumbnail item, but a JPEG one in the Exif metadata.
 *
 * So one or two small reads are enough most of the time. With a [layout], the files of the phones that store everything at the end
 * need only one, as soon as another one has been read.
 *
 * Format specification: ISO/IEC 14496-12 (boxes) and ISO/IEC 23008-12 (HEIF).
 *
 * @param fileSize The size of the file, or null if it's unknown.
 * @param layout What is known about the files that have already been read. Share it between the files that look alike.
 */
class HeifThumbnailExtractor(
    source: ByteRangeSource,
    private val fileSize: Long? = null,
    private val layout: HeifLayout = HeifLayout(),
) {

    private val reader = BufferedRangeReader(source)

    /** Returns a standalone HEIC or JPEG file that only contains the thumbnail, or null if there's none that can be used. */
    suspend fun extract(): ByteArray? = try {
        (findMetaAtTheEnd() ?: findMeta())?.let { meta -> extractThumbnailItem(meta) ?: extractExifThumbnail(meta) }
    } catch (_: MalformedHeifException) {
        null
    }

    /** Reads the end of the file directly, when that's where the index of the previous file was. */
    private suspend fun findMetaAtTheEnd(): HeifMeta? {
        val tailLength = minOf(layout.tailLength.toLong(), fileSize ?: 0L).toInt()
        if (fileSize == null || tailLength <= 0) return null

        val tailStart = fileSize - tailLength
        val tail = reader.readAvailable(tailStart, tailLength)
        return tail.findPictureMetas().firstNotNullOfOrNull { (position, content) ->
            try {
                HeifMeta.parse(content, offset = tailStart + position)
            } catch (_: MalformedHeifException) {
                null // Only looked like an index
            }
        }
    }

    private suspend fun findMeta(): HeifMeta? {
        var position = 0L
        repeat(MAX_TOP_LEVEL_BOXES) { index ->
            // When the index is at the end, what is needed is around it: the thumbnail is before, and the end of the index after.
            val header = reader.read(position, LARGE_BOX_HEADER_SIZE, before = READ_BEFORE_META, after = READ_AFTER_META)
            val type = header.ascii(4)
            if (index == 0 && type != "ftyp") return null

            var headerSize = BOX_HEADER_SIZE
            var boxSize = header.uint(0)
            if (boxSize == 1L) {
                headerSize = LARGE_BOX_HEADER_SIZE
                boxSize = header.ulong(8)
            }
            if (boxSize < headerSize) return null // Also covers 0, which means "until the end of the file"

            if (type == "meta") {
                if (boxSize > MAX_META_SIZE) return null
                return HeifMeta.parse(reader.read(position + headerSize, (boxSize - headerSize).toInt()), offset = position)
            }
            position += boxSize
        }
        return null
    }

    private suspend fun extractThumbnailItem(meta: HeifMeta): ByteArray? {
        val candidates = meta.thumbnailIds.mapNotNull { id ->
            val location = meta.locations[id]?.takeIf { it.length in 1..MAX_THUMBNAIL_SIZE } ?: return@mapNotNull null
            val type = meta.itemTypes[id]?.takeIf { it == HEVC_ITEM || it == JPEG_ITEM } ?: return@mapNotNull null
            val properties = meta.propertiesOf(id)
            if (type == HEVC_ITEM && properties.none { it.type == "hvcC" }) return@mapNotNull null
            val longSide = properties.find { it.type == "ispe" }?.let { maxOf(it.content.uint(4), it.content.uint(8)) } ?: 0L
            Candidate(type, location, properties, longSide)
        }.sortedBy { it.longSide }

        // Some cameras embed several sizes, take the smallest one that still looks good in a grid
        val thumbnail = candidates.find { it.longSide >= GOOD_ENOUGH_LONG_SIDE } ?: candidates.lastOrNull() ?: return null
        val data = reader.read(thumbnail.location.offset, thumbnail.location.length.toInt()).toByteArray()
        fileSize?.let { layout.update(fileSize = it, firstNeededByte = minOf(meta.offset, thumbnail.location.offset)) }

        return when (thumbnail.type) {
            JPEG_ITEM -> buildJpeg(data, meta.primaryRotation)
            else -> buildHeic(data, thumbnail.properties)
        }
    }

    private suspend fun extractExifThumbnail(meta: HeifMeta): ByteArray? {
        val exifId = meta.itemTypes.entries.find { it.value == EXIF_ITEM }?.key ?: return null
        val exif = meta.locations[exifId] ?: return null
        if (exif.length < MIN_EXIF_SIZE) return null

        // The item starts with the distance to the TIFF header, every offset is then relative to this header
        val start = reader.read(exif.offset, 4, after = READ_AFTER_EXIF)
        val tiff = exif.offset + 4 + start.uint(0)
        val exifEnd = exif.offset + exif.length

        suspend fun read(offset: Long, length: Int): ByteView {
            if (offset < 0 || tiff + offset + length > exifEnd) throw MalformedHeifException()
            return reader.read(tiff + offset, length, after = READ_AFTER_EXIF)
        }

        val header = read(0, 8)
        val isLittleEndian = when (header.ascii(0, 2)) {
            "II" -> true
            "MM" -> false
            else -> return null
        }

        val firstDirectory = header.uint(4, isLittleEndian)
        val firstDirectoryCount = read(firstDirectory, 2).ushort(0, isLittleEndian)
        val thumbnailDirectory = read(firstDirectory + 2 + firstDirectoryCount * TIFF_ENTRY_SIZE, 4).uint(0, isLittleEndian)
        if (thumbnailDirectory == 0L) return null

        val entriesCount = read(thumbnailDirectory, 2).ushort(0, isLittleEndian)
        val entries = read(thumbnailDirectory + 2, entriesCount * TIFF_ENTRY_SIZE)
        var jpegOffset = 0L
        var jpegLength = 0L
        repeat(entriesCount) { index ->
            val entry = index * TIFF_ENTRY_SIZE
            when (entries.ushort(entry, isLittleEndian)) {
                TIFF_TAG_JPEG_OFFSET -> jpegOffset = entries.uint(entry + 8, isLittleEndian)
                TIFF_TAG_JPEG_LENGTH -> jpegLength = entries.uint(entry + 8, isLittleEndian)
            }
        }
        if (jpegOffset == 0L || jpegLength !in 1..MAX_THUMBNAIL_SIZE) return null

        return buildJpeg(read(jpegOffset, jpegLength.toInt()).toByteArray(), meta.primaryRotation)
    }

    private class Candidate(val type: String, val location: ItemLocation, val properties: List<HeifBox>, val longSide: Long)

    companion object {
        private const val HEVC_ITEM = "hvc1"
        private const val JPEG_ITEM = "jpeg"
        private const val EXIF_ITEM = "Exif"

        private const val MAX_TOP_LEVEL_BOXES = 8
        private const val MAX_META_SIZE = 512L * 1_024L
        private const val MAX_THUMBNAIL_SIZE = 256L * 1_024L
        private const val GOOD_ENOUGH_LONG_SIDE = 300L

        private const val READ_BEFORE_META = 64 * 1_024
        private const val READ_AFTER_META = 48 * 1_024
        private const val READ_AFTER_EXIF = 32 * 1_024

        private const val MIN_EXIF_SIZE = 12L
        private const val TIFF_ENTRY_SIZE = 12
        private const val TIFF_TAG_JPEG_OFFSET = 0x0201
        private const val TIFF_TAG_JPEG_LENGTH = 0x0202
    }
}

/** Remembers where the last file had its index and its thumbnail, because the next one often comes from the same phone. */
class HeifLayout {

    /** How much of the end of the file contains both of them, or 0 if they aren't there. */
    @Volatile
    internal var tailLength = 0
        private set

    internal fun update(fileSize: Long, firstNeededByte: Long) {
        if (firstNeededByte < BEGINNING_SIZE) {
            tailLength = 0
            return
        }
        // Otherwise it's an exception, like the pictures that are followed by a video: keep what is known about the others
        val neededLength = fileSize - firstNeededByte
        if (neededLength in 1..MAX_TAIL_LENGTH) {
            // The size of the thumbnail depends on the picture, so keep some margin
            tailLength = (neededLength + neededLength / 2).coerceIn(MIN_TAIL_LENGTH, MAX_TAIL_LENGTH).toInt()
        }
    }

    private companion object {
        const val BEGINNING_SIZE = 16L * 1_024L
        const val MIN_TAIL_LENGTH = 48L * 1_024L
        const val MAX_TAIL_LENGTH = 192L * 1_024L
    }
}

/** Keeps what has already been read, because the next part that is needed is usually next to the previous one. */
private class BufferedRangeReader(private val source: ByteRangeSource) {

    private class Chunk(val offset: Long, val bytes: ByteArray)

    private val chunks = mutableListOf<Chunk>()

    /**
     * Returns exactly [length] bytes. If they haven't been read yet, also reads what surrounds them: at least [before] bytes
     * before them, and [after] bytes after their start.
     */
    suspend fun read(offset: Long, length: Int, before: Int = 0, after: Int = 0): ByteView {
        if (offset < 0 || length < 0) throw MalformedHeifException()
        find(offset, length)?.let { return it }
        if (chunks.size >= MAX_READS) throw MalformedHeifException()

        val start = (offset - before).coerceAtLeast(0L)
        val end = offset + maxOf(length, after, MIN_READ_SIZE)
        // At the beginning of the file, no need to read more than the minimum
        val readLength = if (offset == 0L) MIN_READ_SIZE else (end - start).toInt()
        chunks += Chunk(start, source.read(start, readLength))

        return find(offset, length) ?: throw MalformedHeifException()
    }

    /** Returns up to [length] bytes, or fewer if the file ends before. */
    suspend fun readAvailable(offset: Long, length: Int): ByteView {
        val bytes = source.read(offset, length)
        chunks += Chunk(offset, bytes)
        return ByteView(bytes, 0, bytes.size)
    }

    private fun find(offset: Long, length: Int): ByteView? {
        val chunk = chunks.find { offset >= it.offset && offset + length <= it.offset + it.bytes.size } ?: return null
        val start = (offset - chunk.offset).toInt()
        return ByteView(chunk.bytes, start, start + length)
    }

    private companion object {
        const val MAX_READS = 6
        const val MIN_READ_SIZE = 16 * 1_024
    }
}

private class ItemLocation(val offset: Long, val length: Long)

private class HeifBox(val type: String, val content: ByteView)

/** The parts of the `meta` box that are needed to find a thumbnail. */
private class HeifMeta(
    val offset: Long,
    primaryId: Long,
    val thumbnailIds: List<Long>,
    val itemTypes: Map<Long, String>,
    val locations: Map<Long, ItemLocation>,
    private val properties: List<HeifBox>,
    private val propertyIndexes: Map<Long, List<Int>>,
) {

    /** Number of anti-clockwise quarter turns to apply to display the main picture. */
    val primaryRotation: Int = propertiesOf(primaryId).find { it.type == "irot" }?.let { it.content.ubyte(0) and 3 } ?: 0

    fun propertiesOf(itemId: Long): List<HeifBox> {
        return propertyIndexes[itemId].orEmpty().mapNotNull { properties.getOrNull(it - 1) } // Indexes start at 1
    }

    companion object {

        /** @param offset Where the box starts in the file. */
        fun parse(content: ByteView, offset: Long): HeifMeta {
            val boxes = content.boxes(FULL_BOX_HEADER_SIZE)
            fun box(type: String) = boxes.find { it.type == type }?.content

            val primaryId = box("pitm")?.let { it.sized(4, if (it.ubyte(0) == 0) 2 else 4) } ?: throw MalformedHeifException()
            val itemProperties = box("iprp")?.boxes().orEmpty()

            return HeifMeta(
                offset = offset,
                primaryId = primaryId,
                thumbnailIds = box("iref")?.let { parseThumbnailIds(it, primaryId) }.orEmpty(),
                itemTypes = box("iinf")?.let(::parseItemTypes).orEmpty(),
                locations = box("iloc")?.let(::parseLocations).orEmpty(),
                properties = itemProperties.find { it.type == "ipco" }?.content?.boxes().orEmpty(),
                propertyIndexes = itemProperties.find { it.type == "ipma" }?.content?.let(::parsePropertyIndexes).orEmpty(),
            )
        }

        private fun parseThumbnailIds(iref: ByteView, primaryId: Long): List<Long> {
            val idSize = if (iref.ubyte(0) == 0) 2 else 4
            return iref.boxes(FULL_BOX_HEADER_SIZE).filter { it.type == "thmb" }.mapNotNull { (_, reference) ->
                val targets = List(reference.ushort(idSize)) { reference.sized(idSize + 2 + it * idSize, idSize) }
                reference.sized(0, idSize).takeIf { primaryId in targets }
            }
        }

        private fun parseItemTypes(iinf: ByteView): Map<Long, String> {
            val entriesOffset = FULL_BOX_HEADER_SIZE + if (iinf.ubyte(0) == 0) 2 else 4
            return iinf.boxes(entriesOffset).filter { it.type == "infe" && it.content.ubyte(0) >= 2 }.associate { (_, entry) ->
                val idSize = if (entry.ubyte(0) == 2) 2 else 4
                entry.sized(4, idSize) to entry.ascii(4 + idSize + 2)
            }
        }

        private fun parseLocations(iloc: ByteView): Map<Long, ItemLocation> {
            val version = iloc.ubyte(0)
            val offsetSize = iloc.ubyte(4) shr 4
            val lengthSize = iloc.ubyte(4) and 0xF
            val baseOffsetSize = iloc.ubyte(5) shr 4
            val indexSize = if (version == 0) 0 else iloc.ubyte(5) and 0xF
            val idSize = if (version == 2) 4 else 2

            var position = 6
            fun next(size: Int): Long = iloc.sized(position, size).also { position += size }

            return buildMap {
                repeat(next(idSize).toInt()) {
                    val id = next(idSize)
                    val constructionMethod = if (version == 0) 0 else next(2).toInt() and 0xF
                    next(2) // Data reference index
                    val baseOffset = next(baseOffsetSize)
                    val extentsCount = next(2).toInt()
                    repeat(extentsCount) {
                        next(indexSize)
                        val offset = baseOffset + next(offsetSize)
                        val length = next(lengthSize)
                        // Only keep the items that are stored in one piece, directly in the file
                        if (extentsCount == 1 && constructionMethod == 0) put(id, ItemLocation(offset, length))
                    }
                }
            }
        }

        private fun parsePropertyIndexes(ipma: ByteView): Map<Long, List<Int>> {
            val idSize = if (ipma.ubyte(0) == 0) 2 else 4
            val hasLargeIndexes = ipma.ubyte(3) and 1 == 1

            var position = 8
            fun next(size: Int): Long = ipma.sized(position, size).also { position += size }

            return buildMap {
                repeat(ipma.uint(4).toInt()) {
                    val id = next(idSize)
                    // The first bit tells if the property is essential
                    val indexesCount = next(1).toInt()
                    put(id, List(indexesCount) { if (hasLargeIndexes) next(2).toInt() and 0x7FFF else next(1).toInt() and 0x7F })
                }
            }
        }
    }
}

/** A bounds-checked view on big-endian data, unless told otherwise. */
private class ByteView(private val bytes: ByteArray, private val start: Int, private val end: Int) {

    fun sized(offset: Int, size: Int, isLittleEndian: Boolean = false): Long {
        checkBounds(offset, size)
        return (0 until size).fold(0L) { value, index ->
            val byteIndex = if (isLittleEndian) size - 1 - index else index
            (value shl 8) or (bytes[start + offset + byteIndex].toLong() and 0xFF)
        }
    }

    fun ubyte(offset: Int): Int = sized(offset, 1).toInt()
    fun ushort(offset: Int, isLittleEndian: Boolean = false): Int = sized(offset, 2, isLittleEndian).toInt()
    fun uint(offset: Int, isLittleEndian: Boolean = false): Long = sized(offset, 4, isLittleEndian)
    fun ulong(offset: Int): Long = sized(offset, 8)

    fun ascii(offset: Int, length: Int = 4): String {
        checkBounds(offset, length)
        return String(bytes, start + offset, length, Charsets.ISO_8859_1)
    }

    fun toByteArray(): ByteArray = bytes.copyOfRange(start, end)

    fun boxes(offset: Int = 0): List<HeifBox> = buildList {
        var position = offset
        while (start + position + BOX_HEADER_SIZE <= end) {
            val size = uint(position)
            if (size < BOX_HEADER_SIZE || start + position + size > end) throw MalformedHeifException()
            val content = ByteView(bytes, start + position + BOX_HEADER_SIZE, start + position + size.toInt())
            add(HeifBox(ascii(position + 4), content))
            position += size.toInt()
        }
    }

    /**
     * Looks for what could be the index of a picture when its position is unknown, and returns its position and its content.
     * It always starts with a `hdlr` box that tells it's about a picture, unlike the one of a video.
     */
    fun findPictureMetas(): Sequence<Pair<Int, ByteView>> = sequence {
        for (position in 0..end - start - PICTURE_META_MIN_SIZE) {
            if (bytes[start + position + 4] != 'm'.code.toByte()) continue // Much faster than reading the whole type
            val isPictureMeta = ascii(position + 4) == "meta" && ascii(position + 16) == "hdlr" && ascii(position + 28) == "pict"
            val size = uint(position)
            if (isPictureMeta && size >= PICTURE_META_MIN_SIZE && position + size <= end - start) {
                yield(position to ByteView(bytes, start + position + BOX_HEADER_SIZE, start + position + size.toInt()))
            }
        }
    }

    private fun checkBounds(offset: Int, length: Int) {
        if (offset < 0 || length < 0 || start.toLong() + offset + length > end) throw MalformedHeifException()
    }
}

private operator fun HeifBox.component1() = type
private operator fun HeifBox.component2() = content

private class MalformedHeifException : Exception()

private const val BOX_HEADER_SIZE = 8
private const val LARGE_BOX_HEADER_SIZE = 16
private const val FULL_BOX_HEADER_SIZE = 4 // Version and flags
private const val PICTURE_META_MIN_SIZE = 32 // Up to the type of the `hdlr` box, included

//region Output files
/** The properties needed to decode the thumbnail and to display it in the right orientation and colors. */
private val usefulProperties = setOf("hvcC", "pixi", "colr", "irot", "imir")
private val essentialProperties = setOf("hvcC", "clap", "irot", "imir")

/** Builds a HEIC file in which the thumbnail is the main, and only, picture. */
private fun buildHeic(data: ByteArray, properties: List<HeifBox>): ByteArray {
    // Cropping must come before the rotation
    val keptProperties = sizeProperties(properties) +
            properties.filter { it.type in usefulProperties }.distinctBy { it.type }.map { it.type to it.content.toByteArray() }

    val fileType = box("ftyp") { writeUtf8("heic").writeInt(0).writeUtf8("mif1").writeUtf8("heic") }

    fun meta(dataOffset: Int) = fullBox("meta") {
        write(fullBox("hdlr") { writeInt(0).writeUtf8("pict").write(ByteArray(12)).writeByte(0) })
        write(fullBox("pitm") { writeShort(1) })
        write(
            fullBox("iloc") {
                writeByte(0x44).writeByte(0) // Offsets and lengths use 4 bytes, there's no base offset
                writeShort(1).writeShort(1).writeShort(0).writeShort(1).writeInt(dataOffset).writeInt(data.size)
            }
        )
        write(
            fullBox("iinf") {
                writeShort(1)
                write(fullBox("infe", version = 2) { writeShort(1).writeShort(0).writeUtf8("hvc1").writeByte(0) })
            }
        )
        write(
            box("iprp") {
                write(box("ipco") { keptProperties.forEach { (type, content) -> write(box(type) { write(content) }) } })
                write(
                    fullBox("ipma") {
                        writeInt(1).writeShort(1).writeByte(keptProperties.size)
                        keptProperties.forEachIndexed { index, (type, _) ->
                            writeByte((index + 1) or if (type in essentialProperties) 0x80 else 0)
                        }
                    }
                )
            }
        )
    }

    val metaSize = meta(dataOffset = 0).size
    return Buffer()
        .write(fileType)
        .write(meta(dataOffset = fileType.size + metaSize + BOX_HEADER_SIZE))
        .write(box("mdat") { write(data) })
        .readByteArray()
}

/**
 * Some cameras declare a size that isn't the one of the encoded thumbnail, which decoders can refuse. So declare the real size,
 * and crop what exceeds the size that was declared, because it's only padding.
 */
private fun sizeProperties(properties: List<HeifBox>): List<Pair<String, ByteArray>> {
    val declaredSize = properties.find { it.type == "ispe" }?.content ?: return emptyList()
    val realSize = properties.find { it.type == "hvcC" }?.let { HevcPictureSize.parse(it.content.toByteArray()) }
        ?: return listOf("ispe" to declaredSize.toByteArray())

    val width = minOf(declaredSize.uint(4), realSize.width.toLong()).toInt()
    val height = minOf(declaredSize.uint(8), realSize.height.toLong()).toInt()
    val size = Buffer().writeInt(0).writeInt(realSize.width).writeInt(realSize.height).readByteArray()
    if (width == 0 || height == 0 || (width == realSize.width && height == realSize.height)) return listOf("ispe" to size)

    // Width, height, then distance between the centers, each one as a fraction
    val crop = Buffer()
        .writeInt(width).writeInt(1)
        .writeInt(height).writeInt(1)
        .writeInt(width - realSize.width).writeInt(2)
        .writeInt(height - realSize.height).writeInt(2)
        .readByteArray()
    return listOf("ispe" to size, "clap" to crop)
}

private fun box(type: String, writeContent: Buffer.() -> Unit): ByteString {
    val content = Buffer().apply(writeContent)
    return Buffer()
        .writeInt(BOX_HEADER_SIZE + content.size.toInt())
        .write(type.encodeUtf8())
        .apply { writeAll(content) }
        .readByteString()
}

private fun fullBox(type: String, version: Int = 0, writeContent: Buffer.() -> Unit): ByteString = box(type) {
    writeByte(version).write(ByteArray(3))
    writeContent()
}

private val jpegStart = "ffd8".decodeHex()

/** Adds the rotation to the JPEG, because it was only stored in the HEIC file. */
private fun buildJpeg(data: ByteArray, antiClockwiseQuarterTurns: Int): ByteArray? {
    if (data.size < jpegStart.size || !jpegStart.rangeEquals(0, data, 0, jpegStart.size)) return null

    val exifOrientation = when (antiClockwiseQuarterTurns) {
        1 -> 8
        2 -> 3
        3 -> 6
        else -> return data
    }

    val exif = Buffer()
        .writeUtf8("Exif").writeShort(0)
        .writeUtf8("MM").writeShort(42).writeInt(8) // TIFF header, followed by the only directory
        .writeShort(1) // With only one entry: orientation (0x0112), stored as one short
        .writeShort(0x0112).writeShort(3).writeInt(1).writeShort(exifOrientation).writeShort(0)
        .writeInt(0)

    return Buffer()
        .write(jpegStart)
        .writeShort(0xFFE1).writeShort(exif.size.toInt() + 2).apply { writeAll(exif) }
        .write(data, jpegStart.size, data.size - jpegStart.size)
        .readByteArray()
}
//endregion
