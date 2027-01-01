package dev.stannybyte.tiledogs

import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in only: actual Android installer for isolated emulator package and a
 * disposable test signer, NEVER the real app. Root QA drives the OS prompt,
 * including refusal and confirmation; no automation of acceptance here. */
@RunWith(AndroidJUnit4::class)
class UpdaterQaDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private fun requireQa(){
        assumeTrue("explicit disposable updater QA package required",
            InstrumentationRegistry.getArguments().getString("updaterQa")=="true")
        check(BuildConfig.DEBUG&&context.packageName=="dev.stannybyte.tiledogs.updaterqa")
        check(BuildConfig.PUBLIC_UPDATE_REPOSITORY.isBlank())
    }
    private val services get()=(context.applicationContext as TileDogsApplication).services
    private val candidate get()=File(context.filesDir,"update-qa-target.apk")
    private fun stageCandidate(cache:UpdateCache):UpdateOffer {
        check(candidate.isFile&&candidate.length()<=MAX_UPDATE_APK_BYTES)
        val target=requireNotNull(readArchiveIdentity(context.packageManager,candidate))
        val old=readPackageIdentity(context.packageManager.getPackageInfo(context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())))
        val offer=UpdateOffer(target.versionCode,target.versionName,false,
            UpdateAsset("TagFinder-qa.apk","",candidate.length(),
                java.security.MessageDigest.getInstance("SHA-256").let { digest->
                    candidate.inputStream().use{input->
                        val buf=ByteArray(64*1024)
                        while(true){val n=input.read(buf);if(n<0)break;digest.update(buf,0,n)}
                    };digestHex(digest.digest())
                }))
        check(UpdatePolicy.safeArchive(old,target,offer,android.os.Build.VERSION.SDK_INT))
        val staged=cache.stageForDownload();candidate.copyTo(staged,overwrite=true);cache.commit(staged)
        return offer
    }
    @Test fun deniedPermissionDoesNotReserveOrStageOsInstall()=runBlocking<Unit>{
        requireQa()
        val client=AppUpdateClient(context,null)
        assertFalse("QA must begin with Android unknown-source permission denied",client.canInstall())
        val cache=UpdateCache(context)
        try{
            val offer=stageCandidate(cache)
            try{client.verifiedInstallerFile(offer);fail("Must not install without permission")}
            catch(_:UpdateFailure){}
            assertNull(services.updateHandoff.current())
        }finally{cache.clear()}
    }
    @Test fun stageActualSignedUpgradeAndOpenOsConfirmation()=runBlocking<Unit>{
        requireQa()
        val client=AppUpdateClient(context,null)
        assertTrue("Owner QA must enable the isolated package's install-source permission",client.canInstall())
        // Real app process and foreground Activity, but fictional local
        // authorised tracker fixture and no BLE ring commands.
        val vault=SecureCollarStore(context)
        val existing=vault.load()
        try{
            if(existing.isEmpty()){
                val fixture=CollarGrant("0011223344556677","Synthetic Keys",null,ByteArray(16), AccountTrackerRole.OWNER)
                try{vault.mergeAuthorised(listOf(fixture))}finally{fixture.close()}
            }else check(existing.all{it.dog.name=="Synthetic Keys"})
        }finally{existing.forEach{it.close()}}
        val activity=instrumentation.startActivitySync(Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // Wait for normal app startup so its updater cleanup doesn't race
        // the test's deliberately inserted local fixture download.
        instrumentation.waitForIdleSync()
        delay(1500)
        val cache=UpdateCache(context)
        val offer=stageCandidate(cache)
        val file=client.verifiedInstallerFile(offer)
        val lease=requireNotNull(services.radio.beginInstallerHandoff(offer.versionCode))
        check(candidate.delete()) // test-only input; OS gets only verified staged copy
        services.updateInstaller.stageAndCommit(lease,offer,file)
        val event=withTimeout(30000){
            services.updateInstaller.event.first{it.phase in setOf(InstallPhase.CONFIRMATION,InstallPhase.FAILED,InstallPhase.RECOVERY)}
        }
        assertEquals(InstallPhase.CONFIRMATION,event.phase)
        assertFalse(File(context.cacheDir,"tag-finder-updates/update.apk").exists())
        val fictionalId=UUID.randomUUID().toString()
        assertEquals(RadioSubmission.INSTALLER_ACTIVE,services.radio.request(fictionalId,RingAction.RING,0))
        assertEquals(WidgetSubmitResult.INSTALLER_ACTIVE,services.widgets.request(fictionalId,RingAction.RING,0))
        assertNotEquals(WidgetSubmitResult.INSTALLER_ACTIVE,services.widgets.request(fictionalId,RingAction.STOP,0))
        val prompt=requireNotNull(services.updateInstaller.takeConfirmation())
        instrumentation.runOnMainSync { activity.startActivity(prompt) }
        // QA operator now refuses or accepts the actual system prompt. Do not
        // finish the Activity or automate consent from this test.
    }
    @Test fun verifyTerminalSessionAndPreservedSyntheticVault()=runBlocking<Unit>{
        requireQa()
        instrumentation.startActivitySync(Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        val cleaned=services.updateInstaller.reconcile()
        assertTrue("Expected terminal cancelled or installed session",cleaned)
        assertNull(services.updateHandoff.current())
        assertFalse(services.updateHandoff.blocksNewSound())
        assertFalse(File(context.cacheDir,"tag-finder-updates/update.apk").exists())
        val vault=SecureCollarStore(context).load()
        try{assertEquals(listOf("Synthetic Keys"),vault.map{it.dog.name})}
        finally{vault.forEach{it.close()}}
        val expected=InstrumentationRegistry.getArguments().getString("expectedVersion")?.toLongOrNull()
        if(expected!=null)assertEquals(expected,context.packageManager.getPackageInfo(context.packageName,
            PackageManager.PackageInfoFlags.of(0)).longVersionCode)
    }
    @Test fun cancelAbandonsExactPendingOsSession()=runBlocking<Unit>{
        requireQa()
        val pending=services.updateHandoff.current()?:error("No QA session to cancel")
        services.updateInstaller.cancel()
        withTimeout(15000){
            while(services.updateHandoff.current()!=null){
                services.updateInstaller.reconcile()
                delay(250)
            }
        }
        assertNull(pending.sessionId?.let{context.packageManager.packageInstaller.getSessionInfo(it)})
        assertFalse(services.updateHandoff.blocksNewSound())
    }
}
