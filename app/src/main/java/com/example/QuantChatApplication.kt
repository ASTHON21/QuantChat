package com.example

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import com.example.data.AppReleaseInfo
import com.example.data.QuantRuntimeHost
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.integration.BackgroundExecutionHost
import com.quantchat.integration.BackgroundTaskRegistry
import com.quantchat.integration.LifecycleDiagnosticBridge
import com.quantchat.integration.MaintenanceReport
import com.quantchat.integration.ModelMaintenanceWorker
import com.quantchat.integration.QuantNotificationChannels
import com.quantchat.integration.SystemIntegrationBridge

class QuantChatApplication : Application() {

    private var startedActivityCount: Int = 0

    override fun onCreate() {
        super.onCreate()
        QuantNotificationChannels.ensureChannels(this)
        BackgroundTaskRegistry.refreshNotificationPermission(this)
        recordProcessStartDiagnostics()

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val recreated = savedInstanceState != null
                LifecycleDiagnosticBridge.record(
                    eventType = "activity_created",
                    severity = DiagnosticSeverity.INFO,
                    result = if (recreated) DiagnosticResult.RECOVERED else DiagnosticResult.PASS,
                    details = mapOf(
                        "activity" to activity::class.java.simpleName,
                        "recreated" to recreated.toString()
                    )
                )
            }

            override fun onActivityStarted(activity: Activity) {
                val prevCount = startedActivityCount
                startedActivityCount++
                BackgroundTaskRegistry.setAppInForeground(startedActivityCount > 0)
                if (prevCount == 0 && startedActivityCount > 0) {
                    LifecycleDiagnosticBridge.record(
                        eventType = "app_foreground_entered",
                        details = mapOf("activity" to activity::class.java.simpleName)
                    )
                }
            }

            override fun onActivityResumed(activity: Activity) {
                BackgroundTaskRegistry.refreshNotificationPermission(this@QuantChatApplication)
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                val prevCount = startedActivityCount
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                BackgroundTaskRegistry.setAppInForeground(startedActivityCount > 0)
                if (prevCount > 0 && startedActivityCount == 0) {
                    LifecycleDiagnosticBridge.record(
                        eventType = "app_background_entered",
                        immediate = true,
                        details = mapOf(
                            "activity" to activity::class.java.simpleName,
                            "changing_configurations" to activity.isChangingConfigurations.toString()
                        )
                    )
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                LifecycleDiagnosticBridge.record(
                    eventType = "activity_destroyed",
                    details = mapOf(
                        "activity" to activity::class.java.simpleName,
                        "is_finishing" to activity.isFinishing.toString(),
                        "is_changing_configurations" to activity.isChangingConfigurations.toString()
                    )
                )
            }
        })

        BackgroundTaskRegistry.registerHost(object : BackgroundExecutionHost {
            private val host by lazy { QuantRuntimeHost.getInstance(this@QuantChatApplication) }

            override fun isThermalBlockingNonEssentialMaintenance(): Boolean =
                host.isThermalBlockingNonEssentialMaintenance()

            override fun onPauseDownloadFromNotification() =
                host.onPauseDownloadFromNotification()

            override fun onCancelDownloadFromNotification() =
                host.onCancelDownloadFromNotification()

            override fun onStopInferenceFromNotification() =
                host.onStopInferenceFromNotification()

            override suspend fun runMaintenanceSweep(checkUpdatesOnline: Boolean): MaintenanceReport =
                host.runMaintenanceSweep(checkUpdatesOnline)

            override fun createLaunchMainIntent(openModelsTab: Boolean): Intent {
                return Intent(this@QuantChatApplication, MainActivity::class.java).apply {
                    if (openModelsTab) {
                        action = SystemIntegrationBridge.ACTION_OPEN_MODELS
                    }
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            }
        })

        ModelMaintenanceWorker.schedulePeriodic(this)
    }

    internal fun recordProcessStartDiagnostics() {
        val prefs = getSharedPreferences(PREFS_LIFECYCLE_MARKER, Context.MODE_PRIVATE)
        val prevPid = prefs.getInt(KEY_LAST_PID, -1)
        val prevStartedAt = prefs.getLong(KEY_LAST_STARTED_AT_MS, 0L)
        val prevCleanExit = prefs.getBoolean(KEY_CLEAN_EXIT, true)
        val currentPid = Process.myPid()

        if (prevPid > 0 && prevPid != currentPid && !prevCleanExit) {
            LifecycleDiagnosticBridge.record(
                eventType = "process_prior_unclean_termination",
                severity = DiagnosticSeverity.WARNING,
                result = DiagnosticResult.RECOVERED,
                immediate = true,
                details = mapOf(
                    "previous_pid" to prevPid.toString(),
                    "previous_started_at_ms" to prevStartedAt.toString(),
                    "current_pid" to currentPid.toString()
                )
            )
        }

        LifecycleDiagnosticBridge.record(
            eventType = "process_started",
            severity = DiagnosticSeverity.INFO,
            result = DiagnosticResult.PASS,
            details = mapOf(
                "pid" to currentPid.toString(),
                "version" to AppReleaseInfo.versionName,
                "had_prior_marker" to (prevPid > 0).toString()
            )
        )

        prefs.edit()
            .putInt(KEY_LAST_PID, currentPid)
            .putLong(KEY_LAST_STARTED_AT_MS, System.currentTimeMillis())
            .putString(KEY_LAST_APP_VERSION, AppReleaseInfo.versionName)
            .putBoolean(KEY_CLEAN_EXIT, false)
            .apply()
    }

    companion object {
        const val PREFS_LIFECYCLE_MARKER = "quantchat_lifecycle_marker"
        const val KEY_LAST_PID = "last_pid"
        const val KEY_LAST_STARTED_AT_MS = "last_started_at_ms"
        const val KEY_LAST_APP_VERSION = "last_app_version"
        const val KEY_CLEAN_EXIT = "clean_exit"
    }
}
