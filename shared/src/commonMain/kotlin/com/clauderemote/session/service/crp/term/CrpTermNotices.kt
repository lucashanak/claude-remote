package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.term.TermNotice

/** At most one notice per [EVERY_MS]; counts of the same kind add up meanwhile, none is lost. */
internal class CrpTermNotices {
    companion object {
        const val EVERY_MS = 2_000L
    }

    private val held = ArrayList<TermNotice>()
    private var next = Long.MIN_VALUE

    fun add(n: TermNotice) {
        val at = held.indexOfFirst {
            it == n || (it is TermNotice.Uncertain && n is TermNotice.Uncertain) ||
                (it is TermNotice.NotSent && n is TermNotice.NotSent && it.code == n.code && it.button == n.button)
        }
        if (at < 0) { held += n; return }
        val old = held[at]
        held[at] = when {
            old is TermNotice.Uncertain && n is TermNotice.Uncertain -> TermNotice.Uncertain(old.count + n.count)
            old is TermNotice.NotSent && n is TermNotice.NotSent -> old.copy(count = old.count + n.count)
            else -> n
        }
    }

    fun deadline(): Long? = if (held.isEmpty()) null else next

    /** The one to show now: a lost key before a mere state, and a state only while it [holds]. */
    fun take(now: Long, holds: (TermNotice) -> Boolean): TermNotice? {
        held.removeAll { !counts(it) && !holds(it) }
        if (now < next || held.isEmpty()) return null
        next = now + EVERY_MS
        return held.removeAt(maxOf(0, held.indexOfFirst(::counts)))
    }

    /** The terminal has ended: everything about lost keys at once. */
    fun rest(): List<TermNotice> = held.filter(::counts).also { held.clear() }

    private fun counts(n: TermNotice) = n is TermNotice.NotSent || n is TermNotice.Uncertain || n is TermNotice.Elsewhere
}
