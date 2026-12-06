package io.happyclaw.kit

import java.io.IOException
import java.util.concurrent.CancellationException

/** Some HTTP adapters wrap cancellation, or deliver OkHttp's IOException("Canceled"). */
fun Throwable.rethrowIfCancellation() {
    val seen = mutableSetOf<Throwable>()
    var error: Throwable? = this
    while (error != null && seen.add(error)) {
        if (error is CancellationException) throw error
        if (error is IOException && error.message?.lowercase() in setOf("canceled", "cancelled")) {
            throw CancellationException("Request cancelled").apply { initCause(this@rethrowIfCancellation) }
        }
        error = error.cause
    }
}
