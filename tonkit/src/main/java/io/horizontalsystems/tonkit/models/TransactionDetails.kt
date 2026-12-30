package io.horizontalsystems.tonkit.models

data class TransactionDetails(
    val event: Event,
    val risk: EmulationRisk,
)
