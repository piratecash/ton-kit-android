package io.horizontalsystems.tonkit.storage

import io.horizontalsystems.tonkit.PlatformContext
import io.horizontalsystems.tonkit.TonV2Fixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EventDaoMessageHashDesktopTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val database by lazy {
        KitDatabase.getInstance(PlatformContext(tmp.root), "event-dao-hash", ByteArray(32) { it.toByte() })
    }
    private val dao by lazy { database.eventDao() }

    private val finished = TonV2Fixture.event.copy(id = "finished", extMsgHash = "hash-1", inProgress = false)
    private val mempool = TonV2Fixture.event.copy(id = "hash-2", extMsgHash = null, inProgress = true)
    private val withoutHash = TonV2Fixture.event.copy(id = "old", extMsgHash = null)

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun eventsByMessageHash_finishedAndMempoolEvents_returnsBoth() = runBlocking {
        dao.save(listOf(finished, mempool, withoutHash))

        assertEquals(setOf(finished, mempool), dao.eventsByMessageHash(listOf("hash-1", "hash-2")).toSet())
    }

    @Test
    fun eventsByMessageHash_foreignHash_returnsNothing() = runBlocking {
        dao.save(listOf(finished, mempool, withoutHash))

        assertEquals(emptyList<Any>(), dao.eventsByMessageHash(listOf("hash-3")))
    }
}
