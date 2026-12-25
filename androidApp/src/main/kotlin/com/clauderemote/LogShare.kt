package com.clauderemote

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import com.clauderemote.util.FileLogger
import java.io.File

/**
 * Shares the log as a file: the text itself, up to 512 KB and two bytes a character in the parcel, could pass the 1 MB
 * an intent may carry and crash the tap. One file in the app's cache, overwritten by the next share.
 */
internal fun shareLogFile(activity: Activity, log: String) {
    try {
        val file = File(File(activity.cacheDir, "logs").apply { mkdirs() }, "claude-remote-log.txt")
        file.writeText(log)
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Claude Remote Debug Log")
            clipData = ClipData.newRawUri("", uri) // the chooser passes the read grant on through it
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(send, "Share Log"))
    } catch (e: Exception) {
        FileLogger.error("LogShare", "Sharing the log failed: ${e.message}", e)
        Toast.makeText(activity, "Sharing failed: ${e.message}", Toast.LENGTH_LONG).show()
    }
}
