package io.horizontalsystems.tonkit.storage

import io.horizontalsystems.tonkit.PlatformContext
import io.horizontalsystems.tonkit.TonV2Fixture
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.Tag
import io.horizontalsystems.tonkit.models.TagQuery
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EventDaoPeriodDesktopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val database by lazy {
        KitDatabase.getInstance(PlatformContext(tmp.root), "event-dao-period", ByteArray(32) { it.toByte() })
    }
    private val dao by lazy { database.eventDao() }
    private val any = TagQuery(null, null, null, null)
    private val incoming = TagQuery(Tag.Type.Incoming, null, null, null)

    @After
    fun tearDown() {
        database.close()
    }

    private fun event(id: String, lt: Long, timestamp: Long) =
        TonV2Fixture.event.copy(id = id, lt = lt, timestamp = timestamp)

    private suspend fun save(event: Event, type: Tag.Type) {
        dao.saveWithTags(listOf(event), listOf(Tag(eventId = event.id, type = type)))
    }

    private suspend fun seed() {
        save(event("a", 1, 100), Tag.Type.Incoming)
        save(event("b", 2, 200), Tag.Type.Outgoing)
        save(event("c", 3, 300), Tag.Type.Incoming)
    }

    private suspend fun ids(
        query: TagQuery = any,
        beforeLt: Long? = null,
        since: Long? = null,
        until: Long? = null,
    ) = dao.events(query, beforeLt, 100, since, until).map { it.id }

    @Test
    fun events_sinceTimestamp_isInclusive() = runBlocking {
        seed()

        assertEquals(listOf("c", "b"), ids(since = 200))
    }

    @Test
    fun events_untilTimestamp_isExclusive() = runBlocking {
        seed()

        assertEquals(listOf("b", "a"), ids(until = 300))
    }

    @Test
    fun events_sinceAndUntil_returnsHalfOpenPeriod() = runBlocking {
        seed()

        assertEquals(listOf("b"), ids(since = 150, until = 300))
    }

    @Test
    fun events_cursorAndPeriod_appliesBoth() = runBlocking {
        seed()

        assertEquals(listOf("b"), ids(beforeLt = 3, since = 150))
    }

    @Test
    fun events_periodAndTagQuery_appliesBoth() = runBlocking {
        seed()

        assertEquals(listOf("c"), ids(incoming, since = 150))
    }

    @Test
    fun events_periodWithoutMatches_returnsEmpty() = runBlocking {
        seed()

        assertEquals(emptyList<String>(), ids(since = 400))
    }

    @Test
    fun oldestTimestamp_noFilter_returnsMinimum() = runBlocking {
        seed()

        assertEquals(100L, dao.oldestTimestamp(any))
    }

    @Test
    fun oldestTimestamp_tagFilter_returnsMinimumOfMatching() = runBlocking {
        seed()

        assertEquals(200L, dao.oldestTimestamp(TagQuery(Tag.Type.Outgoing, null, null, null)))
    }

    @Test
    fun oldestTimestamp_emptyStorage_returnsNull() = runBlocking {
        assertNull(dao.oldestTimestamp(any))
    }

    @Test
    fun oldestTimestamp_noMatchingTag_returnsNull() = runBlocking {
        seed()

        assertNull(dao.oldestTimestamp(TagQuery(Tag.Type.Swap, null, null, null)))
    }
}
