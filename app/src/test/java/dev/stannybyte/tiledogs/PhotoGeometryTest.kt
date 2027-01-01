package dev.stannybyte.tiledogs

import org.junit.Assert.*
import org.junit.Test

class PhotoGeometryTest {
    @Test fun samsung200MpPhotoDownsamplesBeforeDecode() {
        assertEquals(PhotoGeometry.Size(768, 576), PhotoGeometry.fit(16_320, 12_240))
        assertEquals(PhotoGeometry.Size(576, 768), PhotoGeometry.fit(12_240, 16_320))
        assertEquals(PhotoGeometry.Size(128, 64), PhotoGeometry.fit(128, 64))
        assertEquals(PhotoGeometry.Size(1, 768), PhotoGeometry.fit(1, 20_000))
    }

    @Test fun corruptOrPathologicalHeadersFailBeforeAllocation() {
        for ((width, height) in listOf(0 to 800, -1 to 8, 30_001 to 1, 30_000 to 30_000,
            Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { PhotoGeometry.fit(width, height) }
        }
    }

    @Test fun filenamesCanOnlyComeFromCanonicalPrivateIds() {
        val id = ProfileId.create()
        assertEquals(id, ProfileId.requireValid(id))
        for (bad in listOf("../other", "a/b", "00000000-0000-4000-8000-00000000000A",
            "1-2-3-4-5", id + ".jpg", "$id/../other")) {
            assertFalse(ProfileId.isValid(bad))
            assertThrows(IllegalArgumentException::class.java) { ProfileId.requireValid(bad) }
        }
    }
}
