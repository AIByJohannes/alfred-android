package com.aibyjohannes.alfred.notifications

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aibyjohannes.alfred.MainActivity
import com.aibyjohannes.alfred.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent Termux-style foreground service that keeps the Alfred process alive
 * across app switches for the lifetime of an active session, and clears its
 * ongoing notification when the session closes.
 */
class AlfredSessionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var statusObserverJob: Job? = null
    private var isInForeground = false
    private var lastPostedStatus: AlfredSessionStatus? = null

    private val notificationManager: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT_SESSION -> {
                AlfredSessionController.requestExit()
                stopSessionForeground()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_SESSION, null -> {
                ensureNotificationChannel()
                val currentStatus = AlfredSessionController.status.value
                val notification = buildNotification(currentStatus)
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                isInForeground = true
                lastPostedStatus = currentStatus
                AlfredSessionController.setServiceRunning(true)
                startObservingStatusUpdates()
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AlfredSessionController.requestExit()
        stopSessionForeground()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        statusObserverJob?.cancel()
        statusObserverJob = null
        serviceScope.cancel()
        stopSessionForeground()
        AlfredSessionController.setServiceRunning(false)
        super.onDestroy()
    }

    private fun startObservingStatusUpdates() {
        if (statusObserverJob?.isActive == true) return
        statusObserverJob = serviceScope.launch {
            AlfredSessionController.status.collect { status ->
                if (isInForeground && status != lastPostedStatus) {
                    lastPostedStatus = status
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(status))
                }
            }
        }
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.session_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.session_notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    internal fun buildNotification(status: AlfredSessionStatus): Notification {
        val statusText = when (status) {
            AlfredSessionStatus.IDLE -> getString(R.string.session_notification_status_idle)
            AlfredSessionStatus.WORKING -> getString(R.string.session_notification_status_working)
            AlfredSessionStatus.WAITING_FOR_ANSWER -> getString(R.string.session_notification_status_waiting)
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, AlfredSessionService::class.java).apply {
            action = ACTION_EXIT_SESSION
        }
        val exitPendingIntent = PendingIntent.getService(
            this,
            REQUEST_EXIT_SESSION,
            exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_model)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPendingIntent)
            .addAction(
                R.drawable.ic_close,
                getString(R.string.session_notification_action_exit),
                exitPendingIntent
            )
            .build()
    }

    private fun stopSessionForeground() {
        isInForeground = false
        lastPostedStatus = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
    }

    companion object {
        private const val TAG = "AlfredSessionService"
        const val CHANNEL_ID = "alfred_active_session"
        const val NOTIFICATION_ID = 2001
        const val ACTION_START_SESSION = "com.aibyjohannes.alfred.notifications.ACTION_START_SESSION"
        const val ACTION_EXIT_SESSION = "com.aibyjohannes.alfred.notifications.ACTION_EXIT_SESSION"
        internal const val REQUEST_OPEN_APP = 2001
        internal const val REQUEST_EXIT_SESSION = 2002

        fun startSession(context: Context): Boolean {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AlfredSessionService::class.java)
                .setAction(ACTION_START_SESSION)
            return try {
                ContextCompat.startForegroundService(appContext, intent)
                true
            } catch (error: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Foreground session service start blocked by system", error)
                false
            } catch (error: SecurityException) {
                Log.w(TAG, "Foreground session service start rejected by permissions", error)
                false
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Foreground session service start rejected in current state", error)
                false
            }
        }

        fun stopSession(context: Context) {
            val appContext = context.applicationContext
            AlfredSessionController.updateStatus(AlfredSessionStatus.IDLE)
            AlfredSessionController.setServiceRunning(false)
            appContext.stopService(Intent(appContext, AlfredSessionService::class.java))
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(NOTIFICATION_ID)
        }
    }
}
