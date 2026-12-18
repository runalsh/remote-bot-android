package com.remotebot.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.remotebot.app.service.RemoteBotService
import com.remotebot.core.common.logger.AppLogger

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            -> {
                if (!RemoteBotService.isServiceExplicitlyEnabled(context)) {
                    AppLogger.i("BootReceiver", "Skipping auto-start after ${intent.action}: service was explicitly stopped by user")
                    return
                }
                runCatching {
                    RemoteBotService.startService(context)
                }.onFailure { e ->
                    AppLogger.e("BootReceiver", "Failed to auto-start RemoteBotService after ${intent.action}: ${e.message}", e)
                }
            }
        }
    }
}
