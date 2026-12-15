package com.clauderemote.session.service.crp.tx
internal fun newCrpTxSource(deps: com.clauderemote.session.service.crp.conn.CrpStreamDeps): CrpTxSource? = CrpTxSourceImpl(deps)

