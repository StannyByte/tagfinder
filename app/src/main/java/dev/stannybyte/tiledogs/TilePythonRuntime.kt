package dev.stannybyte.tiledogs

import kotlinx.coroutines.sync.Mutex

/** Serialises Python startup and both normal owner-account read flows. */
internal object TilePythonRuntime {
    val monitor = Mutex()
}
