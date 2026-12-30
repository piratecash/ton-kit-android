package io.horizontalsystems.tonkit.api

import okhttp3.Interceptor
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Counts the POSTs of one signed message after which the network may hold it. */
@OptIn(ExperimentalAtomicApi::class)
class BroadcastAttempts internal constructor() {
    private val unresolved = AtomicInt(0)

    internal val count: Int
        get() = unresolved.load()

    /** Install as a network interceptor: it then sees OkHttp's own resends and only established connections. */
    internal val counter = Interceptor { chain ->
        unresolved.incrementAndFetch()
        val response = chain.proceed(chain.request())
        if (response.code == RetryAfterParser.HTTP_TOO_MANY_REQUESTS) unresolved.decrementAndFetch()
        response
    }
}
