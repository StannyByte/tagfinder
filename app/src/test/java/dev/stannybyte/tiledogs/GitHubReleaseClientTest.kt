package dev.stannybyte.tiledogs

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** In-memory HTTPS response fixtures. No real GitHub request, token or APK. */
class GitHubReleaseClientTest {
    private val repo=PublicUpdateRepository.parse("Example/TagFinder")!!
    private val pkg="dev.example.fixture"
    private val apkName="TagFinder-2.apk"
    private val apk="synthetic signed artifact placeholder".toByteArray()
    private val tag="v2"
    private val manifest=JSONObject().put("schemaVersion",1).put("packageName",pkg)
        .put("versionCode",2).put("versionName","2").put("apkName",apkName)
        .put("size",apk.size).put("sha256",sha256(apk)).toString().toByteArray()
    private val installed=UpdateIdentity(pkg,1,"1",setOf("a".repeat(64)),33)
    private fun asset(name:String,bytes:ByteArray)=JSONObject().put("name",name)
        .put("size",bytes.size).put("digest","sha256:"+sha256(bytes))
        .put("state","uploaded").put("browser_download_url",repo.downloadUrl(tag,name))
    private val meta=JSONObject().put("draft",false).put("prerelease",false).put("tag_name",tag)
        .put("assets",JSONArray().put(asset(UPDATE_MANIFEST_NAME,manifest)).put(asset(apkName,apk))).toString().toByteArray()
    private val requests=java.util.Collections.synchronizedList(mutableListOf<String>())
    private fun response(req:Request,bytes:ByteArray,code:Int=200,redirect:String?=null):Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .body(bytes.toResponseBody()).apply{if(redirect!=null)header("Location",redirect)}.build()
    private fun client(configured:PublicUpdateRepository?=repo,route:(Request)->Response):GitHubReleaseClient =
        GitHubReleaseClient(configured,OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .addInterceptor{chain->
                val request=chain.request()
                assertTrue(request.url.isHttps)
                assertNull(request.header("Authorization"));assertNull(request.header("Cookie"))
                requests.add(request.url.toString())
                route(request)
            }.build())
    private fun normal(req:Request):Response=when(req.url.toString()){
        repo.apiUrl(false)->{
            assertEquals("2026-03-10",req.header("X-GitHub-Api-Version"))
            response(req,meta)
        }
        repo.downloadUrl(tag,UPDATE_MANIFEST_NAME)->response(req,manifest)
        repo.downloadUrl(tag,apkName)->response(req,byteArrayOf(),302,
            "https://release-assets.githubusercontent.com/github-production-release-asset/fixture?sig=fake")
        "https://release-assets.githubusercontent.com/github-production-release-asset/fixture?sig=fake"->response(req,apk)
        else->error("Unexpected fixture route")
    }
    @Test fun validHttpsReleaseAndCdnAssetPassExactHash()=runBlocking<Unit>{
        val c=client(route=::normal)
        val offer=(c.check(false,installed) as UpdateCheck.Available).offer
        val file=File.createTempFile("tagfinder-update",".apk")
        try{
            val progress=mutableListOf<Int>()
            c.download(offer,installed,file){progress.add(it)}
            assertArrayEquals(apk,file.readBytes())
            assertEquals(100,progress.last())
            assertEquals(4,requests.size)
        }finally{file.delete()}
    }
    @Test fun privateChannelDoesNotMakeEvenOneRequest()=runBlocking<Unit>{
        val c=client(null){error("no network allowed")}
        assertEquals(UpdateCheck.PrivateChannel,c.check(false,installed))
        assertTrue(requests.isEmpty())
    }
    @Test fun deniesCrossOriginApiAndAssetRedirectsBeforeFollowing()=runBlocking<Unit>{
        val api=client{req->response(req,byteArrayOf(),302,"https://evil.invalid/meta")}
        assertEquals(UpdateCheck.Unavailable,api.check(false,installed))
        assertEquals(listOf(repo.apiUrl(false)),requests.toList())
        requests.clear()
        val asset=client{req->if(req.url.host=="github.com")response(req,byteArrayOf(),302,"http://release-assets.githubusercontent.com/github-production-release-asset/fixture") else normal(req)}
        assertEquals(UpdateCheck.Unavailable,asset.check(false,installed))
        assertEquals(2,requests.size)
    }
    @Test fun rejectsTamperedManifestAndNonMonotonicRelease()=runBlocking<Unit>{
        val bad=client{req->if(req.url.host=="github.com")response(req,manifest.copyOf().also{it[0]=0})else normal(req)}
        assertEquals(UpdateCheck.Unavailable,bad.check(false,installed))
        val valid=client(route=::normal)
        assertEquals(UpdateCheck.NoNewerRelease,valid.check(false,installed.copy(versionCode=2)))
    }
    @Test fun corruptAndOversizeDownloadNeverVerifies()=runBlocking<Unit>{
        val c=client{req->if(req.url.host=="release-assets.githubusercontent.com")response(req,apk.copyOf().also{it[0]=0})else normal(req)}
        val offer=(c.check(false,installed) as UpdateCheck.Available).offer
        val file=File.createTempFile("tagfinder-corrupt",".apk")
        try{
            try{c.download(offer,installed,file){};fail("must reject wrong digest")}
            catch(_:UpdateFailure){}
            try{c.download(offer.copy(asset=offer.asset.copy(size=MAX_UPDATE_APK_BYTES+1)),installed,file){};fail("must reject oversized asset")}
            catch(_:UpdateFailure){}
        }finally{file.delete()}
    }
}
