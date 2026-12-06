package io.horizontalsystems.tonkit.core

import com.tonapps.security.Security
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.models.EncryptedComment
import kotlinx.io.bytestring.ByteString
import org.ton.cell.Cell
import org.ton.cell.CellBuilder
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.kotlin.crypto.PublicKeyEd25519
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.xor

/** The TON "simple" encrypted comment (op 0x2167da4b), ported from Tonkeeper's CommentEncryption. */
internal object CommentEncryption {
    private val OP_CODE = byteArrayOf(0x21, 0x67, 0xda.toByte(), 0x4b)
    private const val SIMPLE_ENCRYPTION = "simple"
    private const val ROOT_CELL_BYTE_LENGTH = 35 + 4
    private const val CELL_BYTE_LENGTH = 127
    private const val MAX_CELL_COUNT = 16
    private const val KEY_SIZE = 32
    private const val BLOCK_SIZE = 16
    private const val MIN_PADDING = 16

    fun encrypt(
        text: String,
        senderKey: PrivateKeyEd25519,
        recipientKey: PublicKeyEd25519,
        senderAddress: Address,
    ): Cell {
        require(text.isNotEmpty()) { "Empty comment" }
        val data = text.toByteArray()
        val prefixed = randomPrefix(data.size) + data
        val encrypted = encryptWithPrefix(prefixed, sharedSecret(senderKey, recipientKey), salt(senderAddress))
        val pubXor = recipientKey.bytes() xor senderKey.publicKey().bytes()
        return snakeCell(OP_CODE + pubXor + encrypted)
    }

    /** The sender salt makes it work for either side of the transfer: pub_xor yields the other party's key. */
    fun decrypt(comment: EncryptedComment, myKey: PrivateKeyEd25519, senderAddress: Address): String {
        require(comment.encryptionType == SIMPLE_ENCRYPTION) { "Unsupported encryption ${comment.encryptionType}" }
        val cipherText = comment.cipherText.hexToByteArray()
        val myPublicKey = myKey.publicKey().bytes()
        val peerKey = PublicKeyEd25519(ByteString(cipherText.copyOfRange(0, KEY_SIZE) xor myPublicKey))
        val encrypted = cipherText.copyOfRange(KEY_SIZE, cipherText.size)
        require(encrypted.size >= BLOCK_SIZE && encrypted.size % BLOCK_SIZE == 0) { "Invalid cipher text size" }

        val msgKey = encrypted.copyOfRange(0, BLOCK_SIZE)
        val decrypted = aesCbc(Cipher.DECRYPT_MODE, hmacSha512(sharedSecret(myKey, peerKey), msgKey))
            .doFinal(encrypted, BLOCK_SIZE, encrypted.size - BLOCK_SIZE)
        require(hmacSha512(salt(senderAddress), decrypted).copyOf(BLOCK_SIZE).contentEquals(msgKey)) { "Hash mismatch" }

        val prefixLength = decrypted[0].toInt()
        require(prefixLength in MIN_PADDING..decrypted.size) { "Invalid prefix size" }
        return decrypted.copyOfRange(prefixLength, decrypted.size).decodeToString()
    }

    /** Rejects a low-order peer point: an all-zero secret would make the ciphertext readable by anyone. */
    fun sharedSecret(privateKey: PrivateKeyEd25519, publicKey: PublicKeyEd25519): ByteArray {
        require(publicKey.key.size == KEY_SIZE) { "Invalid public key size" }
        return privateKey.computeSharedSecret(publicKey).also { secret ->
            require(secret.any { it != 0.toByte() }) { "Low-order public key" }
        }
    }

    private fun encryptWithPrefix(data: ByteArray, sharedSecret: ByteArray, salt: ByteArray): ByteArray {
        val msgKey = hmacSha512(salt, data).copyOf(BLOCK_SIZE)
        return msgKey + aesCbc(Cipher.ENCRYPT_MODE, hmacSha512(sharedSecret, msgKey)).doFinal(data)
    }

    private fun randomPrefix(dataLength: Int): ByteArray {
        val prefixLength = ((MIN_PADDING + BLOCK_SIZE - 1 + dataLength) and -BLOCK_SIZE) - dataLength
        return Security.randomBytes(prefixLength).also { it[0] = prefixLength.toByte() }
    }

    private fun salt(senderAddress: Address) = senderAddress.toUserFriendly(bounceable = true).toByteArray()

    private fun snakeCell(bytes: ByteArray): Cell {
        val rest = bytes.copyOfRange(ROOT_CELL_BYTE_LENGTH, bytes.size)
        require((rest.size + CELL_BYTE_LENGTH - 1) / CELL_BYTE_LENGTH <= MAX_CELL_COUNT) { "Text too long" }
        return CellBuilder.beginCell()
            .storeBytes(bytes.copyOf(ROOT_CELL_BYTE_LENGTH))
            .storeRef(deepRef(rest))
            .endCell()
    }

    private fun deepRef(bytes: ByteArray): Cell {
        val builder = CellBuilder.beginCell().storeBytes(bytes.copyOf(minOf(bytes.size, CELL_BYTE_LENGTH)))
        if (bytes.size > CELL_BYTE_LENGTH) {
            builder.storeRef(deepRef(bytes.copyOfRange(CELL_BYTE_LENGTH, bytes.size)))
        }
        return builder.endCell()
    }

    private fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(key, "HmacSHA512")) }.doFinal(data)

    private fun aesCbc(mode: Int, hash: ByteArray): Cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
        val iv = IvParameterSpec(hash.copyOfRange(KEY_SIZE, KEY_SIZE + BLOCK_SIZE))
        init(mode, SecretKeySpec(hash.copyOf(KEY_SIZE), "AES"), iv)
    }

    private fun PublicKeyEd25519.bytes() = key.toByteArray()

    private infix fun ByteArray.xor(other: ByteArray) = ByteArray(size) { this[it] xor other[it] }
}
