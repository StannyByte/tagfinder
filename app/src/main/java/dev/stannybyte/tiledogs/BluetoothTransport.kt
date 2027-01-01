@file:Suppress("MissingPermission")
package dev.stannybyte.tiledogs

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.BluetoothAdapter
import android.os.SystemClock
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

private val TILE_SERVICE = UUID.fromString("0000feed-0000-1000-8000-00805f9b34fb")
private val COMMAND_UUID = UUID.fromString("9d410018-35d6-f4dd-ba60-e7bd8dc491c0")
private val REPLY_UUID = UUID.fromString("9d410019-35d6-f4dd-ba60-e7bd8dc491c0")
private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

class BluetoothTransport(
    context: Context,
    private val onSoundCapability: (ProgrammableSoundCapability) -> Unit = {},
    private val onReadyControl: (String) -> Unit = {},
) : AutoCloseable {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(BluetoothManager::class.java)
    @Volatile private var cachedResolver: Pair<Set<String>, OwnedAdvertisementResolver>? = null
    private val recentDevices = FreshOwnerDeviceCache<Found>(SystemClock::elapsedRealtime)
    private val readyAuthority=ReadyForegroundAuthority()
    internal fun setForegroundPresence(active:Boolean)=readyAuthority.set(active)
    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) recentDevices.clear()
        }
    }
    init {
        // Protected system broadcast. Clear all stale radio references when Bluetooth changes.
        this.context.registerReceiver(bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            Context.RECEIVER_EXPORTED)
    }

    fun invalidateGrants() { cachedResolver = null; recentDevices.clear() }
    override fun close() {
        readyAuthority.set(false)
        invalidateGrants()
        runCatching { context.unregisterReceiver(bluetoothState) }
    }

    private suspend fun resolverFor(grants: List<CollarGrant>): OwnedAdvertisementResolver {
        val ids = grants.map { it.id }.toSet()
        cachedResolver?.let { if (it.first.containsAll(ids)) return it.second }
        val created = withContext(Dispatchers.Default) { OwnedAdvertisementResolver(grants) }
        cachedResolver = ids to created
        return created
    }

    data class Detection(val ownId: String, val rssi: Int?, val seenAt: Long, val signalAt: Long?, val connectable: Boolean)
    private class Found(val device: BluetoothDevice, val signal: SignalSample?) {
        fun observed(at: Long) = AuthenticatedObservation(at, signal?.takeIf { it.observedAt <= at })
    }

    /** Android's scan timestamp is monotonic. Respect delayed callbacks rather
     * than relabelling an old advert as a current connection opportunity. */
    private fun advertAt(result: ScanResult): Long? {
        val wall = System.currentTimeMillis()
        val timestamp = result.timestampNanos
        if (timestamp <= 0L) return wall // immediate callback, no usable platform timestamp
        val elapsed = SystemClock.elapsedRealtimeNanos() - timestamp
        if (elapsed < 0L || elapsed > 30_000_000_000L) return null
        return (wall - elapsed / 1_000_000L).takeIf { it > 0 }
    }
    private fun signal(result: ScanResult, at: Long) = result.rssi.takeIf { it in -127..-1 }?.let { SignalSample(it, at) }

    /** A time-limited scan filters service advertisements and only returns owned IDs. */
    suspend fun scanOwned(collars: List<EnrolledCollar>, timeoutMs: Long = 5_000L,
                          lowLatency: Boolean = false): List<Detection> {
        val ids = collars.associate { it.grant.id to it.dog.id }
        if (ids.isEmpty()) return emptyList()
        val resolver = resolverFor(collars.map { it.grant })
        val seen = LinkedHashMap<String, Detection>()
        val samples = mutableMapOf<String, RecentSignalSamples>()
        val latestAdvert = mutableMapOf<String, Long>()
        runScan(timeoutMs, lowLatency) { result ->
            val at = advertAt(result) ?: return@runScan false
            val match = resolver.resolve(result.device.address, result.scanRecord?.getServiceData(ParcelUuid(TILE_SERVICE)))
            match?.let {
                if ((latestAdvert[it.id] ?: 0L) > at) return@let
                latestAdvert[it.id] = at
                val series = samples.getOrPut(it.id) { RecentSignalSamples() }
                signal(result, at)?.let(series::add)
                val measured = series.latest()
                val connectable = it.connectAllowed && result.isConnectable &&
                    System.currentTimeMillis() - at in 0L..5000L
                if (connectable) recentDevices.seen(it.id, result.device.address, Found(result.device, measured),
                    SystemClock.elapsedRealtime() - (System.currentTimeMillis() - at).coerceAtLeast(0L))
                else recentDevices.invalidate(it.id)
                ids[it.id]?.let { id ->
                    if ((seen[id]?.seenAt ?: 0L) <= at) seen[id] = Detection(id, measured?.rssi, at,
                        measured?.observedAt, connectable)
                }
            }
            seen.size == ids.size
        }
        return seen.values.toList()
    }

    private suspend fun find(grant: CollarGrant, action: RingAction): Found? {
        val adapter = manager?.adapter ?: throw OperationFailure("Bluetooth unavailable", "BT_UNAVAILABLE")
        if (!adapter.isEnabled) { recentDevices.clear(); throw OperationFailure("Turn Bluetooth on", "BT_OFF") }
        recentDevices.get(grant.id, action)?.let { return it }
        val resolver = resolverFor(listOf(grant))
        var found: Found? = null
        runScan(6_000L, true) { result ->
            val at = advertAt(result) ?: return@runScan false
            val match = resolver.resolve(result.device.address, result.scanRecord?.getServiceData(ParcelUuid(TILE_SERVICE)))
            if (match?.id == grant.id && match.connectAllowed && result.isConnectable &&
                System.currentTimeMillis() - at in 0L..5000L) {
                found = Found(result.device, signal(result, at))
                recentDevices.seen(grant.id, result.device.address, requireNotNull(found),
                    SystemClock.elapsedRealtime() - (System.currentTimeMillis() - at).coerceAtLeast(0L))
                true
            } else false
        }
        return found
    }

    /** Do not attempt to connect to unauthorised advertisers, even for discovery. */
    private suspend fun runScan(timeoutMs: Long, lowLatency: Boolean, accept: (ScanResult) -> Boolean) {
        val adapter = manager?.adapter ?: throw OperationFailure("Bluetooth unavailable", "BT_UNAVAILABLE")
        if (!adapter.isEnabled) throw OperationFailure("Turn Bluetooth on", "BT_OFF")
        val scanner = adapter.bluetoothLeScanner ?: throw OperationFailure("Bluetooth unavailable", "BT_UNAVAILABLE")
        val results = Channel<ScanResult>(64)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { results.trySend(result) }
            override fun onBatchScanResults(batch: MutableList<ScanResult>) { batch.forEach { results.trySend(it) } }
            override fun onScanFailed(errorCode: Int) { results.close(OperationFailure("Bluetooth scan failed; try again", "SCAN_FAILED_" + errorCode)) }
        }
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(TILE_SERVICE)).build(),
            ScanFilter.Builder().setServiceData(ParcelUuid(TILE_SERVICE), byteArrayOf()).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowLatency) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED)
            .setReportDelay(0L).build()
        try {
            scanner.startScan(filters, settings, callback)
            withTimeoutOrNull(timeoutMs) {
                for (result in results) if (accept(result)) break
            }
        } finally {
            runCatching { scanner.stopScan(callback) }
            results.close()
        }
    }

    /** Foreground-only proactive handshake based strictly on a fresh
     * connectable owner-matched advert from the batch scan. No extra scan,
     * automatic connect, heartbeat, sound command or persistent pairing.
     */
    internal suspend fun prepareOwned(
        grant: CollarGrant,
        progress: (ConnectionPhase) -> Unit,
    ): PreparedTrackerLink? {
        val adapter=manager?.adapter ?: return null
        if(!adapter.isEnabled)return null
        val found=recentDevices.get(grant.id,RingAction.CHECK)?:return null
        val foregroundGeneration=readyAuthority.snapshot()?:return null
        val connection=GattSession(context)
        var session:TileSession?=null
        var keep=false
        try {
            withTimeout(12_000L) {
                progress(ConnectionPhase.CONNECTING)
                connection.connect(found.device)
                progress(ConnectionPhase.AUTHENTICATING)
                val opened=TileSession(connection,onReadyControl)
                session=opened
                val key=grant.keyCopy()
                try { opened.open(key) } finally { key.fill(0) }
            }
            val authenticatedAt=SystemClock.elapsedRealtime()
            val opened=requireNotNull(session)
            opened.attachForegroundTkaLease(ForegroundTkaLease(authenticatedAt,SystemClock::elapsedRealtime){
                readyAuthority.permits(foregroundGeneration)
            })
            val prepared=PreparedSongChannel(grant.id,found,connection,opened,
                authenticatedAt, System.currentTimeMillis())
            if(!prepared.usable)throw OperationFailure("Tracker did not remain ready","READY_INVALIDATED")
            keep=true
            return prepared
        } catch(e:TimeoutCancellationException) {
            throw OperationFailure("Tracker warm connection timed out","READY_SETUP_TIMEOUT")
        } finally {
            if(!keep){
                session?.close()
                connection.close()
                recentDevices.invalidate(grant.id)
            }
        }
    }

    /** The only path that writes an authorised PLAY. Both cold and ready
     * links use the same durable pre-write hook, ACK verifier and retained
     * handle semantics. Never retry a possibly transmitted PLAY.
     */
    private suspend fun playAuthenticated(
        ownerId:String,found:Found,connection:GattSession,session:TileSession, ownerObservedAt:Long,
        settings:RingSettings,remaining:()->Long,progress:(ConnectionPhase)->Unit,
        beforePlay:suspend ()->Unit,markPossiblySent:()->Unit,
        readyBeforeWrite:()->Boolean={true},
    ):RetainedRingStart {
        // Reject incompatible selected sound before safety journaling or PLAY.
        RingSoundPolicy.requireCompatible(settings.sound,session.ordinarySongSupported,session.timedSongSupported)
        val hardwareSeconds=settings.durationSeconds.takeIf{session.timedSongSupported&&!settings.sound.builtInBeep}
        if(remaining()<=0L)
            throw OperationFailure("Tracker connection timed out before ringing","TIMEOUT_AUTHENTICATING")
        beforePlay()
        val started=SystemClock.elapsedRealtime()
        if(remaining()<=0L||!readyBeforeWrite()){
            // A durable safety record now exists, but deliberately send no
            // PLAY on an invalidated channel. Recover STOP only; do not
            // silently replay the user's Ring on some later connection.
            return RetainedRingStart(null,false,hardwareSeconds,found.observed(ownerObservedAt),started,
                OperationFailure("Tracker connection changed before ringing","READY_INVALIDATED_BEFORE_SEND"))
        }
        progress(ConnectionPhase.SENDING)
        markPossiblySent()
        val issue:OperationFailure?=try {
            withTimeout(RingSoundPolicy.acknowledgementLimit(settings,remaining())){session.command(RingAction.RING,settings,retain=true)}
            null
        }catch(_:TimeoutCancellationException){
            OperationFailure("Ring command not confirmed","TIMEOUT_SENDING")
        }catch(e:CancellationException){
            recentDevices.invalidate(ownerId);throw e
        }catch(e:OperationFailure){e}
        catch(_:Exception){OperationFailure("Ring command not confirmed","UNCONFIRMED")}
        val acknowledged=issue==null
        val observation = found.observed(if (acknowledged) System.currentTimeMillis() else ownerObservedAt)
        if(acknowledged){
            recentDevices.afterAuthenticatedRing(ownerId,found.device.address,found)
            progress(ConnectionPhase.DEVICE_ACKNOWLEDGED)
        }
        if(!connection.connected){
            recentDevices.invalidate(ownerId)
            return RetainedRingStart(null,acknowledged,hardwareSeconds,observation,started,
                issue?:OperationFailure("Connection lost after Ring","GATT_LOST_DURING_RING"))
        }
        return RetainedRingStart(HeldSongChannel(connection,session){
            recentDevices.invalidate(ownerId)
        },acknowledged,hardwareSeconds,observation,started,issue)
    }

    /** A short-lived ready lease is not yet a ringing session. The idle
     * protocol owner may handle only a verified, negotiated TKA event. An
     * explicit command consumes the handle once, under the same mutex. */
    private inner class PreparedSongChannel(
        private val ownerId:String,private val found:Found,
        private val connection:GattSession,private val session:TileSession,
        private val authenticatedAt:Long,
        private val ownerObservedAt:Long,
    ):PreparedTrackerLink {
        private val protocolMutex=Mutex()
        private var claimed=false
        private var closed=false
        private var transferred=false
        private var protocolInvalidated=false
        private var handoffRequested=false
        override fun requestHandoff(){handoffRequested=true}
        override val observation:AuthenticatedObservation get()=found.observed(ownerObservedAt)
        private fun connectedInLease()=connection.connected && !protocolInvalidated &&
            SystemClock.elapsedRealtime()-authenticatedAt in 0 until ForegroundReadyPool.LEASE_MS &&
            runCatching{manager?.adapter?.isEnabled==true}.getOrDefault(false)
        // The idle monitor must get a chance to inspect a newly queued frame;
        // a command separately refuses any unclassified frame before PLAY.
        private fun stillReady()=connectedInLease() && !connection.hasUnconsumedReply
        override val usable:Boolean get()=!closed&&!claimed&&connectedInLease()
        override val programmableSoundCapability:ProgrammableSoundCapability
            get()=if(usable&&stillReady())session.programmableSoundCapability else ProgrammableSoundCapability.UNKNOWN

        override suspend fun awaitInvalidation():ReadyInvalidation {
            while(usable&&!handoffRequested){
                val event=connection.awaitIdleInvalidation()
                if(event!==ReadyInvalidation.UNSOLICITED_REPLY)return event
                val invalidation=protocolMutex.withLock {
                    if(!usable||handoffRequested)return@withLock ReadyInvalidation.LINK_INVALIDATED
                    try {
                        session.handleIdleControl().also{if(it!=null)protocolInvalidated=true}
                    }catch(e:CancellationException){
                        // If a claim/pause cancelled after receive or possible
                        // write, never transfer a potentially advanced nonce.
                        protocolInvalidated=true
                        close()
                        throw e
                    }catch(_:Exception){
                        protocolInvalidated=true
                        ReadyInvalidation.control(ReadyControl.MALFORMED)
                    }
                }
                if(invalidation!=null)return invalidation
            }
            return ReadyInvalidation.LINK_INVALIDATED
        }

        override suspend fun ring(settings:RingSettings,beforePlay:suspend()->Unit,
                                  progress:(ConnectionPhase)->Unit):RetainedRingStart? = protocolMutex.withLock {
            if(!usable||!stillReady()){close();return@withLock null}
            claimed=true
            val until=SystemClock.elapsedRealtime()+9_000L
            try {
                val result=playAuthenticated(ownerId,found,connection,session,ownerObservedAt,settings,
                    { (until-SystemClock.elapsedRealtime()).coerceAtLeast(0L) },
                    progress,beforePlay,{},::stillReady)
                transferred=result.session!=null
                result
            } finally {close()}
        }

        override suspend fun stop():SessionStopOutcome = protocolMutex.withLock {
            if(!usable||!stillReady()){
                close()
                return@withLock SessionStopOutcome(false,false,OperationFailure("Ready connection lost","STOP_LINK_LOST"))
            }
            claimed=true
            val link=HeldSongChannel(connection,session){recentDevices.invalidate(ownerId)}
            transferred=true
            try {link.stop()}
            finally {link.close();close()}
        }

        override fun close(){
            if(closed)return
            closed=true
            if(!transferred){
                session.close();connection.close();recentDevices.invalidate(ownerId)
            }
        }
    }

    /**
     * Short deliberate ringing session. The authenticated channel survives
     * Ring ACK so Stop can use it immediately. Only a verified owner match can
     * open a connection. After any possibly transmitted Ring, never replay it.
     */
    internal suspend fun retainRing(
        grant: CollarGrant,
        settings: RingSettings,
        progress: (ConnectionPhase) -> Unit,
        retry: (String, Int) -> Unit = { _, _ -> },
        beforePlay: suspend () -> Unit = {},
    ): RetainedRingStart {
        val expires = SystemClock.elapsedRealtime() + 35_000L
        var stage = ConnectionPhase.SCANNING
        fun report(value: ConnectionPhase) { stage = value; progress(value) }
        fun remaining() = (expires - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        var priorFailure: OperationFailure? = null
        for (attempt in 1..2) {
            var gatt: GattSession? = null
            var channel: TileSession? = null
            var keep = false
            var possiblySent = false
            try {
                val found = withTimeout(remaining()) {
                    report(ConnectionPhase.SCANNING)
                    val match = find(grant,RingAction.RING)
                        ?: throw OperationFailure("Tracker not nearby or not advertising","SCAN_NO_OWNER_MATCH")
                    report(ConnectionPhase.CONNECTING)
                    val connection=GattSession(context)
                    gatt=connection
                    connection.connect(match.device)
                    report(ConnectionPhase.AUTHENTICATING)
                    val session=TileSession(connection,onReadyControl)
                    channel=session
                    val key=grant.keyCopy()
                    try { session.open(key) } finally { key.fill(0) }
                    match
                }
                val connection=requireNotNull(gatt)
                val session=requireNotNull(channel)
                val result=playAuthenticated(grant.id,found,connection,session,System.currentTimeMillis(),settings,
                    ::remaining,::report,beforePlay,{possiblySent=true})
                keep=result.session!=null
                return result
            } catch (e: CancellationException) {
                recentDevices.invalidate(grant.id)
                if (e !is TimeoutCancellationException) throw e
                priorFailure=OperationFailure("Tracker setup timed out","TIMEOUT_"+stage.name)
                if (possiblySent || stage!=ConnectionPhase.CONNECTING || attempt==2 || remaining()<=0L)
                    throw requireNotNull(priorFailure)
            } catch (e: OperationFailure) {
                recentDevices.invalidate(grant.id)
                priorFailure=e
                val transient=(e.code=="SCAN_NO_OWNER_MATCH" || e.code.startsWith("GATT_CLOSE_") ||
                    (stage==ConnectionPhase.CONNECTING && e.code.startsWith("GATT_CONNECT")))
                if (possiblySent || !transient || attempt==2 || remaining()<=0L) throw e
            } finally {
                if (!keep) {
                    channel?.close()
                    gatt?.close()
                }
            }
            report(ConnectionPhase.RETRYING)
            retry(priorFailure?.code ?: "PRE_COMMAND_CONNECTION",attempt)
            delay(600L*attempt)
        }
        throw priorFailure ?: OperationFailure("Tracker setup not confirmed","UNCONFIRMED")
    }

    internal suspend fun operate(
        grant: CollarGrant, action: RingAction, progress: (ConnectionPhase) -> Unit,
        retry: (String, Int) -> Unit = { _, _ -> },
        checkCapability: (ProgrammableSoundCapability) -> Unit = {},
    ): AuthenticatedObservation {
        var stage = ConnectionPhase.SCANNING
        fun report(value: ConnectionPhase) { stage = value; progress(value) }
        return try { withTimeout(35_000L) {
            var failure: OperationFailure? = null
            for (attempt in 1..2) {
                var commandStarted = false
                try {
                    report(ConnectionPhase.SCANNING)
                    val found = find(grant, action) ?: throw OperationFailure(
                        "Tracker not nearby or not advertising", "SCAN_NO_OWNER_MATCH")
                    report(ConnectionPhase.CONNECTING)
                    GattSession(context).use { gatt ->
                        gatt.connect(found.device)
                        report(ConnectionPhase.AUTHENTICATING)
                        val key = grant.keyCopy()
                        try {
                            TileSession(gatt,onReadyControl).use { channel ->
                                channel.open(key)
                                if (action != RingAction.CHECK) {
                                    report(ConnectionPhase.SENDING)
                                    commandStarted = true // Never retry a possibly transmitted command.
                                    channel.command(action)
                                } else {
                                    // User-selected owner CHECK only. The ordinary
                                    // handshake already supplied READY; do not request
                                    // a Song Map, sound bytes or send a playback command.
                                    runCatching { onSoundCapability(channel.programmableSoundCapability) }
                                    checkCapability(channel.programmableSoundCapability)
                                }
                                report(ConnectionPhase.DEVICE_ACKNOWLEDGED)
                            }
                        } finally { key.fill(0) }
                    }
                    if (action == RingAction.RING)
                        recentDevices.afterAuthenticatedRing(grant.id, found.device.address, found)
                    else recentDevices.invalidate(grant.id)
                    return@withTimeout found.observed(System.currentTimeMillis())
                } catch (e: TimeoutCancellationException) {
                    recentDevices.invalidate(grant.id)
                    failure = OperationFailure("Tracker command timed out", "TIMEOUT_" + stage.name)
                    if (commandStarted || stage != ConnectionPhase.CONNECTING || attempt == 2) throw failure
                } catch (e: CancellationException) {
                    recentDevices.invalidate(grant.id)
                    throw e
                } catch (e: OperationFailure) {
                    recentDevices.invalidate(grant.id)
                    failure = e
                    val transient = (e.code == "SCAN_NO_OWNER_MATCH" || e.code.startsWith("GATT_CLOSE_") ||
                        (stage == ConnectionPhase.CONNECTING && e.code.startsWith("GATT_CONNECT")))
                    if (commandStarted || !transient || attempt == 2) throw e
                } catch (e: Exception) {
                    recentDevices.invalidate(grant.id)
                    throw e
                }
                // Bounded retry before any song write only. A fresh owner-match is
                // required; no scheduled job may replay this request later.
                report(ConnectionPhase.RETRYING)
                retry(failure?.code ?: "PRE_COMMAND_CONNECTION", attempt)
                delay(600L * attempt)
            }
            throw failure ?: OperationFailure("Tracker command not confirmed", "UNCONFIRMED")
        } } catch (_: TimeoutCancellationException) {
            recentDevices.invalidate(grant.id)
            throw OperationFailure("Tracker command timed out; no automatic retry", "TIMEOUT_" + stage.name)
        }
    }
}

