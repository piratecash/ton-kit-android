package com.tonapps.tonkeeper.core.entities

import com.tonapps.blockchain.ton.TonSendMode
import com.tonapps.blockchain.ton.TonTransferHelper
import com.tonapps.blockchain.ton.contract.BaseWalletContract
import com.tonapps.blockchain.ton.contract.MessageType
import com.tonapps.extensions.toByteArray
import com.tonapps.blockchain.ton.extensions.sign
import com.tonapps.icu.Coins
import com.tonapps.ledger.ton.TonPayloadFormat
import com.tonapps.ledger.ton.Transaction
import com.tonapps.ledger.ton.TransactionBuilder
import com.tonapps.ledger.ton.commentHint
import com.tonapps.ledger.ton.deviceTimeout
import com.tonapps.security.Security
import com.tonapps.security.hex
import com.tonapps.wallet.api.entity.BalanceEntity
import com.tonapps.wallet.data.account.entities.WalletEntity
import org.ton.kotlin.crypto.PrivateKeyEd25519
import org.ton.bitstring.BitString
import org.ton.block.AddrStd
import org.ton.block.StateInit
import org.ton.cell.Cell
import org.ton.contract.wallet.MessageData
import org.ton.contract.wallet.WalletTransfer
import org.ton.contract.wallet.WalletTransferBuilder
import org.ton.tlb.CellRef
import java.math.BigInteger

