package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    private val repo = PublicUpdateRepository.parse("Example/Tag-Finder")!!
    private val pkg = "dev.stannybyte.tiledogs"
    private val digest = "a".repeat(64)
    private fun asset(name:String, size:Long, hash:String=digest, url:String=repo.downloadUrl("v1.2.3", name)) =
        JSONObject().put("name",name).put("size",size).put("digest","sha256:$hash")
            .put("state","uploaded").put("browser_download_url",url)
    private fun release(preview:Boolean=false, draft:Boolean=false, assets:JSONArray=JSONArray()
        .put(asset(UPDATE_MANIFEST_NAME,400)).put(asset("TagFinder-1.2.3.apk",85_000_000))) =
        JSONObject().put("tag_name","v1.2.3").put("draft",draft).put("prerelease",preview)
            .put("assets",assets)
    private fun manifest() = JSONObject().put("schemaVersion",1).put("packageName",pkg)
        .put("versionCode",11L).put("versionName","1.2.3").put("apkName","TagFinder-1.2.3.apk")
        .put("size",85_000_000L).put("sha256",digest)

    @Test fun privateAndUntrustedRepositoryDoesNotConfigureNetwork() {
        assertNull(PublicUpdateRepository.parse(""))
        listOf("https://github.com/Example/Tag-Finder","a/../b","a/b?token=oops","a/b#c","../b","a/..").forEach {
            assertNull(PublicUpdateRepository.parse(it))
        }
        assertEquals("https://api.github.com/repos/Example/Tag-Finder/releases/latest",repo.apiUrl(false))
    }

    @Test fun stableByDefaultAndExplicitPreviewSelection() {
        assertNull(UpdatePolicy.selectRelease(release(preview=true).toString(),repo,false))
        assertNull(UpdatePolicy.selectRelease(release(draft=true).toString(),repo,false))
        val list=JSONArray().put(release(draft=true)).put(release(preview=true)).put(release())
        assertTrue(UpdatePolicy.selectRelease(list.toString(),repo,true)!!.preview)
        assertFalse(UpdatePolicy.selectRelease(release().toString(),repo,false)!!.preview)
    }

    @Test fun onlyExactReleaseAssetsAndGitHubHosts() {
        val badUrl="https://github.com/Other/Tag-Finder/releases/download/v1.2.3/TagFinder-1.2.3.apk"
        val bad=release(assets=JSONArray().put(asset(UPDATE_MANIFEST_NAME,400))
            .put(asset("TagFinder-1.2.3.apk",85_000_000,url=badUrl)))
        assertNull(UpdatePolicy.selectRelease(bad.toString(),repo,false))
        assertTrue(UpdatePolicy.allowedCdn("https://release-assets.githubusercontent.com/github-production-release-asset/123?sig=synthetic"))
        assertFalse(UpdatePolicy.allowedCdn("https://release-assets.githubusercontent.com.evil.invalid/path"))
        assertFalse(UpdatePolicy.allowedCdn("http://release-assets.githubusercontent.com/path"))
        assertFalse(UpdatePolicy.allowedCdn("https://user@release-assets.githubusercontent.com/path"))
        assertFalse(UpdatePolicy.allowedCdn("https://release-assets.githubusercontent.com:444/path"))
    }

    @Test fun missingDigestAndDuplicateAssetsFailClosed() {
        val missing=release(assets=JSONArray().put(asset(UPDATE_MANIFEST_NAME,400).apply{remove("digest")})
            .put(asset("TagFinder-1.2.3.apk",85_000_000)))
        assertNull(UpdatePolicy.selectRelease(missing.toString(),repo,false))
        val duplicated=release(assets=JSONArray().put(asset(UPDATE_MANIFEST_NAME,400))
            .put(asset(UPDATE_MANIFEST_NAME,400)).put(asset("TagFinder-1.2.3.apk",85_000_000)))
        assertNull(UpdatePolicy.selectRelease(duplicated.toString(),repo,false))
        val oversized=release(assets=JSONArray().put(asset(UPDATE_MANIFEST_NAME,400))
            .put(asset("TagFinder-1.2.3.apk",MAX_UPDATE_APK_BYTES+1)))
        assertNull(UpdatePolicy.selectRelease(oversized.toString(),repo,false))
    }

    @Test fun versionCodeManifestAndAssetMustMatch() {
        val candidate=UpdatePolicy.selectRelease(release().toString(),repo,false)!!
        val offer=UpdatePolicy.parseManifest(manifest().toString(),candidate,pkg,10)!!
        assertEquals(11L,offer.versionCode)
        assertNull(UpdatePolicy.parseManifest(manifest().toString(),candidate,pkg,11))
        assertNull(UpdatePolicy.parseManifest(manifest().put("packageName","other.app").toString(),candidate,pkg,10))
        assertNull(UpdatePolicy.parseManifest(manifest().put("size",1).toString(),candidate,pkg,10))
        assertNull(UpdatePolicy.parseManifest(manifest().put("sha256","b".repeat(64)).toString(),candidate,pkg,10))
        assertNull(UpdatePolicy.parseManifest(manifest().put("versionCode","11").toString(),candidate,pkg,10))
    }

    @Test fun exactSignerPackageAndArchiveVersionMustMatch() {
        val candidate=UpdatePolicy.selectRelease(release().toString(),repo,false)!!
        val offer=UpdatePolicy.parseManifest(manifest().toString(),candidate,pkg,10)!!
        val installed=UpdateIdentity(pkg,10L,"1.2.2",setOf(digest),33)
        val archive=UpdateIdentity(pkg,11L,"1.2.3",setOf(digest),33)
        assertTrue(UpdatePolicy.safeArchive(installed,archive,offer,37))
        assertFalse(UpdatePolicy.safeArchive(installed,archive.copy(signers=setOf("b".repeat(64))),offer,37))
        assertFalse(UpdatePolicy.safeArchive(installed,archive.copy(packageName="$pkg.debug"),offer,37))
        assertFalse(UpdatePolicy.safeArchive(installed,archive.copy(versionCode=10L),offer,37))
        assertFalse(UpdatePolicy.safeArchive(installed,archive.copy(minSdk=38),offer,37))
        assertFalse(UpdatePolicy.safeArchive(installed.copy(signers=emptySet()),archive,offer,37))
    }
}
