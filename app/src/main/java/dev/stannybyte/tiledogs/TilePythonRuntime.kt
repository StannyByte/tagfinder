package dev.stannybyte.tiledogs

import kotlinx.coroutines.sync.Mutex

/** Serialises Python startup and normal owner-account, network, sharing, ringtone
 * catalogue and ringtone asset download flows. */
internal object TilePythonRuntime {
    val monitor = Mutex()
}
