package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.TonTransferHelper
import com.tonapps.blockchain.ton.contract.HashSigner
import com.tonapps.blockchain.ton.extensions.base64
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.models.Network
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ton.bitstring.BitString
import org.ton.block.AddrStd
import org.ton.block.Coins
import org.ton.block.MsgAddressInt
import org.ton.boc.BagOfCells
import org.ton.cell.Cell
import org.ton.cell.buildCell
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.tlb.loadTlb
import java.math.BigInteger

class EncryptedCommentSendTest {
    private val wallet = TonWallet.Seed(ByteArray(32) { 7 }, TonWalletVersion.V4R2)
    private val walletAddress = wallet.address(Network.MainNet)
    private val recipientPrivateKey = PrivateKeyEd25519(ByteArray(32) { 9 })
    private val recipientKey = recipientPrivateKey.publicKey()
    private val recipient = FriendlyAddress(AddrStd.parse("0:" + "2f".repeat(32)), isBounceable = false)
    private val amount = TonKit.SendAmount.Amount(BigInteger.TEN)
    private val nft = Address.parse("0:" + "3c".repeat(32))
    private val jettonWallet = Address.parse("0:" + "4d".repeat(32))
    private val api = FakeApi(currentSeqno = listOf(3))
    private val sender = TransactionSender(api, wallet, Network.MainNet)
    private val builder = TonRawTransactionBuilder(api, wallet.walletEntity(Network.MainNet), null, wallet.commentPrivateKey)

    @Test
    fun tonTransfer_withRecipientKey_bodyIsEncryptedCommentRecipientCanRead() = runBlocking {
        val transfer = builder.tonTransfer(recipient, amount, "секрет", encryptCommentFor = recipientKey)

        val body = transfer.gift.messageData.body
        assertEquals(ENCRYPTED_COMMENT_OP, body.beginParse().loadUInt(32).toInt())
        assertEquals("секрет", decryptAsRecipient(body))
        assertNull("no plain device hint", transfer.comment)
    }

    @Test
    fun jettonTransfer_withRecipientKey_forwardPayloadIsEncryptedComment() = runBlocking {
        val transfer = builder.jettonTransfer(jettonWallet, recipient, BigInteger.ONE, "hi", encryptCommentFor = recipientKey)

        val body = transfer.gift.messageData.body.beginParse()
        assertEquals(0xf8a7ea5, body.loadUInt(32).toInt())
        body.loadUInt(64)
        body.loadTlb(Coins)
        body.loadTlb(MsgAddressInt)
        body.loadTlb(MsgAddressInt)
        body.loadBit()
        body.loadTlb(Coins)
        assertTrue(body.loadBit())
        assertEquals("hi", decryptAsRecipient(body.loadRef()))
    }

    @Test
    fun nftTransfer_withRecipientKey_forwardPayloadIsEncryptedComment() = runBlocking {
        val transfer = builder.nftTransfer(nft, recipient, "hi", encryptCommentFor = recipientKey)

        val body = transfer.gift.messageData.body.beginParse()
        assertEquals(0x5fcc3d14, body.loadUInt(32).toInt())
        body.loadUInt(64)
        body.loadTlb(MsgAddressInt)
        body.loadTlb(MsgAddressInt)
        body.loadBit()
        body.loadTlb(Coins)
        assertTrue(body.loadBit())
        assertEquals("hi", decryptAsRecipient(body.loadRef()))
    }

    @Test
    fun estimateFee_encryptedComment_emulatesMessageOfTheSentSize() = runBlocking {
        sender.estimateFee(recipient, amount, "hi")
        sender.estimateFee(recipient, amount, "hi", recipientKey)
        sender.send(recipient, amount, "hi", recipientKey)

        val (plainEstimate, encryptedEstimate) = api.estimatedBocs.map(::treeBits)
        assertEquals(encryptedEstimate, treeBits(api.sentBocs.single()))
        assertNotEquals(plainEstimate, encryptedEstimate)
    }

    @Test
    fun tonTransfer_blankCommentWithKey_sendsNoComment() = runBlocking {
        listOf("", " \t", "\u2003".repeat(120), " ".repeat(TonKit.MAX_COMMENT_BYTES + 1)).forEach { blank ->
            val body = builder.tonTransfer(recipient, amount, blank, encryptCommentFor = recipientKey).gift.messageData.body

            assertEquals(0, body.bits.size)
            assertTrue(body.refs.isEmpty())
        }
    }

    @Test
    fun transferEntityCopy_commentCleared_signsNoOldComment() = runBlocking {
        val transfer = builder.tonTransfer(recipient, amount, "invoice 42")
        val cleared = transfer.copy(comment = null).gift.messageData.body

        assertEquals(0, cleared.bits.size)
    }

    @Test
    fun tonTransfer_keyOnWalletWithoutPrivateKey_throwsCommentEncryptionUnavailable() {
        val card = TonWallet.FullAccess(wallet.publicKeyEd25519, ZeroSigner, TonWalletVersion.V4R2)
        val cardSender = TransactionSender(api, card, Network.MainNet)

        assertThrows(TonKit.WalletError.CommentEncryptionUnavailable::class.java) {
            runBlocking { cardSender.send(recipient, amount, "hi", recipientKey) }
        }
    }

