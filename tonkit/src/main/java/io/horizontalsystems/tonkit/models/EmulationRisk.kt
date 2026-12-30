package io.horizontalsystems.tonkit.models

import io.horizontalsystems.tonkit.Address
import io.tonapi.models.Risk
import java.math.BigInteger

/** Jettons and NFTs the emulated message takes from the wallet: they travel in payloads, not in the TON amount. */
data class EmulationRisk(
    val jettons: List<JettonAmount>,
    val nfts: List<Address>,
) {
    data class JettonAmount(val jetton: Jetton, val amount: BigInteger)

    companion object {
        fun fromApi(risk: Risk) = EmulationRisk(
            jettons = risk.jettons.map { JettonAmount(Jetton.fromPreview(it.jetton), BigInteger(it.quantity)) },
            nfts = risk.nfts.map { Address.parse(it.address) },
        )
    }
}
