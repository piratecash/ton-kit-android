package io.horizontalsystems.tonkit.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.RoomRawQuery
import androidx.room.Transaction
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventSyncState
import io.horizontalsystems.tonkit.models.Tag
import io.horizontalsystems.tonkit.models.TagContent
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.TagToken

@Dao
interface EventDao {

    @Query("SELECT * FROM EventSyncState LIMIT 0, 1")
    suspend fun eventSyncState(): EventSyncState?

    suspend fun events(
        tagQuery: TagQuery,
        beforeLt: Long?,
        limit: Int,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null,
    ): List<Event> {
        val filter = EventFilter(tagQuery, beforeLt, sinceTimestamp, untilTimestamp)

        val sql = """
            SELECT DISTINCT Event.*
            FROM Event
            ${filter.joinClause}
            ${filter.whereClause}
            ORDER BY event.lt DESC
            LIMIT $limit
            """

        return events(filter.toRawQuery(sql))
    }

    suspend fun oldestTimestamp(tagQuery: TagQuery): Long? {
        val filter = EventFilter(tagQuery, null, null, null)

        val sql = """
            SELECT MIN(Event.timestamp)
            FROM Event
            ${filter.joinClause}
            ${filter.whereClause}
            """

        return oldestTimestamp(filter.toRawQuery(sql))
    }

    @RawQuery
    suspend fun events(query: RoomRawQuery): List<Event>

    @RawQuery
    suspend fun oldestTimestamp(query: RoomRawQuery): Long?

    @Query("SELECT * FROM Event WHERE id IN (:ids)")
    suspend fun events(ids: List<String>): List<Event>

    /** An event still in the mempool has the message hash for its id. */
    @Query("SELECT * FROM Event WHERE extMsgHash IN (:hashes) OR id IN (:hashes)")
    suspend fun eventsByMessageHash(hashes: List<String>): List<Event>

    @Query("SELECT COUNT(*) FROM Event WHERE id = :id AND inProgress = 0")
    suspend fun isEventCompleted(id: String): Boolean

    @Query("SELECT * FROM Event ORDER BY lt DESC LIMIT 0, 1")
    suspend fun latestEvent(): Event?

    @Query("SELECT * FROM Event ORDER BY lt ASC LIMIT 0, 1")
    suspend fun oldestEvent(): Event?

    @Query("SELECT * FROM Event WHERE inProgress = 0 ORDER BY lt DESC LIMIT 0, 1")
    suspend fun latestCompletedEvent(): Event?

    @Query("SELECT * FROM Event WHERE inProgress = 0 ORDER BY lt ASC LIMIT 0, 1")
    suspend fun oldestCompletedEvent(): Event?

    @Query("SELECT * FROM Event WHERE inProgress = 1")
    suspend fun eventsInProgress(): List<Event>

    @Query("SELECT platform, jettonAddress FROM Tag WHERE platform IS NOT NULL")
    suspend fun tagTokens(): List<TagToken>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(eventSyncState: EventSyncState)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(events: List<Event>)

    @Transaction
    suspend fun saveWithTags(events: List<Event>, tags: List<Tag>) {
        save(events)
        deleteTags(events.map { it.id })
        insertTags(tags)
    }

    @Transaction
    suspend fun deletePending(eventId: String) {
        // A rescan may have completed it since it was read.
        if (isEventCompleted(eventId)) return
        deleteTags(listOf(eventId))
        delete(eventId)
    }

    @Query("DELETE FROM Event WHERE id = :eventId")
    suspend fun delete(eventId: String)

    /** Empty addresses are read as null: [Converters] cannot parse the empty list it writes. */
    @Query(
        "SELECT type, platform, jettonAddress, NULLIF(addresses, '') AS addresses FROM Tag WHERE eventId = :eventId"
    )
    suspend fun tagContents(eventId: String): List<TagContent>

    @Query("DELETE FROM Tag WHERE eventId IN (:eventIds)")
    suspend fun deleteTags(eventIds: List<String>)

    @Insert
    suspend fun insertTags(tags: List<Tag>)
}

private class EventFilter(
    tagQuery: TagQuery,
    beforeLt: Long?,
    sinceTimestamp: Long?,
    untilTimestamp: Long?,
) {
    private val arguments = mutableListOf<String>()
    private val whereConditions = mutableListOf<String>()
    val joinClause: String

    init {
        if (!tagQuery.isEmpty) {
            tagQuery.type?.let { add("Tag.type = ?", it.name) }
            tagQuery.platform?.let { add("Tag.platform = ?", it.name) }
            tagQuery.jettonAddress?.let { add("Tag.jettonAddress = ?", it.toRaw()) }
            tagQuery.address?.let { add("Tag.addresses LIKE ?", "%${it.toRaw()}%") }
        }
        joinClause = if (tagQuery.isEmpty) "" else "INNER JOIN tag ON event.id = tag.eventId"

        beforeLt?.let { add("event.lt < ?", it.toString()) }
        sinceTimestamp?.let { add("event.timestamp >= ?", it.toString()) }
        untilTimestamp?.let { add("event.timestamp < ?", it.toString()) }
    }

    val whereClause: String
        get() = if (whereConditions.isEmpty()) "" else "WHERE ${whereConditions.joinToString(" AND ")}"

    fun toRawQuery(sql: String) = RoomRawQuery(sql) { statement ->
        arguments.forEachIndexed { index, argument -> statement.bindText(index + 1, argument) }
    }

    private fun add(condition: String, argument: String) {
        whereConditions.add(condition)
        arguments.add(argument)
    }
}
