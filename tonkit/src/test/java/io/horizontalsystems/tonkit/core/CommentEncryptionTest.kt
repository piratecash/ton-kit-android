package io.horizontalsystems.tonkit.core

import com.tonapps.security.hex
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.models.EncryptedComment
import io.horizontalsystems.tonkit.models.RecipientCommentKey
import io.tonapi.infrastructure.ClientException
import kotlinx.coroutines.runBlocking
import kotlinx.io.bytestring.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ton.cell.Cell
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.kotlin.crypto.PublicKeyEd25519
import java.io.IOException

class CommentEncryptionTest {
    private val senderKey = PrivateKeyEd25519(ByteArray(32) { 1 })
    private val recipientKey = PrivateKeyEd25519(ByteArray(32) { 2 })
    private val senderAddress = Address.parse("0:" + "11".repeat(32))
    private val lowOrderKey = PublicKeyEd25519(ByteString(*ByteArray(32).also { it[0] = 1 }))

    @Test
    fun decrypt_recipientReadsIncomingComment_returnsText() {
        val comment = encrypt("Привет, TON")

        assertEquals("Привет, TON", CommentEncryption.decrypt(comment, recipientKey, senderAddress))
    }

    @Test
    fun decrypt_senderReadsOwnOutgoingComment_returnsText() {
        val comment = encrypt("hello")

        assertEquals("hello", CommentEncryption.decrypt(comment, senderKey, senderAddress))
    }

    @Test
    fun encrypt_sameText_randomPrefixGivesDifferentCipherTextOfSameLength() {
        val first = encrypt("hello").cipherText
        val second = encrypt("hello").cipherText

        assertNotEquals(first, second)
        assertEquals(first.length, second.length)
    }

    @Test
    fun encrypt_120CyrillicChars_spansSnakeCellsAndRoundTrips() {
        val text = "Ж".repeat(120)

        val cell = CommentEncryption.encrypt(text, senderKey, recipientKey.publicKey(), senderAddress)

        assertTrue("payload continues in a ref", cell.refs.single().refs.isNotEmpty())
        assertEquals(text, CommentEncryption.decrypt(cell.toEncryptedComment(), recipientKey, senderAddress))
    }

    @Test
    fun encrypt_payload_startsWithEncryptedCommentOpCode() {
        val cell = CommentEncryption.encrypt("hi", senderKey, recipientKey.publicKey(), senderAddress)

        assertEquals(0x2167da4b, cell.beginParse().loadUInt(32).toInt())
    }

    @Test
    fun decrypt_otherSenderAddress_throws() {
        val comment = encrypt("hi")

        assertThrows(IllegalArgumentException::class.java) {
            CommentEncryption.decrypt(comment, recipientKey, Address.parse("0:" + "22".repeat(32)))
        }
    }

    @Test
    fun decrypt_tamperedCipherText_throws() {
        val comment = encrypt("hi")
        val lastByte = comment.cipherText.takeLast(2).toInt(16) xor 1
        val tampered = comment.copy(cipherText = comment.cipherText.dropLast(2) + "%02x".format(lastByte))

        assertThrows(IllegalArgumentException::class.java) {
            CommentEncryption.decrypt(tampered, recipientKey, senderAddress)
        }
    }

    @Test
    fun decrypt_unsupportedEncryptionType_throws() {
        val comment = encrypt("hi").copy(encryptionType = "other")

        assertThrows(IllegalArgumentException::class.java) {
            CommentEncryption.decrypt(comment, recipientKey, senderAddress)
        }
    }

    @Test
    fun encrypt_lowOrderRecipientKey_throws() {
        assertThrows(IllegalArgumentException::class.java) {
            CommentEncryption.encrypt("hi", senderKey, lowOrderKey, senderAddress)
        }
    }

