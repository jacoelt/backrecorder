package com.backrecorderapp.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.retryWhen

// Three quick attempts - at 1s, 2s and 4s - cover a read that loses a race with a write. Past
// those the store is genuinely unwell, so the caller is told on the fourth failure, about 7s in.
private const val BURST_RETRIES = 3L
private const val INITIAL_RETRY_DELAY_MS = 1_000L
private const val MAX_RETRY_DELAY_MS = 60_000L

// Clamps the shift itself, not just the result: `1_000L shl 64` wraps to a negative value, which
// `coerceAtMost` would hand back as the delay.
private const val MAX_BACKOFF_SHIFT = 6L

/**
 * Re-subscribes to this flow after a failure, for as long as the collector lives, with an
 * exponential backoff capped at [MAX_RETRY_DELAY_MS]. [onPersistentFailure] runs once, when the
 * failures outlast the first [BURST_RETRIES] quick attempts, and may emit a fallback value.
 *
 * A plain `catch` is **terminal**, and that is what this replaces (#156): a collector that is
 * never cancelled — anything collecting for the life of the process — stops seeing values
 * entirely once its flow completes, so a choice the user makes afterwards silently has no effect
 * until the app is restarted.
 *
 * The count comes from `retryWhen`'s own `attempt`, which upstream emissions never reset. That is
 * deliberate: an upstream that emits a cached value and *then* fails on every subscription would
 * otherwise sit at the backoff floor forever, re-subscribing once a second and never reaching
 * [onPersistentFailure] — so the fallback would never be emitted and nothing would be logged.
 */
fun <T> Flow<T>.retryIndefinitely(
    retryable: (Throwable) -> Boolean = { true },
    onPersistentFailure: suspend FlowCollector<T>.(Throwable) -> Unit = {}
): Flow<T> = retryWhen { cause, attempt ->
    // Cancellation reaches the predicate like any other throwable; retrying it would fight the
    // scope that is shutting this collection down.
    if (cause is CancellationException || !retryable(cause)) {
        return@retryWhen false
    }
    if (attempt == BURST_RETRIES) onPersistentFailure(cause)
    delay(retryDelayMs(attempt))
    true
}

internal fun retryDelayMs(attempt: Long): Long =
    (INITIAL_RETRY_DELAY_MS shl attempt.coerceAtMost(MAX_BACKOFF_SHIFT).toInt())
        .coerceAtMost(MAX_RETRY_DELAY_MS)
