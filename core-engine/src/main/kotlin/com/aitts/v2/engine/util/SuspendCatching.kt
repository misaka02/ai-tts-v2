package com.aitts.v2.engine.util

import kotlinx.coroutines.CancellationException

/**
 * Like [runCatching], but always rethrows [CancellationException] so structured
 * concurrency cancellation and session aborts are never swallowed.
 */
inline fun <T> suspendRunCatching(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}
