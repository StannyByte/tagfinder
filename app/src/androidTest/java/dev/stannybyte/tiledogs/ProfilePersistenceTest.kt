package dev.stannybyte.tiledogs

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey

/** Synthetic only, isolated debug-app directory. Never read any user's enrolled data or photos. */
@RunWith(AndroidJUnit4::class)
class ProfilePersistenceTest {
    private class IsolatedContext(parent: Context, val fixtureDirectory: File) : ContextWrapper(parent) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = fixtureDirectory
    }

    private fun fixture(): IsolatedContext {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "dev.stannybyte.tiledogs.debug")
        val folder = File(app.cacheDir, "synthetic-profile-" + ProfileId.create())
        check(folder.mkdir())
        return IsolatedContext(app, folder)
    }

    @Test fun actualLegacyCiphertextOpensAndMigratesWithoutReauthorisation() {
        val context = fixture()
        try {
            val store = SecureCollarStore(context)
            val id = ProfileId.create()
            val originalKey = ByteArray(16) { it.toByte() }
            val bootstrap = CollarGrant("0011223344556677", "Synthetic", null, originalKey.copyOf(), AccountTrackerRole.OWNER)
            // Ensure the same debug-package AndroidKeystore AES key exists.
            store.mergeAuthorised(listOf(bootstrap))
            val legacy = JSONArray().put(JSONObject()
                .put("dogId", id).put("name", "Synthetic legacy")
                .put("transportId", "0011223344556677").put("title", "Synthetic")
                .put("seenAt", 2000L).put("rssi", -62)
                .put("authKey", Base64.getEncoder().encodeToString(originalKey)))
                .toString().toByteArray(Charsets.UTF_8)
            val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .getKey("tile-dogs-storage-v1", null) as SecretKey
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD("TileDogs:collars:v1".toByteArray(Charsets.UTF_8))
            File(context.noBackupFilesDir, "collars.v1").writeBytes(byteArrayOf(1) + cipher.iv + cipher.doFinal(legacy))
            legacy.fill(0)
            val read = store.load()
            try {
                assertEquals(id, read.single().dog.id)
                assertEquals("Synthetic legacy", read.single().dog.name)
                assertEquals(0L, read.single().dog.assignmentRevision)
                assertNull(read.single().dog.photoRevision)
                val restoredKey = read.single().grant.keyCopy()
                try { assertArrayEquals(originalKey, restoredKey) } finally { restoredKey.fill(0) }
                store.save(read) // first production write migrates optional profile fields
            } finally { read.forEach { it.close() } }
            val migrated = SecureCollarStore(context).load()
            try {
                assertEquals(id, migrated.single().dog.id)
                assertEquals(0L, migrated.single().dog.assignmentRevision)
                val restoredKey = migrated.single().grant.keyCopy()
                try { assertArrayEquals(originalKey, restoredKey) } finally { restoredKey.fill(0) }
            } finally { migrated.forEach { it.close() }; originalKey.fill(0) }
        } finally { context.fixtureDirectory.deleteRecursively() }
    }

    @Test fun photoIsPrivateBoundedVersionedAndPreservedOnReplacement() = runBlocking {
        val context = fixture()
        val resolver = context.contentResolver
        var fixtureUri: Uri? = null
        try {
            // Synthetic JPEG with metadata. An own-created MediaStore image is
            // readable without broad gallery access and removed in finally.
            val original = File(context.fixtureDirectory, "synthetic.jpg")
            Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).let { image ->
                try {
                    image.eraseColor(0xff7755aa.toInt())
                    original.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                } finally { image.recycle() }
            }
            ExifInterface(original.absolutePath).apply {
                setAttribute(ExifInterface.TAG_MAKE, "SYNTHETIC_FIXTURE")
                saveAttributes()
            }
            val selectedUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "synthetic-profile-" + ProfileId.create() + ".jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TileDogsSynthetic")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }) ?: error("Cannot create own synthetic picker fixture")
            fixtureUri = selectedUri
            resolver.openOutputStream(selectedUri)?.use { out -> original.inputStream().use { it.copyTo(out) } }
                ?: error("Fixture unavailable")
            resolver.update(selectedUri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            val store = SecureCollarStore(context)
            val repo = DogRepository(store, DogPhotoStore(context))
            repo.addAuthorised(listOf(CollarGrant("0011223344556677", "Synthetic", null, ByteArray(16) { 1 }, AccountTrackerRole.OWNER)))
            val id = repo.profiles().single().id
            repo.setPhoto(id, selectedUri)
            val profile = repo.profiles().single()
            val revision = requireNotNull(profile.photoRevision)
            val file = File(context.noBackupFilesDir, "dog-photos/$id/$revision.jpg")
            assertTrue(file.isFile)
            assertTrue(file.length() <= DogPhotoStore.MAX_ENCODED_BYTES)
            assertNull(ExifInterface(file.absolutePath).getAttribute(ExifInterface.TAG_MAKE))
            val thumbnail = requireNotNull(repo.loadPhoto(id))
            try { assertEquals(768, thumbnail.width); assertEquals(576, thumbnail.height) }
            finally { thumbnail.recycle() }

            // Reopen repository (simulates app restart) and preserve photo association.
            val reopened = DogRepository(SecureCollarStore(context), DogPhotoStore(context))
            assertEquals(revision, reopened.profiles().single().photoRevision)
            try {
                reopened.setPhoto(id, Uri.parse("content://missing.synthetic.fixture/invalid"))
                fail("Invalid source should fail")
            } catch (_: OperationFailure) {
                assertEquals(revision, reopened.profiles().single().photoRevision)
                assertTrue(file.isFile)
            }

            // Deliberately obstruct only the isolated fixture's AtomicFile
            // temporary path. A failed vault commit must preserve old pointer
            // and old photo, even after writing a fresh revision.
            val blocked = File(context.noBackupFilesDir, "collars.v1.new")
            assertTrue(blocked.mkdir())
            File(blocked, "synthetic-obstruction").writeText("fixture")
            try {
                try {
                    reopened.setPhoto(id, selectedUri)
                    fail("Obstructed fixture vault should reject commit")
                } catch (_: OperationFailure) {
                    assertEquals(revision, reopened.profiles().single().photoRevision)
                    assertTrue(file.isFile)
                }
            } finally { blocked.deleteRecursively() }

            // Replacement write must preserve UUID/photo but reset retired tracker observations.
            assertTrue(reopened.recordRadioSighting(id, 0L, 10_000L, -50))
            assertTrue(reopened.recordPhoneSighting(id, 0L, PhoneSighting(0.0, 0.0, 10f, 9990L, 10_000L)))
            assertTrue(reopened.recordBattery(id, 0L, BatteryReading(BatterySource.STANDARD_BLE, 10_010L, percent = 70)))
            reopened.rename(id, "Renamed")
            reopened.replace(id, CollarGrant("0011223344556688", "Replacement", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER))
            val replaced = reopened.profiles().single()
            assertEquals(id, replaced.id)
            assertEquals("Renamed", replaced.name)
            assertEquals(revision, replaced.photoRevision)
            assertEquals(1L, replaced.assignmentRevision)
            assertNull(replaced.seenAt)
            assertNull(replaced.phoneSighting)
            assertNull(replaced.battery)
            assertFalse(reopened.recordRadioSighting(id, 0L, 20_000L, -25))
            assertFalse(reopened.recordPhoneSighting(id, 0L, PhoneSighting(0.0, 0.0, 5f, 20_000L, 20_000L)))
            assertFalse(reopened.recordBattery(id, 0L, BatteryReading(BatterySource.STANDARD_BLE, 20_000L, percent = 99)))

            // A new photo pointer gets a new private revision; prior revision is retired.
            reopened.setPhoto(id, selectedUri)
            assertNotEquals(revision, reopened.profiles().single().photoRevision)
            assertFalse(file.exists())
            reopened.removePhoto(id)
            assertNull(reopened.profiles().single().photoRevision)
            assertNull(reopened.loadPhoto(id))
            reopened.setPhoto(id, selectedUri)
            reopened.remove(id)
            assertTrue(reopened.profiles().isEmpty())
            assertFalse(File(context.noBackupFilesDir, "dog-photos/$id").exists())
        } finally {
            fixtureUri?.let { resolver.delete(it, null, null) }
            context.fixtureDirectory.deleteRecursively()
        }
    }

    @Test fun localHideRestoreAndBatteryNotePersistAcrossRepositoryReopen() = runBlocking {
        val context = fixture()
        val note = System.currentTimeMillis() - 60_000L
        try {
            val repo = DogRepository(SecureCollarStore(context))
            repo.addAuthorised(listOf(
                CollarGrant("0011223344556677", "Keys", null, ByteArray(16) { 1 }, AccountTrackerRole.OWNER),
                CollarGrant("0011223344556688", "Wallet", null, ByteArray(16) { 2 }, AccountTrackerRole.OWNER),
            ))
            val keys = repo.profiles().first { it.name == "Keys" }
            val low = BatteryReading(BatterySource.STANDARD_BLE, System.currentTimeMillis() - 1_000L, percent = 12)
            assertTrue(repo.recordBattery(keys.id, 0L, low))
            assertTrue(repo.recordBatteryReplacement(keys.id, 0L, note))
            assertFalse(repo.recordBatteryReplacement(keys.id, 1L, note + 1L))

            repo.setHidden(keys.id, 0L, true)
            assertEquals(listOf("Wallet"), repo.profiles().map { it.name })
            val hidden = repo.profiles(includeHidden = true).first { it.id == keys.id }
            assertTrue(hidden.hiddenLocally)
            assertEquals(1L, hidden.assignmentRevision)
            assertEquals(note, hidden.localBatteryReplacedAt)
            assertEquals(low, hidden.battery)
            assertFalse(repo.recordBatteryReplacement(keys.id, 1L, note + 2L))
            assertFalse(repo.recordBattery(keys.id, 1L,
                BatteryReading(BatterySource.STANDARD_BLE, System.currentTimeMillis(), percent = 80)))

            // Reopen the encrypted vault: hidden state and local note persist,
            // while hidden rows stay excluded from active readers.
            val reopened = DogRepository(SecureCollarStore(context))
            assertEquals(listOf("Wallet"), reopened.profiles().map { it.name })
            val persisted = reopened.profiles(includeHidden = true).first { it.id == keys.id }
            assertTrue(persisted.hiddenLocally)
            assertEquals(note, persisted.localBatteryReplacedAt)
            assertEquals(low, persisted.battery)

            reopened.setHidden(keys.id, 1L, false)
            val restored = reopened.profiles().first { it.id == keys.id }
            assertFalse(restored.hiddenLocally)
            assertEquals(2L, restored.assignmentRevision)
            assertEquals(note, restored.localBatteryReplacedAt)
            assertEquals(low, restored.battery)

            assertTrue(reopened.recordBatteryReplacement(keys.id, 2L, note + 5_000L))
            val updated = reopened.profiles().first { it.id == keys.id }
            assertEquals(note + 5_000L, updated.localBatteryReplacedAt)
            assertEquals(low, updated.battery)
            assertEquals(2L, updated.assignmentRevision)
            assertTrue(reopened.recordBatteryReplacement(keys.id, 2L, null))
            val cleared = reopened.profiles().first { it.id == keys.id }
            assertNull(cleared.localBatteryReplacedAt)
            assertEquals(low, cleared.battery)
            assertEquals(2L, cleared.assignmentRevision)

            assertTrue(reopened.recordBatteryReplacement(keys.id, 2L, note + 6_000L))
            reopened.replace(keys.id,
                CollarGrant("0011223344556699", "Replacement", null, ByteArray(16) { 3 }, AccountTrackerRole.OWNER))
            val replaced = reopened.profiles().first { it.id == keys.id }
            assertEquals("Keys", replaced.name)
            assertNull(replaced.localBatteryReplacedAt)
            assertNull(replaced.battery)
            assertEquals(3L, replaced.assignmentRevision)

            reopened.remove(keys.id)
            assertTrue(reopened.profiles().none { it.id == keys.id })
            assertEquals(listOf("Wallet"), reopened.profiles().map { it.name })
        } finally {
            context.fixtureDirectory.deleteRecursively()
        }
    }
}
