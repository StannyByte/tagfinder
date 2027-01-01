package dev.stannybyte.tiledogs

/** Ring always uses the Tile's installed Find tone with the configured volume
 * and optional timed-stop duration. No custom sound choice or beep patterns. */
internal object RingCommandPolicy {
    private const val FIND_TONE = 0x01

    fun ordinarySongSupported(ready:ByteArray):Boolean=ready.size>=8&&(ready[1].toInt() and 0x08)!=0
    fun command(settings:RingSettings,timedSong:Boolean):ByteArray {
        val find=byteArrayOf(0x05,0x02,FIND_TONE.toByte(),settings.volume.wire.toByte())
        return if(timedSong)find+byteArrayOf(settings.durationSeconds.toByte())else find
    }
    fun recoverySeconds(settings:RingSettings)=settings.durationSeconds
    fun stopDelay(settings:RingSettings,started:Long,now:Long):Long =
        (started+settings.durationSeconds*1000L-now).coerceAtLeast(0L)
}
