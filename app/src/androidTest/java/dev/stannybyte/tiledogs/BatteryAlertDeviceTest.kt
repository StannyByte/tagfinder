package dev.stannybyte.tiledogs

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit synthetic debug-emulator fixture only; never reads or alters a
 * real owner account, performs network calls or touches Bluetooth hardware. */
@RunWith(AndroidJUnit4::class)
class BatteryAlertDeviceTest{
    @Test fun committedFreshBatteryReadAlertsOnceAndRearms()=runBlocking{
        assumeTrue(InstrumentationRegistry.getArguments().getString("battery_demo")=="1")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName=="dev.stannybyte.tiledogs.debug")
        check(Build.HARDWARE in listOf("ranchu","goldfish")||Build.FINGERPRINT.startsWith("generic/"))
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)
        val app=context.applicationContext as TileDogsApplication
        val services=app.services
        val repo=services.repository
        repo.withOwnedCollars{rows->
            check(rows.map{it.grant.id to it.dog.name}.toSet()==setOf(
                "0011223344556677" to "Keys","0011223344556688" to "Wallet","0011223344556699" to "Luggage"))
        }
        check(services.mapEnabled())
        val profile=repo.profiles().single{it.name=="Keys"}
        val target=ReadyAssignment(profile.id,profile.assignmentRevision)
        val id=(target.hashCode()*31+AlertKind.BATTERY.ordinal) and 0x7fffffff
        val manager=requireNotNull(context.getSystemService(NotificationManager::class.java))
        fun note()=manager.activeNotifications.singleOrNull{it.id==id}?.notification
        suspend fun observe(status:BatteryStatus):BatteryReading{
            delay(15)
            val value=BatteryReading(BatterySource.OWNER_ACCOUNT,System.currentTimeMillis(),status=status)
            assertTrue(repo.recordBattery(target.dogId,target.assignmentRevision,value))
            delay(100)
            return value
        }
        services.alerts.set(target,AlertKind.BATTERY,false)
        services.alerts.set(target,AlertKind.BATTERY,true)
        try{
            assertTrue(services.alerts.views.value[target]?.battery==true)
            assertNull(note())
            val low=observe(BatteryStatus.LOW)
            val first=note()
            assertEquals("Keys · Battery low",first?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals(Notification.VISIBILITY_PRIVATE,first?.visibility)
            assertEquals("Tag Finder alert",first?.publicVersion?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            manager.cancel(id);delay(100)
            assertTrue(repo.recordBattery(target.dogId,target.assignmentRevision,low))
            observe(BatteryStatus.DEAD)
            assertNull(note())
            val stored=TrackerAlertVault(context).load().single{it.target==target}.battery
            assertEquals(BatterySource.OWNER_ACCOUNT,stored?.notifiedSource)
            assertFalse(repo.recordBattery(target.dogId,target.assignmentRevision+1,
                BatteryReading(BatterySource.OWNER_ACCOUNT,System.currentTimeMillis(),status=BatteryStatus.HEALTHY)))
            observe(BatteryStatus.HEALTHY)
            observe(BatteryStatus.LOW)
            assertNotNull(note())
        }finally{
            services.alerts.set(target,AlertKind.BATTERY,false)
        }
        assertNull(services.alerts.views.value[target]?.takeIf{it.battery})
        assertNull(TrackerAlertVault(context).load().singleOrNull{it.target==target}?.battery)
        delay(100);assertNull(note())
    }
}
