package dev.stannybyte.tiledogs

import android.content.Context
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * Explicit screenshot-only data in a clean emulator debug package, never the
 * release APK, never a real Tile account. The screenshot caption must disclose
 * that the sample items/sightings/reports are synthetic.
 *
 * Do not run in the ordinary instrumentation suite: requires readme_demo=1.
 * This fixture performs NO login, cloud request, scan, pairing, Ring or Stop.
 */
@RunWith(AndroidJUnit4::class)
class ReadmeDemoFixtureTest {
    private val publicSyntheticItems = listOf(
        "0011223344556677" to "Keys",
        "0011223344556688" to "Wallet",
        "0011223344556699" to "Luggage",
    )

    @Test fun seedSyntheticReadmeItems() = runBlocking {
        assumeTrue("Explicit README demo invocation required",
            InstrumentationRegistry.getArguments().getString("readme_demo") == "1")
        val args = InstrumentationRegistry.getArguments()
        val publicCityDemo = args.getString("map_city_demo") == "1"
        val expiredSessionDemo = args.getString("map_expired_demo") == "1"
        val historyDemo = args.getString("history_demo") == "1"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.stannybyte.tiledogs.debug")
        check(Build.HARDWARE in listOf("ranchu", "goldfish") ||
            Build.FINGERPRINT.startsWith("generic/")) { "Emulator required" }
        if (expiredSessionDemo) {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val network = connectivity.activeNetwork
            check(network == null || connectivity.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
                "Expired-session fixture requires emulator network disabled"
            }
        }

        val store = SecureCollarStore(context)
        val before = store.load()
        try { assertTrue("README fixture requires a clean debug app", before.isEmpty()) }
        finally { before.forEach { it.close() } }
        val mapFile = File(context.noBackupFilesDir, "tile-network-map.v1")
        check(listOf(mapFile, File(mapFile.path + ".bak"), File(mapFile.path + ".new")).none { it.exists() })

        val repo = DogRepository(store, DogPhotoStore(context))
        repo.addAuthorised(publicSyntheticItems.mapIndexed { index, (id, name) ->
            CollarGrant(id, name, null, ByteArray(16) { byte -> (byte + index * 32).toByte() }, AccountTrackerRole.OWNER)
        })
        val profiles = repo.profiles()
        assertEquals(setOf("Keys", "Wallet", "Luggage"), profiles.map { it.name }.toSet())
        val now = System.currentTimeMillis()
        val keys = profiles.single { it.name == "Keys" }
        val wallet = profiles.single { it.name == "Wallet" }
        val luggage = profiles.single { it.name == "Luggage" }
        // Fictional historical data for layout only. No assertion of real BLE
        // presence or live GPS. The app still performs its own real UI state.
        assertTrue(repo.recordRadioSighting(keys.id, keys.assignmentRevision, now - 60_000L, -57))
        assertTrue(repo.recordRadioSighting(wallet.id, wallet.assignmentRevision, now - 12 * 60_000L, -75))
        assertTrue(repo.recordRadioSighting(luggage.id, luggage.assignmentRevision, now - 3 * 60 * 60_000L, null))
        assertTrue(repo.recordBattery(wallet.id, wallet.assignmentRevision,
            BatteryReading(BatterySource.OWNER_ACCOUNT, now, status = BatteryStatus.LOW)))

        val reports = JSONObject()
        // Fictional positions: default ocean points remain the README-only
        // example. Optional public park demo points are arbitrary synthetic
        // samples in Golden Gate Park, San Francisco, never owner locations.
        // The operator may enable the basemap for these demo points only.
        // No external maps action or owner network request from this fixture.
        val (keyLat, keyLng) = if (publicCityDemo) 37.7693 to -122.4863 else 0.0 to 0.0
        val (walletLat, walletLng) = if (publicCityDemo) 37.7701 to -122.4819 else 1.0 to 1.0
        reports.put("${keys.id}:${keys.assignmentRevision}:${publicSyntheticItems[0].first}",
            TileNetworkCodec.reportJson(TileNetworkReport(keyLat, keyLng, 35.0,
                now - 5 * 60_000L, now)))
        reports.put("${wallet.id}:${wallet.assignmentRevision}:${publicSyntheticItems[1].first}",
            TileNetworkCodec.reportJson(TileNetworkReport(walletLat, walletLng, null,
                now - 48 * 60_000L, now)))
        val state = JSONObject().put("reports", reports)
        if (historyDemo) {
            // Explicitly synthetic QA-only history. No vendor acceptance or
            // physical sound is claimed. Distinct assignment caches exercise
            // the actual release read/clear isolation code without any account.
            assertTrue(repo.recordAcknowledgement(keys.id, keys.assignmentRevision,
                TrackerAck(TrackerAckKind.RING, now - 8 * 60_000L)))
            assertTrue(repo.recordAcknowledgement(keys.id, keys.assignmentRevision,
                TrackerAck(TrackerAckKind.STOP, now - 8 * 60_000L + 15_000L, true)))
            val cacheKey = "${keys.id}:${keys.assignmentRevision}:${publicSyntheticItems[0].first}"
            val prior = TileNetworkReport(keyLat + 0.0001, keyLng + 0.0001, 45.0, now - 60 * 60_000L, now)
            state.put("history", JSONObject().put(cacheKey, ReportHistoryCodec.write(listOf(prior))))
            val points = (1L..3L).map { index ->
                TileHistoryPoint(keyLat + index * 0.0001, keyLng + index * 0.0001, now - index * 60 * 60_000L)
            }
            val snapshot = TileHistorySnapshot(now - TileHistoryRange.LAST_24_HOURS.windowMs, now, now,
                points, false)
            writeDemoCache(context, JSONObject().put(cacheKey, TileHistoryCodec.encode(snapshot)),
                "tile-network-history-v1", "tile-network-history.v1", "TileDogs:tile-network-history:v1", 256_033)
        }
        if (expiredSessionDemo) {
            // Test-only impossible owner session, already expired. Never send it
            // online; only the real app's local expiry path will see it.
            state.put("session", JSONObject()
                .put("clientUuid", "00000000-0000-4000-8000-000000000001")
                .put("cookie", "synthetic-expired-never-sent")
                .put("expiresAt", now - 60_000))
        }
        writeDemoCache(context, state)
        assertTrue(context.getSharedPreferences("tile_dogs_ui", 0).edit()
            .putBoolean("network_map_enabled", true)
            .putBoolean("network_map_remember", expiredSessionDemo).commit())
        // Test the *next real app startup* pruning an expired remembered session,
        // rather than consuming it here with a cached() call.
        if (expiredSessionDemo) return@runBlocking

        val targets = repo.withOwnedCollars { rows ->
            rows.map { NetworkMapTarget(it.dog.id, it.dog.assignmentRevision, it.grant.id) }
        }
        val localCache = TileNetworkClient(context).cached(targets, enabled = true, rememberSession = false)
        assertEquals(setOf(keys.id, wallet.id), localCache.keys)
        assertEquals(35.0, localCache[keys.id]?.accuracyMetres)
        assertNull(localCache[wallet.id]?.accuracyMetres)
        assertNull(localCache[luggage.id])
        if (historyDemo) {
            val client = TileNetworkClient(context)
            val selected = targets.single { it.dogId == keys.id }
            val loaded = client.history(selected, { targets }, { true }, { false })
            assertEquals(1, loaded.savedReports.size)
            assertEquals(3, loaded.vendor?.points?.size)
            assertEquals(2, repo.acknowledgements(keys.id, keys.assignmentRevision).size)
            val other = client.history(targets.single { it.dogId == wallet.id }, { targets }, { true }, { false })
            assertTrue(other.savedReports.isEmpty()); assertNull(other.vendor)
        }
    }

    private fun writeDemoCache(context: Context, rows: JSONObject, alias: String = "tile-network-map-v1",
                               fileName: String = "tile-network-map.v1", aad: String = "TileDogs:tile-network-map:v1",
                               maxRead: Int = 65_537) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        // A clean test package has no map key; don't overwrite any cache key.
        check(!ks.containsAlias(alias)) { "README fixture requires no existing map key" }
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
        val plain = rows.toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            val encrypted = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val file = AtomicFile(File(context.noBackupFilesDir, fileName))
            val out = file.startWrite()
            try {
                out.write(encrypted)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
            check(file.openRead().use { it.readNBytes(maxRead) }.contentEquals(encrypted))
        } finally { plain.fill(0) }
    }
}
