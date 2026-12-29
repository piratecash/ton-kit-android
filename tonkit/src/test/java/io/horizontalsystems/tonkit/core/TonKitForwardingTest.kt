package io.horizontalsystems.tonkit.core

import co.touchlab.kermit.Logger
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.api.IApiListener
import io.horizontalsystems.tonkit.models.Network
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.math.BigInteger

/**
 * Guards what [TonKit] passes on unchanged: the network observer of [TonKit.buildOkHttpClient]
 * (without one OkHttp's default factory yields [EventListener.NONE]) and the messages it signs.
 */
class TonKitForwardingTest {

    private val recordingFactory = object : EventListener.Factory {
        override fun create(call: Call): EventListener = EventListener.NONE
    }

    private val logger = Logger.withTag("TonKitForwardingTest")

    @Test
    fun buildOkHttpClient_withFactory_attachesIt() {
        val client = TonKit.buildOkHttpClient(logger, emptyList(), recordingFactory)

        assertSame(recordingFactory, client.eventListenerFactory)
    }

    @Test
    fun buildOkHttpClient_withoutFactory_installsNoObserver() {
        val client = TonKit.buildOkHttpClient(logger, emptyList(), null)

        val call = client.newCall(Request.Builder().url("https://tonapi.io").build())
        assertSame(EventListener.NONE, client.eventListenerFactory.create(call))
    }

    @Test
    fun signTransfer_thenSend_sendsExactlyTheSignedMessages() = runBlocking {
        val kit = kit(TransactionSender(api, wallet, Network.MainNet))
        val ton = kit.signTonTransfer(recipient, TonKit.SendAmount.Amount(BigInteger.TEN), "memo")
        val jetton = kit.signJettonTransfer(kit.receiveAddress, recipient, BigInteger.TEN, "memo", seqno = 9)
        assertTrue(api.sentBocs.isEmpty())

        kit.send(ton.boc)
        kit.send(jetton.boc)

        assertEquals(listOf(ton.boc, jetton.boc), api.sentBocs)
        assertEquals(api.sentBocs.map(::messageHash), listOf(ton.messageHash, jetton.messageHash))
    }

    @Test
    fun signMessage_returnsWhatSignReturnsWithItsHash() = runBlocking {
        val kit = kit(TransactionSender(api, wallet, Network.MainNet))
        val message = JSONObject().put("address", RawMessageTestHelper.senderAddress).put("amount", "100")
        val request = SendRequestEntity(JSONObject().put("messages", JSONArray(listOf(message))), "id", "dapp")

        val signed = kit.signMessage(request, wallet, seqno = 9)

        assertEquals(kit.sign(request, wallet, seqno = 9), signed.boc)
        assertEquals(messageHash(signed.boc), signed.messageHash)
    }

    @Test
    fun signTransfer_watchOnly_throws() {
        val kit = kit(transactionSender = null)

        assertThrows(TonKit.WalletError.WatchOnly::class.java) {
            runBlocking { kit.signTonTransfer(recipient, TonKit.SendAmount.Max, null) }
        }
        assertThrows(TonKit.WalletError.WatchOnly::class.java) {
            runBlocking { kit.signJettonTransfer(kit.receiveAddress, recipient, BigInteger.TEN, null) }
        }
    }

    private val api = FakeApi(currentSeqno = listOf(3))
    private val wallet = TonWallet.Seed(ByteArray(32) { 7 }, TonWalletVersion.W5)
    private val recipient = FriendlyAddress.parse(RawMessageTestHelper.senderAddress)

    private fun messageHash(boc: String) = RawMessageUtils.decode(boc.base64()).messageHash

    private fun kit(transactionSender: TransactionSender?): TonKit {
        val address = wallet.address(Network.MainNet)
        return TonKit(
            address = address,
            apiListener = unused<IApiListener>(),
            accountManager = AccountManager(address, api, unused(), null, logger),
            jettonManager = JettonManager(address, api, unused(), emptyList(), logger),
            eventManager = EventManager(address, api, unused(), logger),
            transactionSender = transactionSender,
            rawMessageBroadcaster = RawMessageBroadcaster(api, unused()),
            network = Network.MainNet,
            transactionSigner = TransactionSigner(fakeTonApi(seqno = null, rawTime = 1_893_455_000)),
            api = api,
        )
    }

    private inline fun <reified T> unused(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("Unexpected ${method.name}")
        } as T
}
