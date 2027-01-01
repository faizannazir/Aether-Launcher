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
 * Notification content is read only after the user grants notification-listener access.
 */
class CameraCapsuleService : NotificationListenerService() {
    private data class Candidate(
        val notification: StatusBarNotification,
        val importance: Int,
        val activity: String,
        val priority: Int
    )

    companion object {
        private const val MAX_CANDIDATES = 40

        private var instance: CameraCapsuleService? = null
        private val attachedState = MutableStateFlow(false)
        val attached = attachedState.asStateFlow()

        fun refresh(context: Context) {
            val service = instance
            if (service != null) {
                Handler(Looper.getMainLooper()).post { service.refreshWindow() }
            } else {
                requestRebind(ComponentName(context, CameraCapsuleService::class.java))
            }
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
                // Notification callbacks can be missed while the display is off.
                // Rehydrate only ongoing activities; old one-shot alerts must not replay.
                syncActiveActivities()
                refreshWindow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        scope.launch {
            HomePreferences(this@CameraCapsuleService).options.collect { value ->
                options = value
                if (value.showCapsule && connected) {
                    syncActiveActivities()
                } else if (!value.showCapsule) {
                    candidates.clear()
                }
                refreshWindow()
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        syncActiveActivities()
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
        window.updateOptions(current)
        renderBestCandidate(window)
    }

    private fun unlocked(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /**
     * Restores ongoing notifications after listener reconnects and screen unlock.
     * Ordinary alerts are deliberately excluded so they are never replayed later.
     */
    private fun syncActiveActivities() {
        if (!connected || options?.showCapsule != true) return

        try {
            val rankingMap = currentRanking
            val active = activeNotifications ?: return
            val activeKeys = active.asSequence()
                .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                .map { it.key }
                .toSet()

            candidates.keys.retainAll(activeKeys)
            active.forEach { notification ->
                if (activityType(notification.notification) != null) {
                    updateCandidate(notification, rankingMap, includeAlert = false)
                }
            }
        } catch (_: SecurityException) {
            // Android may revoke listener access while settings are changing.
            candidates.clear()
        } catch (_: IllegalStateException) {
            // The listener is not fully connected yet; the next callback retries.
        }
    }

    override fun onNotificationPosted(notification: StatusBarNotification, rankingMap: RankingMap) {
        if (options?.showCapsule != true || !unlocked()) return
        updateCandidate(notification, rankingMap, includeAlert = true)
        refreshWindow()
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap) {
        val snapshot = candidates.values.map { it.notification }
        snapshot.forEach { notification ->
            updateCandidate(
                notification,
                rankingMap,
                includeAlert = candidates[notification.key]?.activity == "ALERT"
            )
        }
        refreshWindow()
    }

    private fun updateCandidate(
        notification: StatusBarNotification,
        rankingMap: RankingMap,
        includeAlert: Boolean
    ) {
        if (notification.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            candidates.remove(notification.key)
            return
        }

        val ranking = Ranking()
        if (!rankingMap.getRanking(notification.key, ranking) || !ranking.matchesInterruptionFilter()) {
            candidates.remove(notification.key)
            return
        }

        val activity = activityType(notification.notification)
        val isLiveActivity = activity != null
        if (!isLiveActivity && !includeAlert) {
            candidates.remove(notification.key)
            return
        }

        val suppressedPeek = NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK or
            NotificationManager.Policy.SUPPRESSED_EFFECT_SCREEN_ON
        if (!isLiveActivity && (
                ranking.importance < NotificationManager.IMPORTANCE_DEFAULT ||
                    ranking.suppressedVisualEffects and suppressedPeek != 0
                )
        ) {
            candidates.remove(notification.key)
            return
        }

        val type = activity ?: "ALERT"
        candidates[notification.key] = Candidate(
            notification = notification,
            importance = ranking.importance,
            activity = type,
            priority = activityPriority(type)
        )

        // Bound memory if a notification provider behaves incorrectly and never clears entries.
        while (candidates.size > MAX_CANDIDATES) {
            val oldest = candidates.values.minByOrNull { it.notification.postTime } ?: break
            candidates.remove(oldest.notification.key)
        }
    }

    override fun onNotificationRemoved(notification: StatusBarNotification) {
        candidates.remove(notification.key)
        refreshWindow()
    }

    private fun activityType(notification: Notification): String? =
        when (notification.category) {
            Notification.CATEGORY_CALL -> "CALL"
            Notification.CATEGORY_ALARM -> "TIMER"
            Notification.CATEGORY_TRANSPORT -> "MUSIC"
            Notification.CATEGORY_PROGRESS -> "DOWNLOAD"
            else -> if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) "LIVE" else null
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
        val progress = if (max > 0 && value >= 0) {
            (value.toLong() * 100L / max.toLong()).toInt().coerceIn(0, 100)
        } else {
            null
        }

        // Category-based activities stay visible until their source notification is removed.
        // Some media, alarm and call apps do not set FLAG_ONGOING_EVENT consistently.
        window.showActivity(
            packageName = sbn.packageName,
            appLabel = appLabel,
            activityLabel = candidate.activity,
            title = title,
            detail = detail,
            progress = progress,
            pendingIntent = sbn.notification.contentIntent,
            persistent = candidate.activity != "ALERT"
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
