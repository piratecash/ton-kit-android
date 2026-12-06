package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.blockchain.ton.extensions.toByteArray
import com.tonapps.icu.Coins
import com.tonapps.tonkeeper.core.entities.TransferEntity
import com.tonapps.wallet.api.entity.BalanceEntity
import com.tonapps.wallet.data.account.entities.WalletEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.models.SignedRawTonTransaction
import io.horizontalsystems.tonkit.models.TonFeeEstimate
import io.tonapi.models.EmulateMessageToWalletRequestParamsInner
import org.ton.cell.Cell
import org.ton.contract.wallet.WalletTransfer
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.kotlin.crypto.PublicKeyEd25519
import java.math.BigInteger

internal class TonRawTransactionBuilder(
    private val api: IApi,
    private val wallet: WalletEntity,
    private val deviceSigner: TonTransactionDeviceSigner? = null,
    private val commentPrivateKey: PrivateKeyEd25519? = null,
) {
    val sender = wallet.senderAddress

    suspend fun tonTransfer(
        recipient: FriendlyAddress,
        amount: TonKit.SendAmount,
        comment: String?,
        seqno: Int? = null,
        validUntil: Long? = null,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TransferEntity {
        val amountData = amount.data()

        return transfer(
            value = amountData.value,
            isMax = amountData.isMax,
            recipient = recipient,
            comment = comment,
            encryptCommentFor = encryptCommentFor,
            walletAddress = sender.toRaw(),
            isTon = true,
            seqno = seqno,
            validUntil = validUntil,
        )
    }

    suspend fun jettonTransfer(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        seqno: Int? = null,
        validUntil: Long? = null,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TransferEntity {
        return transfer(
            value = amount,
            isMax = false,
            recipient = recipient,
            comment = comment,
            encryptCommentFor = encryptCommentFor,
            walletAddress = jettonWallet.toRaw(),
            isTon = false,
            seqno = seqno,
            validUntil = validUntil,
        )
    }

    suspend fun nftTransfer(
        nft: Address,
        recipient: FriendlyAddress,
        comment: String?,
        seqno: Int? = null,
        validUntil: Long? = null,
        encryptCommentFor: PublicKeyEd25519? = null,
    ): TransferEntity {
        return transfer(
            value = BigInteger.valueOf(NFT_TRANSFER_ATTACHED),
            isMax = false,
            recipient = recipient,
            comment = comment,
            encryptCommentFor = encryptCommentFor,
            walletAddress = sender.toRaw(),
            isTon = true,
            seqno = seqno,
            validUntil = validUntil,
            nftAddress = nft.toRaw(),
            // The message goes to the NFT contract, not the recipient: a failure must bounce the TON back.
            bounceable = true,
        )
    }

    suspend fun estimateFee(transfer: TransferEntity): TonFeeEstimate {
        val nft = transfer.nftAddress?.let { NftTransfer(Address.parse(it), Address(transfer.destination)) }
        return estimateFee(transfer.toSignedMessage(true), listOf(transfer.gift), nft)
    }

    suspend fun estimateFee(transfers: List<WalletTransfer>): TonFeeEstimate {
        val seqno = api.getAccountSeqno(sender)
        val message = wallet.signedMessage(seqno, safeTimeout(), transfers, useEmptySigner = true)
        return estimateFee(message, transfers)
    }

    private suspend fun estimateFee(
        message: Cell,
        transfers: List<WalletTransfer>,
        nft: NftTransfer? = null,
    ): TonFeeEstimate {
        val attached = transfers.sumOf { BigInteger.valueOf(it.coins.coins.amount.toLong()) }
        // Headroom over the attached value, so the emulated wallet is never underfunded.
        val balance = attached + BigInteger.valueOf(EMULATED_BALANCE)
        val params = listOf(EmulateMessageToWalletRequestParamsInner(sender.toRaw(), balance.toLongExact()))
        val emulated = api.estimateFee(message.base64(), params)

        val fee = if (nft != null) emulated.traceFees else emulated.totalFees
        return TonFeeEstimate(
            fee = fee,
            totalDebit = emulated.grossFee + attached,
            nftNotTransferred = nft != null && !emulated.trace.deliversNft(nft.item, sender, nft.recipient),
        )
    }

    suspend fun signedTransaction(transfer: TransferEntity, fee: BigInteger): SignedRawTonTransaction {
        val signed = signedTransaction(transfer)
        return SignedRawTonTransaction(
            raw = signed.raw,
            bocBase64 = signed.bocBase64,
            messageHash = signed.messageHash,
            fee = fee,
            validUntil = signed.validUntil,
            senderAddress = signed.senderAddress,
            seqno = signed.seqno,
        )
    }

    suspend fun signedTransaction(transfer: TransferEntity): BuiltRawTonTransaction {
        val message = deviceSigner?.signedMessage(transfer.contract, transfer.ledgerTransaction)
            ?: transfer.toSignedMessage(false)
        val decoded = RawMessageUtils.decode(message.toByteArray())

        return BuiltRawTonTransaction(
            raw = decoded.raw,
            bocBase64 = decoded.bocBase64,
            messageHash = decoded.messageHash,
            validUntil = transfer.validUntil,
            senderAddress = sender.toRaw(),
            seqno = transfer.seqno,
        )
    }

    private suspend fun transfer(
        value: BigInteger,
        isMax: Boolean,
        recipient: FriendlyAddress,
        comment: String?,
        encryptCommentFor: PublicKeyEd25519?,
        walletAddress: String,
        isTon: Boolean,
        seqno: Int? = null,
        validUntil: Long? = null,
        nftAddress: String? = null,
        bounceable: Boolean = recipient.isBounceable,
    ): TransferEntity {
        // Explicit seqno/validUntil enable offline building: with both provided
        // no network call is made on this path.
        val resolvedSeqno = seqno ?: api.getAccountSeqno(sender)
        val resolvedValidUntil = validUntil ?: safeTimeout()

        return TransferEntity.Builder(wallet)
            .setSeqno(resolvedSeqno)
            .setAmount(Coins.of(value.toBigDecimal(Coins.DEFAULT_DECIMALS)))
            .setMax(isMax)
            .setDestination(recipient.addrStd)
            .setBounceable(bounceable)
            .setComment(comment, encryptCommentFor)
            .setValidUntil(resolvedValidUntil)
            .setToken(BalanceEntity(isTon, walletAddress))
            .apply { nftAddress?.let { setNftAddress(it) } }
            .build()
    }

    private fun TransferEntity.Builder.setComment(comment: String?, encryptFor: PublicKeyEd25519?) =
        when {
            encryptFor == null -> setComment(comment?.withinCommentLimit())
            comment.isNullOrBlank() -> setComment(null)
            else -> setEncryptedComment(encryptedComment(comment.withinCommentLimit(), encryptFor))
        }

    private fun String.withinCommentLimit() =
        also { if (toByteArray().size > TonKit.MAX_COMMENT_BYTES) throw TonKit.WalletError.InvalidComment }

    private fun encryptedComment(comment: String, recipientKey: PublicKeyEd25519): Cell {
        val privateKey = commentPrivateKey ?: throw TonKit.WalletError.CommentEncryptionUnavailable
        return CommentEncryption.encrypt(comment, privateKey, recipientKey, sender)
    }

    private suspend fun safeTimeout(ttl: Long = DEFAULT_TTL_SECONDS): Long {
        return try {
            api.getRawTime() + ttl
        } catch (error: Throwable) {
            System.currentTimeMillis() / MILLIS_IN_SECOND + ttl
        }
    }

    // BigInteger.longValueExact() exists on Android only from API 31.
    private fun BigInteger.toLongExact(): Long {
        if (bitLength() >= Long.SIZE_BITS) throw ArithmeticException("BigInteger out of long range")
        return toLong()
    }

    private fun TonKit.SendAmount.data(): AmountData {
        return when (this) {
            is TonKit.SendAmount.Amount -> AmountData(value, false)
            TonKit.SendAmount.Max -> AmountData(BigInteger.ZERO, true)
        }
    }

    private data class AmountData(
        val value: BigInteger,
        val isMax: Boolean,
    )

    private class NftTransfer(val item: Address, val recipient: Address)

    companion object {
        private const val DEFAULT_TTL_SECONDS = 5 * 60L
        private const val MILLIS_IN_SECOND = 1000L
        private const val EMULATED_BALANCE = 1_000_000_000L
        private const val NFT_TRANSFER_ATTACHED = 50_000_000L
    }
}

internal data class BuiltRawTonTransaction(
    val raw: ByteArray,
    val bocBase64: String,
    val messageHash: String,
    val validUntil: Long,
    val senderAddress: String,
    val seqno: Int,
)
