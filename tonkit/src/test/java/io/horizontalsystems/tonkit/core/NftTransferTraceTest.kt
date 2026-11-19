package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.contract.HashSigner
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.models.TonFeeEstimate
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ton.bitstring.BitString
import org.ton.block.AddrStd
import org.ton.kotlin.crypto.PublicKeyEd25519

// Fixtures are live /v2/wallet/emulate answers: "trap" is NFT #1148 of collection 0:f50b6be4…, which keeps itself
// and the attached TON on nft_transfer; "honest" is a regular TEP-62 item.
class NftTransferTraceTest {

    @Test
    fun estimateFee_trapNftTransfer_flagsNotTransferred() = runBlocking {
        assertEquals(
            TonFeeEstimate(6_879_778.toBigInteger(), 50_536_870.toBigInteger(), nftNotTransferred = true),
            trapEstimate("nft-transfer-trap", TRAP_RECIPIENT),
        )
    }

    @Test
    fun estimateFee_trapNftBurn_flagsNotTransferred() = runBlocking {
        assertEquals(
            TonFeeEstimate(6_882_716.toBigInteger(), 50_536_919.toBigInteger(), nftNotTransferred = true),
            trapEstimate("nft-burn-trap", BURN_ADDRESS),
        )
    }

    @Test
    fun estimateFee_honestNftTransfer_doesNotFlag() = runBlocking {
        assertEquals(
            TonFeeEstimate(1_217_556.toBigInteger(), 50_572_529.toBigInteger(), nftNotTransferred = false),
            honestEstimate(fixture("nft-transfer-honest"), HONEST_RECIPIENT),
        )
    }

    @Test
    fun estimateFee_honestNftBurn_doesNotFlag() = runBlocking {
        assertEquals(
            TonFeeEstimate(1_216_482.toBigInteger(), 50_572_569.toBigInteger(), nftNotTransferred = false),
            honestEstimate(fixture("nft-burn-honest"), BURN_ADDRESS),
        )
    }

    @Test
    fun estimateFee_itemOnlyRefundsSender_flagsNotTransferred() = runBlocking {
        val trace = honestTransfer { item -> item.removeChildren { it.op() == OP_OWNERSHIP_ASSIGNED } }

        assertTrue(honestEstimate(trace, HONEST_RECIPIENT).nftNotTransferred)
    }

    @Test
    fun estimateFee_itemAlsoMessagesThirdAddress_flagsNotTransferred() = runBlocking {
        val trace = honestTransfer { item ->
            val extra = JSONObject(item.children().getJSONObject(0).toString())
            extra.transaction().getJSONObject("account").put("address", "0:" + "77".repeat(32))
            item.children().put(extra)
        }

        assertTrue(honestEstimate(trace, HONEST_RECIPIENT).nftNotTransferred)
    }

    @Test
    fun estimateFee_traceWithoutItem_flagsNotTransferred() = runBlocking {
        val trace = honestTransfer { item ->
            item.transaction().getJSONObject("account").put("address", "0:" + "88".repeat(32))
        }

        assertTrue(honestEstimate(trace, HONEST_RECIPIENT).nftNotTransferred)
    }

    @Test
    fun estimateFee_recipientDeploysOnReceipt_doesNotFlag() = runBlocking {
        val trace = honestTransfer { item ->
            val recipientNode = item.children().objects().first { it.op() == OP_OWNERSHIP_ASSIGNED }
            val deployed = JSONObject(recipientNode.toString())
            deployed.transaction().put("orig_status", "nonexist").put("end_status", "active")
                .getJSONObject("account").put("address", "0:" + "99".repeat(32))
            recipientNode.put("children", JSONArray().put(deployed))
        }

        assertFalse(honestEstimate(trace, HONEST_RECIPIENT).nftNotTransferred)
    }

    @Test
    fun estimateFee_coinTransferOnTrapTrace_doesNotFlag() = runBlocking {
        val estimate = sender(fixture("nft-transfer-trap"), TRAP_WALLET_KEY)
            .estimateFee(friendly(TRAP_RECIPIENT), TonKit.SendAmount.Amount(1_000_000.toBigInteger()), null)

        assertFalse(estimate.nftNotTransferred)
    }

    private suspend fun trapEstimate(name: String, recipient: String) =
        sender(fixture(name), TRAP_WALLET_KEY).estimateFee(Address.parse(TRAP_NFT), friendly(recipient), null)

    private suspend fun honestEstimate(trace: String, recipient: String) =
        sender(trace, HONEST_WALLET_KEY).estimateFee(Address.parse(HONEST_NFT), friendly(recipient), null)

    private fun honestTransfer(edit: (item: JSONObject) -> Unit): String {
        val root = JSONObject(fixture("nft-transfer-honest"))
        edit(root.getJSONObject("trace").children().getJSONObject(0))
        return root.toString()
    }

    private fun sender(trace: String, publicKeyHex: String): TransactionSender {
        val publicKey = PublicKeyEd25519(ByteString(*publicKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
        val wallet = TonWallet.FullAccess(publicKey, failingSigner, TonWalletVersion.V4R2)
        return TransactionSender(fakeTonApi(SEQNO, RAW_TIME, trace), wallet, Network.MainNet)
    }

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/$name.json")) { "No fixture $name" }
            .bufferedReader().use { it.readText() }

    private fun friendly(raw: String) = FriendlyAddress(AddrStd.parse(raw), isBounceable = false)

    private fun JSONObject.transaction(): JSONObject = getJSONObject("transaction")

    private fun JSONObject.children(): JSONArray = getJSONArray("children")

    private fun JSONObject.op(): String? = transaction().optJSONObject("in_msg")?.optString("op_code")

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun JSONObject.removeChildren(predicate: (JSONObject) -> Boolean) {
        put("children", JSONArray(children().objects().filterNot(predicate)))
    }

    private val failingSigner = object : HashSigner {
        override fun sign(hash: BitString): BitString = error("estimate must not sign")
    }

    private companion object {
        const val SEQNO = 5
        const val RAW_TIME = 1_893_455_000
        const val OP_OWNERSHIP_ASSIGNED = "0x05138d91"
        const val TRAP_WALLET_KEY = "66cc182b4cebea016d6c23733b6463f5c5aaab78eabd1db5adaaea8aa6befd71"
        const val TRAP_NFT = "0:4d10e55bb7abeea044365ea5bc1abd9f257ce3372fde071ea5049988dd34a5fe"
        const val TRAP_RECIPIENT = "0:9ba9385db2c06e3de5d838fe4a987798241e9b1554c3f7594a38357e40ef3a0d"
        const val HONEST_WALLET_KEY = "35384e9c366d593efc5ca6cb377b299ee83a5573d8a9fca73b0aabefc03bfaf4"
        const val HONEST_NFT = "0:6a1c65ced9769d8737bdc42f4fea87d4b14fc1280b2937994c7bde7155117fa2"
        const val HONEST_RECIPIENT = "0:da88e4654855fdd33af0495de316d1bb980140d1e72f15c1fb01bde7e66e1ea4"
        const val BURN_ADDRESS = "0:0000000000000000000000000000000000000000000000000000000000000000"
    }
}