private class GattSession(private val context: Context) : AutoCloseable {
    private enum class Kind { CONNECT, SERVICES, DESCRIPTOR, WRITE }
    private class Event(val kind: Kind, val status: Int)
    private val events = Channel<Event>(32)
    private val notifications = Channel<ByteArray>(32)
    private val replyActivity = Channel<Unit>(Channel.CONFLATED)
    private val repliesReceived = AtomicLong(0)
    private val repliesConsumed = AtomicLong(0)
    val hasUnconsumedReply:Boolean get()=repliesReceived.get()!=repliesConsumed.get()
    private var gatt: BluetoothGatt? = null
    private var command: BluetoothGattCharacteristic? = null
    private var response: BluetoothGattCharacteristic? = null
    @Volatile private var disconnected = false
    @Volatile private var linkUp = false
    val connected: Boolean get() = linkUp && !disconnected
    private val lost = CompletableDeferred<OperationFailure>()
    @Volatile private var lossStatus: Int? = null
    suspend fun awaitUnexpectedLoss(): OperationFailure = lost.await()
    // Signal queued activity without consuming a frame. The sole protocol
    // owner must authenticate/classify it before any further command.
    suspend fun awaitIdleInvalidation(): ReadyInvalidation {
        while(connected&&!hasUnconsumedReply){
            select<Unit>{
                lost.onAwait{}
                replyActivity.onReceiveCatching{}
            }
        }
        // Keep the packet unread. Only distinguish Android's bounded status
        // from the presence of an unconsumed (possibly nonce advancing) reply.
        val status=lossStatus
        return when {
            status!=null -> ReadyInvalidation.gattClosed(status)
            hasUnconsumedReply -> ReadyInvalidation.UNSOLICITED_REPLY
            else -> ReadyInvalidation.LINK_INVALIDATED
        }
    }
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                if (disconnected) return
                linkUp = true
                events.trySend(Event(Kind.CONNECT, status))
            } else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                linkUp = false
                val failure = OperationFailure("Bluetooth connection closed", "GATT_CLOSE_" + status)
                if (!disconnected) {
                    lossStatus=status
                    lost.complete(failure)
                }
                events.close(failure)
                notifications.close(failure)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            events.trySend(Event(Kind.SERVICES, status))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD) events.trySend(Event(Kind.DESCRIPTOR, status))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid == COMMAND_UUID) events.trySend(Event(Kind.WRITE, status))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            if(characteristic.uuid==REPLY_UUID){
                repliesReceived.incrementAndGet()
                if(notifications.trySend(value.copyOf()).isFailure)
                    notifications.close(OperationFailure("Too many tracker responses"))
                replyActivity.trySend(Unit)
            }
        }
    }

    private suspend fun awaitEvent(kind: Kind, timeout: Long) = withTimeout(timeout) {
        val event = events.receive()
        if (event.kind != kind || event.status != BluetoothGatt.GATT_SUCCESS)
            throw OperationFailure("Bluetooth handshake failed", "GATT_" + kind.name + "_" + event.status)
    }

    @Suppress("DEPRECATION")
    suspend fun connect(device: BluetoothDevice) {
        val connected = if (Build.VERSION.SDK_INT >= 37) device.connectGatt(
            BluetoothGattConnectionSettings.Builder()
                .setAutoConnectEnabled(false)
                .setTransport(BluetoothDevice.TRANSPORT_LE)
                .setAutomaticMtuEnabled(false).build(),
            context.mainExecutor, callback
        ) else device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = connected ?: throw OperationFailure("Bluetooth connection not available", "GATT_CONNECT_UNAVAILABLE")
        awaitEvent(Kind.CONNECT, 8_000L)
        if (!connected.discoverServices()) throw OperationFailure("Tracker services unavailable", "GATT_SERVICES")
        awaitEvent(Kind.SERVICES, 5_000L)

        // Characteristics may live under another service UUID; never assume FEED is the GATT parent.
        command = connected.services.asSequence().mapNotNull { it.getCharacteristic(COMMAND_UUID) }.firstOrNull()
            ?: throw OperationFailure("Tracker command service not supported", "GATT_COMMAND_MISSING")
        response = connected.services.asSequence().mapNotNull { it.getCharacteristic(REPLY_UUID) }.firstOrNull()
            ?: throw OperationFailure("Tracker reply service not supported", "GATT_REPLY_MISSING")
        val commandChar = requireNotNull(command)
        if ((commandChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0)
            throw OperationFailure("Tracker command mode unsupported", "GATT_WRITE_MODE")
        val replyChar = requireNotNull(response)
        if ((replyChar.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) == 0)
            throw OperationFailure("Tracker notifications unavailable", "GATT_NOTIFY_MODE")
        val descriptor = replyChar.getDescriptor(CCCD) ?: throw OperationFailure("Tracker notifications unavailable", "GATT_NOTIFY")
        if (!connected.setCharacteristicNotification(replyChar, true)) throw OperationFailure("Tracker notifications unavailable", "GATT_NOTIFY")
        val notifyValue = if ((replyChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        if (connected.writeDescriptor(descriptor, notifyValue) != BluetoothStatusCodes.SUCCESS)
            throw OperationFailure("Tracker subscription failed", "GATT_SUBSCRIBE")
        awaitEvent(Kind.DESCRIPTOR, 3_000L)
    }

    suspend fun write(frame: ByteArray) {
        val connection = gatt ?: throw OperationFailure("Tracker connection unavailable")
        val characteristic = command ?: throw OperationFailure("Tracker command unavailable")
        if (connection.writeCharacteristic(characteristic, frame,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) != BluetoothStatusCodes.SUCCESS)
            throw OperationFailure("Tracker write failed", "GATT_WRITE")
        awaitEvent(Kind.WRITE, 3_000L)
    }

    suspend fun nextResponse(): ByteArray = notifications.receive().also { repliesConsumed.incrementAndGet() }
    fun pollPendingResponse():ByteArray?=notifications.tryReceive().getOrNull()?.also{repliesConsumed.incrementAndGet()}

    override fun close() {
        if (disconnected) return
        disconnected = true
        linkUp = false
        events.close()
        notifications.close()
        replyActivity.close()
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        command = null
        response = null
        gatt = null
    }
}

/**
 * Owner-authenticated experimental Tile client. Deliberately refuses an invalid
 * SRES and authenticates the command response. No retries of a Ring after timeout.
 * Upstream READY is a special control reply and not an operational success.
 */
private class TileSession(private val gatt: GattSession,private val controlDiagnostic:(String)->Unit={}) : AutoCloseable {
    private val token = TileProtocol.token()
    private var cid = 0
    private var sessionKey: ByteArray? = null
    private var sendNonce = 0L
    private var receiveNonce = 0L
    private var ready = false
    private var tkaNegotiated=false
    private var foregroundTkaLease:ForegroundTkaLease?=null
    fun attachForegroundTkaLease(lease:ForegroundTkaLease){foregroundTkaLease=lease}
    var ordinarySongSupported=false
        private set
    var timedSongSupported = false
        private set
    var programmableSoundCapability = ProgrammableSoundCapability.UNKNOWN
        private set

    /** Only an already authenticated, exact CHECK can enter this helper.
     * GATT write success is not a protocol ACK; there is no reply expected. */
    private suspend fun respondTkaIfAllowed():Boolean {
        controlDiagnostic(ReadyControl.TKA_CHECK.diagnosticCode)
        if(foregroundTkaLease?.claim()!=true){
            controlDiagnostic("TKA_RESPONSE_NOT_ALLOWED")
            return false
        }
        sendNonce+=1
        try {
            withTimeout(ForegroundTkaLease.WRITE_LIMIT_MS){
                gatt.write(TileProtocol.channel(cid,requireNotNull(sessionKey),sendNonce,ReadyControlProtocol.responseMessage()))
            }
        }catch(e:TimeoutCancellationException){
            controlDiagnostic("TKA_RESPONSE_FAILED")
            throw OperationFailure("Tracker keepalive write failed","TKA_RESPONSE_FAILED")
        }catch(e:CancellationException){throw e}
        catch(_:Exception){
            controlDiagnostic("TKA_RESPONSE_FAILED")
            throw OperationFailure("Tracker keepalive write failed","TKA_RESPONSE_FAILED")
        }
        controlDiagnostic("TKA_RESPONSE_WRITTEN")
        return true
    }

    /** Single protocol owner; unknown/malformed/close never retain the link.
     * Consume only the pending frame for validation, without logging content. */
    suspend fun handleIdleControl():ReadyInvalidation? {
        val frame=gatt.pollPendingResponse()?:return ReadyInvalidation.control(ReadyControl.MALFORMED)
        val category=try {
            ReadyControlProtocol.inspect(cid,requireNotNull(sessionKey),receiveNonce+1,frame,tkaNegotiated)
        }finally{frame.fill(0)}
        if(category!=ReadyControl.TKA_CHECK)return ReadyInvalidation.control(category)
        receiveNonce+=1 // exact authenticated next frame, advanced once
        return try {
            if(respondTkaIfAllowed())null else ReadyInvalidation.TKA_NOT_ALLOWED
        }catch(e:CancellationException){throw e}
        catch(_:OperationFailure){ReadyInvalidation.TKA_WRITE_FAILED}
    }

    private suspend fun request(frame: ByteArray, expected: Int, readyReply: Boolean = false): TileProtocol.Reply {
        gatt.write(frame)
        return withTimeout(5_000L) {
            var interleavedControls=0
            while (true) {
                val frameReceived = gatt.nextResponse()
                val result = if (cid == 0) TileProtocol.parseConnectionless(token, frameReceived) else {
                    if (frameReceived.isEmpty() || (frameReceived[0].toInt() and 255) != cid) continue
                    receiveNonce += 1
                    if (readyReply && !ready && frameReceived.size in 6..27 && frameReceived[1] == 1.toByte()) {
                        // Upstream READY consumes the first receive nonce with special framing.
                        // Device identity must already have passed the SRES proof. Actual Ring/Stop
                        // responses always require a verified directional MIC.
                        TileProtocol.Reply(1, frameReceived.copyOfRange(2, frameReceived.size - 4))
                    } else TileProtocol.parseChannel(cid, requireNotNull(sessionKey), receiveNonce, frameReceived)
                }
                if (result == null) continue
                if (result.code == expected) return@withTimeout result
                // Never consider a control notification to be a Ring/Stop
                // acknowledgement. Both share the same verified RX nonce.
                val control=if(cid!=0&&ready)ReadyControlProtocol.classify(result,tkaNegotiated) else ReadyControl.UNKNOWN
                if(control==ReadyControl.TKA_CHECK){
                    if(++interleavedControls>ForegroundTkaLease.MAX_RESPONSES)
                        throw OperationFailure("Too many tracker control replies","READY_TKA_LIMIT")
                    // If the original foreground lease is gone, send no new
                    // keepalive. Continue waiting for the already-issued
                    // explicit command's independently authenticated ACK.
                    respondTkaIfAllowed()
                    continue
                }
                throw OperationFailure("Tracker rejected the request",if(control==ReadyControl.UNKNOWN)"REPLY_UNEXPECTED"else control.diagnosticCode)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    suspend fun open(key: ByteArray) {
        val challenge = TileProtocol.challenge()
        val peer = request(TileProtocol.connectionless(token, 0x14, challenge), 0x15)
        if (!TileProtocol.checkChallenge(key, challenge, peer.payload))
            throw OperationFailure("Tracker ownership could not be verified", "AUTH_SRES")
        val opened = request(TileProtocol.connectionless(token, 0x10, challenge), 0x12)
        if (opened.payload.size < 14) throw OperationFailure("Tracker channel unavailable", "AUTH_CHANNEL")
        cid = opened.payload[0].toInt() and 255
        sessionKey = TileProtocol.session(key, challenge, opened.payload.copyOfRange(1, 14), cid, token)
        sendNonce += 1
        val readyMessage = request(TileProtocol.channel(cid, requireNotNull(sessionKey), sendNonce, byteArrayOf(0x12, 0x13)),
            1, readyReply = true)
        ordinarySongSupported=RingSoundPolicy.ordinarySongSupported(readyMessage.payload)
        timedSongSupported = TileProtocol.supportsTimedSong(readyMessage.payload)
        tkaNegotiated=ReadyControlProtocol.tkaAdvertised(readyMessage.payload)
        programmableSoundCapability = TileProtocol.programmableSoundCapability(readyMessage.payload)
        ready = true
    }

    suspend fun command(action: RingAction, settings: RingSettings? = null, retain: Boolean = false) {
        check(ready)
        val payload = when (action) {
            RingAction.RING -> if (settings == null) byteArrayOf(0x05, 0x02, 0x01, 0x03)
                else TileProtocol.ringCommand(settings,timedSongSupported)
            RingAction.STOP -> byteArrayOf(0x05, 0x03)
            RingAction.CHECK -> error("Check does not send a song")
        }
        sendNonce += 1
        val response = request(TileProtocol.channel(cid, requireNotNull(sessionKey), sendNonce, payload), 0x07)
        if (response.payload.firstOrNull() != payload[1]) throw OperationFailure("Tracker did not acknowledge the command", "COMMAND_ACK")
        if (!retain) finish()
    }

    suspend fun finish() {
        if (!ready) return
        ready=false
        // Intentional channel close. Cleanup cannot undo an authenticated ACK.
        sendNonce += 1
        runCatching {
            gatt.write(TileProtocol.channel(cid, requireNotNull(sessionKey), sendNonce, byteArrayOf(0x11, 0x00)))
        }
    }

    override fun close() { foregroundTkaLease=null; sessionKey?.fill(0); sessionKey = null; token.fill(0) }
}


/** The GATT channel is kept only for one active short find song. The controller
 * owns a bounded timer/loss monitor, and always closes this handle on exit. */
private class HeldSongChannel(
    private val gatt: GattSession,
    private val channel: TileSession,
    private val invalidate: () -> Unit,
) : ActiveRingSession {
    private val mutex = Mutex()
    @Volatile private var closed = false
    override val connected: Boolean get() = !closed && gatt.connected
    override suspend fun awaitUnexpectedLoss(): OperationFailure = gatt.awaitUnexpectedLoss()

    override suspend fun stop(): SessionStopOutcome = mutex.withLock {
        // Lost before Stop started: safe for controller to make one fresh
        // owner-matched STOP-only attempt. No Ring may ever be sent here.
        if (!connected) {
            close()
            return@withLock SessionStopOutcome(false,false,
                OperationFailure("Ring connection already lost","STOP_LINK_LOST"))
        }
        try {
            channel.command(RingAction.STOP,retain=true)
            channel.finish()
            SessionStopOutcome(true,true)
        } catch (_: TimeoutCancellationException) {
            SessionStopOutcome(false,true,OperationFailure("Stop not confirmed","TIMEOUT_STOP"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationFailure) {
            SessionStopOutcome(false,true,e)
        } catch (_: Exception) {
            SessionStopOutcome(false,true,OperationFailure("Stop not confirmed","STOP_UNCONFIRMED"))
        } finally { close() }
    }

    override fun close() {
        if (closed) return
        closed=true
        invalidate()
        channel.close()
        gatt.close()
    }
}
