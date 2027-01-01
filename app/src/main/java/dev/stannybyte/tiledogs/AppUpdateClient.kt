package dev.stannybyte.tiledogs

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Android side of the updater: exact installed/archived package identity
 * plus a private bounded file cache. Internet transport contains no owner
 * account credentials or device identities. */
internal class AppUpdateClient(context:Context,repo:PublicUpdateRepository?) {
    private val app=context.applicationContext
    private val pm=app.packageManager
    private val releases=GitHubReleaseClient(repo)
    private val cache=UpdateCache(app)

    suspend fun check(includePreviews:Boolean):UpdateCheck =
        withContext(Dispatchers.IO){releases.check(includePreviews,installedIdentity())}

    suspend fun download(offer:UpdateOffer,progress:suspend(Int)->Unit)=withContext(Dispatchers.IO){
        val stage=cache.stageForDownload()
        try{
            releases.download(offer,installedIdentity(),stage,progress)
            currentCoroutineContext().ensureActive()
            verifyArchive(stage,offer)
            cache.commit(stage)
        }finally{
            stage.delete()
        }
    }
    private fun installedIdentity()=readPackageIdentity(pm.getPackageInfo(app.packageName,
        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())))

    private fun verifyArchive(file:File,offer:UpdateOffer) {
        val identity=readArchiveIdentity(pm,file)?:throw UpdateFailure()
        if(!UpdatePolicy.safeArchive(installedIdentity(),identity,offer,Build.VERSION.SDK_INT))
            throw UpdateFailure()
    }

    fun canInstall()=runCatching{pm.canRequestPackageInstalls()}.getOrDefault(false)

    /** Recheck bytes and the actual installed identity immediately before
     * staging into Android PackageInstaller's own private session. */
    suspend fun verifiedInstallerFile(offer:UpdateOffer):File=withContext(Dispatchers.IO){
        if(!canInstall())throw UpdateFailure()
        val file=cache.readyFile()
        verifyInstallerBytes(file,offer)
        verifyArchive(file,offer)
        file
    }

    suspend fun startupCleanup()=withContext(Dispatchers.IO){cache.clear()}
    suspend fun clearDownload()=withContext(Dispatchers.IO){cache.clear()}
}

/** Shared real Android package parser, also exercised on disposable signed
 * archive fixtures. Compare archive contents signers, not APK filenames. */
internal fun readPackageIdentity(info:PackageInfo):UpdateIdentity {
    val signers=info.signingInfo?.apkContentsSigners?.map{sha256(it.toByteArray())}?.toSet().orEmpty()
    return UpdateIdentity(info.packageName,info.longVersionCode,info.versionName.orEmpty(),
        signers,info.applicationInfo?.minSdkVersion?:0)
}
internal fun readArchiveIdentity(pm:PackageManager,file:File):UpdateIdentity? =
    pm.getPackageArchiveInfo(file.absolutePath,
        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))?.let(::readPackageIdentity)

/** Copy and rehash the exact verified file while staging into the OS session.
 * Never load the whole APK into memory. */
internal suspend fun verifyInstallerBytes(file:File,offer:UpdateOffer,output:java.io.OutputStream?=null){
    if(file.length()!=offer.asset.size||offer.asset.size !in 1..MAX_UPDATE_APK_BYTES)throw UpdateFailure()
    val sha=MessageDigest.getInstance("SHA-256")
    file.inputStream().use{input->
        val buffer=ByteArray(64*1024)
        var total=0L
        while(true){
            currentCoroutineContext().ensureActive()
            val count=input.read(buffer)
            if(count<0)break
            total+=count
            if(total>offer.asset.size)throw UpdateFailure()
            sha.update(buffer,0,count)
            output?.write(buffer,0,count)
        }
        if(total!=offer.asset.size||digestHex(sha.digest())!=offer.asset.digest)throw UpdateFailure()
    }
}


/** A bounded single-file private cache. Android PackageInstaller owns its
 * staged copy after fsync; no Activity/provider reads this source file. */
internal class UpdateCache(private val app:Context) {
    private val dir=File(app.cacheDir,"tag-finder-updates")
    private fun privateDir(create:Boolean):File{
        if(create&&!dir.exists()&&!dir.mkdir())throw UpdateFailure()
        if(java.nio.file.Files.isSymbolicLink(dir.toPath()))throw UpdateFailure()
        if(dir.exists() && (!dir.isDirectory || dir.canonicalFile.parentFile!=app.cacheDir.canonicalFile ||
                    dir.canonicalFile.name!="tag-finder-updates"))throw UpdateFailure()
        return dir
    }
    private fun checked(name:String,create:Boolean):File{
        val root=privateDir(create)
        val file=File(root,name)
        if(java.nio.file.Files.isSymbolicLink(file.toPath()))throw UpdateFailure()
        if(file.exists() && (file.canonicalFile.parentFile!=root.canonicalFile ||
                    file.canonicalFile.name!=name||!file.isFile))throw UpdateFailure()
        return file
    }
    private fun remove(name:String){
        val file=checked(name,false)
        if(file.exists()&&!file.delete())throw UpdateFailure()
    }
    fun stageForDownload():File{
        clear()
        return checked("update.partial.apk",true)
    }
    fun commit(staging:File){
        val final=checked("update.apk",true)
        if(final.exists()||!staging.renameTo(final))throw UpdateFailure()
    }
    fun readyFile():File=checked("update.apk",false).also{if(!it.isFile)throw UpdateFailure()}
    fun clear(){
        remove("update.part") // remove interrupted downloads from older previews
        remove("update.partial.apk")
        remove("update.apk")
    }
}
