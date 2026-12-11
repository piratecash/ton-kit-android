package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FixtureApi
import io.horizontalsystems.tonkit.PlatformContext
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.api.IApiListener
import io.horizontalsystems.tonkit.models.Account
import io.horizontalsystems.tonkit.models.AccountStatus
import io.horizontalsystems.tonkit.models.Action
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventSyncState
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.models.SyncState
import io.horizontalsystems.tonkit.models.Tag
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.action
import io.horizontalsystems.tonkit.models.content
import io.horizontalsystems.tonkit.models.contractCall
import io.horizontalsystems.tonkit.models.event
import io.horizontalsystems.tonkit.models.jettonA
import io.horizontalsystems.tonkit.models.jettonSwap
import io.horizontalsystems.tonkit.models.jettonTransfer
import io.horizontalsystems.tonkit.models.liquidityDeposit
import io.horizontalsystems.tonkit.models.ownerAccount
import io.horizontalsystems.tonkit.models.tonTransfer
import io.horizontalsystems.tonkit.storage.KitDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class RescanDesktopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val database by lazy {
        KitDatabase.getInstance(PlatformContext(tmp.root), "rescan-MainNet", ByteArray(32))
    }
    private val dao by lazy { database.eventDao() }
    private val address = ownerAccount.address
    private val api = HistoryApi()
    private val logger = Logger.withTag("RescanDesktopTest")
    private val eventManager by lazy { EventManager(address, api, dao, logger) }
    private val kit by lazy {
        TonKit(
            address = address,
            apiListener = SilentListener,
            accountManager = AccountManager(address, api, database.accountDao(), null, logger),
            jettonManager = JettonManager(address, api, database.jettonDao(), emptyList(), logger),
            eventManager = eventManager,
            transactionSender = null,
            rawMessageBroadcaster = RawMessageBroadcaster(api, database.rawMessageBroadcastDao()),
            network = Network.MainNet,
            transactionSigner = TransactionSigner(TonKit.getTonApi(Network.MainNet)),
            api = api,
        )
    }

    private val collectors = CoroutineScope(Dispatchers.Unconfined)
    private val rescans by lazy { collected(kit.rescannedFlow) }
    private val ordinaryUpdates by lazy { collected(kit.eventFlow(TagQuery(null, null, null, null))) }

    @After
    fun tearDown() {
        collectors.cancel()
        database.close()
    }

    // History

    @Test
    fun rescanHistory_storedEventWithoutDetails_replacesItWithItsTags() = runBlocking {
        val deposit = event(liquidityDeposit(null, jettonA))
        store(event(action(Action.Type.LiquidityDeposit)))
        api.events = listOf(deposit)

        kit.rescanHistory()

        assertStored(deposit)
        assertEquals(2, dao.tagContents(deposit.id).size)
    }

    @Test
    fun rescanHistory_wrongTagsOfCorrectEvent_replacesTags() = runBlocking {
        val swap = event(jettonSwap())
        dao.saveWithTags(listOf(swap), listOf(Tag(swap.id, Tag.Type.Outgoing, Tag.Platform.Native)))
        api.events = listOf(swap)

        kit.rescanHistory()

        assertStored(swap)
        assertEquals(emptyList<Event>(), kit.events(TagQuery(Tag.Type.Outgoing, null, null, null)))
    }

    @Test
    fun rescanHistory_gapLeftByFailedSync_fillsIt() = runBlocking {
        api.events = listOf(numbered(1))
        kit.sync()
        api.events = (1..250).map(::numbered)
        api.failOnEventsRequest(2)
        kit.sync()
        kit.sync()
        assertEquals("the ordinary sync does not return to the gap", 101, storedIds().size)

        kit.rescanHistory()

        assertEquals(api.events.map { it.id }.toSet(), storedIds())
    }

    @Test
    fun rescanHistory_eventsOutsideStoredRange_areLeftToOrdinarySync() = runBlocking {
        store(numbered(10), numbered(20))
        api.events = listOf(5, 9, 10, 15, 20, 21, 30).map { numbered(it, amount = 2) }

        kit.rescanHistory()

        assertStored(numbered(10, amount = 2), numbered(15, amount = 2), numbered(20, amount = 2))

        ordinaryUpdates
        kit.sync()
        assertEquals(api.events.map { it.id }.toSet(), storedIds())
        assertEquals(listOf("30", "21", "9", "5"), ordinaryUpdates.flatMap { it.events }.map { it.id })
    }

    @Test
    fun rescanHistory_newerEventInTheSameSecond_isNotWritten() = runBlocking {
        store(numbered(10), numbered(20))
        api.events = listOf(numbered(10), numbered(20), numbered(21, timestamp = 20))

        kit.rescanHistory()

        assertStored(numbered(10), numbered(20))
    }

    @Test
    fun rescanHistory_emptyStorage_succeedsWithoutRequests() = runBlocking {
        rescans
        api.events = listOf(numbered(1))

        kit.rescanHistory()

        assertEquals(0, api.eventsRequests)
        assertEquals(emptySet<String>(), storedIds())
        assertEquals(0, rescans.size)
    }

    @Test
    fun rescanHistory_shortPageBeforeOldestEvent_continues() = runBlocking {
        store(numbered(1), numbered(2), numbered(3))
        api.events = (1..3).map { numbered(it, amount = 2) }
        api.pageSize = 1

        kit.rescanHistory()

        assertStored(numbered(1, amount = 2), numbered(2, amount = 2), numbered(3, amount = 2))
        assertEquals("nothing is requested below the oldest event", 3, api.eventsRequests)
    }

    @Test
    fun rescanHistory_eventInProgressInAnswer_isNotWritten() = runBlocking {
        val stored = listOf(numbered(1), numbered(2), numbered(5))
        store(*stored.toTypedArray())
        api.events = (1..5).map { numbered(it, amount = 2, inProgress = true) }

        kit.rescanHistory()

        assertStored(*stored.toTypedArray())
        assertEquals(0, api.accountRequests)
    }

    @Test
    fun rescanHistory_undeliveredEventAfterLatestTimestamp_isLeftToOrdinarySync() = runBlocking {
        val pending = numbered(5, timestamp = 41, inProgress = true)
        val missing = numbered(6, timestamp = 42)
        store(numbered(1), pending, numbered(10, timestamp = 40))
        api.events = listOf(numbered(1), pending.copy(inProgress = false), missing, numbered(10, timestamp = 40))

        kit.rescanHistory()

        assertStored(numbered(1), pending, numbered(10, timestamp = 40))
        assertEquals(0, api.accountRequests)

        ordinaryUpdates
        kit.sync()
        assertEquals(listOf("6", "5"), ordinaryUpdates.flatMap { it.events }.map { it.id })
    }

    @Test
    fun rescanHistory_pendingEventOrdinarySyncHasPassed_isCompletedAndBalancesRefreshOnce() = runBlocking {
        store(numbered(1, inProgress = true), numbered(2), numbered(3, inProgress = true))
        dao.save(EventSyncState(allSynced = true))
        api.events = (1..3).map(::numbered)
        kit.sync()
        assertFalse("the ordinary sync does not complete them", dao.isEventCompleted("1") || dao.isEventCompleted("3"))
        api.accountRequests = 0
        api.balance = 77

        kit.rescanHistory()

        assertStored(numbered(1), numbered(2), numbered(3))
        assertEquals(1, api.accountRequests)
        assertEquals(77L, kit.account?.balance)
    }

    @Test
    fun rescanHistory_failsAfterCompletingPendingEvent_stillRefreshesBalances() = runBlocking {
        store(numbered(1), numbered(2, inProgress = true))
        api.events = (1..2).map(::numbered)
        api.pageSize = 1
        api.failOnEventsRequest(2)

        assertThrows(IOException::class.java) { runBlocking { kit.rescanHistory() } }

        assertStored(numbered(1), numbered(2))
        assertEquals(1, api.accountRequests)
    }

    @Test
    fun rescanHistory_poorerAnswer_keepsStoredEventAndReplacesOthers() = runBlocking {
        store(numbered(1), event(liquidityDeposit(null, jettonA), id = "2", lt = 2), numbered(3))
        api.events = listOf(
            numbered(1, amount = 2),
            event(liquidityDeposit(null), id = "2", lt = 2),
            numbered(3, amount = 2),
        )

        kit.rescanHistory()

        assertStored(
            numbered(1, amount = 2),
            event(liquidityDeposit(null, jettonA), id = "2", lt = 2),
            numbered(3, amount = 2),
        )
    }

    @Test
    fun rescanHistory_reclassifiedAction_replacesItUnlessCommentIsLost() = runBlocking {
        store(event(tonTransfer(), id = "1", lt = 1), event(tonTransfer("memo"), id = "2", lt = 2))
        api.events = listOf(event(contractCall(), id = "1", lt = 1), event(contractCall(), id = "2", lt = 2))

        kit.rescanHistory()

        assertStored(event(contractCall(), id = "1", lt = 1), event(tonTransfer("memo"), id = "2", lt = 2))
    }

    @Test
    fun rescanHistory_swapStoredAsTransferWithGeneratedLabel_becomesSwap() = runBlocking {
        val swap = event(jettonSwap())
        store(event(jettonTransfer("Call: StonfiSwap")))
        api.events = listOf(swap)

        kit.rescanHistory()

        assertStored(swap)
    }

    @Test
    fun rescanHistory_partialActionList_keepsJettonMovementAndItsTag() = runBlocking {
        val stored = event(tonTransfer(), jettonTransfer())
        store(stored)
        api.events = listOf(event(tonTransfer()))

        kit.rescanHistory()

        assertStored(stored)
    }

    @Test
    fun rescanHistory_emptyFirstPageWithStoredEvents_fails() = runBlocking {
        rescans
        store(numbered(1))

        assertThrows(IllegalStateException::class.java) { runBlocking { kit.rescanHistory() } }

        assertStored(numbered(1))
        assertEquals(0, rescans.size)
    }

    @Test
    fun rescanHistory_emptyPageBeforeOldestEvent_succeeds() = runBlocking {
        store(numbered(1), numbered(2))
        api.events = listOf(numbered(2, amount = 2))

        kit.rescanHistory()

        assertStored(numbered(1), numbered(2, amount = 2))
    }

    @Test
    fun rescanHistory_secondPageFails_keepsFirstPageAndRetryStartsOver() = runBlocking {
        rescans
        store(*(1..150).map(::numbered).toTypedArray())
        api.events = (1..150).map { numbered(it, amount = 2) }
        api.failOnEventsRequest(2)

        val error = assertThrows(IOException::class.java) { runBlocking { kit.rescanHistory() } }

        assertSame(api.failure, error)
        assertStored(*(1..150).map { numbered(it, amount = if (it > 50) 2 else 1) }.toTypedArray())
        assertEquals(1, rescans.size)

        kit.rescanHistory()
        assertStored(*api.events.toTypedArray())
    }

    @Test
    fun rescanHistory_firstPageFails_reportsNothingStored() = runBlocking {
        rescans
        store(numbered(1))
        api.failOnEventsRequest(1)

        assertThrows(IOException::class.java) { runBlocking { kit.rescanHistory() } }

        assertStored(numbered(1))
        assertEquals(0, rescans.size)
    }

    @Test
    fun rescanHistory_cancelledOnSecondPage_signalsStoredPageAndStaysOffline() = runBlocking {
        rescans
        store(numbered(1), numbered(2, inProgress = true))
        api.events = (1..2).map(::numbered)
        api.pageSize = 1
        val secondRequest = api.hangOnEventsRequest(2)

        val rescan = launch(Dispatchers.Default) { kit.rescanHistory() }
        secondRequest.await()
        rescan.cancel()
        rescan.join()

        assertTrue(rescan.isCancelled)
        assertStored(numbered(1), numbered(2))
        assertEquals(1, rescans.size)
        assertEquals(0, api.accountRequests)
    }

    @Test
    fun rescanHistory_success_signalsOnlyRescannedFlowAndKeepsSyncState() = runBlocking {
        rescans
        ordinaryUpdates
        store(numbered(1), numbered(3))
        api.events = (1..3).map { numbered(it, amount = 2) }
        val syncStates = collected(kit.eventSyncStateFlow)

        kit.rescanHistory()

        assertEquals(1, rescans.size)
        assertEquals(0, ordinaryUpdates.size)
        assertEquals(1, syncStates.size)
        assertTrue(syncStates.single() is SyncState.NotSynced)
        assertNull(dao.eventSyncState())
    }

    // One event

    @Test
    fun rescanEvent_notStored_returnsNullWithoutRequest() = runBlocking {
        api.events = listOf(numbered(1))

        assertNull(kit.rescanEvent("1"))

        assertEquals(0, api.eventRequests)
        assertEquals(emptySet<String>(), storedIds())
    }

    @Test
    fun rescanEvent_sameData_reportsUnchanged() = runBlocking {
        // Swap tags have no addresses, transfer tags have one.
        val stored = event(jettonSwap(), tonTransfer("memo"), jettonTransfer())
        store(stored)
        api.events = listOf(stored)

        val rescanned = kit.rescanEvent(stored.id)

        assertEquals(stored, rescanned?.event)
        assertEquals(false, rescanned?.changed)
        assertStored(stored)
    }

    @Test
    fun rescanEvent_wrongTagsOfCorrectEvent_fixesThemAndReportsChanged() = runBlocking {
        val swap = event(jettonSwap())
        val correct = swap.tags(address)
        dao.saveWithTags(listOf(swap), correct + Tag(swap.id, Tag.Type.Outgoing, Tag.Platform.Native))
        api.events = listOf(swap)

        assertEquals(true, kit.rescanEvent(swap.id)?.changed)

        assertStored(swap)
        assertEquals(false, kit.rescanEvent(swap.id)?.changed)
    }

    @Test
    fun rescanEvent_differentData_replacesAndSignalsOnlyRescannedFlow() = runBlocking {
        rescans
        ordinaryUpdates
        store(numbered(1), numbered(2))
        api.events = listOf(numbered(1, amount = 2), numbered(2, amount = 2))

        val rescanned = kit.rescanEvent("1")

        assertEquals(numbered(1, amount = 2), rescanned?.event)
        assertEquals(true, rescanned?.changed)
        assertStored(numbered(1, amount = 2), numbered(2))
        assertEquals(1, rescans.size)
        assertEquals(0, ordinaryUpdates.size)
    }

    @Test
    fun rescanEvent_newJettonName_storesItAndReportsUnchanged() = runBlocking {
        val renamed = event(jettonTransfer(jetton = jettonA.copy(name = "Renamed")))
        store(event(jettonTransfer()))
        api.events = listOf(renamed)

        assertEquals(false, kit.rescanEvent(renamed.id)?.changed)

        assertStored(renamed)
    }

    @Test
    fun rescanEvent_correctedTicker_reportsChanged() = runBlocking {
        val corrected = event(jettonTransfer(jetton = jettonA.copy(symbol = "NEW")))
        store(event(jettonTransfer()))
        api.events = listOf(corrected)

        assertEquals(true, kit.rescanEvent(corrected.id)?.changed)

        assertStored(corrected)
    }

    @Test
    fun rescanEvent_poorerAnswer_throwsAndKeepsStored() =
        assertRejected(stored = event(tonTransfer("memo")), answer = event(tonTransfer()))

    @Test
    fun rescanEvent_richerEventStoredDuringRequest_throwsAndKeepsIt() = runBlocking {
        val richer = event(tonTransfer("memo"))
        store(event(tonTransfer()))
        api.events = listOf(event(tonTransfer()))
        api.duringEventRequest = { store(richer) }

        assertThrows(IllegalStateException::class.java) { runBlocking { kit.rescanEvent(richer.id) } }

        assertStored(richer)
    }

    @Test
    fun rescanEvent_sameEventStoredDuringRequest_reportsUnchanged() = runBlocking {
        val fresh = event(jettonSwap())
        store(event(jettonTransfer()))
        api.events = listOf(fresh)
        api.duringEventRequest = { store(fresh) }

        assertEquals(false, kit.rescanEvent(fresh.id)?.changed)
    }

    @Test
    fun rescanEvent_storedInProgress_throwsAndKeepsStored() =
        assertRejected(stored = event(tonTransfer(), inProgress = true), answer = event(tonTransfer()))

    @Test
    fun rescanEvent_answerInProgress_throwsAndKeepsStored() =
        assertRejected(stored = event(tonTransfer()), answer = event(tonTransfer(amount = 2), inProgress = true))

    @Test
    fun rescanEvent_answerWithAnotherId_throwsAndKeepsStored() {
        api.answerWithAnyId = true
        assertRejected(stored = event(tonTransfer()), answer = event(tonTransfer(), id = "other"))
    }

    @Test
    fun rescanEvent_unknownToNetwork_throwsAndKeepsStored() = runBlocking {
        rescans
        store(numbered(1))

        assertThrows(IOException::class.java) { runBlocking { kit.rescanEvent("1") } }

        assertStored(numbered(1))
        assertEquals(0, rescans.size)
    }

    private fun assertRejected(stored: Event, answer: Event) = runBlocking {
        rescans
        store(stored)
        api.events = listOf(answer)

        assertThrows(IllegalStateException::class.java) { runBlocking { kit.rescanEvent(stored.id) } }

        assertStored(stored)
        assertEquals(0, rescans.size)
        assertEquals(if (stored.inProgress) 0 else 1, api.eventRequests)
    }

    private fun numbered(number: Int) = numbered(number, amount = 1)

    private fun numbered(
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

    private suspend fun store(vararg events: Event) =
        dao.saveWithTags(events.toList(), events.flatMap { it.tags(address) })

    private suspend fun storedEvents() = dao.events(TagQuery(null, null, null, null), null, Int.MAX_VALUE)

    private suspend fun storedIds() = storedEvents().map { it.id }.toSet()

    private suspend fun assertStored(vararg expected: Event) {
        assertEquals(expected.sortedByDescending { it.lt }, storedEvents())
        expected.forEach { event ->
            assertEquals(event.tags(address).map { it.content() }, dao.tagContents(event.id))
        }
    }

    private fun <T> collected(flow: Flow<T>): List<T> = CopyOnWriteArrayList<T>().also { values ->
        collectors.launch { flow.collect { values += it } }
    }

    /** Pages like tonapi: before_lt and start_date are both exclusive. */
    private class HistoryApi : IApi by FixtureApi(emptyList()) {
        val failure = IOException("no answer")
        var events = emptyList<Event>()
        var pageSize = Int.MAX_VALUE
        var balance = 0L
        var answerWithAnyId = false
        var duringEventRequest: suspend () -> Unit = {}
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
            return Account(address, balance, AccountStatus.ACTIVE)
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
            return events
                .filter { beforeLt == null || it.lt < beforeLt }
                .filter { startTimestamp == null || it.timestamp > startTimestamp }
                .sortedByDescending { it.lt }
                .take(minOf(limit, pageSize))
        }

        override suspend fun getEvent(address: Address, eventId: String): Event {
            eventRequests++
            duringEventRequest()
            return events.find { answerWithAnyId || it.id == eventId } ?: throw failure
        }
    }

    private object SilentListener : IApiListener {
        override val transactionFlow = emptyFlow<String>()
        override fun start(address: Address) = Unit
        override fun stop() = Unit
    }
}
