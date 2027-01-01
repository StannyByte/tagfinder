package dev.stannybyte.tiledogs

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AutomaticUpdatePolicyTest {
    private val asset=UpdateAsset("TagFinder-0.4.6.apk","https://github.com/example/example/releases/download/v0.4.6/TagFinder-0.4.6.apk",42L,"0".repeat(64))
    private val update=UpdateOffer(13L,"0.4.6",false,asset)
    @Test fun configuredLaunchChecksMetadataOnlyAndOffersNewRelease()=runTest {
        var calls=0
        var attempted=0L
        val actual=AutomaticUpdatePolicy.check(true,1_000_000,0,{attempted=it}){
            calls++;UpdateCheck.Available(update)
        }
        assertEquals(update,actual)
        assertEquals(1,calls)
        assertEquals(1_000_000L,attempted)
        assertEquals(update,AutomaticUpdatePolicy.banner(actual,12,0))
        assertNull(AutomaticUpdatePolicy.banner(actual,13,0))
        assertNull(AutomaticUpdatePolicy.banner(actual,12,13))
        assertEquals(update,AutomaticUpdatePolicy.banner(update,12,12))
    }
    @Test fun noChannelOrRecentAttemptCausesNoRequest()=runTest {
        var calls=0
        suspend fun check(configured:Boolean,last:Long)=AutomaticUpdatePolicy.check(configured,1_000_000,last,
            {fail("Must not record attempt")},{calls++;UpdateCheck.Available(update)})
        assertNull(check(false,0))
        assertNull(check(true,999_999))
        assertEquals(0,calls)
        assertTrue(AutomaticUpdatePolicy.due(true,1_000_000,100_000))
    }
    @Test fun currentOfflineAndPreviewRemainQuiet()=runTest {
        for(result in listOf(UpdateCheck.NoNewerRelease,UpdateCheck.Unavailable,UpdateCheck.PrivateChannel,
            UpdateCheck.Available(update.copy(preview=true)))){
            assertNull(AutomaticUpdatePolicy.check(true,42,0,{}, {result}))
        }
        assertNull(AutomaticUpdatePolicy.check(true,42,0,{}, {throw IllegalStateException("offline")}))
    }
}
