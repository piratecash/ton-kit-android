package io.horizontalsystems.tonkit.tonconnect

import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.security.CryptoBox
import com.tonapps.security.hex
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import com.tonapps.wallet.data.tonconnect.entities.DAppEntity
import io.horizontalsystems.tonkit.TonV2Fixture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TonConnectKitAnswerDesktopTest {
    private val server = MockWebServer()
    private val dAppKeys = TonV2Fixture.bobKeyPair
    private val dApp = TonV2Fixture.dApps().first().copy(clientId = hex(dAppKeys.publicKey))
    private val request = SendRequestEntity(JSONObject(), "request-1", dApp.uniqueId)

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun approve_bridgeFailsAtFirst_repeatsTheSameBytesUntilTaken() = runTest {
        enqueue(500, 500, 200)

        assertTrue(kit().approve(request, dApp, "signed-boc"))

        val answers = List(server.requestCount) { server.takeRequest().body.readUtf8() }
        assertEquals(3, answers.size)
        assertEquals(1, answers.distinct().size)
        assertEquals(6_000L, currentTime)
        val answer = decrypted(answers.first())
        assertEquals("request-1", answer.getString("id"))
        assertEquals("signed-boc", answer.getString("result"))
    }

    @Test
    fun approve_bridgeNeverTakesTheAnswer_returnsFalseAfterFiveAttempts() = runTest {
        enqueue(500, 500, 500, 500, 500, 500)

        assertFalse(kit().approve(request, dApp, "signed-boc"))

        assertEquals(5, server.requestCount)
        assertEquals(12_000L, currentTime)
    }

    @Test
    fun approve_dAppReconnectedMeanwhile_answersTheSessionThatAsked() = runTest {
        enqueue(200)
        val reconnected = dApp.copy(clientId = "c3".repeat(32))

        assertTrue(kit(reconnected).approve(request, dApp, "signed-boc"))

        assertEquals(dApp.clientId, server.takeRequest().requestUrl?.queryParameter("to"))
    }

    @Test
    fun rejectAndBadRequest_bridgeFails_areNotRepeated() = runTest {
        enqueue(500, 500, 500)
        val kit = kit()

        kit.reject(request)
        kit.badRequest(request)

        assertEquals(2, server.requestCount)
        assertEquals(0L, currentTime)
    }

    private fun kit(connected: DAppEntity = dApp) =
        tonConnectKit(MutableStateFlow(listOf(connected)), server.url("/bridge").toString())

    private fun enqueue(vararg codes: Int) = codes.forEach { server.enqueue(MockResponse().setResponseCode(it)) }

    private fun decrypted(answer: String) =
        JSONObject(CryptoBox.decrypt(answer.base64(), dApp.keyPair.publicKey, dAppKeys.privateKey).decodeToString())
}
