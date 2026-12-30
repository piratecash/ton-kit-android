package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.tonkit.HistoryApi
import io.horizontalsystems.tonkit.PlatformContext
import io.horizontalsystems.tonkit.assertStored
import io.horizontalsystems.tonkit.models.Action
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventSyncState
import io.horizontalsystems.tonkit.models.SyncState
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.action
import io.horizontalsystems.tonkit.models.ownerAccount
import io.horizontalsystems.tonkit.models.tonTransfer
import io.horizontalsystems.tonkit.numbered
import io.horizontalsystems.tonkit.storage.KitDatabase
import io.horizontalsystems.tonkit.store
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList

class EventSyncDesktopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val database by lazy {
        KitDatabase.getInstance(PlatformContext(tmp.root), "sync-MainNet", ByteArray(32))
    }
    private val dao by lazy { database.eventDao() }
    private val api = HistoryApi()
    private val eventManager by lazy {
        EventManager(ownerAccount.address, api, dao, Logger.withTag("EventSyncDesktopTest"))
    }
    private val collectors = CoroutineScope(Dispatchers.Unconfined)
    private val delivered = CopyOnWriteArrayList<Event>()
    private val rescans = CopyOnWriteArrayList<Unit>()

    // A mempool row carries the message hash; the finished event has another id and is not newer.
    private val mempoolRow = numbered(20, inProgress = true).copy(id = "message")
    private val finished = numbered(19)
    private val notFound = Result.failure<Event>(ClientException("entity not found", 404))

    @Before
    fun setUp() {
        collectors.launch { eventManager.eventFlow(TagQuery(null, null, null, null)).collect { delivered += it.events } }
        collectors.launch { eventManager.rescannedFlow.collect { rescans += it } }
    }

    @After
    fun tearDown() {
        collectors.cancel()
        database.close()
    }

    @Test
    fun sync_mempoolRowFinishedUnderAnotherId_isReplacedByFinishedEvent() = runBlocking {
        api.events = listOf(numbered(1))
        api.mempool = listOf(mempoolRow)
        api.eventAnswers = mapOf(mempoolRow.id to Result.success(mempoolRow))
        eventManager.sync()
        dao.assertStored(numbered(1), mempoolRow)
        assertEquals("an unfinished row is not a change", 0, rescans.size)

        finishMempoolRow()
        eventManager.sync()

        dao.assertStored(numbered(1), finished)
        assertTrue(dao.tagContents(mempoolRow.id).isEmpty())
        assertEquals(1, delivered.count { it == finished })
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_stuckRowWithFinishedEventOlderThanStored_isReplaced() = runBlocking {
        store(numbered(1), mempoolRow, numbered(30))
        finishMempoolRow()

        eventManager.sync()

        dao.assertStored(numbered(1), finished, numbered(30))
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_rowFinishedUnderSameIdAfterNewerEvent_isCompletedAndSignalledOnce() = runBlocking {
        store(numbered(1), numbered(2, inProgress = true), numbered(3))
        api.events = (1..3).map(::numbered)

        eventManager.sync()

        dao.assertStored(numbered(1), numbered(2), numbered(3))
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_rowCompletedByNewEventsPage_isSignalledOnce() = runBlocking {
        store(numbered(1), numbered(2, inProgress = true))
        api.events = listOf(numbered(1), numbered(2))

        eventManager.sync()

        dao.assertStored(numbered(1), numbered(2))
        assertEquals(0, api.eventRequests)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_pageFailsAfterRowWasCompleted_stillSignals() = runBlocking {
        store(numbered(1), numbered(2, inProgress = true))
        api.events = listOf(numbered(1), numbered(2))
        dao.save(EventSyncState(allSynced = false))
        api.failOnEventsRequest(2)

        eventManager.sync()

        assertEquals(SyncState.NotSynced(api.failure), eventManager.syncStateFlow.value)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_eventNotNewerThanPendingRow_isDelivered() = runBlocking {
        store(numbered(10), mempoolRow)
        api.eventAnswers = mapOf(mempoolRow.id to Result.success(mempoolRow))
        api.events = listOf(numbered(10), numbered(15))

        eventManager.sync()

        dao.assertStored(numbered(10), numbered(15), mempoolRow)
        assertEquals(listOf("15"), delivered.map { it.id })
    }

    @Test
    fun sync_rowFinishedAfterPageWasRead_earlierEventIsNotSkipped() = runBlocking {
        store(numbered(1), mempoolRow)
        api.events = listOf(numbered(1))
        api.duringEventRequest = {
            finishMempoolRow()
            api.events += numbered(15)
        }

        eventManager.sync()

        dao.assertStored(numbered(1), numbered(15), finished)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_finishedEventNotInPagesYet_rowWaitsForNextSync() = runBlocking {
        store(numbered(1), mempoolRow)
        api.eventAnswers = mapOf(mempoolRow.id to Result.success(finished))

        eventManager.sync()
        dao.assertStored(numbered(1), mempoolRow)
        assertEquals(0, rescans.size)

        api.events = listOf(numbered(1), numbered(15), finished)
        eventManager.sync()
        dao.assertStored(numbered(1), numbered(15), finished)
    }

    @Test
    fun sync_pageHasLessDataThanAnswerById_keepsAnswerById() = runBlocking {
        store(numbered(1), mempoolRow)
        api.duringEventRequest = {
            finishMempoolRow()
            api.events = listOf(numbered(1), finished.copy(actions = listOf(action(Action.Type.Unknown))))
        }

        eventManager.sync()

        dao.assertStored(numbered(1), finished)
    }

    @Test
    fun sync_pageAndAnswerByIdEachLackData_keepsStoredPage() = runBlocking {
        val withComment = finished.copy(actions = listOf(tonTransfer(comment = "memo")))
        val withoutComment = finished.copy(actions = listOf(tonTransfer(), tonTransfer()))
        store(numbered(1), mempoolRow)
        api.duringEventRequest = {
            api.events = listOf(numbered(1), withComment)
            api.eventAnswers = mapOf(mempoolRow.id to Result.success(withoutComment))
        }

        eventManager.sync()

        dao.assertStored(numbered(1), withComment)
    }

    @Test
    fun sync_rowCompletedDuringRequestAnsweredNotFound_isKept() = runBlocking {
        val completed = mempoolRow.copy(inProgress = false)
        store(numbered(1), mempoolRow)
        api.eventAnswers = mapOf(mempoolRow.id to notFound)
        api.duringEventRequest = { store(completed) }

        eventManager.sync()

        dao.assertStored(numbered(1), completed)
    }

    @Test
    fun sync_cancelledOnSecondRow_keepsFirstRowFinished() = runBlocking {
        store(numbered(1, inProgress = true), numbered(2, inProgress = true), numbered(3))
        dao.save(EventSyncState(allSynced = true))
        api.events = (1..3).map(::numbered)
        api.duringEventRequest = { if (api.eventRequests == 2) throw CancellationException() }

        eventManager.sync()

        assertEquals(1, dao.eventsInProgress().size)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_rowStoredAndFinishedByOneSync_isSignalled() = runBlocking {
        api.events = listOf(numbered(1))
        api.mempool = listOf(mempoolRow)
        api.duringEventRequest = ::finishMempoolRow

        eventManager.sync()

        dao.assertStored(numbered(1), finished)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_twoFirstOperationsFinished_eventsNextToThemAreNotSkipped() = runBlocking {
        val laterRow = numbered(30, inProgress = true).copy(id = "later")
        val sameSecond = numbered(21, timestamp = finished.timestamp)
        store(laterRow, mempoolRow)
        api.duringEventRequest = {
            api.events = listOf(finished, sameSecond, numbered(25), numbered(29))
            api.eventAnswers = mapOf(
                mempoolRow.id to Result.success(finished),
                laterRow.id to Result.success(numbered(29)),
            )
        }

        eventManager.sync()

        dao.assertStored(finished, sameSecond, numbered(25), numbered(29))
    }

    @Test
    fun sync_firstOperationOfNewWallet_isFinished() = runBlocking {
        store(mempoolRow)
        api.duringEventRequest = ::finishMempoolRow

        eventManager.sync()

        dao.assertStored(finished)
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_onlyStuckRowStoredAsWholeHistory_loadsHistory() = runBlocking {
        storeStuckRowOnly()
        api.events = (1..150).map(::numbered)

        eventManager.sync()

        dao.assertStored(*api.events.toTypedArray())
        assertEquals(true, dao.eventSyncState()?.allSynced)
    }

    @Test
    fun sync_historyAfterStuckRowIsInterrupted_nextSyncLoadsTheRest() = runBlocking {
        storeStuckRowOnly()
        api.events = (1..150).map(::numbered)
        api.failOnEventsRequest(2)
        eventManager.sync()
        assertEquals(false, dao.eventSyncState()?.allSynced)

        eventManager.sync()

        dao.assertStored(*api.events.toTypedArray())
        assertEquals(true, dao.eventSyncState()?.allSynced)
    }

    @Test
    fun sync_onlyPendingRow_historyIsNotMarkedAsLoaded() = runBlocking {
        api.mempool = listOf(mempoolRow)
        api.eventAnswers = mapOf(mempoolRow.id to Result.success(mempoolRow))

        eventManager.sync()

        dao.assertStored(mempoolRow)
        assertTrue(dao.eventSyncState()?.allSynced != true)
    }

    @Test
    fun sync_unknownToNetwork_dropsOldRowAndKeepsRecentOne() = runBlocking {
        val recent = numbered(21, timestamp = System.currentTimeMillis() / 1000, inProgress = true)
        store(numbered(1), mempoolRow, recent)
        api.eventAnswers = mapOf(mempoolRow.id to notFound, recent.id to notFound)

        eventManager.sync()

        dao.assertStored(numbered(1), recent)
        assertTrue(dao.tagContents(mempoolRow.id).isEmpty())
        assertEquals(1, rescans.size)
    }

    @Test
    fun sync_oneRowFails_isKeptAndOthersAreFinished() = runBlocking {
        val failing = numbered(25, inProgress = true)
        store(numbered(1), failing, mempoolRow)
        finishMempoolRow()

        eventManager.sync()

        dao.assertStored(numbered(1), finished, failing)
        assertEquals(SyncState.Synced, eventManager.syncStateFlow.value)
    }

    @Test
    fun sync_noPendingRows_requestsNoSingleEventsAndDoesNotSignal() = runBlocking {
        store(numbered(1))
        api.events = listOf(numbered(1), numbered(2))

        eventManager.sync()

        assertEquals(0, api.eventRequests)
        assertEquals(0, rescans.size)
    }

    private suspend fun store(vararg events: Event) {
        dao.store(*events)
        dao.save(EventSyncState(allSynced = true))
    }

    private suspend fun storeStuckRowOnly() {
        store(mempoolRow.copy(lt = 1000, timestamp = 1000))
        api.eventAnswers = mapOf(mempoolRow.id to notFound)
    }

    private fun finishMempoolRow() {
        api.mempool = emptyList()
        api.events += finished
        api.eventAnswers = mapOf(mempoolRow.id to Result.success(finished))
    }
}
