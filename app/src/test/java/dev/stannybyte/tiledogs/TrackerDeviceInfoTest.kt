package dev.stannybyte.tiledogs

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TrackerDeviceInfoTest {
    private val now=1_800_000_000_000L
    @Test fun onlyTypedBoundedProductDataSurvivesCodec(){
        val row=JSONObject().put("fetchedAt",now).put("model","Tile Pro")
            .put("family","Keys").put("hardware","12.34").put("firmware","1.2.3")
            .put("batteryReplacedAt",now-1000).put("lost",true).put("lostAt",now-1)
            .put("hidden",true).put("inactive",false).put("authKey","synthetic-not-retained")
        val parsed=TrackerDeviceInfoCodec.parse(row,now)!!
        assertEquals("Tile Pro",parsed.model)
        assertEquals(now-1000,parsed.batteryReplacedAt)
        assertEquals(true,parsed.lost)
        assertEquals(false,parsed.inactive)
        assertEquals(parsed,TrackerDeviceInfoCodec.parse(TrackerDeviceInfoCodec.write(parsed),now))
        assertFalse(TrackerDeviceInfoCodec.write(parsed).has("authKey"))
        assertEquals("TrackerDeviceInfo(redacted)",parsed.toString())
    }
    @Test fun invalidOptionalValuesAreUnknownAndNeverCoerced(){
        val row=JSONObject().put("fetchedAt",now).put("model","InternalCodename")
            .put("hardware","0011223344556677").put("firmware",5).put("batteryReplacedAt",now.toString())
            .put("lost","true").put("lostAt",now-1).put("hidden",1).put("inactive","false")
        assertNull(TrackerDeviceInfoCodec.parse(row,now))
        assertNull(TrackerDeviceInfoCodec.parse(row.put("fetchedAt",now+60_001),now))
    }
    @Test fun newerSnapshotDoesNotRetimestampMissingFields(){
        val old=TrackerDeviceInfo(now-2000,model="Tile Mate",firmware="1.2",hidden=true)
        val fresh=TrackerDeviceInfo(now,model="Tile Mate")
        assertEquals(fresh,TrackerDeviceInfoCodec.newer(old,fresh))
        assertNull(TrackerDeviceInfoCodec.newer(old,fresh)?.hidden)
        assertEquals(fresh,TrackerDeviceInfoCodec.newer(fresh,old))
    }
}