    @Test
    fun decrypt_pubXorPointsToLowOrderKey_throws() {
        val pubXor = lowOrderKey.key.toByteArray().xor(recipientKey.publicKey().key.toByteArray())
        val comment = EncryptedComment("simple", hex(pubXor + ByteArray(32)))

        val error = assertThrows(IllegalArgumentException::class.java) {
            CommentEncryption.decrypt(comment, recipientKey, senderAddress)
        }
        assertEquals("Low-order public key", error.message)
    }

    @Test
    fun recipientCommentKey_validKey_available() = runBlocking {
        val key = recipientKey.publicKey()

        val result = lookup(FakeApi(publicKey = hex(key.key.toByteArray())))

        assertEquals(key.key, (result as RecipientCommentKey.Available).key.key)
    }

    @Test
    fun recipientCommentKey_notFound_notActivated() = runBlocking {
        assertEquals(RecipientCommentKey.NotActivated, lookup(FakeApi(publicKeyError = ClientException(statusCode = 404))))
    }

    @Test
    fun recipientCommentKey_otherClientError_unsupported() = runBlocking {
        assertEquals(RecipientCommentKey.Unsupported, lookup(FakeApi(publicKeyError = ClientException(statusCode = 400))))
    }

    @Test
    fun recipientCommentKey_undecodableKey_unsupported() = runBlocking {
        assertEquals(RecipientCommentKey.Unsupported, lookup(FakeApi(publicKey = "zz")))
        assertEquals(RecipientCommentKey.Unsupported, lookup(FakeApi(publicKey = "ab".repeat(31))))
    }

    @Test
    fun recipientCommentKey_lowOrderKey_unsupported() = runBlocking {
        val result = lookup(FakeApi(publicKey = hex(lowOrderKey.key.toByteArray())))

        assertEquals(RecipientCommentKey.Unsupported, result)
    }

    @Test
    fun recipientCommentKey_walletWithoutLocalKey_unsupportedWithoutRequest() = runBlocking {
        val api = FakeApi(throwOnAnyCall = IllegalStateException("no request expected"))

        assertEquals(RecipientCommentKey.Unsupported, TonKit.recipientCommentKey(api, senderAddress, null))
    }

    @Test
    fun recipientCommentKey_rateLimited_throws() {
        assertThrows(ClientException::class.java) {
            runBlocking { lookup(FakeApi(publicKeyError = ClientException(statusCode = 429))) }
        }
    }

    @Test
    fun recipientCommentKey_transportError_throws() {
        assertThrows(IOException::class.java) {
            runBlocking { lookup(FakeApi(publicKeyError = IOException("offline"))) }
        }
    }

    @Test
    fun commentPrivateKey_cardSigner_isNull() {
        val card = TonWallet.FullAccess(senderKey.publicKey(), DeviceOnlyHashSigner, TonWalletVersion.W5)

        assertNull(card.commentPrivateKey)
    }

    @Test
    fun commentPrivateKey_seedWallet_isTheSigningKey() {
        val wallet = TonWallet.Seed(ByteArray(32) { 1 }, TonWalletVersion.W5)

        assertEquals(senderKey.key, wallet.commentPrivateKey?.key)
    }

    private suspend fun lookup(api: FakeApi) = TonKit.recipientCommentKey(api, senderAddress, senderKey)

    private fun encrypt(text: String) =
        CommentEncryption.encrypt(text, senderKey, recipientKey.publicKey(), senderAddress).toEncryptedComment()

    private fun ByteArray.xor(other: ByteArray) = ByteArray(size) { (this[it].toInt() xor other[it].toInt()).toByte() }
}

/** The cipher text as TonAPI reports it: the snake payload without the op code, in hex. */
internal fun Cell.toEncryptedComment() =
    EncryptedComment("simple", snakeBytes().let { hex(it.copyOfRange(4, it.size)) })

internal fun Cell.snakeBytes(): ByteArray = bits.toByteArray() + (refs.singleOrNull()?.snakeBytes() ?: ByteArray(0))