data class TransferEntity(
    val wallet: WalletEntity,
    val token: BalanceEntity,
    val destination: AddrStd,
    val amount: Coins,
    val max: Boolean,
    val seqno: Int,
    val validUntil: Long,
    val bounceable: Boolean,
    val comment: String?,
    val nftAddress: String? = null,
    // One per transfer: the signed body and the device hint must carry the same id.
    val queryId: BigInteger = newWalletQueryId(),
    val encryptedComment: Cell? = null,
) {

    private val payload: Cell?
        get() = encryptedComment ?: TonTransferHelper.text(comment)

    val contract: BaseWalletContract
        get() = wallet.contract

    val isTon: Boolean
        get() = token.isTon

    val isNft: Boolean
        get() = nftAddress != null

    val stateInit: StateInit?
        get() = if (seqno == 0) contract.stateInit else null

    val sendMode: Int
        get() {
            return if (max && isTon) TonSendMode.CARRY_ALL_REMAINING_BALANCE.value else (TonSendMode.PAY_GAS_SEPARATELY.value + TonSendMode.IGNORE_ERRORS.value)
        }

    private val coins: org.ton.block.Coins
        get() {
            return org.ton.block.Coins.ofNano(amount.toLong())
        }


    internal val gift: WalletTransfer by lazy {
        val builder = WalletTransferBuilder()
        builder.bounceable = bounceable
        builder.sendMode = sendMode
        val messageBody = body() ?: Cell.empty()
        val stateInitRef = stateInit?.let { CellRef(it, StateInit) }
        builder.messageData = MessageData.raw(messageBody, stateInitRef)
        if (isNft) {
            builder.coins = coins
            builder.destination = AddrStd.parse(nftAddress!!)
        } else if (!isTon) {
            builder.coins = TRANSFER_PRICE
            builder.destination = AddrStd.parse(token.walletAddress)
        } else {
            builder.coins = coins
            builder.destination = destination
        }
        builder.build()
    }

    private val gifts: Array<WalletTransfer> by lazy {
        arrayOf(gift)
    }

    val unsignedBody: Cell by lazy {
        contract.createTransferUnsignedBody(
            validUntil = validUntil,
            seqno = seqno,
            messageType = MessageType.External,
            gifts = gifts
        )
    }

    val ledgerTransaction: Transaction by lazy {
        val builder = TransactionBuilder()
        if (isNft) {
            builder.setCoins(coins)
            builder.setDestination(AddrStd.parse(nftAddress!!))
            builder.setPayload(
                TonPayloadFormat.NftTransfer(
                    queryId = queryId,
                    newOwnerAddress = destination,
                    excessesAddress = contract.address,
                    forwardPayload = payload,
                    forwardAmount = org.ton.block.Coins.ofNano(1L),
                    customPayload = null
                )
            )
        } else if (!isTon) {
            builder.setCoins(TRANSFER_PRICE)
            builder.setDestination(AddrStd.parse(token.walletAddress))
            builder.setPayload(
                TonPayloadFormat.JettonTransfer(
                    queryId = queryId,
                    coins = coins,
                    receiverAddress = destination,
                    excessesAddress = contract.address,
                    forwardPayload = payload,
                    forwardAmount = org.ton.block.Coins.ofNano(1L),
                    customPayload = null
                )
            )
        } else {
            builder.setCoins(coins)
            builder.setDestination(destination)
            if (!comment.isNullOrEmpty()) {
                builder.setPayload(commentHint(comment))
            }
        }
        builder.setBody(body())
        builder.setSendMode(sendMode)
        builder.setSeqno(seqno)
        builder.setTimeout(deviceTimeout(seqno, validUntil))
        builder.setBounceable(bounceable)
        builder.setStateInit(stateInit)
        builder.build()
    }

    fun signedHash(privateKey: PrivateKeyEd25519): BitString {
        return BitString(privateKey.sign(unsignedBody.hash()))
    }

    fun messageBodyWithSign(signature: BitString): Cell {
        return contract.signedBody(signature, unsignedBody)
    }

    fun transferMessage(signature: BitString): Cell {
        val signedBody = messageBodyWithSign(signature)
        return contract.createTransferMessageCell(contract.address, seqno, signedBody)
    }

    fun transferMessage(signedBody: Cell): Cell {
        return contract.createTransferMessageCell(contract.address, seqno, signedBody)
    }

    private fun body(): Cell? {
        if (isNft) {
            return nftBody()
        } else if (!isTon) {
            return jettonBody()
        }
        return payload
    }

    private fun jettonBody(): Cell {
        return TonTransferHelper.jetton(
            coins = coins,
            toAddress = destination,
            responseAddress = contract.address,
            queryId = queryId,
            body = payload,
        )
    }

    private fun nftBody(): Cell {
        return TonTransferHelper.nft(
            newOwnerAddress = destination,
            excessesAddress = contract.address,
            queryId = queryId,
            body = payload,
        )
    }

    fun toSignedMessage(useEmptySigner: Boolean): Cell {
        return contract.createTransferMessageCellFromUnsignedBody(
            address = contract.address,
            useEmptySigner = useEmptySigner,
            seqno = seqno,
            unsignedBody = unsignedBody,
        )
    }

    class Builder(private val wallet: WalletEntity) {
        private var token: BalanceEntity? = null
        private var destination: AddrStd? = null
        private var amount: Coins? = null
        private var max: Boolean = false
        private var seqno: Int? = null
        private var validUntil: Long? = null
        private var bounceable: Boolean = false
        private var comment: String? = null
        private var encryptedComment: Cell? = null
        private var nftAddress: String? = null

        fun setNftAddress(nftAddress: String) = apply { this.nftAddress = nftAddress }

        fun setToken(token: BalanceEntity) = apply { this.token = token }

        fun setDestination(destination: AddrStd) = apply { this.destination = destination }

        fun setDestination(destination: String) = setDestination(AddrStd.parse(destination))

        fun setAmount(amount: Coins) = apply { this.amount = amount }

        fun setMax(max: Boolean = true) = apply { this.max = max }

        fun setSeqno(seqno: Int) = apply { this.seqno = seqno }

        fun setValidUntil(validUntil: Long) = apply { this.validUntil = validUntil }

        fun setBounceable(bounceable: Boolean = false) = apply { this.bounceable = bounceable }

        fun setComment(comment: String?) = apply {
            this.comment = comment
            this.encryptedComment = null
        }

        fun setEncryptedComment(payload: Cell) = apply {
            this.comment = null
            this.encryptedComment = payload
        }

        fun build(): TransferEntity {
            val token = token ?: throw IllegalArgumentException("Token is not set")
            val destination = destination ?: throw IllegalArgumentException("Destination is not set")
            val amount = amount ?: throw IllegalArgumentException("Amount is not set")
            val seqno = seqno ?: throw IllegalArgumentException("Seqno is not set")
            val validUntil = validUntil ?: throw IllegalArgumentException("ValidUntil is not set")
            return TransferEntity(
                wallet = wallet,
                token = token,
                destination = destination,
                amount = amount,
                max = max,
                seqno = seqno,
                validUntil = validUntil,
                bounceable = bounceable,
                comment = comment,
                nftAddress = nftAddress,
                encryptedComment = encryptedComment,
            )
        }
    }

    companion object {

        private val TRANSFER_PRICE = org.ton.block.Coins.ofNano(Coins.of(0.064, 9).toLong())

        fun newWalletQueryId(): BigInteger {
            return try {
                val tonkeeperSignature = 0x546de4ef.toByteArray()
                val randomBytes = Security.randomBytes(4)
                val value = tonkeeperSignature + randomBytes
                val hexString = hex(value)
                BigInteger(hexString, 16)
            } catch (e: Throwable) {
                BigInteger.ZERO
            }
        }
    }
}
