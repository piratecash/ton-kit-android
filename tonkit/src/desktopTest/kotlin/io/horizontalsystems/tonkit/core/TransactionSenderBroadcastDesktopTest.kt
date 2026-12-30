package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.api.BroadcastAttempts
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.api.TonApi
import io.horizontalsystems.tonkit.models.Network
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.net.ConnectException

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionSenderBroadcastDesktopTest {
    private val server = MockWebServer()
    private val wallet = TonWallet.Seed(ByteArray(32) { 7 }, TonWalletVersion.W5)
    private val recipient = FriendlyAddress.parse(RawMessageTestHelper.senderAddress)
    private val contract = Address.parse(RawMessageTestHelper.senderAddress)
    private val amount = TonKit.SendAmount.Amount(BigInteger.TEN)
    private val signingApi = FakeApi(currentSeqno = listOf(3))
    private val sender = TransactionSender(LocalNodeApi(), wallet, Network.MainNet)
    private val signed = runBlocking { sender.sign(recipient, amount, null) }

    private val lookedUp = mutableListOf<String>()
    private var lookup: suspend () -> Boolean = { false }

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun send_nodeUnreachable_throwsOriginalErrorWithoutLookup() = runTest {
        server.shutdown()

        assertTrue(sendError() is ConnectException)
        assertEquals(emptyList<String>(), lookedUp)
    }

    @Test
    fun send_refusedNotOnChain_throwsRefusalAfterOneLookup() = runTest {
        server.enqueue(MockResponse().setResponseCode(406))

        assertEquals(406, sendError().statusCode())
        assertEquals(listOf(signed.messageHash), lookedUp)
        assertEquals(0L, currentTime)
    }

    @Test
    fun send_refusedAndLookupNeverReturns_throwsRefusalAfterItsLimit() = runTest {
        server.enqueue(MockResponse().setResponseCode(406))
        lookup = { withContext(NonCancellable) { awaitCancellation() } }

        assertEquals(406, sendError().statusCode())
        assertEquals(5_000L, currentTime)
    }

    @Test
    fun send_refusedButOnChain_succeeds() = runTest {
        server.enqueue(MockResponse().setResponseCode(406))
        lookup = { true }

        assertNull(sendError())
    }

    @Test
    fun send_answerLostFoundOnThirdLookup_succeedsWithoutSendingAgain() = runTest {
        server.enqueue(answerLost())
        lookup = { lookedUp.size == 3 }

        assertNull(sendError())
        assertEquals(List(3) { signed.messageHash }, lookedUp)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun send_answerLostNeverOnChain_throwsUnconfirmedAfterLookupWindow() = runTest {
        server.enqueue(answerLost())

        val error = sendError() as TonKit.WalletError.BroadcastUnconfirmed

        assertEquals(signed.messageHash, error.messageHash)
        assertTrue(error.cause is IOException)
        assertEquals(15_000L, currentTime)
        assertEquals(1, server.requestCount)
        assertEquals(signed.boc, JSONObject(server.takeRequest().body.readUtf8()).getString("boc"))
    }

    @Test
    fun send_duplicateMessageAnswer_isNotTakenForRefusal() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"duplicate message"}"""))

        assertEquals(400, unconfirmedCause().statusCode())
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun send_resentByHttpClientThenRefused_throwsUnconfirmed() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", 0))
        server.enqueue(MockResponse().setResponseCode(406))

        assertEquals(406, unconfirmedCause().statusCode())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun send_firstKeyRateLimitedThenRefused_throwsRefusal() = runTest {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setResponseCode(406))

        assertEquals(406, sendError().statusCode())
        assertEquals(2, server.requestCount)
        assertEquals(1, lookedUp.size)
    }

    @Test
    fun send_lookupFails_throwsUnconfirmed() = runTest {
        server.enqueue(answerLost())
        lookup = { throw IOException("lookup") }

        assertTrue(unconfirmedCause() is IOException)
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun send_lookupNeverReturnsNorReactsToCancellation_throwsUnconfirmedInTime() = runTest {
        server.enqueue(answerLost())
        lookup = { withContext(NonCancellable) { awaitCancellation() } }

        assertTrue(unconfirmedCause() is IOException)
        assertEquals(15_000L, currentTime)
    }

    @Test
    fun send_callerCancelledDuringLookup_throwsCancellation() = runTest {
        server.enqueue(answerLost())
        val lookupStarted = CompletableDeferred<Unit>()
        lookup = {
            lookupStarted.complete(Unit)
            awaitCancellation()
        }
        var error: Throwable? = null

        val sending = launch { error = sendError() }
        lookupStarted.await()
        sending.cancelAndJoin()

        assertTrue(error is CancellationException)
    }

    @Test
    fun send_everyKindOfTransferWithLostAnswer_throwsUnconfirmed() = runTest {
        val transfers = mapOf<String, suspend () -> Unit>(
            "ton" to { sender.send(recipient, amount, null) },
            "jetton" to { sender.send(contract, recipient, BigInteger.TEN, null) },
            "nft" to { sender.send(contract, recipient, null) },
        )

        transfers.forEach { (kind, send) ->
            server.enqueue(answerLost())
            assertTrue(kind, errorOf(send) is TonKit.WalletError.BroadcastUnconfirmed)
        }
    }

    private suspend fun sendError(): Throwable? = errorOf { sender.send(signed.boc) }

    private suspend fun unconfirmedCause(): Throwable =
        (sendError() as TonKit.WalletError.BroadcastUnconfirmed).cause

    private suspend fun errorOf(send: suspend () -> Unit): Throwable? = try {
        send()
        null
    } catch (error: Throwable) {
        error
    }

    private fun Throwable?.statusCode() = (this as ClientException).statusCode

    private fun answerLost() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    /** Real POSTs through the kit's own client. The lookup is scripted: virtual time does not wait for a real one. */
    private inner class LocalNodeApi : IApi by signingApi {
        private val client = TonKit.buildOkHttpClient(Logger.withTag("Test"), listOf("key1", "key2")).newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }
            .build()
        private val tonApi = TonApi(Network.MainNet, client)

        override suspend fun send(boc: String, attempts: BroadcastAttempts?) = tonApi.send(boc, attempts)

        override suspend fun transactionExistsByMessageHash(messageHash: String): Boolean {
            lookedUp += messageHash
            return lookup()
        }
    }
}
