package com.hikdoor.app

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.ScrollView
import android.widget.TextView

/** Home-screen widget: one tap opens the chosen door. */
class DoorWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { update(ctx, mgr, it) }
    }

    companion object {
        fun update(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
            val door = Prefs.door(ctx, Prefs.widgetDoor(ctx, widgetId))
            val views = RemoteViews(ctx.packageName, R.layout.widget_door)
            views.setTextViewText(R.id.widgetName, door?.title ?: "اختر باب")
            val intent = if (door != null)
                Intent("com.hikdoor.app.OPEN").setClass(ctx, OpenDoorActivity::class.java)
                    .putExtra("door", door.id).putExtra("widget", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            else Intent(ctx, MainActivity::class.java)
            views.setOnClickPendingIntent(R.id.widgetRoot, PendingIntent.getActivity(
                ctx, widgetId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            mgr.updateAppWidget(widgetId, views)
        }

        /** Refresh all widgets (e.g. after a door is renamed). */
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            mgr.getAppWidgetIds(ComponentName(ctx, DoorWidget::class.java)).forEach { update(ctx, mgr, it) }
        }
    }
}

/** Shown when the widget is placed: pick which door it opens. */
class WidgetConfigActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }

        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        box.addView(TextView(this).apply { text = "الويدجت يفتح أي باب؟"; textSize = 20f; setPadding(0, 0, 0, pad) })
        val doors = Prefs.doors(this)
        if (doors.isEmpty()) box.addView(TextView(this).apply { text = "أضف باب من التطبيق أول" })
        doors.forEach { d ->
            box.addView(Button(this).apply {
                text = d.title
                setOnClickListener {
                    Prefs.setWidgetDoor(this@WidgetConfigActivity, widgetId, d.id)
                    DoorWidget.update(this@WidgetConfigActivity, AppWidgetManager.getInstance(this@WidgetConfigActivity), widgetId)
                    setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                    finish()
                }
            })
        }
        setContentView(ScrollView(this).apply { addView(box) })
    }
}
