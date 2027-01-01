package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

internal const val UPDATE_MANIFEST_NAME = "tag-finder-update.json"
internal const val MAX_UPDATE_APK_BYTES = 256L * 1024L * 1024L
private const val MAX_UPDATE_MANIFEST_BYTES = 16L * 1024L
private val segment = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}")
private val apkBasename = Regex("TagFinder-[A-Za-z0-9._-]{1,80}\\.apk")
private val sha256Hex = Regex("[0-9a-f]{64}")

/** Build-time repository only. No runtime override or account credentials. */
internal class PublicUpdateRepository private constructor(val owner:String,val name:String) {
    fun apiUrl(includePreviews:Boolean):String =
        "https://api.github.com/repos/$owner/$name/releases" +
            if(includePreviews) "?per_page=10" else "/latest"

    fun downloadUrl(tag:String,asset:String):String = "https://github.com/$owner/$name/releases/download/$tag/$asset"

    fun matchesDownload(raw:String,tag:String,asset:String):Boolean = runCatching {
        val uri=URI(raw)
        val path=uri.rawPath.split('/')
        https(uri,"github.com") && uri.rawQuery==null && uri.rawFragment==null &&
            path.size==7 && path[1].equals(owner,true) && path[2].equals(name,true) &&
            path[3]=="releases" && path[4]=="download" && path[5]==tag && path[6]==asset
    }.getOrDefault(false)

    companion object {
        fun parse(configured:String):PublicUpdateRepository? {
            val pieces=configured.split('/')
            if(pieces.size!=2||pieces.any{!segment.matches(it)})return null
            return PublicUpdateRepository(pieces[0],pieces[1])
        }
    }
}

private fun https(uri:URI,host:String) =
    uri.scheme=="https" && uri.host.equals(host,ignoreCase=true) &&
        (uri.port==-1||uri.port==443) && uri.rawUserInfo==null

internal data class UpdateAsset(val name:String,val url:String,val size:Long,val digest:String)
internal data class UpdateRelease(val tag:String,val preview:Boolean,val manifest:UpdateAsset,val apks:List<UpdateAsset>)
internal data class UpdateOffer(val versionCode:Long,val versionName:String,val preview:Boolean,val asset:UpdateAsset)
internal data class UpdateIdentity(val packageName:String,val versionCode:Long,val versionName:String,val signers:Set<String>,val minSdk:Int)

internal object UpdatePolicy {
    private fun number(obj:JSONObject,key:String):Long? {
        val value=obj.opt(key)
        return if(value is Long)value else if(value is Int)value.toLong() else null
    }

    /** Stable endpoint returns an object. Opt-in preview endpoint returns a
     * newest-first bounded list. Never fall back to a draft or mismatched asset. */
    fun selectRelease(json:String,repo:PublicUpdateRepository,includePreviews:Boolean):UpdateRelease? = runCatching {
        val obj=if(includePreviews){
            val rows=JSONArray(json)
            require(rows.length()<=10)
            (0 until rows.length()).mapNotNull{rows.optJSONObject(it)}.firstOrNull{
                it.opt("draft")==false && it.opt("prerelease") is Boolean
            }?:return@runCatching null
        }else JSONObject(json)
        require(obj.opt("draft")==false)
        val preview=obj.opt("prerelease") as? Boolean?:return@runCatching null
        require(includePreviews||!preview)
        val tag=obj.opt("tag_name") as? String?:return@runCatching null
        require(segment.matches(tag))
        val rows=obj.getJSONArray("assets")
        require(rows.length()<=64)
        val assets=(0 until rows.length()).mapNotNull{rows.optJSONObject(it)}.filter {
            val name=it.opt("name") as? String?:return@filter false
            name==UPDATE_MANIFEST_NAME || apkBasename.matches(name)
        }
        val parsed=assets.map { row->
            val name=row.getString("name")
            val url=row.opt("browser_download_url") as? String?:error("invalid release asset")
            val size=number(row,"size")?:error("invalid asset size")
            val digest=(row.opt("digest") as? String).orEmpty().removePrefix("sha256:").lowercase(Locale.ROOT)
            require(row.opt("state")=="uploaded" && row.optString("digest").startsWith("sha256:"))
            require(sha256Hex.matches(digest)&&repo.matchesDownload(url,tag,name))
            require(size in 1..(if(name==UPDATE_MANIFEST_NAME)MAX_UPDATE_MANIFEST_BYTES else MAX_UPDATE_APK_BYTES))
            UpdateAsset(name,url,size,digest)
        }
        require(parsed.map{it.name}.toSet().size==parsed.size)
        val manifest=parsed.singleOrNull{it.name==UPDATE_MANIFEST_NAME}?:return@runCatching null
        UpdateRelease(tag,preview,manifest,parsed.filter{it.name!=UPDATE_MANIFEST_NAME})
    }.getOrNull()

    /** VersionCode is authoritative, not version-name sorting. Runtime archive
     * verification repeats every identity check before Android sees any APK. */
    fun parseManifest(json:String,release:UpdateRelease,installedPackage:String,installedCode:Long):UpdateOffer? = runCatching {
        val o=JSONObject(json)
        require(number(o,"schemaVersion")==1L && o.opt("packageName")==installedPackage)
        val code=number(o,"versionCode")?:return@runCatching null
        val name=o.opt("versionName") as? String?:return@runCatching null
        require(code>installedCode && segment.matches(name))
        val apk=o.opt("apkName") as? String?:return@runCatching null
        val digest=(o.opt("sha256") as? String).orEmpty()
        require(sha256Hex.matches(digest))
        val asset=release.apks.singleOrNull{it.name==apk}?:return@runCatching null
        require(number(o,"size")==asset.size && digest==asset.digest)
        UpdateOffer(code,name,release.preview,asset)
    }.getOrNull()

    fun safeArchive(installed:UpdateIdentity,archive:UpdateIdentity,offer:UpdateOffer,sdk:Int):Boolean =
        installed.packageName==archive.packageName && installed.versionCode<archive.versionCode &&
            archive.versionCode==offer.versionCode && archive.versionName==offer.versionName &&
            installed.signers.isNotEmpty() && installed.signers.all{sha256Hex.matches(it)} &&
            installed.signers==archive.signers && archive.minSdk in 1..sdk

    // A redirect is followed only from a verified repository asset, never from
    // an arbitrary metadata URL. Preserve no private headers or credentials.
    fun allowedCdn(raw:String):Boolean = runCatching {
        val uri=URI(raw)
        val host=uri.host?.lowercase(Locale.ROOT)?:return@runCatching false
        host in setOf("release-assets.githubusercontent.com","objects.githubusercontent.com") &&
            https(uri,host) && uri.rawFragment==null && uri.rawPath?.startsWith("/github-production-release-asset")==true
    }.getOrDefault(false)
}
