package com.clauderemote.session.service.crp.ev
internal fun newCrpEvSource(deps: com.clauderemote.session.service.crp.conn.CrpStreamDeps): CrpEvSource? = CrpEvSourceImpl(deps)

