package io.evanescia.codexdroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionBridge
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Decision
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal typealias SessionAction = ForegroundSessionState.Command

internal class CodexSessionBridge(
    profile: ProductProfile,
    private val dispatch: (SessionAction) -> Unit,
) : ForegroundSessionBridge {
    // Android 15 budgets dataSync time. An idle WebSocket is not a transfer.
    private val keepIdle = profile == ProductProfile.CODEX_STANDALONE_FULL

    override fun onSessionConnected() {
        if (keepIdle) dispatch(SessionAction.IDLE)
    }
    override fun onTurnActive(statusText: String) = dispatch(SessionAction.ACTIVE)
    override fun onTurnIdle() = dispatch(if (keepIdle) SessionAction.IDLE else SessionAction.STOP)
    override fun onSessionStopped() = dispatch(SessionAction.STOP)
}

class CodexSessionService : LifecycleService() {
    private val app get() = application as CodexDroidApp
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lockTimeout: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val engine = app.hostFacade.engineOrchestrator.activeEngine.value
        val command = commandFor(intent?.action)
        if (command == SessionAction.CANCEL) engine.cancelActiveTurn()
        val decision = sessions.onStartCommand(
            command, intent?.getLongExtra(EXTRA_GEN, 0L) ?: 0L, app.hostFacade.productProfile, engine.state.value,
        )
        val promoted = promoteForegroundSafely(decision == Decision.ACTIVE)
        if (promoted && decision == Decision.ACTIVE) acquireLocks() else releaseLocks()
        if (decision == Decision.HALT) {
            lifecycleScope.launch {
                try {
                    app.hostFacade.deviceControl.executeThreeTierEmergencyStop(
                        triggerSource = StopTriggerSource.NOTIFICATION,
                        stopBackend = true,
                    )
                } finally {
                    stopForegroundAndSelf(startId)
                }
            }
        } else if (!promoted || decision == Decision.STOP) {
            stopForegroundAndSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun promoteForegroundSafely(active: Boolean): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(active), app.hostProvider.foregroundServiceType(Build.VERSION.SDK_INT),
        )
        true
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Foreground promotion failed: ${failure.javaClass.simpleName}")
        false
    }

    private fun stopForegroundAndSelf(startId: Int) {
        if (stopSelfResult(startId)) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        sessions.onTimeout()
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        app.hostFacade.engineOrchestrator.activeEngine.value.cancelActiveTurn()
    }

    override fun onDestroy() {
        sessions.onDestroy()
        releaseLocks()
        super.onDestroy()
    }

    private fun acquireLocks() {
        if (lockTimeout != null) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CodexDroid::Turn")
        wakeLock?.setReferenceCounted(false)
        wakeLock?.acquire(LOCK_LIMIT_MS)
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifi?.createWifiLock(mode, "CodexDroid::Transfer")
        wifiLock?.setReferenceCounted(false)
        wifiLock?.acquire()
        lockTimeout = lifecycleScope.launch {
            delay(LOCK_LIMIT_MS)
            releaseLocks()
        }
    }

    private fun releaseLocks() {
        lockTimeout?.cancel()
        lockTimeout = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun notification(active: Boolean): Notification {
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = Intent(this, CodexMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        fun control(action: String) = PendingIntent.getService(
            this, 0, Intent(this, CodexSessionService::class.java).setAction(action), pendingFlags,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_evanescia)
            .setColor(0xFFFF6B9D.toInt())
            .setContentTitle(getString(R.string.session_title, getString(R.string.app_name)))
            .setContentText(getString(if (active) R.string.session_active else R.string.session_idle))
            .setContentIntent(PendingIntent.getActivity(this, 0, open, pendingFlags))
            .setOngoing(true)
            .apply { if (active) addAction(0, getString(R.string.session_cancel), control(CANCEL)) }
            .addAction(0, getString(R.string.session_halt), control(HALT))
            .build()
    }

    companion object {
        private const val TAG = "CodexSession"
        private const val CHANNEL = "codex_session"
        private const val NOTIFICATION_ID = 1001
        private const val LOCK_LIMIT_MS = 15L * 60_000L
        private const val CANCEL = "io.evanescia.codexdroid.CANCEL"
        private const val HALT = "io.evanescia.codexdroid.EMERGENCY_STOP"

        fun ensureNotificationChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL, context.getString(R.string.session_channel), NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }

        private const val EXTRA_GEN = "io.evanescia.codexdroid.GEN"
        private val sessions = ForegroundSessionState()

        internal fun commandFor(action: String?) = when (action) {
            HALT -> SessionAction.HALT
            CANCEL -> SessionAction.CANCEL
            else -> SessionAction.entries.firstOrNull { it.name == action }
        }

        internal fun dispatch(context: Context, action: SessionAction) {
            val intent = Intent(context, CodexSessionService::class.java).setAction(action.name)
            try {
                sessions.dispatch(action) { gen ->
                    intent.putExtra(EXTRA_GEN, gen)
                    if (action == SessionAction.STOP) context.startService(intent) != null
                    else context.startForegroundService(intent) != null
                }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Service dispatch failed: ${failure.javaClass.simpleName}")
            }
        }
    }
}
