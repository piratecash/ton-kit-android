package io.horizontalsystems.tonkit

import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.models.Account
import io.horizontalsystems.tonkit.models.AccountStatus
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.content
import io.horizontalsystems.tonkit.models.event
import io.horizontalsystems.tonkit.models.ownerAccount
import io.horizontalsystems.tonkit.models.tonTransfer
import io.horizontalsystems.tonkit.storage.EventDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import java.io.IOException

/** Pages like tonapi: before_lt and start_date are both exclusive, mempool rows come only without them. */
internal class HistoryApi : IApi by FixtureApi(emptyList()) {
    val failure = IOException("no answer")
    var events = emptyList<Event>()
    var mempool = emptyList<Event>()
    var pageSize = Int.MAX_VALUE
    var balance = 0L
    var answerWithAnyId = false
    var eventAnswers = emptyMap<String, Result<Event>>()
    var duringEventRequest: suspend () -> Unit = {}
    var beforeAccountAnswer: suspend () -> Unit = {}
    var eventsRequests = 0
    var eventRequests = 0
    var accountRequests = 0
    private var requestsToFailure = 0
    private var requestsToHang = 0
    private val hanging = CompletableDeferred<Unit>()

    fun failOnEventsRequest(number: Int) {
        requestsToFailure = number
    }

    fun hangOnEventsRequest(number: Int): CompletableDeferred<Unit> {
        requestsToHang = number
        return hanging
    }

    override suspend fun getAccount(address: Address): Account {
        accountRequests++
        val account = Account(address, balance, AccountStatus.ACTIVE)
        beforeAccountAnswer()
        return account
    }

    override suspend fun getEvents(
        address: Address,
        beforeLt: Long?,
        startTimestamp: Long?,
        limit: Int,
    ): List<Event> {
        eventsRequests++
        if (--requestsToFailure == 0) throw failure
        if (--requestsToHang == 0) {
            hanging.complete(Unit)
            awaitCancellation()
        }
        val pending = if (beforeLt == null && startTimestamp == null) mempool else emptyList()
        val page = events
            .filter { beforeLt == null || it.lt < beforeLt }
            .filter { startTimestamp == null || it.timestamp > startTimestamp }
            .sortedByDescending { it.lt }
        return (pending + page).take(minOf(limit, pageSize))
    }

    override suspend fun getEvent(address: Address, eventId: String): Event {
        eventRequests++
        duringEventRequest()
        return eventAnswers[eventId]?.getOrThrow()
            ?: events.find { answerWithAnyId || it.id == eventId }
            ?: throw failure
    }
}

internal fun numbered(number: Int) = numbered(number, amount = 1)

internal fun numbered(
    number: Int,
    amount: Long = 1,
    timestamp: Long = number.toLong(),
    inProgress: Boolean = false,
) = event(
    tonTransfer(amount = amount),
    id = number.toString(),
    lt = number.toLong(),
    timestamp = timestamp,
    inProgress = inProgress,
)

internal suspend fun EventDao.store(vararg events: Event) =
    saveWithTags(events.toList(), events.flatMap { it.tags(ownerAccount.address) })

internal suspend fun EventDao.storedEvents() = events(TagQuery(null, null, null, null), null, Int.MAX_VALUE)

internal suspend fun EventDao.assertStored(vararg expected: Event) {
    assertEquals(expected.sortedByDescending { it.lt }, storedEvents())
    expected.forEach { event ->
        assertEquals(event.tags(ownerAccount.address).map { it.content() }, tagContents(event.id))
    }
}
