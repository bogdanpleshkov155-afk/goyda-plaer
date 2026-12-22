package com.goyda.player

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class PlayerWidgetProvider : AppWidgetProvider() {
    companion object {
        const val ACTION_REFRESH = "com.goyda.player.widget.REFRESH"
        const val EXTRA_TITLE = "widget_title"
        const val EXTRA_ARTIST = "widget_artist"
        const val EXTRA_PLAYING = "widget_playing"
        const val EXTRA_COVER = "widget_cover"
        const val ACTION_PREVIOUS = "com.goyda.player.widget.PREVIOUS"
        const val ACTION_PLAY_PAUSE = "com.goyda.player.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "com.goyda.player.widget.NEXT"

        fun update(context: Context, title: String = "Goyda Player", artist: String = "Открой плеер и выбери музыку", playing: Boolean = false, coverPath: String = "") {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, PlayerWidgetProvider::class.java))
            ids.forEach { id ->
                val views = RemoteViews(context.packageName, R.layout.player_widget)
                views.setTextViewText(R.id.widget_title, title.ifBlank { "Goyda Player" })
                views.setTextViewText(R.id.widget_artist, artist.ifBlank { " " })
                val bitmap = if (coverPath.isNotBlank()) android.graphics.BitmapFactory.decodeFile(coverPath) else null
                if (bitmap != null) views.setImageViewBitmap(R.id.widget_cover, bitmap)
                else views.setImageViewResource(R.id.widget_cover, android.R.drawable.ic_menu_gallery)
                views.setImageViewResource(R.id.widget_play_pause, if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
                views.setOnClickPendingIntent(R.id.widget_previous, actionPendingIntent(context, ACTION_PREVIOUS, id * 10 + 1))
                views.setOnClickPendingIntent(R.id.widget_play_pause, actionPendingIntent(context, ACTION_PLAY_PAUSE, id * 10 + 2))
                views.setOnClickPendingIntent(R.id.widget_next, actionPendingIntent(context, ACTION_NEXT, id * 10 + 3))
                val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                views.setOnClickPendingIntent(R.id.widget_title, PendingIntent.getActivity(context, id * 10 + 4, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                manager.updateAppWidget(id, views)
            }
        }

        private fun actionPendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, PlayerWidgetActionReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        update(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            update(
                context,
                intent.getStringExtra(EXTRA_TITLE).orEmpty(),
                intent.getStringExtra(EXTRA_ARTIST).orEmpty(),
                intent.getBooleanExtra(EXTRA_PLAYING, false),
                intent.getStringExtra(EXTRA_COVER).orEmpty()
            )
        }
    }
}
