package dev.stannybyte.tiledogs

/** Closed list of documented, non-melodic firmware beep candidates.
 * The default is always Find; no custom upload, guessed IDs or repeats. */
enum class RingSound(val label:String,internal val wire:Int) {
    FIND("Find",0x01),
    ONE_BIP("Single beep",0x0d),
    TWO_BIP("Double beep",0x0e),
    THREE_BIP("Triple beep",0x0f),
    FOUR_BIP("Four beeps",0x10),
    FIVE_BIP("Five beeps",0x11);

    internal val builtInBeep:Boolean get()=this!=FIND
    companion object {
        internal fun fromStored(value:String?):RingSound=entries.firstOrNull{it.name==value}?:FIND
    }
}

internal object RingSoundPolicy {
    fun ordinarySongSupported(ready:ByteArray):Boolean=ready.size>=8&&(ready[1].toInt() and 0x08)!=0
    fun requireCompatible(sound:RingSound,ordinarySong:Boolean,timedSong:Boolean){
        // Physical evidence is for ordinary legacy Song, not TSD.
        // Never silently substitute a different tune or call it supported.
        if(sound.builtInBeep&&(!ordinarySong||timedSong))throw OperationFailure(
            "This connection doesn't support the selected beep. Choose Find in Ring sound.","RING_SOUND_UNSUPPORTED")
    }
    fun command(settings:RingSettings,timedSong:Boolean):ByteArray {
        val sound=settings.sound
        if(sound.builtInBeep){
            require(!timedSong) { "Legacy built-in beep cannot use timed payload" }
            return byteArrayOf(0x05,0x02,sound.wire.toByte(),RingVolume.LOW.wire.toByte())
        }
        val find=byteArrayOf(0x05,0x02,RingSound.FIND.wire.toByte(),settings.volume.wire.toByte())
        return if(timedSong)find+byteArrayOf(settings.durationSeconds.toByte())else find
    }
    /** Exactly one short built-in request. Its intrinsic hardware duration
     * is unknown, so retain the same durable safety journal and bounded Stop. */
    fun recoverySeconds(settings:RingSettings)=if(settings.sound.builtInBeep)3 else settings.durationSeconds
    fun acknowledgementLimit(settings:RingSettings,remaining:Long)=if(settings.sound.builtInBeep)minOf(1_000L,remaining)else remaining
    fun stopDelay(settings:RingSettings,started:Long,now:Long):Long =
        if(settings.sound==RingSound.ONE_BIP)0L
        else if(settings.sound.builtInBeep)minOf(900L,(started+1_000L-now).coerceAtLeast(0L))
        else (started+settings.durationSeconds*1000L-now).coerceAtLeast(0L)
}

/** Ephemeral proof. Never restored or inferred from activity history.
 * A preview cannot approve a different serial, assignment or sound. */
internal enum class SoundPreviewStage { TESTING, RING_ACKNOWLEDGED, STOP_ACKNOWLEDGED, FAILED }
internal data class SoundPreview(
    val serial:Long, val assignment:ReadyAssignment, val sound:RingSound,
    val stage:SoundPreviewStage=SoundPreviewStage.TESTING,
) {
    fun ringAcknowledged(serial:Long)=if(this.serial==serial&&stage==SoundPreviewStage.TESTING)
        copy(stage=SoundPreviewStage.RING_ACKNOWLEDGED) else this
    fun stopAcknowledged(serial:Long)=if(this.serial==serial&&stage==SoundPreviewStage.RING_ACKNOWLEDGED)
        copy(stage=SoundPreviewStage.STOP_ACKNOWLEDGED) else this
    fun failed(serial:Long)=if(this.serial==serial&&stage!=SoundPreviewStage.STOP_ACKNOWLEDGED)
        copy(stage=SoundPreviewStage.FAILED) else this
    fun confirms(assignment:ReadyAssignment,sound:RingSound,heardAndSilent:Boolean)=
        this.assignment==assignment&&this.sound==sound&&heardAndSilent&&stage==SoundPreviewStage.STOP_ACKNOWLEDGED
}

internal fun selectableRingSound(sound:RingSound,verified:Set<RingSound>)=sound==RingSound.FIND||sound in verified
