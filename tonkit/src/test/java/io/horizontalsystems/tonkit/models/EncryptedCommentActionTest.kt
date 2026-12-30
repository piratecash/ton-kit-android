package io.horizontalsystems.tonkit.models

import io.horizontalsystems.tonkit.storage.Converters
import io.tonapi.models.AccountAddress as ApiAccountAddress
import io.tonapi.models.Action as ApiAction
import io.tonapi.models.ActionSimplePreview
import io.tonapi.models.EncryptedComment as ApiEncryptedComment
import io.tonapi.models.TonTransferAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EncryptedCommentActionTest {

    @Test
    fun fromApi_tonTransferWithEncryptedComment_keepsCipherTextAndRoundTrips() {
        val converters = Converters()
        val action = Action.fromApi(
            ApiAction(
                type = ApiAction.Type.TonTransfer,
                status = ApiAction.Status.ok,
                simplePreview = ActionSimplePreview("n", "d", emptyList()),
                baseTransactions = emptyList(),
                tonTransfer = TonTransferAction(
                    sender = account('2'),
                    recipient = account('3'),
                    amount = 5,
                    encryptedComment = ApiEncryptedComment("simple", "abcd"),
                ),
            )
        )

        val restored = converters.stringToActionList(converters.actionListToString(listOf(action)))

        assertEquals(EncryptedComment("simple", "abcd"), action.tonTransfer?.encryptedComment)
        assertEquals(listOf(action), restored)
    }

    @Test
    fun converters_actionStoredBeforeEncryptedComments_parsesWithoutIt() {
        val legacyJson = """[{"type":"TonTransfer","status":"OK","tonTransfer":{"sender":{"address":"${raw('2')}",""" +
            """"name":null,"isScam":false,"isWallet":true},"recipient":{"address":"${raw('3')}","name":null,""" +
            """"isScam":false,"isWallet":true},"amount":"5","comment":"hi"}}]"""

        val transfer = Converters().stringToActionList(legacyJson)?.single()?.tonTransfer

        assertEquals("hi", transfer?.comment)
        assertNull(transfer?.encryptedComment)
    }

    private fun raw(fill: Char) = "0:" + fill.toString().repeat(64)

    private fun account(fill: Char) = ApiAccountAddress(raw(fill), isScam = false, isWallet = true)
}
