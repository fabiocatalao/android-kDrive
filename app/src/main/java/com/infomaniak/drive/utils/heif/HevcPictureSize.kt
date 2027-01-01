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

data class HevcPictureSize(val width: Int, val height: Int) {

    companion object {
        private const val NAL_ARRAYS_OFFSET = 22
        private const val SPS_NAL_TYPE = 33
        private const val NAL_HEADER_SIZE = 2
        private const val MAX_SIZE = 16_384

        /**
         * Reads the real size of a picture in its decoder configuration (the content of the `hvcC` box, see ISO/IEC 14496-15).
         * Returns null if it can't be found.
         */
        fun parse(decoderConfiguration: ByteArray): HevcPictureSize? = try {
            findSps(decoderConfiguration)?.let(::parseSps)
        } catch (_: IndexOutOfBoundsException) {
            null
        }

        private fun findSps(configuration: ByteArray): ByteArray? {
            fun ubyte(index: Int) = configuration[index].toInt() and 0xFF
            fun ushort(index: Int) = (ubyte(index) shl 8) or ubyte(index + 1)

            var position = NAL_ARRAYS_OFFSET + 1
            repeat(ubyte(NAL_ARRAYS_OFFSET)) {
                val type = ubyte(position) and 0x3F
                val count = ushort(position + 1)
                position += 3
                repeat(count) {
                    val start = position + 2
                    val end = start + ushort(position)
                    if (end > configuration.size) return null
                    if (type == SPS_NAL_TYPE) return configuration.copyOfRange(minOf(start + NAL_HEADER_SIZE, end), end)
                    position = end
                }
            }
            return null
        }

        /** See "Sequence parameter set RBSP syntax" in ITU-T H.265. */
        private fun parseSps(sps: ByteArray): HevcPictureSize? = with(BitReader(sps.withoutEmulationPrevention())) {
            skip(4) // sps_video_parameter_set_id
            val maxSubLayersMinus1 = read(3)
            if (maxSubLayersMinus1 != 0) return null // Never used for still pictures
            skip(1) // sps_temporal_id_nesting_flag
            skip(96) // profile_tier_level
            readExpGolomb() // sps_seq_parameter_set_id
            val chromaFormat = readExpGolomb()
            if (chromaFormat == 3) skip(1) // separate_colour_plane_flag
            val codedWidth = readExpGolomb()
            val codedHeight = readExpGolomb()
            if (codedWidth !in 1..MAX_SIZE || codedHeight !in 1..MAX_SIZE) return null

            val hasCrop = read(1) == 1
            if (!hasCrop) return HevcPictureSize(codedWidth, codedHeight)

            val horizontalUnit = if (chromaFormat == 1 || chromaFormat == 2) 2 else 1
            val verticalUnit = if (chromaFormat == 1) 2 else 1
            val width = codedWidth - (readExpGolomb() + readExpGolomb()) * horizontalUnit
            val height = codedHeight - (readExpGolomb() + readExpGolomb()) * verticalUnit
            return if (width in 1..codedWidth && height in 1..codedHeight) HevcPictureSize(width, height) else null
        }

        /** Removes the 3 of each 0, 0, 3 sequence. */
        private fun ByteArray.withoutEmulationPrevention(): ByteArray {
            var zeros = 0
            return filter { byte ->
                val isPrevention = zeros >= 2 && byte.toInt() == 3
                zeros = if (byte.toInt() == 0) zeros + 1 else 0
                !isPrevention
            }.toByteArray()
        }
    }

    private class BitReader(private val bytes: ByteArray) {
        private var position = 0

        fun skip(count: Int) {
            position += count
        }

        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                value = (value shl 1) or ((bytes[position / 8].toInt() shr (7 - position % 8)) and 1)
                position++
            }
            return value
        }

        fun readExpGolomb(): Int {
            var zeros = 0
            while (read(1) == 0) zeros++
            if (zeros > 30) throw IndexOutOfBoundsException()
            return (1 shl zeros) - 1 + read(zeros)
        }
    }
}
