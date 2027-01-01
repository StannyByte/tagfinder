package dev.stannybyte.tiledogs

import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Synthetic cache/signature/admission lifecycle tests. Never installs an APK,
 * sends a GATT command or touches the non-debug application. */
@RunWith(AndroidJUnit4::class)
class UpdateCacheTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private fun requireDebug(){check(BuildConfig.DEBUG&&context.packageName.endsWith(".debug"))}
    @Test fun privateCacheRemovesPartialAndReadyInstallerWithoutSharedStorage(){
        requireDebug()
        val cache=UpdateCache(context)
        try{
            val partial=cache.stageForDownload()
            partial.writeBytes(byteArrayOf(1,2,3))
            cache.commit(partial)
            assertFalse(partial.exists())
            assertTrue(cache.readyFile().isFile)
            UpdateCache(context).clear()
            assertFalse(File(context.cacheDir,"tag-finder-updates/update.apk").exists())
            val staging=cache.stageForDownload();staging.writeText("synthetic")
            UpdateCache(context).clear()
            assertFalse(staging.exists())
        }finally{cache.clear()}
    }

    @Test fun privateDebugBuildHasNoInstallerPermissionOrResultReceiver() {
        requireDebug()
        val manifest=context.packageManager.getPackageInfo(context.packageName,
            PackageManager.PackageInfoFlags.of((PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS).toLong()))
        assertFalse(manifest.requestedPermissions.orEmpty().contains("android.permission.REQUEST_INSTALL_PACKAGES"))
        assertFalse(manifest.receivers.orEmpty().any{it.name.endsWith(".UpdateInstallReceiver")})
        assertNull(context.packageManager.resolveContentProvider(context.packageName+".updates.fileprovider",
            PackageManager.ComponentInfoFlags.of(0)))
    }

    @Test fun actualAndroidArchiveCertificatesAndPackageVersionChecks()=runBlocking<Unit>{
        requireDebug()
        val dir=File(context.cacheDir,"archive-fixtures-"+UUID.randomUUID()).apply{mkdir()}
        try{
            fun file(name:String)=File(dir,"$name.apk").also{out->
                instrumentation.context.assets.open("update-fixtures/$name.apk").use{input->
                    out.outputStream().use{input.copyTo(it)}
                }
            }
            val installed=requireNotNull(readArchiveIdentity(context.packageManager,file("baseline")))
            val upgrade=file("upgrade")
            val identity=requireNotNull(readArchiveIdentity(context.packageManager,upgrade))
            val offer=UpdateOffer(10,"10",false,UpdateAsset("fixture.apk","",upgrade.length(),sha256(upgrade.readBytes())))
            assertTrue(UpdatePolicy.safeArchive(installed,identity,offer,Build.VERSION.SDK_INT))
            verifyInstallerBytes(upgrade,offer)
            for(name in listOf("wrong-signer","wrong-package","old-version","future-sdk")){
                val candidate=readArchiveIdentity(context.packageManager,file(name))
                assertFalse("Must reject $name",candidate!=null&&UpdatePolicy.safeArchive(installed,candidate,offer,Build.VERSION.SDK_INT))
            }
            upgrade.appendBytes(byteArrayOf(0))
            try{verifyInstallerBytes(upgrade,offer);fail("Must reject changed APK")}
            catch(_:UpdateFailure){}
        }finally{dir.deleteRecursively()}
    }

    @Test fun coordinatorAndWidgetShareDurableGateWithoutBlockingStop()=runBlocking<Unit>{
        requireDebug()
        val services=(context.applicationContext as TileDogsApplication).services
        val fakeId=UUID.randomUUID().toString() // never matches a real or simulated tracker
        val lease=requireNotNull(services.radio.beginInstallerHandoff(BuildConfig.VERSION_CODE.toLong()+1))
        try{
            assertEquals(RadioSubmission.INSTALLER_ACTIVE,services.radio.request(fakeId,RingAction.RING,0))
            assertEquals(WidgetSubmitResult.INSTALLER_ACTIVE,services.widgets.request(fakeId,RingAction.RING,0))
            assertEquals(RadioSubmission.INSTALLER_ACTIVE,services.radio.request(fakeId,RingAction.CHECK,0))
            assertNotEquals(RadioSubmission.INSTALLER_ACTIVE,services.radio.request(fakeId,RingAction.STOP,0))
            assertNotEquals(WidgetSubmitResult.INSTALLER_ACTIVE,services.widgets.request(fakeId,RingAction.STOP,0))
            val reopened=UpdateHandoffGate(AndroidUpdateHandoffPersistence(context),{BuildConfig.VERSION_CODE.toLong()})
            assertTrue(reopened.blocks(RingAction.RING));assertFalse(reopened.blocks(RingAction.STOP))
            // No OS session ever exists in this private debug test. A stale
            // callback token must not release the active coordinator lease.
            assertFalse(reopened.release(UUID.randomUUID().toString()))
        }finally{assertTrue(services.updateHandoff.release(lease.token))}
        assertNotEquals(RadioSubmission.INSTALLER_ACTIVE,services.radio.request(fakeId,RingAction.RING,0))
    }

    @Test fun staleOrWrongSessionCallbackCannotReleaseGate()=runBlocking<Unit>{
        requireDebug()
        val services=(context.applicationContext as TileDogsApplication).services
        val reserved=requireNotNull(services.radio.beginInstallerHandoff(BuildConfig.VERSION_CODE.toLong()+1))
        val bound=services.updateHandoff.bind(reserved.token,12345)
        fun callback(token:String,id:Int,status:Int=PackageInstaller.STATUS_FAILURE_ABORTED)=
            Intent(UpdateInstaller.UPDATE_INSTALL_RESULT).apply{
                data=Uri.parse("tagfinder-update://result/$id/$token")
                putExtra(PackageInstaller.EXTRA_SESSION_ID,id)
                putExtra(PackageInstaller.EXTRA_STATUS,status)
            }
        try{
            services.updateInstaller.receive(callback(UUID.randomUUID().toString(),12345))
            services.updateInstaller.receive(callback(bound.token,12346))
            assertTrue(services.updateHandoff.blocksNewSound())
            services.updateInstaller.receive(callback(bound.token,12345,PackageInstaller.STATUS_PENDING_USER_ACTION))
            assertTrue(services.updateHandoff.blocksNewSound())
            // Matching terminal callback fixture from exact synthetic session.
            services.updateInstaller.receive(callback(bound.token,12345))
            assertNull(services.updateHandoff.current())
        }finally{services.updateHandoff.release(bound.token)}
    }

}
