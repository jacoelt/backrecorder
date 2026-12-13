package com.backrecorderapp.util

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Runs [block] to completion exactly once, and only while this lifecycle is at least STARTED.
 *
 * A stop cancels a run in progress and the next start runs it again from the top, so a snackbar
 * shown here is never timed out behind Home or another destination and then counted as seen
 * (#193). Returns without running [block] if the lifecycle is destroyed first.
 */
suspend fun Lifecycle.runOnceWhileStarted(block: suspend () -> Unit) = coroutineScope {
    val finished = CompletableDeferred<Unit>()
    val runner = launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            // repeatOnLifecycle reruns this on every start until runner.cancel() lands; a restart in
            // that gap must not show it twice.
            if (finished.isCompleted) return@repeatOnLifecycle
            block()
            finished.complete(Unit)
        }
        finished.complete(Unit)
    }
    finished.await()
    runner.cancel()
}
