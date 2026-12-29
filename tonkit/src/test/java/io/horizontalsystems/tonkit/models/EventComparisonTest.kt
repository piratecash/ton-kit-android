package io.horizontalsystems.tonkit.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventComparisonTest {

    private val encrypted = EncryptedComment("simple", "abcd")

    @Test
    fun losesDataOf_commentMissing_isTrueForEveryTransferKind() {
        assertLoses(event(tonTransfer("memo")), event(tonTransfer()))
        assertLoses(event(tonTransfer(encryptedComment = encrypted)), event(tonTransfer()))
        assertLoses(event(jettonTransfer("memo")), event(jettonTransfer()))
        assertLoses(event(jettonTransfer(encryptedComment = encrypted)), event(jettonTransfer()))
        assertLoses(event(nftTransfer("memo")), event(nftTransfer()))
        assertLoses(event(nftTransfer(encryptedComment = encrypted)), event(nftTransfer()))
    }

    @Test
    fun losesDataOf_reclassifiedWithoutComment_isTrue() {
        assertLoses(event(tonTransfer("memo")), event(contractCall()))
        assertLoses(event(jettonTransfer(encryptedComment = encrypted)), event(liquidityDeposit(null, jettonA)))
    }

    @Test
    fun losesDataOf_commentMovedToAnotherAction_isFalse() {
        assertKeeps(event(tonTransfer("memo")), event(contractCall(), jettonTransfer("memo")))
    }

    @Test
    fun losesDataOf_oneOfTwoEqualCommentsMissing_isTrue() {
        assertLoses(event(tonTransfer("memo"), tonTransfer("memo")), event(tonTransfer("memo"), tonTransfer()))
    }

    @Test
    fun losesDataOf_emptyCommentMissing_isFalse() {
        assertKeeps(event(tonTransfer("")), event(tonTransfer()))
    }

    @Test
    fun losesDataOf_generatedCallLabelMissing_isFalse() {
        assertKeeps(event(jettonTransfer("Call: StonfiSwap")), event(jettonSwap()))
        assertKeeps(event(jettonTransfer("Call: StonfiSwapOkRef")), event(jettonSwap()))
        assertKeeps(event(tonTransfer("Call: 0x6d61676f")), event(contractCall()))
    }

    @Test
    fun losesDataOf_textResemblingCallLabelMissing_isTrue() {
        listOf("Call: me tomorrow", "Call: ", "Call:StonfiSwap", "Recall: StonfiSwap", "Call: a\nb").forEach {
            assertLoses(event(jettonTransfer(it)), event(jettonSwap()))
        }
    }

    @Test
    fun losesDataOf_callLabelMissingWithSameActionTypes_isTrue() {
        assertLoses(event(tonTransfer("Call: Alice")), event(tonTransfer()))
        assertLoses(event(jettonTransfer("Call: StonfiProvideLiquidity")), event(jettonTransfer()))
        assertLoses(event(jettonTransfer("Call: Alice"), tonTransfer()), event(jettonTransfer(), tonTransfer()))
    }

    @Test
    fun losesDataOf_readableActionMissingWithoutReplacement_isTrue() {
        assertLoses(event(tonTransfer(), jettonTransfer()), event(tonTransfer()))
        assertLoses(event(jettonTransfer(), jettonTransfer()), event(jettonTransfer()))
        assertLoses(event(jettonSwap(), tonTransfer()), event(jettonSwap(), action(Action.Type.Unknown)))
    }

    @Test
    fun losesDataOf_sameTypeWithoutDetails_isTrue() {
        assertLoses(event(jettonTransfer()), event(action(Action.Type.JettonTransfer)))
        assertLoses(
            event(jettonTransfer()),
            event(tonTransfer(), action(Action.Type.JettonTransfer)),
        )
    }

    @Test
    fun losesDataOf_fewerLiquidityDepositTokens_isTrue() {
        assertLoses(event(liquidityDeposit(null, jettonA)), event(liquidityDeposit(null)))
    }

    @Test
    fun losesDataOf_transferPartyOrSwapSideMissing_isTrue() {
        assertLoses(event(jettonTransfer()), event(jettonTransfer(sender = null)))
        assertLoses(event(jettonSwap()), event(jettonSwap(masterIn = null)))
        assertLoses(event(jettonSwap()), event(jettonSwap(tonOut = null)))
    }

    @Test
    fun losesDataOf_readableActionBecameUnreadable_isTrue() {
        assertLoses(event(tonTransfer()), event(action(Action.Type.Unknown)))
        assertLoses(event(tonTransfer(), jettonTransfer()), event(tonTransfer(), action(Action.Type.Unknown)))
        assertLoses(event(tonTransfer(), action(Action.Type.Unknown)), event(action(Action.Type.Unknown)))
        assertLoses(event(tonTransfer()), event())
    }

    @Test
    fun losesDataOf_reclassifiedToReadableAction_isFalse() {
        assertKeeps(event(tonTransfer(), jettonTransfer()), event(jettonSwap()))
        assertKeeps(event(contractCall()), event(liquidityDeposit(null, jettonA)))
        assertKeeps(
            event(tonTransfer(), jettonTransfer(), jettonMint()),
            event(liquidityDeposit(null, jettonA), jettonMint()),
        )
        assertKeeps(
            event(tonTransfer(), jettonTransfer(), jettonMint()),
            event(liquidityDeposit(null, jettonA)),
        )
    }

    @Test
    fun losesDataOf_unreadableActionAdded_isFalse() {
        assertKeeps(event(tonTransfer()), event(tonTransfer(), action(Action.Type.Unknown)))
    }

    @Test
    fun losesDataOf_richerOrEqualAnswer_isFalse() {
        assertKeeps(event(action(Action.Type.LiquidityDeposit)), event(liquidityDeposit(null, jettonA)))
        assertKeeps(event(liquidityDeposit(null)), event(liquidityDeposit(null, jettonA)))
        assertKeeps(event(jettonTransfer(sender = null)), event(jettonTransfer("memo")))
        assertKeeps(event(action(Action.Type.Unknown)), event(action(Action.Type.Unknown)))
        // The order of actions is not data.
        assertKeeps(
            event(liquidityDeposit(null), liquidityDeposit(null, jettonA)),
            event(liquidityDeposit(null, jettonA), liquidityDeposit(null)),
        )
    }

    @Test
    fun withoutLabels_onlyLabelsDiffer_isEqual() {
        val renamed = jettonA.copy(
            name = "New",
            image = null,
            verification = JettonVerificationType.BLACKLIST,
        )
        fun actions(jetton: Jetton) = event(
            jettonTransfer(jetton = jetton),
            jettonSwap(masterIn = jetton),
            jettonBurn(jetton),
            jettonMint(jetton),
            liquidityDeposit(null, jetton),
        )

        assertEquals(actions(jettonA).withoutLabels(), actions(renamed).withoutLabels())
        assertEquals(
            allActions().withoutLabels(),
            allActions { it.copy(name = "friend.ton", isScam = true, isWallet = false) }.withoutLabels(),
        )
    }

    @Test
    fun withoutLabels_onlyMessageHashDiffers_isEqual() {
        val stored = event(tonTransfer())

        assertEquals(stored.withoutLabels(), stored.copy(extMsgHash = "abcd").withoutLabels())
    }

    @Test
    fun withoutLabels_depositTokenSymbolDiffers_isEqual() {
        val renamed = jettonA.copy(name = "New", symbol = "New")

        assertEquals(
            event(liquidityDeposit(null, jettonA)).withoutLabels(),
            event(liquidityDeposit(null, renamed)).withoutLabels(),
        )
    }

    @Test
    fun withoutLabels_symbolOutsideDepositDiffers_isNotEqual() {
        val corrected = jettonA.copy(symbol = "NEW")

        listOf<(Jetton) -> Action>(
            { jettonTransfer(jetton = it) },
            { jettonSwap(masterIn = it) },
            { jettonBurn(it) },
            { jettonMint(it) },
        ).forEach { action ->
            assertNotEquals(event(action(jettonA)).withoutLabels(), event(action(corrected)).withoutLabels())
        }
    }

    @Test
    fun withoutLabels_transactionDataDiffers_isNotEqual() {
        val original = event(jettonTransfer()).withoutLabels()

        assertNotEquals(original, event(jettonTransfer(jetton = jettonB)).withoutLabels())
        assertNotEquals(original, event(jettonTransfer(jetton = jettonA.copy(decimals = 9))).withoutLabels())
        assertNotEquals(original, event(jettonTransfer(sender = friendAccount)).withoutLabels())
        assertNotEquals(original, event(jettonTransfer("memo")).withoutLabels())
        assertNotEquals(original, event(jettonTransfer().copy(status = Action.Status.FAILED)).withoutLabels())
    }

    private fun allActions(relabel: (AccountAddress) -> AccountAddress = { it }): Event {
        fun transform(action: Action) = action.copy(
            tonTransfer = action.tonTransfer?.run { copy(sender = relabel(sender), recipient = relabel(recipient)) },
            jettonTransfer = action.jettonTransfer
                ?.run { copy(sender = sender?.let(relabel), recipient = recipient?.let(relabel)) },
            jettonBurn = action.jettonBurn?.run { copy(sender = relabel(sender)) },
            jettonMint = action.jettonMint?.run { copy(recipient = relabel(recipient)) },
            jettonSwap = action.jettonSwap?.run { copy(userWallet = relabel(userWallet), router = relabel(router)) },
            smartContractExec = action.smartContractExec?.run { copy(contract = relabel(contract)) },
            liquidityDeposit = action.liquidityDeposit?.run { copy(from = relabel(from)) },
            nftTransfer = action.nftTransfer
                ?.run { copy(sender = sender?.let(relabel), recipient = recipient?.let(relabel)) },
        )
        val actions = listOf(
            tonTransfer(), jettonTransfer(), jettonBurn(), jettonMint(),
            jettonSwap(), contractCall(), liquidityDeposit(null), nftTransfer(),
        )
        return event(*actions.map(::transform).toTypedArray())
    }

    private fun assertLoses(stored: Event, fresh: Event) =
        assertTrue("$fresh should be poorer than $stored", fresh.losesDataOf(stored))

    private fun assertKeeps(stored: Event, fresh: Event) =
        assertFalse("$fresh should not be poorer than $stored", fresh.losesDataOf(stored))
}
