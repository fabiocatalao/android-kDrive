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

import okio.ByteString.Companion.decodeHex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HevcPictureSizeTest {

    // Decoder configurations of thumbnails that come from real phones
    private val simple = (
            "01016000000000000000000078f000fcfdf8f800000303200001001840010c01ffff01600000030000030000030000030078" +
                    "3c09210001002342010101600000030000030000030000030078a00402018168f4aec96f006e0a0c0c0122000100084401c0" +
                    "2425606632"
            ).decodeHex().toByteArray()
    private val cropped = (
            "01016000000000000000000099f000fcfdf8f800000b03a00001001840010c01ffff01600000030000030000030000030099" +
                    "2c09a10001002542010101600000030000030000030000030099a0040203c7de8b4aec96e6e0a0c0c0571429a20001000844" +
                    "01c062d6066320"
            ).decodeHex().toByteArray()

    @Test
    fun sizeIsRead() {
        assertEquals(HevcPictureSize(512, 384), HevcPictureSize.parse(simple))
    }

    @Test
    fun cropIsTakenIntoAccount() {
        assertEquals(HevcPictureSize(512, 236), HevcPictureSize.parse(cropped))
    }

    @Test
    fun invalidConfigurationsGiveNothing() {
        assertNull(HevcPictureSize.parse(ByteArray(0)))
        assertNull(HevcPictureSize.parse(ByteArray(100)))
        assertNull(HevcPictureSize.parse(simple.copyOf(60)))
    }

    @Test
    fun corruptedConfigurationsNeverCrash() {
        cropped.indices.forEach { index ->
            (0..0xFF).forEach { value -> HevcPictureSize.parse(cropped.copyOf().also { it[index] = value.toByte() }) }
        }
    }
}
