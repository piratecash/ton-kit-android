package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventInfo
import io.horizontalsystems.tonkit.models.EventSyncState
import io.horizontalsystems.tonkit.models.RescannedEvent
import io.horizontalsystems.tonkit.models.SyncState
import io.horizontalsystems.tonkit.models.Tag
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.TagToken
import io.horizontalsystems.tonkit.models.content
import io.horizontalsystems.tonkit.models.losesDataOf
import io.horizontalsystems.tonkit.models.withoutLabels
import io.horizontalsystems.tonkit.storage.EventDao
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

class EventManager(
    private val address: Address,
    private val api: IApi,
    private val dao: EventDao,
    private val logger: Logger,
) {
    private val eventFlow = MutableSharedFlow<EventInfoWithTags>()

    private val _syncStateFlow =
        MutableStateFlow<SyncState>(SyncState.NotSynced(TonKit.SyncError.NotStarted))
    val syncStateFlow = _syncStateFlow.asStateFlow()

    private val _rescannedFlow =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rescannedFlow: Flow<Unit> = _rescannedFlow.asSharedFlow()

    suspend fun events(
        tagQuery: TagQuery,
        beforeLt: Long?,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null,
    ): List<Event> {
        return dao.events(tagQuery, beforeLt, limit ?: 100, sinceTimestamp, untilTimestamp)
    }

    suspend fun eventsByMessageHash(hashes: List<String>): List<Event> = dao.eventsByMessageHash(hashes)

    suspend fun oldestEventTimestamp(tagQuery: TagQuery): Long? {
        return dao.oldestTimestamp(tagQuery)
    }

    fun eventFlow(tagQuery: TagQuery): Flow<EventInfo> {
        var filteredEventFlow: Flow<EventInfoWithTags> = eventFlow.asSharedFlow()

        if (!tagQuery.isEmpty) {
            filteredEventFlow = filteredEventFlow.filter { info: EventInfoWithTags ->
                info.events.any { eventWithTags ->
                    eventWithTags.tags.any { it.conforms(tagQuery) }
                }
            }
        }

        return filteredEventFlow.map { info ->
            EventInfo(
                info.events.map { it.event },
                info.initial
            )
        }
    }

    suspend fun tagTokens(): List<TagToken> {
        return dao.tagTokens()
    }

    /** Returns true when an event stored in progress was finished or dropped. */
    suspend fun sync(): Boolean {
        logger.d { "Syncing events..." }

        if (_syncStateFlow.value is SyncState.Syncing) {
            logger.d { "Syncing events is in progress" }
            return false
        }

        _syncStateFlow.update {
            SyncState.Syncing
        }

        var anyFinished = false
        try {
            var pending = dao.eventsInProgress()
            try {
                syncLatest()
                syncHistory()
                pending = pending + dao.eventsInProgress()
                finishPending()
            } finally {
                anyFinished = signalFinished(pending)
            }

            _syncStateFlow.update {
                SyncState.Synced
            }
        } catch (e: Throwable) {
            _syncStateFlow.update {
                SyncState.NotSynced(e)
            }
        }
        return anyFinished
    }

    // A row in progress is not a position: its finished event may have another id and an earlier timestamp.
    private suspend fun syncLatest() {
        val startTimestamp = dao.latestCompletedEvent()?.timestamp ?: return
        logger.d { "Fetching latest events..." }

        var beforeLt: Long? = null
        do {
            val events = api.getEvents(address, beforeLt, startTimestamp, limit)
            logger.d { "Got latest events: ${events.size}, beforeLt: $beforeLt, startTimestamp: $startTimestamp" }

            handleLatest(events)
            beforeLt = events.lastOrNull()?.lt
        } while (events.size >= limit)
    }

    private suspend fun syncHistory() {
        val oldestCompleted = dao.oldestCompletedEvent()
        val allSynced = dao.eventSyncState()?.allSynced ?: false
        if (allSynced && oldestCompleted != null) return

        logger.d { "Fetching history events..." }
        // Saved while only a row in progress was stored; an interrupted load must be continued by the next sync.
        if (allSynced) dao.save(EventSyncState(allSynced = false))

        var beforeLt = oldestCompleted?.lt
        do {
            val events = api.getEvents(address, beforeLt, null, limit)
            logger.d { "Got history events: ${events.size}, beforeLt: $beforeLt" }

            handle(events, true)
            beforeLt = events.lastOrNull()?.lt
        } while (events.size >= limit)

        if (dao.oldestCompletedEvent() != null) {
            dao.save(EventSyncState(allSynced = true))
        }
    }

    private suspend fun finishPending() {
        dao.eventsInProgress().forEach { row ->
            val event = finishedEvent(row) ?: return@forEach
            // Only pages move the cursor: an answer by id says nothing about the events before it.
            if (!isCoveredByPages(event)) {
                syncLatest()
                syncHistory()
                if (!isCoveredByPages(event)) return@forEach
            }

            // A page read in between may have stored the same event with less data.
            val stored = storedEvent(event.id)
            val hasMoreData = stored == null || stored.inProgress ||
                stored.losesDataOf(event) && !event.losesDataOf(stored)
            if (hasMoreData) handle(listOf(event), false)
            if (event.id != row.id) dao.deletePending(row.id)
        }
    }

    private suspend fun isCoveredByPages(event: Event): Boolean =
        dao.latestCompletedEvent()?.let { event.timestamp <= it.timestamp } ?: false

    /** The network finds a mempool row by its message hash and answers with the finished event under its own id. */
    private suspend fun finishedEvent(row: Event): Event? =
        try {
            api.getEvent(address, row.id).takeIf { !it.inProgress }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ClientException && e.statusCode == 404 && row.isExpired()) {
                dao.deletePending(row.id)
            } else {
                logger.w(e) { "Failed to check the event in progress at lt ${row.lt}" }
            }
            null
        }

    private fun Event.isExpired() = System.currentTimeMillis() / 1000 - timestamp > unknownEventLifetimeSeconds

    // Not cancellable: a row that is gone from the database must be reported by rescannedFlow.
    private suspend fun signalFinished(pending: List<Event>): Boolean = withContext(NonCancellable) {
        val pendingIds = dao.eventsInProgress().map { it.id }
        val anyFinished = pending.any { it.id !in pendingIds }
        if (anyFinished) _rescannedFlow.tryEmit(Unit)
        anyFinished
    }

    private suspend fun handleLatest(events: List<Event>) {
        val (inProgressEvents, completedEvents) = events.partition { it.inProgress }

        val eventsToHandle = mutableListOf<Event>()

        if (completedEvents.isNotEmpty()) {
            val existingEvents = dao.events(completedEvents.map { it.id })
            completedEvents.forEach { completedEvent ->
                val existingEvent = existingEvents.find { it.id == completedEvent.id }
                if (existingEvent == null || existingEvent.inProgress) {
                    eventsToHandle.add(completedEvent)
                }
            }
        }

        handle(inProgressEvents + eventsToHandle, false)
    }

    private suspend fun handle(events: List<Event>, initial: Boolean) {
        if (events.isEmpty()) return

        val eventsWithTags = events.map { event ->
            EventWithTags(event, event.tags(address))
        }

        val tags = eventsWithTags.map { it.tags }.flatten()
        dao.saveWithTags(events, tags)

        eventFlow.emit(EventInfoWithTags(eventsWithTags, initial))
    }

    /** Replaces events inside the stored range only, so the ordinary sync keeps its position at both ends. */
    internal suspend fun rescanHistory(): HistoryRescan {
        val latest = dao.latestEvent()
        val oldest = dao.oldestEvent()
        if (latest == null || oldest == null) return HistoryRescan()

        var anyReplaced = false
        var completedStuckEvent = false
        var error: Throwable? = null
        try {
            var beforeLt = latest.lt + 1
            while (beforeLt > oldest.lt) {
                val page = api.getEvents(address, beforeLt, null, limit)
                logger.d { "Got events to rescan: ${page.size}, beforeLt: $beforeLt" }
                if (page.isEmpty()) {
                    check(beforeLt <= latest.lt) { "The network returned no events while some are stored" }
                    break
                }
                beforeLt = page.last().lt

                val stored = dao.events(page.map { it.id }).associateBy { it.id }
                val replacements = page.filter {
                    it.lt in oldest.lt..latest.lt && canReplace(stored[it.id], it, latest.timestamp)
                }
                if (replacements.isEmpty()) continue

                replace(replacements)
                anyReplaced = true
                completedStuckEvent = completedStuckEvent || replacements.any { stored[it.id]?.inProgress == true }
            }
        } catch (e: Throwable) {
            error = e
        }
        if (anyReplaced) _rescannedFlow.tryEmit(Unit)
        return HistoryRescan(completedStuckEvent, error)
    }

    private fun canReplace(stored: Event?, fresh: Event, latestTimestamp: Long): Boolean = when {
        fresh.inProgress -> false
        // The ordinary sync requests strictly newer events and will deliver this one itself, with its notification.
        stored?.inProgress != false && fresh.timestamp > latestTimestamp -> false
        stored != null && fresh.losesDataOf(stored) -> {
            logger.w { "Rescan kept the stored event at lt ${stored.lt}: the answer has less data" }
            false
        }
        else -> true
    }

    suspend fun rescanEvent(eventId: String): RescannedEvent? {
        val storedBefore = storedEvent(eventId) ?: return null
        check(!storedBefore.inProgress) { "The stored event is still in progress" }

        val fresh = api.getEvent(address, eventId)
        // The endpoint also accepts a transaction hash, so the answer may be another event.
        check(fresh.id == eventId) { "The answer is another event" }
        check(!fresh.inProgress) { "The event is in progress in the answer" }

        // A history rescan or the ordinary sync may have written the event during the request.
        val stored = storedEvent(eventId) ?: return null
        check(!fresh.losesDataOf(stored)) { "The answer has less data than the stored event" }

        val tagsChanged = dao.tagContents(eventId).toSet() != fresh.tags(address).map { it.content() }.toSet()
        val changed = tagsChanged || fresh.withoutLabels() != stored.withoutLabels()
        replace(listOf(fresh))
        _rescannedFlow.tryEmit(Unit)
        return RescannedEvent(fresh, changed)
    }

    private suspend fun storedEvent(eventId: String): Event? = dao.events(listOf(eventId)).firstOrNull()

    // Not cancellable: a page that reached the database must be reported by rescannedFlow.
    private suspend fun replace(events: List<Event>) = withContext(NonCancellable) {
        dao.saveWithTags(events, events.flatMap { it.tags(address) })
    }

    suspend fun isEventCompleted(eventId: String) : Boolean {
        return dao.isEventCompleted(eventId)
    }

    companion object {
        private const val limit = 100
        private const val unknownEventLifetimeSeconds = 60 * 60L
    }

    /** The outcome is returned with the [error], not thrown: pages stored before it still need a follow-up. */
    internal class HistoryRescan(
        val completedStuckEvent: Boolean = false,
        val error: Throwable? = null,
    )

    private data class EventWithTags(
        val event: Event,
        val tags: List<Tag>,
    )

    private data class EventInfoWithTags(
        val events: List<EventWithTags>,
        val initial: Boolean,
    )
}