package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Additive v2 profile-row encoding inside the original AES-GCM envelope.
 * Never change the vault's filename, Keystore alias or AAD for an app upgrade.
 * Legacy proof rows have no profileVersion/assignment/photo/metadata fields.
 * Invalid optional photo/observation data must not lose a valid owner grant.
 * Malformed mandatory fields fail closed, and no JSON/keys enter errors or logs.
 */
internal object CollarVaultCodec {
    const val MAX_ROWS = 16
    const val MAX_ENVELOPE_BYTES = 65_536
    const val MAX_PLAINTEXT_BYTES = MAX_ENVELOPE_BYTES - (1 + 12 + 16)
    private const val VERSION = 2

    fun decode(plain: ByteArray): List<EnrolledCollar> {
        val result = ArrayList<EnrolledCollar>()
        try {
            require(plain.size in 2..MAX_PLAINTEXT_BYTES)
            val rows = JSONArray(String(plain, StandardCharsets.UTF_8))
            require(rows.length() <= MAX_ROWS)
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val revision = if (row.has("profileVersion")) exactLong(row, "profileVersion") else 1L
                require(revision in 1L..VERSION.toLong())
                val keyText = string(row, "authKey", 24)
                val key = Base64.getDecoder().decode(keyText)
                try {
                    require(key.size == 16 && Base64.getEncoder().encodeToString(key) == keyText)
                    val id = ProfileId.requireValid(string(row, "dogId", 36))
                    val name = string(row, "name", 100)
                    val grantId = string(row, "transportId", 128)
                    val title = string(row, "title", 100)
                    val address = if (row.isNull("address")) null else string(row, "address", 17)
                    val assignment = if (revision >= 2) exactLong(row, "assignmentRevision") else 0L
                    require(assignment >= 0)
                    val photo = if (revision >= 2) (row.opt("photoRevision") as? String)
                        ?.takeIf(ProfileId::isValid) else null
                    val radioAt = optionalLong(row, "seenAt")?.takeIf { it > 0 }
                    val rssi = if (radioAt != null) optionalLong(row, "rssi")?.takeIf { it in -127L..-1L }?.toInt() else null
                    val metadata = if (revision >= 2) CollarMetadataCodec.read(row) else CollarMetadata()
                    // Legacy ringSound/verifiedRingSounds keys from older app
                    // versions are ignored: Ring always uses the installed Find tone.
                    // Old rows did not record ownership. Preserve locally
                    // provisioned grants without claiming they were owners.
                    val role = if (!row.has("accountRole")) AccountTrackerRole.LEGACY else
                        AccountTrackerRole.valueOf(row.getString("accountRole"))
                    require(role.canPersistOfflineGrant)
                    val grant = CollarGrant(grantId, title, address, key, role)
                    result.add(EnrolledCollar(
                        DogCollar(id, name, grant.id, radioAt, rssi, photo,
                            assignment, metadata.location?.takeIf { radioAt != null && it.seenAt <= radioAt }, metadata.battery,
                            AckHistoryCodec.read(row.optJSONArray("acknowledgements")),
                            optionalLong(row, "activityClearedAt")?.takeIf { it > 0 },
                            // Older previews used last-seen for cached RSSI; do
                            // not relabel that unknown-age sample as current.
                            optionalLong(row, "signalAt")?.takeIf { rssi != null && radioAt != null && it in 1L..radioAt },
                            TrackerDeviceInfoCodec.parse(row.optJSONObject("deviceInfo"),System.currentTimeMillis()),
                            // Older vaults were all visible. Malformed new visibility
                            // data is conservatively hidden until explicitly restored.
                            row.has("hiddenLocally") && row.opt("hiddenLocally") != false,
                            optionalLong(row,"localBatteryReplacedAt")?.takeIf{it in TrackerDeviceInfoCodec.MIN_DATE_MS..System.currentTimeMillis()},
                            // Optional owner note: malformed/oversized data is ignored
                            // without losing the valid owner grant.
                            runCatching{OwnerCard.validatedNote(row.opt("ownerNote") as? String)}.getOrNull()), grant
                    ))
                } catch (e: Exception) {
                    key.fill(0)
                    throw e
                }
            }
            checkUnique(result)
            return result
        } catch (_: Exception) {
            result.forEach { it.close() }
            throw OperationFailure("Stored authorisation could not be opened.", "VAULT_INVALID")
        }
    }

    fun encode(records: List<EnrolledCollar>): ByteArray {
        try {
            checkUnique(records)
            val rows = JSONArray()
            records.forEach { record ->
                val key = record.grant.keyCopy()
                try {
                    val row = JSONObject()
                        .put("profileVersion", VERSION)
                        .put("dogId", record.dog.id)
                        .put("name", record.dog.name)
                        .put("transportId", record.grant.id)
                        .put("title", record.grant.title)
                        .put("address", record.grant.address)
                        .put("seenAt", record.dog.seenAt)
                        .put("rssi", record.dog.rssi)
                        .put("signalAt", record.dog.signalAt)
                        .put("photoRevision", record.dog.photoRevision)
                        .put("assignmentRevision", record.dog.assignmentRevision)
                        .put("accountRole", record.grant.accountRole.name)
                        .put("authKey", Base64.getEncoder().encodeToString(key))
                    if(record.dog.hiddenLocally)row.put("hiddenLocally",true)
                    record.dog.localBatteryReplacedAt?.takeIf{it in TrackerDeviceInfoCodec.MIN_DATE_MS..System.currentTimeMillis()}
                        ?.let{row.put("localBatteryReplacedAt",it)}
                    record.dog.ownerContactNote?.let{row.put("ownerNote",it)}
                    record.dog.deviceInfo?.takeIf { it.hasData }?.let { row.put("deviceInfo",TrackerDeviceInfoCodec.write(it)) }
                    val now = System.currentTimeMillis()
                    val cutoff = record.dog.activityClearedAt?.takeIf { ActivityRetention.valid(it, now) }
                    val activity = AckHistory.retain(record.dog.acknowledgements, now).filter { cutoff == null || it.at > cutoff }
                    if (activity.isNotEmpty()) row.put("acknowledgements", AckHistoryCodec.write(activity))
                    cutoff?.let { row.put("activityClearedAt", it) }
                    rows.put(CollarMetadataCodec.write(row, CollarMetadata(record.dog.phoneSighting, record.dog.battery)))
                } finally { key.fill(0) }
            }
            val plain = rows.toString().toByteArray(StandardCharsets.UTF_8)
            if (plain.size !in 2..MAX_PLAINTEXT_BYTES) {
                plain.fill(0)
                throw IllegalArgumentException()
            }
            return plain
        } catch (_: Exception) {
            throw OperationFailure("Couldn't save local authorisation.", "VAULT_INVALID")
        }
    }

    fun checkUnique(records: List<EnrolledCollar>) {
        require(records.size <= MAX_ROWS)
        require(records.map { it.dog.id }.toSet().size == records.size)
        require(records.map { it.grant.id }.toSet().size == records.size)
        val addresses = records.mapNotNull { it.grant.address }
        require(addresses.toSet().size == addresses.size)
        require(records.all {
            ProfileId.isValid(it.dog.id) &&
                it.dog.name.isNotBlank() && it.dog.name.length <= 100 &&
                it.dog.transportId == it.grant.id &&
                it.grant.accountRole.canPersistOfflineGrant &&
                (it.dog.photoRevision == null || ProfileId.isValid(it.dog.photoRevision)) &&
                it.dog.assignmentRevision >= 0 &&
                (it.dog.seenAt == null || it.dog.seenAt > 0) &&
                (it.dog.rssi == null || (it.dog.seenAt != null && it.dog.rssi in -127..-1)) &&
                (it.dog.signalAt == null || (it.dog.rssi != null && it.dog.seenAt != null && it.dog.signalAt in 1L..it.dog.seenAt)) &&
                (it.dog.ownerContactNote == null || OwnerCard.isStoredNoteValid(it.dog.ownerContactNote))
        })
    }

    private fun string(obj: JSONObject, field: String, max: Int): String =
        (obj.get(field) as String).also { require(it.isNotBlank() && it.length <= max) }

    private fun exactLong(obj: JSONObject, field: String): Long {
        val value = obj.get(field)
        require(value is Int || value is Long)
        return (value as Number).toLong()
    }

    private fun optionalLong(obj: JSONObject, field: String): Long? {
        if (obj.isNull(field)) return null
        return runCatching { exactLong(obj, field) }.getOrNull()
    }
}
