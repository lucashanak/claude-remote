package com.clauderemote.ui.terminal

import com.clauderemote.session.service.term.TerminalBar
import java.awt.BorderLayout
import javax.swing.JPanel

/**
 * The terminal with the notice line over its top rows. In Swing, for no Compose content is drawn over a Swing component;
 * and over the terminal, not beside it: a line that took its rows would resize the tmux window with every notice.
 */
class TerminalPane(
    private val unsureKeys: (tab: String) -> String?,
    private val proceed: (tab: String) -> Unit,
    private val takeOver: (tab: String) -> Unit,
) : JPanel() {
    private val strip = JPanel(BorderLayout()).apply {
        isVisible = false
        background = java.awt.Color(0x3A, 0x32, 0x1E)
        border = javax.swing.BorderFactory.createEmptyBorder(2, 10, 2, 6)
    }
    private val label = javax.swing.JLabel().apply { foreground = java.awt.Color(0xEE, 0xEE, 0xEE) }
    private val buttons = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0)).apply { isOpaque = false }
    private var shown: TerminalBar? = null
    private var shownTab: String? = null
    private var hide: javax.swing.Timer? = null

    init {
        layout = object : BorderLayout() {
            override fun addLayoutComponent(comp: java.awt.Component, constraints: Any?) {
                if (comp !== strip) super.addLayoutComponent(comp, constraints)
            }
        }
        strip.add(label, BorderLayout.CENTER)
        strip.add(buttons, BorderLayout.EAST)
        add(strip)
    }

    override fun isOptimizedDrawingEnabled(): Boolean = !strip.isVisible

    override fun doLayout() {
        super.doLayout()
        strip.setBounds(0, 0, width, strip.preferredSize.height)
    }

    fun show(tab: String?, bar: TerminalBar?) {
        if (tab == shownTab && bar == shown) return // another tab may have an equal bar: the buttons and the shown keys are one tab's
        shownTab = tab
        shown = bar
        hide?.stop()
        label.putClientProperty("html.disable", true) // typed keys are shown as they are
        label.text = bar?.text.orEmpty()
        buttons.removeAll()
        if (tab != null) for (action in bar?.actions.orEmpty()) buttons.add(javax.swing.JButton(action.label).apply {
            isFocusable = false // the keys stay the terminal's
            addActionListener {
                when (action) {
                    TerminalBar.Action.SHOW -> reveal(unsureKeys(tab), bar?.text)
                    TerminalBar.Action.PROCEED -> proceed(tab)
                    TerminalBar.Action.TAKE_OVER -> takeOver(tab)
                }
            }
        })
        strip.isVisible = bar != null
        revalidate()
        repaint()
    }

    private fun reveal(keys: String?, after: String?) {
        label.text = keys ?: return
        hide?.stop()
        hide = javax.swing.Timer(TerminalBar.REVEAL_MS.toInt()) { label.text = after.orEmpty() }
            .also { it.isRepeats = false; it.start() }
    }
}
