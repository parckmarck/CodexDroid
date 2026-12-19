package io.evanescia.agydroid.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.evanescia.agydroid.app.AgyDroidApp
import io.evanescia.agydroid.app.MainActivity
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Command
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Decision
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the active agent session,
 * timeout-bounded `WakeLock`/`WifiLock` acquisition (15-minute ceiling per active turn so
 * screen-off 3+ minute tasks never stall while preventing infinite battery drain),
 * process-group cleanup, and notification-bar cancel/emergency-stop controls.
 */
class AgySessionService : LifecycleService() {
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var netWifiLock: WifiManager.WifiLock? = null
    private var lockTimeoutJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        (application as AgyDroidApp).hostFacade.deviceControl.refreshEmergencyOverlay()
        ensureNotificationChannel(this)
        initLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val app = application as AgyDroidApp
        val engine = app.hostFacade.engineOrchestrator.activeEngine.value
        val command = commandFor(intent?.action)
        if (command == Command.CANCEL) engine.cancelActiveTurn()
        val decision = sessions.onStartCommand(
            command, intent?.getLongExtra(EXTRA_GEN, 0L) ?: 0L, app.hostFacade.productProfile, engine.state.value,
        )
        val status = when (decision) {
            Decision.ACTIVE -> intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "正在执行对话与工具任务（后台防断流保护中）"
            Decision.IDLE -> "常驻会话空闲就绪"
            Decision.STOP -> "正在停止会话服务..."
            Decision.HALT -> "正在执行紧急停止..."
        }
        val promoted = promoteToForeground(status, decision == Decision.ACTIVE)
        if (promoted && decision == Decision.ACTIVE) acquireTimeoutBoundedLocks() else releaseTurnLocks()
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

    private fun stopForegroundAndSelf(startId: Int) {
        if (stopSelfResult(startId)) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        sessions.onTimeout()
        releaseTurnLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        (application as AgyDroidApp).hostFacade.engineOrchestrator.activeEngine.value.cancelActiveTurn()
    }

    override fun onDestroy() {
        sessions.onDestroy()
        releaseTurnLocks()
        super.onDestroy()
    }

    private fun initLocks() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null) {
            cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AgyDroid::AcpTurnWakeLock").apply {
                setReferenceCounted(false)
            }
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (wm != null) {
            @Suppress("DEPRECATION")
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            netWifiLock = wm.createWifiLock(wifiMode, "AgyDroid::AcpTurnWifiLock").apply {
                setReferenceCounted(false)
            }
        }
    }

    private fun acquireTimeoutBoundedLocks() {
        if (lockTimeoutJob != null) return
        runCatching {
            cpuWakeLock?.acquire(MAX_TURN_LOCK_DURATION_MS)
        }
        runCatching {
            if (netWifiLock?.isHeld == false) {
                netWifiLock?.acquire()
            }
        }
        lockTimeoutJob = lifecycleScope.launch {
            delay(MAX_TURN_LOCK_DURATION_MS)
            releaseTurnLocks()
            promoteToForeground(statusText = "单轮后台保活已达 15 分钟上限，已释放唤醒锁", turnActive = false)
        }
    }

    private fun releaseTurnLocks() {
        lockTimeoutJob?.cancel()
        lockTimeoutJob = null
        runCatching {
            if (cpuWakeLock?.isHeld == true) {
                cpuWakeLock?.release()
            }
        }
        runCatching {
            if (netWifiLock?.isHeld == true) {
                netWifiLock?.release()
            }
        }
    }

    private fun promoteToForeground(statusText: String, turnActive: Boolean): Boolean {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        return try {
            val notification = buildForegroundNotification(statusText = statusText, turnActive = turnActive)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            true
        } catch (error: RuntimeException) {
            android.util.Log.w("AgySession", "Foreground start failed: ${error.javaClass.simpleName}")
            false
        }
    }

    private fun buildForegroundNotification(
        statusText: String,
        turnActive: Boolean,
    ): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, AgySessionService::class.java).apply {
            action = ACTION_EMERGENCY_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(io.evanescia.agydroid.R.drawable.ic_stat_evanescia)
            .setColor(0xFFFF6B9D.toInt())
            .setContentTitle("AgyDroid 后台会话守护")
            .setContentText(statusText)
            .setContentIntent(contentPending)
            .setOngoing(true)

        if (turnActive) {
            val cancelTurnIntent = Intent(this, AgySessionService::class.java).apply {
                action = ACTION_CANCEL_TURN
            }
            val cancelTurnPending = PendingIntent.getService(
                this,
                2,
                cancelTurnIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "取消本轮", cancelTurnPending)
        }

        builder.addAction(0, "急停关闭", stopPending)
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "agydroid_session_channel"
        const val NOTIFICATION_ID = 1001
        const val MAX_TURN_LOCK_DURATION_MS: Long = 15L * 60L * 1_000L

        const val ACTION_SESSION_CONNECTED = "io.evanescia.agydroid.action.SESSION_CONNECTED"
        const val ACTION_TURN_ACTIVE = "io.evanescia.agydroid.action.TURN_ACTIVE"
        const val ACTION_TURN_IDLE = "io.evanescia.agydroid.action.TURN_IDLE"
        const val ACTION_CANCEL_TURN = "io.evanescia.agydroid.action.CANCEL_TURN"
        const val ACTION_EMERGENCY_STOP = "io.evanescia.agydroid.action.EMERGENCY_STOP"
        const val ACTION_STOP_SERVICE = "io.evanescia.agydroid.action.STOP_SERVICE"
        const val EXTRA_STATUS_TEXT = "extra_status_text"
        private const val EXTRA_GEN = "io.evanescia.agydroid.GEN"
        private val sessions = ForegroundSessionState()

        internal fun commandFor(action: String?) = when (action) {
            ACTION_SESSION_CONNECTED, ACTION_TURN_IDLE -> Command.IDLE
            ACTION_TURN_ACTIVE -> Command.ACTIVE
            ACTION_STOP_SERVICE -> Command.STOP
            ACTION_CANCEL_TURN -> Command.CANCEL
            ACTION_EMERGENCY_STOP -> Command.HALT
            else -> null
        }

        fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AgyDroid 会话运行服务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "后台运行对话与工具任务，提供取消与急停控制"
                },
            )
        }

        internal fun dispatchServiceAction(
            appCtx: Context,
            action: String,
            statusText: String?,
            requireForegroundStart: Boolean,
        ) {
            try {
                val intent = Intent(appCtx, AgySessionService::class.java).apply {
                    this.action = action
                    if (!statusText.isNullOrBlank()) {
                        putExtra(EXTRA_STATUS_TEXT, statusText)
                    }
                }
                sessions.dispatch(commandFor(action) ?: return, requireForegroundStart) { generation ->
                    intent.putExtra(EXTRA_GEN, generation)
                    if (requireForegroundStart) appCtx.startForegroundService(intent) != null
                    else appCtx.startService(intent) != null
                }
            } catch (error: RuntimeException) {
                android.util.Log.w("AgySession", "Service dispatch failed: ${error.javaClass.simpleName}")
            }
        }
    }
}
