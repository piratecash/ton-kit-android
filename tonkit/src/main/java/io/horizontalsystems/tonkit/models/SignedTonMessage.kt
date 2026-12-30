package io.horizontalsystems.tonkit.models

/** A signed external message ready to be sent, and the hash its event has in [Event.extMsgHash]. */
data class SignedTonMessage(
    val boc: String,
    val messageHash: String,
)
