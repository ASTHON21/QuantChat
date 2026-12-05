package com.quantchat.integration

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity

class LocalApiForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        QuantNotificationChannels.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                LifecycleDiagnosticBridge.record(
                    eventType = "fgs_local_api_action",
                    details = mapOf("action" to "stop", "start_id" to startId.toString())
                )
                BackgroundTaskRegistry.host?.onStopLocalApiFromNotification()
                stopSelfAndClearForeground("Stopped by user")
                START_NOT_STICKY
            }

            ACTION_COMPLETE -> {
                LifecycleDiagnosticBridge.record(
                    eventType = "fgs_local_api_action",
                    details = mapOf("action" to "complete", "start_id" to startId.toString())
                )
                stopSelfAndClearForeground("Stopped")
                START_NOT_STICKY
            }

            else -> {
                promoteToForeground()
                START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val active = BackgroundTaskRegistry.status.value.localApiService.isRunning
        LifecycleDiagnosticBridge.record(
            eventType = "fgs_local_api_task_removed",
            severity = if (active) DiagnosticSeverity.WARNING else DiagnosticSeverity.INFO,
            result = if (active) DiagnosticResult.RECOVERED else DiagnosticResult.PASS,
            immediate = true,
            details = mapOf("server_active" to active.toString())
        )
        if (!active) {
            stopSelfAndClearForeground("Stopped")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val current = BackgroundTaskRegistry.status.value.localApiService
        if (current.foregroundActive) {
            BackgroundTaskRegistry.updateLocalApiService(
                current.copy(foregroundActive = false)
            )
        }
        LifecycleDiagnosticBridge.record(
            eventType = "fgs_local_api_destroyed",
            details = mapOf("was_running" to current.isRunning.toString())
        )
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val current = BackgroundTaskRegistry.status.value.localApiService.copy(
            foregroundActive = true,
            lastLaunchOutcome = ForegroundLaunchOutcome.STARTED
        )
        BackgroundTaskRegistry.updateLocalApiService(current)
        LifecycleDiagnosticBridge.record(
            eventType = "fgs_local_api_started",
            details = mapOf(
                "lan_enabled" to current.lanAccessEnabled.toString(),
                "model" to current.modelName
            )
        )

        val notification = QuantNotificationChannels.buildLocalApiNotification(this, current)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            QuantNotificationChannels.NOTIFICATION_ID_LOCAL_API,
            notification,
            fgsType
        )
    }

    private fun stopSelfAndClearForeground(phaseLabel: String) {
        val current = BackgroundTaskRegistry.status.value.localApiService
        BackgroundTaskRegistry.updateLocalApiService(
            current.copy(
                isRunning = false,
                foregroundActive = false,
                phaseLabel = phaseLabel
            )
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_START_OR_UPDATE = "com.quantchat.integration.action.LOCAL_API_START_OR_UPDATE"
        const val ACTION_STOP = "com.quantchat.integration.action.LOCAL_API_STOP"
        const val ACTION_COMPLETE = "com.quantchat.integration.action.LOCAL_API_COMPLETE"
    }
}
