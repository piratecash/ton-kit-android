package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.wallet.data.account.entities.WalletEntity
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.api.TonApi
import io.horizontalsystems.tonkit.models.EmulationRisk
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.TransactionDetails
import org.ton.cell.Cell
import org.ton.contract.wallet.WalletTransfer
import kotlin.math.min

class TransactionSigner(private val api: TonApi) {

    suspend fun getDetails(request: SendRequestEntity, tonWallet: TonWallet.FullAccess): TransactionDetails {
        return emulate(request, tonWallet.walletEntity(api.network))
    }

    suspend fun getDetails(request: SendRequestEntity, tonWallet: TonWallet.ExternalSigner): TransactionDetails {
        return emulate(request, tonWallet.walletEntity(api.network))
    }

    suspend fun sign(request: SendRequestEntity, tonWallet: TonWallet.FullAccess, seqno: Int? = null): String {
        val walletEntity = tonWallet.walletEntity(api.network)

        val messageSeqno = seqno ?: api.getAccountSeqno(walletEntity.accountId)
        val message = walletEntity.signedMessage(messageSeqno, getSafeValidUntil(request.validUntil), request.transfers, false)
        return message.base64()
    }

    /** Swaps send one message; the device signs no more than that. */
    suspend fun sign(request: SendRequestEntity, tonWallet: TonWallet.ExternalSigner, seqno: Int? = null): String {
        val message = request.messages.singleOrNull()
            ?: throw TonExternalSignerException.UnsupportedMessageCount(request.messages.size)
        val walletEntity = tonWallet.walletEntity(api.network)
        val messageSeqno = seqno ?: api.getAccountSeqno(walletEntity.accountId)
        val transaction = message.toDeviceTransaction(messageSeqno, getSafeValidUntil(request.validUntil))
        return tonWallet.deviceSigner.signedMessage(walletEntity.contract, transaction).base64()
    }

    private suspend fun emulate(request: SendRequestEntity, wallet: WalletEntity): TransactionDetails {
        val seqno = api.getAccountSeqno(wallet.accountId)
        val cell = wallet.signedMessage(seqno, getSafeValidUntil(request.validUntil), request.transfers, true)

        val emulated = api.emulate(cell, wallet.testnet)
        return TransactionDetails(Event.fromApi(emulated.event), EmulationRisk.fromApi(emulated.risk))
    }

    private suspend fun TransactionSigner.getSafeValidUntil(validUntil: Long): Long {
        if (validUntil == 0L) {
            return safeTimeout()
        }
        return min(safeTimeout(), validUntil)
    }

    private suspend fun safeTimeout(ttl: Long = 5 * 60) = try {
        val rawTime = api.getRawTime()
        rawTime + ttl
    } catch(e: Throwable) {
        System.currentTimeMillis() / 1000 + ttl
    }

}

internal fun WalletEntity.signedMessage(
    seqno: Int,
    validUntil: Long,
    transfers: List<WalletTransfer>,
    useEmptySigner: Boolean,
): Cell = sign(seqno, createBody(seqno, validUntil, transfers), useEmptySigner)
