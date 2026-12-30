package io.horizontalsystems.tonkit.models

import io.horizontalsystems.tonkit.Address
import java.math.BigInteger

internal val ownerAccount = account('1')
internal val friendAccount = account('2')
internal val jettonA = jetton('a')
internal val jettonB = jetton('b')

internal fun address(fill: Char): Address = Address.parse("0:" + fill.toString().repeat(64))

internal fun account(fill: Char) = AccountAddress(address(fill), name = null, isScam = false, isWallet = true)

internal fun jetton(fill: Char) = Jetton(
    address = address(fill),
    name = "Jetton $fill",
    symbol = "J$fill",
    decimals = 6,
    image = "https://example.com/$fill.png",
    verification = JettonVerificationType.NONE,
)

internal fun event(
    vararg actions: Action,
    id: String = "event",
    lt: Long = 100,
    timestamp: Long = lt,
    inProgress: Boolean = false,
) = Event(id, lt, timestamp, scam = false, inProgress = inProgress, extra = 0, actions = actions.toList())

internal fun action(type: Action.Type) = Action(
    type = type,
    status = Action.Status.OK,
    tonTransfer = null,
    jettonTransfer = null,
    jettonBurn = null,
    jettonMint = null,
    contractDeploy = null,
    jettonSwap = null,
    smartContractExec = null,
)

internal fun tonTransfer(
    comment: String? = null,
    encryptedComment: EncryptedComment? = null,
    amount: Long = 1,
) = action(Action.Type.TonTransfer).copy(
    tonTransfer = TonTransfer(ownerAccount, friendAccount, BigInteger.valueOf(amount), comment, encryptedComment),
)

internal fun jettonTransfer(
    comment: String? = null,
    encryptedComment: EncryptedComment? = null,
    jetton: Jetton = jettonA,
    sender: AccountAddress? = ownerAccount,
) = action(Action.Type.JettonTransfer).copy(
    jettonTransfer = JettonTransfer(
        sender = sender,
        recipient = friendAccount,
        sendersWallet = address('3'),
        recipientsWallet = address('4'),
        amount = BigInteger.TEN,
        comment = comment,
        jetton = jetton,
        encryptedComment = encryptedComment,
    ),
)

internal fun nftTransfer(comment: String? = null, encryptedComment: EncryptedComment? = null) =
    action(Action.Type.NftTransfer).copy(
        nftTransfer = NftTransfer(address('5'), ownerAccount, friendAccount, comment, encryptedComment),
    )

internal fun jettonSwap(masterIn: Jetton? = jettonA, tonOut: Long? = 7) = action(Action.Type.JettonSwap).copy(
    jettonSwap = JettonSwap(
        dex = "stonfi",
        amountIn = BigInteger.TEN,
        amountOut = BigInteger.ZERO,
        tonIn = null,
        tonOut = tonOut?.let(BigInteger::valueOf),
        userWallet = ownerAccount,
        router = account('6'),
        jettonMasterIn = masterIn,
        jettonMasterOut = null,
    ),
)

internal fun jettonBurn(jetton: Jetton = jettonA) = action(Action.Type.JettonBurn).copy(
    jettonBurn = JettonBurn(ownerAccount, address('3'), BigInteger.TEN, jetton),
)

internal fun jettonMint(jetton: Jetton = jettonA) = action(Action.Type.JettonMint).copy(
    jettonMint = JettonMint(ownerAccount, address('3'), BigInteger.TEN, jetton),
)

internal fun liquidityDeposit(vararg jettons: Jetton?) = action(Action.Type.LiquidityDeposit).copy(
    liquidityDeposit = LiquidityDeposit(
        protocol = "stonfi",
        from = ownerAccount,
        tokens = jettons.map { LiquidityDeposit.Token(BigInteger.TEN, it, address('7')) },
    ),
)

internal fun contractCall() = action(Action.Type.SmartContract).copy(
    smartContractExec = SmartContractExec(account('8'), BigInteger.ONE, operation = "op", payload = null),
)
