package com.backrecorderapp.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen

private const val BURST_RETRIES = 3L
private const val INITIAL_RETRY_DELAY_MS = 1_000L
private const val MAX_RETRY_DELAY_MS = 60_000L
private const val MAX_BACKOFF_SHIFT = 6

/**
 * Re-subscribes to this flow after a failure, for as long as the collector lives, with a capped
 * exponential backoff. [onPersistentFailure] runs once per failure streak, when the streak
 * outlasts the first [BURST_RETRIES] quick attempts, and may emit a fallback value.
 *
 * A plain `catch` is **terminal**, and that is the defect this replaces (#156). These flows are
 * collected exactly once, on the never-cancelled application scope, so a completed collection
 * means the consent gate, user property or crash key never sees another value for the life of the
 * process - a choice the user then makes in Settings silently stops taking effect, with no way
 * back short of a restart. Emitting the fallback from `retryWhen`'s own collector is what lets the
 * degraded value and the continued retrying be one operator instead of a `catch` that ends it.
 *
 * The streak counter is per collection rather than `retryWhen`'s own `attempt`, which never resets:
 * without that, a flow that recovered and later failed again would skip the fallback emission and
 * go straight to the longest backoff.
 */
fun <T> Flow<T>.retryIndefinitely(
    retryable: (Throwable) -> Boolean = { true },
    onPersistentFailure: suspend FlowCollector<T>.(Throwable) -> Unit = {}
): Flow<T> = flow {
    var consecutiveFailures = 0L
    emitAll(
        this@retryIndefinitely
            .onEach { consecutiveFailures = 0L }
            .retryWhen { cause, _ ->
                // Cancellation reaches the predicate like any other throwable; retrying it would
                // fight the scope that is shutting this collection down.
                if (cause is CancellationException || !retryable(cause)) {
                    return@retryWhen false
                }
                if (consecutiveFailures == BURST_RETRIES) onPersistentFailure(cause)
                delay(retryDelayMs(consecutiveFailures))
                consecutiveFailures++
                true
            }
    )
}

internal fun retryDelayMs(consecutiveFailures: Long): Long =
    (INITIAL_RETRY_DELAY_MS shl consecutiveFailures.coerceAtMost(MAX_BACKOFF_SHIFT.toLong()).toInt())
        .coerceAtMost(MAX_RETRY_DELAY_MS)
