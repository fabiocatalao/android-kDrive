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
package com.infomaniak.drive.data.models.file

import com.infomaniak.drive.data.models.ExtensionType
import com.infomaniak.drive.data.models.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FileHeifTypeTest {

    @Test
    fun heifExtensionsAreDetectedRegardlessOfCase() {
        listOf("IMG_0001.HEIC", "photo.heic", "photo.heif", "DSC0001.HIF").forEach { name ->
            assertTrue(File(name = name).isHeif(), name)
        }
    }

    @Test
    fun otherNamesAreNotHeif() {
        listOf("photo.jpg", "photo.heic.zip", "heic", "").forEach { name ->
            assertFalse(File(name = name).isHeif(), name)
        }
    }

    @Test
    fun heifWithoutServerTypeIsAnImage() {
        assertEquals(ExtensionType.IMAGE, File(name = "IMG_0001.HEIC", extensionType = "").getFileType())
        assertEquals(ExtensionType.IMAGE, File(name = "IMG_0001.HEIC", extensionType = "unknown").getFileType())
    }

    @Test
    fun unknownTypeStaysUnknownForOtherFiles() {
        assertEquals(ExtensionType.UNKNOWN, File(name = "data.xyz", extensionType = "unknown").getFileType())
    }

    @Test
    fun folderNamedLikeAHeifPictureStaysAFolder() {
        assertEquals(ExtensionType.FOLDER, File(name = "pictures.heic", type = File.Type.DIRECTORY.value).getFileType())
    }
}
