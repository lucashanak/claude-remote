package com.clauderemote

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** "Kopírovat" of a refused reply: what the user typed goes to the clipboard. Never logged. */
class CopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TEXT) ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Claude Remote", text))
        intent.getStringExtra(EXTRA_SESSION_ID)?.let { AlertNotifier.clearTyped(context, it) }
        // Android 13+ shows its own confirmation.
        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Zkopírováno", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
