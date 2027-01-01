package com.aether.launcher.notification

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.aether.launcher.data.HomePreferences
import com.aether.launcher.data.model.LauncherOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Drives the camera capsule from notifications already posted by other apps.
 * No polling, extra background service, or access to notification contents beyond
 * the user's explicitly granted notification-listener permission is required.
 */
class CameraCapsuleService : NotificationListenerService() {
    private data class Candidate(
        val notification: StatusBarNotification,
        val importance: Int,
        val activity: String,
        val priority: Int
    )

    companion object {
        private var instance: CameraCapsuleService? = null
        private val attachedState = MutableStateFlow(false)
        val attached = attachedState.asStateFlow()

        fun refresh(context: Context) {
            val service = instance
            if (service != null) Handler(Looper.getMainLooper()).post { service.refreshWindow() }
            else requestRebind(ComponentName(context, CameraCapsuleService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var options: LauncherOptions? = null
    private var connected = false
    private var capsule: CameraCapsuleWindow? = null
    private val candidates = LinkedHashMap<String, Candidate>()
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                candidates.clear()
                removeWindow()
            } else {
                refreshWindow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scope.launch {
            HomePreferences(this@CameraCapsuleService).options.collect {
                options = it
                refreshWindow()
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        refreshWindow()
    }

    override fun onListenerDisconnected() {
        connected = false
        candidates.clear()
        removeWindow()
        super.onListenerDisconnected()
    }

    fun refreshWindow() {
        val current = options ?: return
        if (!connected || !current.showCapsule || !Settings.canDrawOverlays(this) || !unlocked()) {
            removeWindow()
            return
        }
        val window = capsule ?: CameraCapsuleWindow(this).also { capsule = it }
        attachedState.value = window.attach()
        renderBestCandidate(window)
    }

    private fun unlocked(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    override fun onNotificationPosted(notification: StatusBarNotification, rankingMap: RankingMap) {
        val current = options ?: return
        if (!current.showCapsule || !unlocked()) return
        if (currentInterruptionFilter == INTERRUPTION_FILTER_NONE ||
            currentInterruptionFilter == INTERRUPTION_FILTER_ALARMS
        ) return
        if (notification.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val ranking = Ranking()
        if (!rankingMap.getRanking(notification.key, ranking) || !ranking.matchesInterruptionFilter()) return

        val notificationObject = notification.notification
        val activity = activityType(notificationObject)
        val isLiveActivity = activity != null
        val suppressedPeek = NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK or
            NotificationManager.Policy.SUPPRESSED_EFFECT_SCREEN_ON
        if (!isLiveActivity && (
                ranking.importance < NotificationManager.IMPORTANCE_DEFAULT ||
                    ranking.suppressedVisualEffects and suppressedPeek != 0
                )
        ) return

        val type = activity ?: "ALERT"
        candidates[notification.key] = Candidate(
            notification = notification,
            importance = ranking.importance,
            activity = type,
            priority = activityPriority(type)
        )
        refreshWindow()
    }

    override fun onNotificationRemoved(notification: StatusBarNotification) {
        candidates.remove(notification.key)
        refreshWindow()
    }

    private fun activityType(notification: Notification): String? {
        return when (notification.category) {
            Notification.CATEGORY_CALL -> "CALL"
            Notification.CATEGORY_ALARM -> "TIMER"
            Notification.CATEGORY_TRANSPORT -> "MUSIC"
            Notification.CATEGORY_PROGRESS -> "DOWNLOAD"
            else -> {
                val ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0
                if (ongoing) "LIVE" else null
            }
        }
    }

    private fun activityPriority(type: String): Int = when (type) {
        "CALL" -> 100
        "TIMER" -> 90
        "MUSIC" -> 80
        "LIVE" -> 70
        "DOWNLOAD" -> 60
        else -> 10
    }

    private fun renderBestCandidate(window: CameraCapsuleWindow) {
        val current = options ?: return
        if (!connected || !current.showCapsule || !unlocked()) {
            window.collapse()
            return
        }
        val candidate = candidates.values.maxWithOrNull(
            compareBy<Candidate> { it.priority }
                .thenBy { it.importance }
                .thenBy { it.notification.postTime }
        )
        if (candidate == null) {
            window.collapse()
            return
        }

        val sbn = candidate.notification
        val extras = sbn.notification.extras
        val appLabel = try {
            val app = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(app).toString()
        } catch (_: Exception) {
            sbn.packageName.substringAfterLast('.')
        }
        val title = if (current.capsuleShowTitles) {
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        } else ""
        val detail = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
            ?: ""
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val value = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val progress = if (max > 0 && value >= 0) (value * 100 / max).coerceIn(0, 100) else null
        val ongoing = candidate.activity != "ALERT" &&
            sbn.notification.flags and Notification.FLAG_ONGOING_EVENT != 0

        window.showActivity(
            packageName = sbn.packageName,
            appLabel = appLabel,
            activityLabel = candidate.activity,
            title = title,
            detail = detail,
            progress = progress,
            pendingIntent = sbn.notification.contentIntent,
            persistent = ongoing
        )
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        removeWindow()
        refreshWindow()
    }

    private fun removeWindow() {
        capsule?.close()
        capsule = null
        attachedState.value = false
    }

    override fun onDestroy() {
        removeWindow()
        unregisterReceiver(screenReceiver)
        candidates.clear()
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
