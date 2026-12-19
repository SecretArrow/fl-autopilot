package com.secretarrow.flap.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

/**
 * Starts / stops the [AutopilotService] and remembers whether automation was
 * running (DataStore) so the boot receiver can restore it after reboot or
 * app update. All start attempts degrade gracefully when Android forbids a
 * background foreground-service start — the WorkManager backstop worker
 * continues the schedule at reduced cadence.
 */
@Singleton
class ServiceController
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val dataStore: DataStore<Preferences>,
        private val notifier: Notifier,
    ) {
        /** Whether automation was last running (persisted across reboots). */
        val wasRunning: Flow<Boolean> = dataStore.data.map { it[KEY_WAS_RUNNING] ?: false }

        fun setWasRunning(running: Boolean) {
            runBlocking { dataStore.edit { it[KEY_WAS_RUNNING] = running } }
        }

        fun start() = sendAction(AutopilotService.ACTION_START)

        fun pause() = sendAction(AutopilotService.ACTION_PAUSE)

        fun resume() = sendAction(AutopilotService.ACTION_RESUME)

        fun stop() = sendAction(AutopilotService.ACTION_STOP)

        /**
         * Restores the service after boot / package replace when automation
         * was running. Catches background-start rejections (IllegalStateException)
         * — the backstop worker takes over in that case.
         */
        fun restoreIfRunning() {
            if (!runBlocking { wasRunning.first() }) return
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AutopilotService::class.java).setAction(AutopilotService.ACTION_START),
                )
            } catch (_: IllegalStateException) {
                notifier.post(
                    category = NotifCategory.AUTOMATION,
                    id = NotifIds.eventId(NotifCategory.AUTOMATION, 2),
                    title = "Automation waiting",
                    text = "Android blocked the background restart — open the app once to resume full cadence.",
                    deeplink = NotifDeeplinks.DASHBOARD,
                )
            }
        }

        private fun sendAction(action: String) {
            val intent = Intent(context, AutopilotService::class.java).setAction(action)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: IllegalStateException) {
                // App in background without a start allowance: the backstop
                // worker keeps the schedule alive; the notification center
                // already tells the user to reopen the app.
            }
        }

        companion object {
            private val KEY_WAS_RUNNING = booleanPreferencesKey("automation_running")
        }
    }