    @Test
    fun tonTransfer_encryptedTextOverLimit_throwsInvalidComment() {
        assertThrows(TonKit.WalletError.InvalidComment::class.java) {
            runBlocking { builder.tonTransfer(recipient, amount, "a".repeat(961), encryptCommentFor = recipientKey) }
        }
    }

    @Test
    fun tonTransfer_longCyrillicPlainComment_bodyIsSnakeCommentWithAllBytes() = runBlocking {
        val text = "я".repeat(TonKit.MAX_COMMENT_BYTES / 2)
        val body = builder.tonTransfer(recipient, amount, text).gift.messageData.body

        assertEquals(text, body.snakeBytes().let { it.copyOfRange(4, it.size) }.decodeToString())
        assertEquals(0, body.beginParse().loadUInt(32).toInt())
        assertTrue(body.allCells().all { it.bits.size <= 1023 })
    }

    @Test
    fun text_commentOf123Bytes_isTheSingleCellAsBefore() {
        val bytes = "a".repeat(123).toByteArray()
        val single = buildCell { storeUInt(0, 32); storeBytes(bytes) }

        assertEquals(single, TonTransferHelper.text(bytes.decodeToString()))
    }

    @Test
    fun jettonTransfer_longPlainComment_forwardPayloadIsSnakeComment() = runBlocking {
        val text = "ж".repeat(200)
        val body = builder.jettonTransfer(jettonWallet, recipient, BigInteger.ONE, text).gift.messageData.body.beginParse()
        body.loadUInt(32 + 64)
        body.loadTlb(Coins)
        body.loadTlb(MsgAddressInt)
        body.loadTlb(MsgAddressInt)
        body.loadBit()
        body.loadTlb(Coins)
        assertTrue(body.loadBit())

        assertEquals(text, body.loadRef().snakeBytes().let { it.copyOfRange(4, it.size) }.decodeToString())
    }

    @Test
    fun tonTransfer_plainCommentOverLimit_throwsInvalidComment() {
        assertThrows(TonKit.WalletError.InvalidComment::class.java) {
            runBlocking { builder.tonTransfer(recipient, amount, "a".repeat(TonKit.MAX_COMMENT_BYTES + 1)) }
        }
    }

    @Test
    fun legacyCallShapes_nullCommentPositionally_sendPlainTransfers() = runBlocking {
        sender.estimateFee(recipient, TonKit.SendAmount.Max, null)
        sender.estimateFee(jettonWallet, recipient, BigInteger.ONE, null)
        sender.estimateFee(nft, recipient, null)
        sender.send(recipient, amount, null)
        sender.send(jettonWallet, recipient, BigInteger.ONE, null)
        sender.send(nft, recipient, null)
        sender.signedTonTransaction(recipient, amount, null)
        sender.signedJettonTransaction(jettonWallet, recipient, BigInteger.ONE, null)
        sender.signedTonTransaction(recipient, amount, null, 3, 100L, BigInteger.ONE)
        sender.signedJettonTransaction(jettonWallet, recipient, BigInteger.ONE, null, 3, 100L, BigInteger.ONE)

        assertEquals(3, api.sentBocs.size)
    }

    private fun decryptAsRecipient(payload: Cell) =
        CommentEncryption.decrypt(payload.toEncryptedComment(), recipientPrivateKey, walletAddress)

    private fun treeBits(boc: String): Int = BagOfCells(base64(boc)).first().totalBits()

    private fun Cell.totalBits(): Int = bits.size + refs.sumOf { it.totalBits() }

    private fun Cell.allCells(): List<Cell> = listOf(this) + refs.flatMap { it.allCells() }

    private object ZeroSigner : HashSigner {
        override fun sign(hash: BitString): BitString = BitString(ByteArray(64))
    }

    private companion object {
        const val ENCRYPTED_COMMENT_OP = 0x2167da4b
    }
}

/** Compile-time guard: the shapes app master calls must keep compiling without the new parameter. */
@Suppress("unused")
private suspend fun legacyTonKitCallShapes(kit: TonKit, recipient: FriendlyAddress, nft: Address, jetton: Address) {
    kit.estimateFee(recipient, TonKit.SendAmount.Max, null)
    kit.send(recipient, TonKit.SendAmount.Max, null)
    kit.send(jetton, recipient, BigInteger.ONE, null)
    kit.estimateFee(jettonWallet = jetton, recipient = recipient, amount = BigInteger.ONE, comment = null)
    kit.sendNftTransfer(nft, recipient, null)
    kit.estimateNftTransferFee(nft, recipient, null)
    kit.signedTonTransaction(
        recipient = recipient,
        amount = TonKit.SendAmount.Max,
        comment = null,
        seqno = 1,
        validUntil = 1L,
        fee = BigInteger.ONE,
    )
    kit.signedJettonTransaction(
        jettonWallet = jetton,
        recipient = recipient,
        amount = BigInteger.ONE,
        comment = null,
        seqno = 1,
        validUntil = 1L,
        fee = BigInteger.ONE,
    )
}
