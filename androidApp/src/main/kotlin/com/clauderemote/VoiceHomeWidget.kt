package com.clauderemote

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.clauderemote.android.R
import com.clauderemote.session.QuickAccess
import com.clauderemote.session.QuickTarget
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.PlatformPreferences
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.VoiceHome
import com.clauderemote.ui.VoiceHomeButton
import com.clauderemote.ui.VoiceHomeLabels
import com.clauderemote.ui.VoiceHomeView
import com.clauderemote.voice.assistant.VoiceHomeFeed
import com.clauderemote.voice.assistant.VoiceHomeRedraw
import com.clauderemote.voice.assistant.VoiceHomeStore
import com.clauderemote.voice.assistant.voiceHomeGuarded
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The voice assistant's home screen widget. It draws from the file [VoiceHomeFeed] keeps and from nothing else: no
 * connection, no polling. Its one alarm does not wake the device; it redraws when "today" changes.
 */
class VoiceHomeWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REDRAW, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> redraw(context)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) = redraw(context)

    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(redrawIntent(context))
    }

    companion object {
        private const val ACTION_REDRAW = "com.clauderemote.action.WIDGET_REDRAW"
        private var feed: VoiceHomeFeed? = null
        // SharedPreferences holds its listeners weakly
        private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

        private fun store(context: Context) = VoiceHomeStore(File(context.noBackupFilesDir, "voice-widget.json"))
        private fun settings(context: Context) = AppSettings(PlatformPreferences(context))
        private fun servers(context: Context) = ServerStorage(PlatformPreferences(context)).loadServers().map { it.id }.toSet()

        @Synchronized
        fun feed(context: Context): VoiceHomeFeed = feed ?: context.applicationContext.let { app ->
            VoiceHomeFeed(store(app), { settings(app).voiceAssistantEnabled }, { servers(app) }, { redraw(app) }).also { feed = it }
        }

        /** From the Application: the switch, the lock and the servers are watched for as long as the process lives. */
        @OptIn(ExperimentalCoroutinesApi::class)
        fun start(context: Context) {
            val app = context.applicationContext
            val background = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
            fun check() { background.launch { voiceHomeGuarded("check") { feed(app).check() } } }
            val watch = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key in VoiceHome.WATCHED) check() }
            listener = watch
            // the name PlatformPreferences uses
            app.getSharedPreferences("claude_remote", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(watch)
            check()
        }

        private var redraw: VoiceHomeRedraw? = null

        @Synchronized
        private fun redraws(app: Context) = redraw ?: VoiceHomeRedraw { draw(app) }.also { redraw = it }

        fun redraw(context: Context) = redraws(context.applicationContext).now()

        private fun draw(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, VoiceHomeWidget::class.java))
            if (ids.isEmpty()) return
            val now = System.currentTimeMillis()
            val data = store(context).read()
            val settings = settings(context)
            val view = VoiceHome.view(settings.voiceAssistantEnabled, servers(context), data, now, settings.biometricLockEnabled)
            ids.forEach { manager.updateAppWidget(it, sized(context, manager.getAppWidgetOptions(it), view)) }
            // RTC, not RTC_WAKEUP, and inexact: a sleeping phone redraws when something else wakes it
            context.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, VoiceHome.nextRedrawMs(data, now), redrawIntent(context))
        }

        private fun redrawIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, VoiceHomeWidget::class.java).setAction(ACTION_REDRAW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun sized(context: Context, options: Bundle, view: VoiceHomeView): RemoteViews {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                val sizes = options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                if (!sizes.isNullOrEmpty()) return RemoteViews(sizes.associateWith { draw(context, view, it.width.toInt(), it.height.toInt()) })
            }
            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
            val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
            val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH)
            // landscape is the wide and low one
            return RemoteViews(draw(context, view, maxW, minH), draw(context, view, minW, maxH))
        }

        private fun draw(context: Context, view: VoiceHomeView, widthDp: Int, heightDp: Int): RemoteViews {
            val fontScale = context.resources.configuration.fontScale
            val fit = VoiceHome.fit(view, heightDp, fontScale)
            val v = RemoteViews(context.packageName, R.layout.voice_widget)
            v.setOnClickPendingIntent(R.id.widget_root, open(context, view.opens))
            val labels = VoiceHome.labels(widthDp, fontScale, view.buttons.size)
            listOf(
                Triple(VoiceHomeButton.DICTATE, R.id.widget_dictate, R.id.widget_dictate_icon),
                Triple(VoiceHomeButton.WRITE, R.id.widget_write, R.id.widget_write_icon),
                Triple(VoiceHomeButton.ASK, R.id.widget_ask, R.id.widget_ask_icon),
            ).forEach { (button, text, icon) ->
                val shown = button in view.buttons
                val words = labels != VoiceHomeLabels.ICONS
                v.setViewVisibility(text, if (shown && words) View.VISIBLE else View.GONE)
                v.setViewVisibility(icon, if (shown && !words) View.VISIBLE else View.GONE)
                if (shown) {
                    v.setTextViewText(text, if (labels == VoiceHomeLabels.LONG) button.label else button.short)
                    listOf(text, icon).forEach { id ->
                        v.setContentDescription(id, button.label)
                        v.setOnClickPendingIntent(id, open(context, button.target))
                    }
                }
            }
            v.setViewVisibility(R.id.widget_buttons, if (view.buttons.isEmpty()) View.GONE else View.VISIBLE)
            fun line(id: Int, text: String?) {
                v.setViewVisibility(id, if (text == null) View.GONE else View.VISIBLE)
                v.setTextViewText(id, text.orEmpty())
            }
            line(R.id.widget_message, fit.message)
            line(R.id.widget_more, fit.more)
            line(R.id.widget_age, fit.age)
            v.removeAllViews(R.id.widget_rows)
            fit.rows.forEach { row ->
                val r = RemoteViews(context.packageName, if (row.late) R.layout.voice_widget_row_late else R.layout.voice_widget_row)
                r.setTextViewText(R.id.widget_row_text, row.text)
                r.setTextViewText(R.id.widget_row_detail, VoiceHome.shownDetail(row, widthDp, fontScale))
                r.setContentDescription(R.id.widget_row_detail, row.detail)
                v.addView(R.id.widget_rows, r)
            }
            return v
        }

        /**
         * A tap. Through the trampoline, which is not exported: there the app gives a listening target its one-time
         * token, which a PendingIntent that lives for weeks could not carry. No [target] = just the app.
         */
        private fun open(context: Context, target: QuickTarget?): PendingIntent {
            val action = target?.let(QuickAccess::actionOf)
            val intent = if (action == null) {
                Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            } else {
                Intent(context, QuickAccessActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // the actions differ, so each button has its own PendingIntent
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}
