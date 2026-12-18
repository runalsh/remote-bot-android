package com.remotebot.core.common.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.remotebot.core.common.logger.AppLogger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentLinkedQueue

data class IncomingSmsEvent(
    val sender: String,
    val body: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val simSlot: Int? = null,
)

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        com.remotebot.core.common.diagnostics.AppDiagnosticsTracker.recordWakeup(
            com.remotebot.domain.model.WakeupSource.SMS,
        )

        val sender = messages[0].displayOriginatingAddress ?: "Unknown"
        val body =
            buildString {
                for (sms in messages) {
                    append(sms.displayMessageBody)
                }
            }
        val timestamp = messages[0].timestampMillis

        val subscriptionId =
            intent
                .getIntExtra("subscription", -1)
                .takeIf { it != -1 } ?: intent
                .getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1)
                .takeIf { it != -1 }

        val simSlot = if (subscriptionId != null && subscriptionId >= 0) subscriptionId else null

        val event =
            IncomingSmsEvent(
                sender = sender,
                body = body,
                timestampMs = timestamp,
                simSlot = simSlot,
            )

        AppLogger.i(
            "SmsReceiver",
            "📩 Incoming SMS from $sender (SIM slot: ${simSlot ?: "default"}, parts: ${messages.size}, length: ${body.length}): ${body.take(
                60,
            )}",
        )
        emitOrBuffer(event)
    }

    companion object {
        private const val MAX_PENDING_SMS = 50
        private val pendingSmsQueue = ConcurrentLinkedQueue<IncomingSmsEvent>()
        private val _smsEvents = MutableSharedFlow<IncomingSmsEvent>(extraBufferCapacity = 64)
        val smsEvents: SharedFlow<IncomingSmsEvent> = _smsEvents.asSharedFlow()

        private fun emitOrBuffer(event: IncomingSmsEvent) {
            if (_smsEvents.subscriptionCount.value > 0) {
                _smsEvents.tryEmit(event)
            } else {
                pendingSmsQueue.add(event)
                while (pendingSmsQueue.size > MAX_PENDING_SMS) {
                    pendingSmsQueue.poll()
                }
                AppLogger.w(
                    "SmsReceiver",
                    "No active SMS collector, buffered incoming SMS from ${event.sender} (pending=${pendingSmsQueue.size})",
                )
            }
        }

        fun drainPendingEvents(): List<IncomingSmsEvent> {
            val drained = mutableListOf<IncomingSmsEvent>()
            while (true) {
                val item = pendingSmsQueue.poll() ?: break
                drained.add(item)
            }
            return drained
        }

        fun emitSimulatedSms(event: IncomingSmsEvent) {
            AppLogger.i("SmsReceiver", "🛠️ [Debug] Simulating incoming SMS from ${event.sender}: ${event.body}")
            emitOrBuffer(event)
        }
    }
}
