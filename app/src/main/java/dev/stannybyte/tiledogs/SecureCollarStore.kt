package dev.stannybyte.tiledogs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One local atomic encrypted store. Preserve proof-v1 file/AAD/Keystore key on upgrade. */
class SecureCollarStore(context: Context) {
    private val vault = AtomicFile(File(context.noBackupFilesDir, "collars.v1"))
    private val aad = "TileDogs:collars:v1".toByteArray(StandardCharsets.UTF_8)

    private fun storageKey(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        check(create) { "Local authorisation needs to be renewed" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    @Synchronized
    fun load(): List<EnrolledCollar> {
        try {
            val envelope = try {
                vault.openRead().use { it.readNBytes(CollarVaultCodec.MAX_ENVELOPE_BYTES + 1) }
            } catch (e: java.io.FileNotFoundException) {
                // Missing file is a clean install, but do not overwrite data if
                // AtomicFile recovery failed or a previous write is present.
                if (vault.baseFile.exists() || File(vault.baseFile.path + ".bak").exists() ||
                    File(vault.baseFile.path + ".new").exists()) throw e
                return emptyList()
            }
            require(envelope.size in 30..CollarVaultCodec.MAX_ENVELOPE_BYTES && envelope[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, storageKey(false), GCMParameterSpec(128, envelope, 1, 12))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(envelope, 13, envelope.size - 13)
            return try { CollarVaultCodec.decode(plain) }
            finally { plain.fill(0) }
        } catch (_: Exception) {
            // Do not carry decrypted contents or lower-layer exception details to UI/logs.
            throw OperationFailure("Stored authorisation could not be opened.", "VAULT_INVALID")
        }
    }

    @Synchronized
    fun save(records: List<EnrolledCollar>) {
        val plain = CollarVaultCodec.encode(records)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, storageKey(true))
            cipher.updateAAD(aad)
            check(cipher.iv.size == 12)
            val encrypted = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val out = vault.startWrite()
            try {
                out.write(encrypted)
                vault.finishWrite(out)
                // AtomicFile does not propagate every rename failure. Verify
                // the exact committed ciphertext, not merely that a file exists.
                val committed = vault.openRead().use { it.readNBytes(CollarVaultCodec.MAX_ENVELOPE_BYTES + 1) }
                check(committed.contentEquals(encrypted)) { "Vault commit unconfirmed" }
            } catch (e: Exception) {
                runCatching { vault.failWrite(out) }
                throw e
            }
        } catch (_: Exception) {
            throw OperationFailure("Couldn't save local authorisation.", "VAULT_WRITE_FAILED")
        } finally { plain.fill(0) }
    }

    /** Compatibility for the original proof path. Production uses revision-aware repository batches. */
    @Synchronized
    fun observe(sightings: Map<String, Pair<Long, Int>>) {
        if (sightings.isEmpty()) return
        val rows = load()
        try {
            val updates = sightings.mapNotNull { (id, hit) ->
                rows.singleOrNull { it.dog.id == id }?.let { row ->
                    RadioSightingUpdate(id, row.dog.assignmentRevision, hit.first, hit.second)
                }
            }
            val result = DogMutations.radioSightings(rows, updates)
            if (result.accepted.isNotEmpty()) save(result.rows)
        } finally { rows.forEach { it.close() } }
    }

    @Synchronized
    fun mergeAuthorised(items: List<CollarGrant>) {
        var old: List<EnrolledCollar> = emptyList()
        try {
            old = load()
            save(DogMutations.mergeAuthorised(old, items))
        } finally {
            old.forEach { it.close() }
            items.forEach { it.close() }
        }
    }

    companion object { private const val KEY_ALIAS = "tile-dogs-storage-v1" }
}
