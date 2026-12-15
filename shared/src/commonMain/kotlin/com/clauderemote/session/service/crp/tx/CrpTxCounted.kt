package com.clauderemote.session.service.crp.tx

/** A tx source whose counters CS writes into its `tx stats` line of the CRP route (dodatek B2bc-3 §2 CT Q2, dodatek 4 TX-5). */
internal interface CrpTxCounted {
    val stats: TxSourceStats
}
