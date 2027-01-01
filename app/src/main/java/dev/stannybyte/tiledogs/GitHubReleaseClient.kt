package dev.stannybyte.tiledogs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal sealed interface UpdateCheck {
    data object PrivateChannel : UpdateCheck
    data object NoNewerRelease : UpdateCheck
    data object Unavailable : UpdateCheck
    data class Available(val offer:UpdateOffer):UpdateCheck
}

internal class UpdateFailure:Exception("Update unavailable")

/** Anonymous public release transport. The optional Call.Factory is an
 * internal test seam; production always uses the fixed HTTPS client below.
 * No runtime URL/host override. */
internal class GitHubReleaseClient(
    private val repo:PublicUpdateRepository?,
    private val client:Call.Factory=OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS)
        .callTimeout(180,TimeUnit.SECONDS).build()
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun request(url:String,api:Boolean=false):Response {
        val builder=Request.Builder().url(url).get().header("User-Agent","TagFinder-Update")
        if(api)builder.header("Accept","application/vnd.github+json")
            .header("X-GitHub-Api-Version","2026-03-10")
        return suspendCancellableCoroutine { continuation->
            val call=client.newCall(builder.build())
            continuation.invokeOnCancellation{call.cancel()}
            call.enqueue(object:Callback{
                override fun onFailure(call:Call,e:IOException){
                    if(continuation.isActive)continuation.resumeWithException(UpdateFailure())
                }
                override fun onResponse(call:Call,response:Response){
                    if(!continuation.isActive)response.close()
                    else continuation.resume(response){_,value,_->value.close()}
                }
            })
        }
    }

    /** No redirects for release API. For the immutable, verified release asset,
     * manually allow at most two HTTPS GitHub release-CDN redirects. */
    private suspend fun assetResponse(asset:UpdateAsset):Response {
        var url=asset.url
        repeat(3){
            val response=request(url)
            if(response.code==200)return response
            val next=response.header("Location")
            val redirected=response.code in setOf(301,302,303,307,308)
            response.close()
            if(!redirected||next==null||!UpdatePolicy.allowedCdn(next))throw UpdateFailure()
            url=next
        }
        throw UpdateFailure()
    }

    private suspend fun readSmall(response:Response,limit:Int):ByteArray=response.use{
        if(it.code!=200)throw UpdateFailure()
        val body=it.body?:throw UpdateFailure()
        if(body.contentLength()>limit)throw UpdateFailure()
        val out=ByteArrayOutputStream()
        body.byteStream().use{input->
            val buffer=ByteArray(8192)
            while(true){
                currentCoroutineContext().ensureActive()
                val count=input.read(buffer)
                if(count<0)break
                if(out.size()+count>limit)throw UpdateFailure()
                out.write(buffer,0,count)
            }
        }
        out.toByteArray()
    }

    suspend fun check(includePreviews:Boolean,installed:UpdateIdentity):UpdateCheck=withContext(Dispatchers.IO){
        val configured=repo?:return@withContext UpdateCheck.PrivateChannel
        try{
            val json=readSmall(request(configured.apiUrl(includePreviews),api=true),512*1024).toString(Charsets.UTF_8)
            val release=UpdatePolicy.selectRelease(json,configured,includePreviews)?:return@withContext UpdateCheck.Unavailable
            val manifest=readSmall(assetResponse(release.manifest),16*1024)
            if(manifest.size.toLong()!=release.manifest.size||sha256(manifest)!=release.manifest.digest)
                throw UpdateFailure()
            val text=manifest.toString(Charsets.UTF_8)
            val candidate=UpdatePolicy.parseManifest(text,release,installed.packageName,0L)
                ?:return@withContext UpdateCheck.Unavailable
            if(candidate.versionCode<=installed.versionCode)UpdateCheck.NoNewerRelease
            else UpdateCheck.Available(candidate)
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){UpdateCheck.Unavailable}
    }

    suspend fun download(offer:UpdateOffer,installed:UpdateIdentity,destination:File,progress:suspend(Int)->Unit)=withContext(Dispatchers.IO){
        val configured=repo?:throw UpdateFailure()
        // Offers are produced by the checked repository metadata; revalidate
        // its URL/name boundary before any download.
        val uri=java.net.URI(offer.asset.url)
        val parts=uri.rawPath.split('/')
        if(parts.size!=7||!configured.matchesDownload(offer.asset.url,parts[5],offer.asset.name)) {
            throw UpdateFailure()
        }
        if(offer.versionCode<=installed.versionCode||offer.asset.size !in 1..MAX_UPDATE_APK_BYTES) {
            throw UpdateFailure()
        }
        assetResponse(offer.asset).use{response->
            val body=response.body?:throw UpdateFailure()
            val length=body.contentLength()
            if(length>=0L&&length!=offer.asset.size)throw UpdateFailure()
            val sha=MessageDigest.getInstance("SHA-256")
            var total=0L
            var last=-1
            body.byteStream().use{input->FileOutputStream(destination).use{output->
                val buffer=ByteArray(64*1024)
                while(true){
                    currentCoroutineContext().ensureActive()
                    val count=input.read(buffer)
                    if(count<0)break
                    total+=count
                    if(total>offer.asset.size)throw UpdateFailure()
                    sha.update(buffer,0,count)
                    output.write(buffer,0,count)
                    val current=((total*100)/offer.asset.size).toInt()
                    if(current!=last){last=current;progress(current)}
                }
                output.fd.sync()
            }}
            if(total!=offer.asset.size||digestHex(sha.digest())!=offer.asset.digest)
                throw UpdateFailure()
        }
        currentCoroutineContext().ensureActive()
    }
}
internal fun digestHex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
internal fun sha256(bytes:ByteArray)=digestHex(MessageDigest.getInstance("SHA-256").digest(bytes))
