package com.goyda.player

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors

class PlayerWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            try {
                val controller = future.get()
                when (intent.action) {
                    PlayerWidgetProvider.ACTION_PREVIOUS -> controller.seekToPreviousMediaItem()
                    PlayerWidgetProvider.ACTION_PLAY_PAUSE -> if (controller.isPlaying) controller.pause() else controller.play()
                    PlayerWidgetProvider.ACTION_NEXT -> controller.seekToNextMediaItem()
                }
                PlayerWidgetProvider.update(
                    context,
                    controller.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty(),
                    controller.currentMediaItem?.mediaMetadata?.artist?.toString().orEmpty(),
                    controller.isPlaying
                )
            } catch (_: Exception) {
                PlayerWidgetProvider.update(context)
            } finally {
                MediaController.releaseFuture(future)
                pending.finish()
            }
        }, MoreExecutors.directExecutor())
    }
}
