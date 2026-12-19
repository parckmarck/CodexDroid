package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * No second collector or dispatcher: read the authoritative snapshot synchronously, but
 * let the source decide when to publish (immediate turn changes, throttled text deltas).
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
class MappedStateFlow<S : Any, T : Any>(
    private val source: StateFlow<S>,
    private val snapshot: () -> S = { source.value },
    private val transform: (S) -> T,
) : StateFlow<T> {
    @Volatile private var cache: Pair<S, T>? = null

    private fun project(input: S): T {
        cache?.let { if (it.first === input) return it.second }
        return transform(input).also { cache = input to it }
    }

    override val value: T get() = project(snapshot())
    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        var previous: T? = null
        source.collect { published ->
            // A new subscriber can arrive part-way through the current throttle interval.
            val next = if (previous == null) value else project(published)
            if (previous != next) {
                previous = next
                collector.emit(next)
            }
        }
    }
}
