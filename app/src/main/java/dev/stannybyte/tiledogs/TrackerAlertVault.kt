package dev.stannybyte.tiledogs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only local UUID/revision, one-shot arm times and battery alert state. No tracker ID, name,
 * Bluetooth address, coordinates, owner key or account session is stored. */
internal class TrackerAlertVault(context:Context){
    private val root=AtomicFile(File(context.noBackupFilesDir,"tracker-alerts.v1"))
    private val alias="tag-finder-alerts-v1"
    private val aad="TagFinder:local-alerts:v1".toByteArray()
    private fun key(create:Boolean):SecretKey{
        val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        (ks.getKey(alias,null) as? SecretKey)?.let{return it}
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run{
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }
    fun load():List<TrackerAlertRecord>{
        val envelope=try{root.openRead().use{it.readNBytes(8193)}}catch(_:java.io.FileNotFoundException){return emptyList()}
        require(envelope.size in 30..8192&&envelope[0]==1.toByte())
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,envelope,1,12));c.updateAAD(aad)
        val plain=c.doFinal(envelope,13,envelope.size-13)
        return try{
            val rows=JSONArray(String(plain,Charsets.UTF_8));require(rows.length()<=16)
            List(rows.length()){i->
                val row=rows.getJSONObject(i)
                val id=ProfileId.requireValid(row.getString("id"))
                val rev=row.getLong("rev");require(rev>=0)
                fun read(name:String):OneShotAlert?=row.optJSONObject(name)?.let{
                    OneShotAlert(it.getLong("armed"),it.getLong("expires"),it.optLong("baseline",0))
                }
                TrackerAlertRecord(ReadyAssignment(id,rev),read("nearby"),read("report"),
                    row.optJSONObject("battery")?.let{runCatching{BatteryAlertStateCodec.read(it)}.getOrNull()})
            }.also{require(it.map{r->r.target}.distinct().size==it.size)}
        }finally{plain.fill(0)}
    }
    fun save(records:List<TrackerAlertRecord>){
        require(records.size<=16&&records.map{it.target}.distinct().size==records.size)
        val rows=JSONArray()
        records.filterNot{it.empty}.forEach{record->
            val row=JSONObject().put("id",ProfileId.requireValid(record.target.dogId)).put("rev",record.target.assignmentRevision)
            fun put(name:String,watch:OneShotAlert?){
                watch?.let{row.put(name,JSONObject().put("armed",it.armedAt).put("expires",it.expiresAt).put("baseline",it.baseline))}
            }
            put("nearby",record.nearby);put("report",record.report)
            record.battery?.let{row.put("battery",BatteryAlertStateCodec.write(it))}
            rows.put(row)
        }
        val plain=rows.toString().toByteArray()
        try{
            require(plain.size<=8100)
            val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key(true));c.updateAAD(aad)
            check(c.iv.size==12)
            val envelope=byteArrayOf(1)+c.iv+c.doFinal(plain)
            val out=root.startWrite()
            try{out.write(envelope);root.finishWrite(out)}catch(e:Exception){root.failWrite(out);throw e}
            check(root.openRead().use{it.readNBytes(8193)}.contentEquals(envelope))
        }finally{plain.fill(0)}
    }
    fun erase(){
        val keyGone=runCatching{
            val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
            ks.deleteEntry(alias);!ks.containsAlias(alias)
        }.getOrDefault(false)
        val filesGone=runCatching{
            root.delete()
            File(root.baseFile.path+".bak").delete()
            File(root.baseFile.path+".new").delete()
            !root.baseFile.exists()&&!File(root.baseFile.path+".bak").exists()&&!File(root.baseFile.path+".new").exists()
        }.getOrDefault(false)
        check(keyGone||filesGone)
    }
}
