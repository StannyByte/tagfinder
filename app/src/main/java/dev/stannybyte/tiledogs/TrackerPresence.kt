package dev.stannybyte.tiledogs

/** One actual advertisement RSSI sample, with its own timestamp. An owner
 * handshake or command acknowledgement is a separate observation, never a
 * new RSSI measurement. No estimated distance from signal strength. */
internal data class SignalSample(val rssi: Int, val observedAt: Long) {
    init { require(rssi in -127..-1 && observedAt > 0) }
    override fun toString() = "SignalSample(redacted)"
}
internal data class AuthenticatedObservation(val seenAt: Long, val signal: SignalSample?) {
    init { require(seenAt > 0 && (signal == null || signal.observedAt <= seenAt)) }
    override fun toString() = "AuthenticatedObservation(redacted)"
}

/** Actual last observation and actual last signal remain independently aged.
 * A scan gap or a missed batch cannot make either observation cease to exist. */
internal object PresenceFreshness {
    const val SIGNAL_FRESH_MS = 45_000L
    const val SEEN_NEARBY_MS = 12_000L
    const val RECENT_OBSERVATION_MS = 60_000L
    fun age(at: Long?, now: Long): Long? = at?.takeIf { it > 0 && now >= it }?.let { now - it }
    fun signalFresh(signalAt: Long?, now: Long) = age(signalAt, now)?.let { it <= SIGNAL_FRESH_MS } == true
    fun recentlySeen(seenAt: Long?, now: Long) = age(seenAt, now)?.let { it <= RECENT_OBSERVATION_MS } == true
    fun signalLevel(rssi: Int?, signalAt: Long?, now: Long): Int =
        if (rssi == null || rssi !in -127..-1 || !signalFresh(signalAt, now)) 0
        else if (rssi > -60) 4 else if (rssi > -75) 3 else if (rssi > -90) 2 else 1

    fun ageLabel(ageMs: Long): String = when {
        ageMs < 1_000L -> "now"
        ageMs < 60_000L -> "${ageMs / 1_000L}s ago"
        ageMs < 60 * 60_000L -> "${ageMs / 60_000L}m ago"
        ageMs < 24 * 60 * 60_000L -> "${ageMs / (60 * 60_000L)}h ago"
        else -> "${ageMs / (24 * 60 * 60_000L)}d ago"
    }
    fun observationLabel(seenAt: Long?, now: Long): String {
        val age = age(seenAt, now) ?: return "Not seen yet"
        return when {
            age <= SEEN_NEARBY_MS -> "Seen nearby"
            age <= RECENT_OBSERVATION_MS -> "Seen ${ageLabel(age)}"
            else -> "Last seen ${ageLabel(age)}"
        }
    }
}

/** Bounded foreground scanning policy. No background scan, no automatic
 * command. A lightweight scheduler may ask often, but actual starts are
 * rate-limited and low-latency boosts are sparse. */
internal class ForegroundPresencePolicy(private val now: () -> Long) {
    enum class Plan(val timeoutMs: Long, val lowLatency: Boolean, val diagnosticCode: String) {
        BOOST(6_000L, true, "STARTED_BOOST"),
        PULSE(4_000L, true, "STARTED_PULSE"),
        BALANCED(8_000L, false, "STARTED_BALANCED"),
    }
    private val starts = ArrayDeque<Long>()
    private var lastBoost: Long? = null
    private var consecutiveEmpty = 0

    fun eligible(firstForeground: Boolean): Boolean {
        val at = now()
        while (starts.isNotEmpty() && at - starts.first() >= WINDOW_MS) starts.removeFirst()
        if (starts.size >= MAX_STARTS_PER_WINDOW) return false
        val last = starts.lastOrNull() ?: return true
        return at - last >= if (firstForeground) RESUME_SPACING_MS else PERIODIC_SPACING_MS
    }
    /** Only call after real eligible owner scan rows are available. */
    fun begin(firstForeground: Boolean, staleCandidate: Boolean): Plan? {
        if (!eligible(firstForeground)) return null
        val at = now()
        val boost = firstForeground || (staleCandidate && (lastBoost == null || at - requireNotNull(lastBoost) >= BOOST_SPACING_MS))
        starts.addLast(at)
        if (boost) {
            lastBoost = at
            return Plan.BOOST
        }
        // A short, foreground-only high-duty pulse avoids letting an early
        // owner advert expire at the end of a long balanced scan. Taper after
        // repeated empty completed scans, without treating a miss as absence.
        return if (consecutiveEmpty < EMPTY_BEFORE_TAPER) Plan.PULSE else Plan.BALANCED
    }
    /** Count only genuine completed owner scans, not cancellation, denial,
     * no eligible rows, or whether a local sighting write succeeded. */
    fun completed(targetCount: Int, matchedCount: Int) {
        require(targetCount > 0 && matchedCount in 0..targetCount)
        consecutiveEmpty = if (matchedCount > 0) 0 else (consecutiveEmpty + 1).coerceAtMost(EMPTY_BEFORE_TAPER)
    }
    companion object {
        const val TICK_MS = 5_000L
        const val PERIODIC_SPACING_MS = 18_000L
        const val RESUME_SPACING_MS = 8_000L
        const val WINDOW_MS = 30_000L
        const val MAX_STARTS_PER_WINDOW = 3
        const val BOOST_SPACING_MS = 60_000L
        const val EMPTY_BEFORE_TAPER = 2
        const val STALE_CANDIDATE_MS = 45_000L
    }
}

/** One coalesced, foreground refresh intent. Repeated requests cannot extend
 * the wait indefinitely; a scan already in progress fulfils the same intent.
 * The foreground scan policy still controls every actual radio start. */
internal class ForegroundRefreshRequest(private val now: () -> Long) {
    private var requestedAt: Long? = null
    fun request() {
        if (!pending()) requestedAt = now()
    }
    fun pending(): Boolean {
        val at = requestedAt ?: return false
        if (now() - at !in 0L until MAX_WAIT_MS) { clear(); return false }
        return true
    }
    fun clear() { requestedAt = null }
    companion object { const val MAX_WAIT_MS = 35_000L }
}

/** Lightweight within-scan smoothing. Median of at most three actual samples;
 * the latest real sample timestamp ages independently. No extra scan dwell. */
internal class RecentSignalSamples {
    private val samples = ArrayDeque<SignalSample>()
    fun add(sample: SignalSample) {
        if (samples.lastOrNull()?.observedAt?.let { sample.observedAt < it } == true) return
        samples.addLast(sample)
        while (samples.size > 3) samples.removeFirst()
    }
    fun latest(): SignalSample? {
        if (samples.isEmpty()) return null
        val sorted = samples.map { it.rssi }.sorted()
        val median = if (sorted.size == 2) (sorted[0] + sorted[1]) / 2 else sorted[sorted.size / 2]
        return SignalSample(median, samples.last().observedAt)
    }
}
