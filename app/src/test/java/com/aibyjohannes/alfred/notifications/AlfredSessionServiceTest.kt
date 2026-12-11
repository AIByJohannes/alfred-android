package com.aibyjohannes.alfred.notifications

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.aibyjohannes.alfred.MainActivity
import com.aibyjohannes.alfred.R
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AlfredSessionServiceTest {

    private lateinit var app: Application
    private lateinit var notificationManager: NotificationManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        AlfredSessionController.resetForTesting()
    }

    @After
    fun tearDown() {
        AlfredSessionController.resetForTesting()
    }

    @Test
    fun `startSession enters foreground with silent ongoing notification, reopen intent, and exit action`() {
        val controller = Robolectric.buildService(AlfredSessionService::class.java).create()
        val service = controller.get()

        service.onStartCommand(
            Intent(app, AlfredSessionService::class.java).setAction(AlfredSessionService.ACTION_START_SESSION),
            0,
            1
        )

        val channel = notificationManager.getNotificationChannel(AlfredSessionService.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())

        val shadowService = shadowOf(service)
        assertEquals(AlfredSessionService.NOTIFICATION_ID, shadowService.lastForegroundNotificationId)
        val notification = shadowService.lastForegroundNotification
        assertNotNull(notification)
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals(app.getString(R.string.app_name), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(
            app.getString(R.string.session_notification_status_idle),
            notification.extras.getString(Notification.EXTRA_TEXT)
        )

        val contentIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, contentIntent.component?.className)
        assertEquals(0, contentIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertTrue((contentIntent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)

        val exitAction = notification.actions?.singleOrNull()
        assertNotNull(exitAction)
        assertEquals(app.getString(R.string.session_notification_action_exit), exitAction!!.title)
        val exitIntent = shadowOf(exitAction.actionIntent).savedIntent
        assertEquals(AlfredSessionService::class.java.name, exitIntent.component?.className)
        assertEquals(AlfredSessionService.ACTION_EXIT_SESSION, exitIntent.action)
        assertTrue(AlfredSessionController.isServiceRunning.value)

        controller.destroy()
    }

    @Test
    fun `status updates refresh ongoing notification text in place`() {
        val controller = Robolectric.buildService(AlfredSessionService::class.java).create()
        val service = controller.get()

        service.onStartCommand(
            Intent(app, AlfredSessionService::class.java).setAction(AlfredSessionService.ACTION_START_SESSION),
            0,
            1
        )

        AlfredSessionController.updateStatus(AlfredSessionStatus.WORKING)
        val workingNotification = shadowOf(notificationManager).getNotification(AlfredSessionService.NOTIFICATION_ID)
        assertNotNull(workingNotification)
        assertEquals(
            app.getString(R.string.session_notification_status_working),
            workingNotification.extras.getString(Notification.EXTRA_TEXT)
        )

        AlfredSessionController.updateStatus(AlfredSessionStatus.WAITING_FOR_ANSWER)
        val waitingNotification = shadowOf(notificationManager).getNotification(AlfredSessionService.NOTIFICATION_ID)
        assertNotNull(waitingNotification)
        assertEquals(
            app.getString(R.string.session_notification_status_waiting),
            waitingNotification.extras.getString(Notification.EXTRA_TEXT)
        )

        AlfredSessionController.updateStatus(AlfredSessionStatus.IDLE)
        val idleNotification = shadowOf(notificationManager).getNotification(AlfredSessionService.NOTIFICATION_ID)
        assertNotNull(idleNotification)
        assertEquals(
            app.getString(R.string.session_notification_status_idle),
            idleNotification.extras.getString(Notification.EXTRA_TEXT)
        )

        controller.destroy()
    }

    @Test
    fun `exit action emits exit request, stops foreground, and removes notification`() = runTest {
        var exitCount = 0
        val collector = launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            AlfredSessionController.exitRequests.collect { exitCount++ }
        }
        val controller = Robolectric.buildService(AlfredSessionService::class.java).create()
        val service = controller.get()

        service.onStartCommand(
            Intent(app, AlfredSessionService::class.java).setAction(AlfredSessionService.ACTION_START_SESSION),
            0,
            1
        )
        AlfredSessionController.updateStatus(AlfredSessionStatus.WORKING)

        service.onStartCommand(
            Intent(app, AlfredSessionService::class.java).setAction(AlfredSessionService.ACTION_EXIT_SESSION),
            0,
            2
        )

        val shadowService = shadowOf(service)
        assertEquals(1, exitCount)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)
        assertNull(shadowOf(notificationManager).getNotification(AlfredSessionService.NOTIFICATION_ID))
        assertEquals(AlfredSessionStatus.IDLE, AlfredSessionController.status.value)

        controller.destroy()
        collector.cancel()
        assertFalse(AlfredSessionController.isServiceRunning.value)
    }

    @Test
    fun `onTaskRemoved emits exit request, stops foreground, and clears notification`() = runTest {
        var exitCount = 0
        val collector = launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            AlfredSessionController.exitRequests.collect { exitCount++ }
        }
        val controller = Robolectric.buildService(AlfredSessionService::class.java).create()
        val service = controller.get()

        service.onStartCommand(
            Intent(app, AlfredSessionService::class.java).setAction(AlfredSessionService.ACTION_START_SESSION),
            0,
            1
        )
        service.onTaskRemoved(Intent(app, MainActivity::class.java))

        val shadowService = shadowOf(service)
        assertEquals(1, exitCount)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.isStoppedBySelf)
        assertNull(shadowOf(notificationManager).getNotification(AlfredSessionService.NOTIFICATION_ID))

        controller.destroy()
        collector.cancel()
    }

    @Test
    fun `companion helpers start and stop AlfredSessionService cleanly`() {
        val started = AlfredSessionService.startSession(app)
        assertTrue(started)

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull(startedIntent)
        assertEquals(AlfredSessionService::class.java.name, startedIntent.component?.className)
        assertEquals(AlfredSessionService.ACTION_START_SESSION, startedIntent.action)

        AlfredSessionController.updateStatus(AlfredSessionStatus.WORKING)
        AlfredSessionService.stopSession(app)

        val stoppedIntent = shadowOf(app).nextStoppedService
        assertNotNull(stoppedIntent)
        assertEquals(AlfredSessionService::class.java.name, stoppedIntent.component?.className)
        assertEquals(AlfredSessionStatus.IDLE, AlfredSessionController.status.value)
        assertFalse(AlfredSessionController.isServiceRunning.value)
    }

    @Test
    fun `manifest declares specialUse foreground service type and required permissions`() {
        val packageManager = app.packageManager
        val packageInfo = packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val requestedPermissions = packageInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(Manifest.permission.FOREGROUND_SERVICE in requestedPermissions)
        assertTrue(Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE in requestedPermissions)

        val serviceInfo = packageManager.getServiceInfo(
            ComponentName(app, AlfredSessionService::class.java),
            PackageManager.GET_META_DATA
        )
        assertFalse(serviceInfo.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, serviceInfo.foregroundServiceType)
    }
}
