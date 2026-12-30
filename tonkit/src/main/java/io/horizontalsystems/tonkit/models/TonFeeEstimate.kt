package io.horizontalsystems.tonkit.models

import io.tonapi.models.Trace
import java.math.BigInteger

/**
 * [totalDebit] is all TON the wallet transaction takes: the value it attaches plus every fee.
 * [nftNotTransferred] is set when the emulated NFT transfer does not hand the item to the recipient.
 */
data class TonFeeEstimate(
    val fee: BigInteger,
    val totalDebit: BigInteger,
    val nftNotTransferred: Boolean = false,
)

/**
 * [grossFee] adds the forwarding fees charged on top of [totalFees]; neither includes the attached value.
 * [traceFees] sums the fees of every transaction in the emulated trace.
 */
data class EmulatedFee(
    val totalFees: BigInteger,
    val grossFee: BigInteger,
    val traceFees: BigInteger,
    val trace: Trace,
)
