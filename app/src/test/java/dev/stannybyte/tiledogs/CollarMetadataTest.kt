package dev.stannybyte.tiledogs

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollarMetadataTest {
    @Test fun invalidBatteryReadNeverInventsPercentage() {
        val s = BatteryCapability.SERVICE
        val c = BatteryCapability.LEVEL
        assertNull(BatteryCapability.standard(s, c, false, byteArrayOf(50), 1))
        assertNull(BatteryCapability.standard(s, c, true, byteArrayOf(101), 1))
        assertNull(BatteryCapability.standard(s, c, true, byteArrayOf(-1), 1))
        assertNull(BatteryCapability.standard(s, c, true, byteArrayOf(50, 0), 1))
        assertNull(BatteryCapability.standard(c, s, true, byteArrayOf(50), 1))
        assertEquals(0, BatteryCapability.standard(s, c, true, byteArrayOf(0), 1)?.percent)
        assertEquals(100, BatteryCapability.standard(s, c, true, byteArrayOf(100), 1)?.percent)
        assertEquals(BatteryStatus.LOW, BatteryCapability.account("LEVEL2", 1)?.status)
        assertNull(BatteryCapability.account("LEVEL2", 1)?.percent)
        assertNull(BatteryCapability.account("UNKNOWN", 1))
    }

    @Test fun validLocationAndBatteryRoundtripAndUnknownMigration() {
        val meta = CollarMetadata(PhoneSighting(1.2, 2.3, 30f, 10_000, 12_000),
            BatteryCapability.account("NONE", 12_000))
        assertEquals(CollarMetadata(), CollarMetadataCodec.read(JSONObject()))
        assertEquals(meta, CollarMetadataCodec.read(CollarMetadataCodec.write(JSONObject(), meta)))
        assertFalse(meta.toString().contains("1.2"))
        assertFalse(meta.location.toString().contains("1.2"))
    }

    @Test fun oldOrInvalidLocationCannotOverwriteNewObservation() {
        val recent = PhoneSighting(12.0, 1.0, 11f, 40_000, 40_000)
        val older = PhoneSighting(1.0, 1.0, 11f, 30_000, 30_000)
        assertEquals(recent, CollarMetadata(recent).withSighting(older).location)
        assertEquals(recent, CollarMetadata(recent).withSighting(null).location)
        assertThrows(IllegalArgumentException::class.java) { PhoneSighting(91.0, 0.0, 10f, 1L, 1L) }
        assertThrows(IllegalArgumentException::class.java) { PhoneSighting(0.0, 0.0, 10f, 1L, 31_000L + 1L) }
    }

    @Test fun malformedOptionalFieldsAreIgnoredIndependently() {
        val row = JSONObject("""{"metadata":{"location":{"latitude":999},"battery":{"source":"STANDARD_BLE","percent":50.1,"observedAt":1}}}""")
        assertEquals(CollarMetadata(), CollarMetadataCodec.read(row))
        val value = BatteryCapability.account("LEVEL1", 100)
        assertEquals(value, CollarMetadata(battery=value).withBattery(BatteryCapability.account("NONE", 99)).battery)
    }
}
