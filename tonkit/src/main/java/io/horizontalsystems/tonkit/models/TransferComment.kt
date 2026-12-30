package io.horizontalsystems.tonkit.models

import io.tonapi.models.EncryptedComment as ApiEncryptedComment
import org.ton.kotlin.crypto.PublicKeyEd25519

/** [cipherText] is hex, without the encrypted-comment op code, exactly as TonAPI returns it. */
data class EncryptedComment(
    val encryptionType: String,
    val cipherText: String,
) {
    internal companion object {
        fun fromApi(comment: ApiEncryptedComment?) =
            comment?.let { EncryptedComment(it.encryptionType, it.cipherText) }
    }
}

sealed interface RecipientCommentKey {
    data class Available(val key: PublicKeyEd25519) : RecipientCommentKey

    data object NotActivated : RecipientCommentKey

    /** The recipient's wallet exposes no usable key, or this wallet cannot encrypt. */
    data object Unsupported : RecipientCommentKey
}
