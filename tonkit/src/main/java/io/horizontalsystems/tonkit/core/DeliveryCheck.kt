package io.horizontalsystems.tonkit.core

import io.horizontalsystems.tonkit.api.IApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** A failed broadcast may still have delivered the message. Reporting that as a failure invites a second send. */
internal class DeliveryCheck(private val api: IApi) {

    /** A message is found only once it is in a block, so one look right after a failure misses it. */
    suspend fun awaitOnChain(messageHash: String): Boolean =
        withTimeoutOrNull(15.seconds) {
            while (!isOnChain(messageHash)) delay(1.seconds)
            true
        } == true

    suspend fun isOnChain(messageHash: String): Boolean {
        // Not a child of the caller: a blocking request ignores cancellation, so a late one is abandoned, not awaited.
        val lookup = CoroutineScope(currentCoroutineContext().minusKey(Job)).async {
            api.transactionExistsByMessageHash(messageHash)
        }
        return try {
            withTimeoutOrNull(5.seconds) { lookup.await() } == true
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            false
        } finally {
            lookup.cancel()
        }
    }
}
