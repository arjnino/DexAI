package com.example.dexai.control

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NotificationSnapshot(
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long
)

class DexAINotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _connected.value = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) {
            instance = null
            _connected.value = false
        }
    }

    fun readRecentNotifications(limit: Int = 20): List<NotificationSnapshot> {
        val list = activeNotifications ?: return emptyList()
        return list.sortedByDescending { it.postTime }.take(limit).map { sbn: StatusBarNotification ->
            val extras = sbn.notification.extras
            NotificationSnapshot(
                packageName = sbn.packageName,
                title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
                postTime = sbn.postTime
            )
        }
    }

    companion object {
        @Volatile
        var instance: DexAINotificationListenerService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
