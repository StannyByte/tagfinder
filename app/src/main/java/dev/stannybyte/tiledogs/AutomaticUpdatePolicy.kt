package dev.stannybyte.tiledogs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** One quiet, rate-limited metadata check on public app launch. No download,
 * install, worker, recurring timer or permission request can originate here. */
internal object AutomaticUpdatePolicy {
    private const val COOLDOWN=15L*60L*1000L
    private const val DEADLINE=10_000L

    fun due(configured:Boolean,now:Long,lastAttempt:Long):Boolean=
        configured&&now>0&&(lastAttempt<=0||lastAttempt>now||now-lastAttempt>=COOLDOWN)

    suspend fun check(
        configured:Boolean,now:Long,lastAttempt:Long,
        rememberAttempt:(Long)->Unit,stableMetadata:suspend()->UpdateCheck,
    ):UpdateOffer? {
        if(!due(configured,now,lastAttempt))return null
        return try{
            rememberAttempt(now)
            val result=withTimeoutOrNull(DEADLINE){stableMetadata()}
            (result as? UpdateCheck.Available)?.offer?.takeUnless{it.preview}
        }catch(e:CancellationException){throw e}
        catch(_:Exception){null}
    }

    fun banner(offer:UpdateOffer?,installed:Long,dismissed:Long):UpdateOffer?=
        offer?.takeIf{!it.preview&&it.versionCode>installed&&it.versionCode>dismissed}
}
