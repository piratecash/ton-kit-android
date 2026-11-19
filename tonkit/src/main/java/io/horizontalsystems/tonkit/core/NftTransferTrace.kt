package io.horizontalsystems.tonkit.core

import io.horizontalsystems.tonkit.Address
import io.tonapi.models.Message
import io.tonapi.models.Trace

/**
 * True when the [nft] item, on its nft_transfer, writes only ownership_assigned to [recipient] and excesses back
 * to [sender]. A trap item answers the transfer by messaging its collection instead and keeps the attached TON.
 */
internal fun Trace.deliversNft(nft: Address, sender: Address, recipient: Address): Boolean {
    val item = find { it.isAt(nft) && it.transaction.inMsg.op() == OP_NFT_TRANSFER } ?: return false
    val outcomes = item.children.orEmpty()
    val delivered = { node: Trace -> node.isAt(recipient) && node.transaction.inMsg.op() == OP_OWNERSHIP_ASSIGNED }
    val refunded = { node: Trace -> node.isAt(sender) && node.transaction.inMsg.op() == OP_EXCESSES }
    return outcomes.any(delivered) && outcomes.all { delivered(it) || refunded(it) }
}

private fun Trace.find(predicate: (Trace) -> Boolean): Trace? =
    if (predicate(this)) this else children.orEmpty().firstNotNullOfOrNull { it.find(predicate) }

private fun Trace.isAt(address: Address) = transaction.account.address.equals(address.toRaw(), ignoreCase = true)

private fun Message?.op(): Long? = this?.opCode?.removePrefix("0x")?.toLongOrNull(16)

private const val OP_NFT_TRANSFER = 0x5fcc3d14L
private const val OP_OWNERSHIP_ASSIGNED = 0x05138d91L
private const val OP_EXCESSES = 0xd53276dbL
