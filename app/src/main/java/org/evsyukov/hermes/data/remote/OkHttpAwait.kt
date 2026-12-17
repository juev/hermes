package org.evsyukov.hermes.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Runs the call on OkHttp's dispatcher and cancels it with the coroutine. */
internal suspend fun Call.await(bufferBody: Boolean = false, admit: ((() -> Unit) -> Boolean)? = null): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    if (!cont.isActive) return@suspendCancellableCoroutine
    val callback = object : Callback {
            override fun onResponse(call: Call, response: Response) {
                // Keep cancellation wired to Call.cancel() until a small setup response is complete.
                if (bufferBody) try {
                    if (response.body.source().request(1_048_577L)) throw IOException("Setup response exceeds 1 MiB")
                } catch (e: IOException) {
                    response.close()
                    cont.resumeWithException(e)
                    return
                }
                cont.resume(response) { _, _, _ -> response.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }
        }
    val enqueueIfActive = { if (cont.isActive) enqueue(callback) }
    val accepted = admit?.invoke(enqueueIfActive) ?: run { enqueueIfActive(); true }
    if (!accepted) cont.resumeWithException(SignInRequiredException("Retired request origin"))
}

/**
 * Hands the response to [block] off the main thread and closes it. The body may still be on its way
 * when the headers are in, and reading it on the main thread fails with NetworkOnMainThreadException.
 */
internal suspend fun <T> Response.consume(block: suspend (Response) -> T): T = withContext(Dispatchers.IO) { use { block(it) } }
