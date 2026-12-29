package io.horizontalsystems.tonkit.models

import androidx.room.Entity
import androidx.room.PrimaryKey
import io.horizontalsystems.tonkit.Address
import io.tonapi.models.AccountEvent

@Entity
data class Event(
    @PrimaryKey
    val id: String,
    val lt: Long,
    val timestamp: Long,
    val scam: Boolean,
    val inProgress: Boolean,
    val extra: Long,
    val actions: List<Action>,
    /** Hash of the external message that started the event, equal to [SignedTonMessage.messageHash] of the sender. */
    val extMsgHash: String? = null,
) {
    fun tags(address: Address): List<Tag> {
        val tags = mutableListOf<Tag>()
        for (action in actions) {
            when (action.type) {
                Action.Type.TonTransfer -> {
                    val tonTransfer = action.tonTransfer ?: continue
                    tags += transferTags(address, tonTransfer.sender, tonTransfer.recipient, Tag.Platform.Native)
                }

                Action.Type.JettonTransfer -> {
                    val jettonTransfer = action.jettonTransfer ?: continue
                    tags += transferTags(
                        address,
                        jettonTransfer.sender,
                        jettonTransfer.recipient,
                        Tag.Platform.Jetton,
                        jettonTransfer.jetton.address,
                    )
                }

                Action.Type.NftTransfer -> {
                    val nftTransfer = action.nftTransfer ?: continue
                    tags += transferTags(address, nftTransfer.sender, nftTransfer.recipient, Tag.Platform.Native)
                }

                Action.Type.JettonBurn -> {
                    val jettonBurn = action.jettonBurn ?: continue
                    tags.add(
                        Tag(
                            id,
                            Tag.Type.Outgoing,
                            Tag.Platform.Jetton,
                            jettonBurn.jetton.address,
                            listOf()
                        )
                    )
                }

                Action.Type.JettonMint -> {
                    val jettonMint = action.jettonMint ?: continue
                    tags.add(
                        Tag(
                            id,
                            Tag.Type.Incoming,
                            Tag.Platform.Jetton,
                            jettonMint.jetton.address,
                            listOf()
                        )
                    )
                }

                Action.Type.JettonSwap -> {
                    val jettonSwap = action.jettonSwap ?: continue

                    val jettonMasterIn = jettonSwap.jettonMasterIn
                    if (jettonMasterIn != null) {
                        tags.add(Tag(id, Tag.Type.Swap, Tag.Platform.Jetton, jettonMasterIn.address))
                    } else {
                        tags.add(Tag(id, Tag.Type.Swap, Tag.Platform.Native))
                    }

                    val jettonMasterOut = jettonSwap.jettonMasterOut
                    if (jettonMasterOut != null) {
                        tags.add(Tag(id, Tag.Type.Swap, Tag.Platform.Jetton, jettonMasterOut.address))
                    } else {
                        tags.add(Tag(id, Tag.Type.Swap, Tag.Platform.Native))
                    }
                }

                Action.Type.SmartContract -> {
                    val smartContractExec = action.smartContractExec ?: continue
                    tags.add(
                        Tag(
                            id,
                            Tag.Type.Outgoing,
                            Tag.Platform.Native,
                            addresses = listOf(smartContractExec.contract.address)
                        )
                    )
                }

                Action.Type.LiquidityDeposit -> {
                    val deposit = action.liquidityDeposit ?: continue
                    if (deposit.from.address != address) continue

                    deposit.tokens.forEach { token ->
                        val jetton = token.jetton
                        tags.add(
                            Tag(
                                id,
                                Tag.Type.Outgoing,
                                if (jetton == null) Tag.Platform.Native else Tag.Platform.Jetton,
                                jetton?.address
                            )
                        )
                    }
                }
                else -> Unit
            }
        }

        return tags
    }

    private fun transferTags(
        address: Address,
        sender: AccountAddress?,
        recipient: AccountAddress?,
        platform: Tag.Platform,
        jettonAddress: Address? = null,
    ): List<Tag> = buildList {
        if (sender?.address == address) {
            add(Tag(id, Tag.Type.Outgoing, platform, jettonAddress, listOfNotNull(recipient?.address)))
        }
        if (recipient?.address == address) {
            add(Tag(id, Tag.Type.Incoming, platform, jettonAddress, listOfNotNull(sender?.address)))
        }
    }

    companion object {
        fun fromApi(event: AccountEvent) = Event(
            event.eventId,
            event.lt,
            event.timestamp,
            event.isScam,
            event.inProgress,
            event.extra,
            event.actions.map { action ->
                Action.fromApi(action)
            },
            event.extMsgHash,
        )
    }
}

data class EventInfo(
    val events: List<Event>,
    val initial: Boolean
)

data class RescannedEvent(
    val event: Event,
    /** False when the stored event and its tags already matched the network, labels aside. */
    val changed: Boolean,
)

@Entity
data class EventSyncState(
    @PrimaryKey
    val id: String,
    val allSynced: Boolean
) {
    constructor(allSynced: Boolean) : this("unique_id", allSynced)
}
