package io.horizontalsystems.tonkit.models

import io.horizontalsystems.tonkit.Address

/** A [Tag] without its generated id. */
data class TagContent(
    val type: Tag.Type?,
    val platform: Tag.Platform?,
    val jettonAddress: Address?,
    val addresses: List<Address>?,
)

internal fun Tag.content() = TagContent(type, platform, jettonAddress, addresses.ifEmpty { null })

/** True when replacing [stored] with this answer would erase a comment or a movement that was readable. */
internal fun Event.losesDataOf(stored: Event): Boolean =
    losesComments(stored) || losesDetails(stored) || losesReadableActions(stored)

/** tonapi labels contract calls this way itself and drops the label once it can classify the call. */
private val generatedCallLabel = Regex("Call: \\S+")

private fun Event.losesComments(stored: Event): Boolean {
    val left = comments().toMutableList()
    val lost = stored.comments().filterNot { left.remove(it) }
    return lost.any { !(it is String && generatedCallLabel.matches(it) && reclassifies(stored)) }
}

private fun Event.comments(): List<Any> = actions.flatMap { action ->
    val plain = listOfNotNull(
        action.tonTransfer?.comment,
        action.jettonTransfer?.comment,
        action.nftTransfer?.comment,
    ).filter { it.isNotEmpty() }
    plain + listOfNotNull(
        action.tonTransfer?.encryptedComment,
        action.jettonTransfer?.encryptedComment,
        action.nftTransfer?.encryptedComment,
    )
}

private fun Event.losesDetails(stored: Event): Boolean = Action.Type.entries.any { type ->
    stored.detailCounts(type).zip(detailCounts(type)).any { (before, now) -> now < before }
}

private fun Event.detailCounts(type: Action.Type): List<Int> =
    actions.filter { it.type == type }.map { it.detailCount() }.sortedDescending()

private fun Event.losesReadableActions(stored: Event): Boolean =
    !reclassifies(stored) && Action.Type.entries.any { readableCount(it) < stored.readableCount(it) }

/** Only another reading of the same movements may explain a stored action or label missing from the answer. */
private fun Event.reclassifies(stored: Event): Boolean =
    Action.Type.entries.any { readableCount(it) > stored.readableCount(it) }

private fun Event.readableCount(type: Action.Type): Int = detailCounts(type).count { it > 0 }

private fun Action.detailCount(): Int = listOfNotNull(
    tonTransfer,
    jettonTransfer,
    jettonTransfer?.sender,
    jettonTransfer?.recipient,
    jettonBurn,
    jettonMint,
    contractDeploy,
    jettonSwap,
    jettonSwap?.run { jettonMasterIn ?: tonIn },
    jettonSwap?.run { jettonMasterOut ?: tonOut },
    smartContractExec,
    nftTransfer,
    nftTransfer?.sender,
    nftTransfer?.recipient,
).size + liquidityDeposit?.tokens.orEmpty().size

/**
 * Drops what describes the jetton or the address today and not the transaction, and the message hash,
 * which the events stored by an older version lack.
 */
internal fun Event.withoutLabels(): Event = copy(actions = actions.map { it.withoutLabels() }, extMsgHash = null)

private fun Action.withoutLabels() = copy(
    tonTransfer = tonTransfer?.run {
        copy(sender = sender.withoutLabels(), recipient = recipient.withoutLabels())
    },
    jettonTransfer = jettonTransfer?.run {
        copy(
            sender = sender?.withoutLabels(),
            recipient = recipient?.withoutLabels(),
            jetton = jetton.withoutLabels(),
        )
    },
    jettonBurn = jettonBurn?.run { copy(sender = sender.withoutLabels(), jetton = jetton.withoutLabels()) },
    jettonMint = jettonMint?.run { copy(recipient = recipient.withoutLabels(), jetton = jetton.withoutLabels()) },
    jettonSwap = jettonSwap?.run {
        copy(
            userWallet = userWallet.withoutLabels(),
            router = router.withoutLabels(),
            jettonMasterIn = jettonMasterIn?.withoutLabels(),
            jettonMasterOut = jettonMasterOut?.withoutLabels(),
        )
    },
    smartContractExec = smartContractExec?.run { copy(contract = contract.withoutLabels()) },
    liquidityDeposit = liquidityDeposit?.run {
        copy(
            from = from.withoutLabels(),
            // The symbol of a deposited jetton is its name: tonapi sends no ticker there.
            tokens = tokens.map { it.copy(jetton = it.jetton?.withoutLabels()?.copy(symbol = "")) },
        )
    },
    nftTransfer = nftTransfer?.run {
        copy(sender = sender?.withoutLabels(), recipient = recipient?.withoutLabels())
    },
)

private fun AccountAddress.withoutLabels() = copy(name = null, isScam = false, isWallet = false)

private fun Jetton.withoutLabels() =
    copy(name = "", image = null, verification = JettonVerificationType.UNKNOWN)
