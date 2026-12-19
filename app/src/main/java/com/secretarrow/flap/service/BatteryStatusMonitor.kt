package com.secretarrow.flap.service

import android.content.Context
import android.os.PowerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Whether Android is exempting the app from battery optimization. False
 * means Doze can suspend the automation service and WorkManager for hours
 * once the screen goes off — the #1 cause of "the app died overnight". The
 * Dashboard reads this every 10 s so the state updates as soon as the user
 * returns from the system exemption dialog.
 */
@Singleton
class BatteryStatusMonitor
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        /** `true` while the app is exempt (unrestricted background use). */
        val exempt: Flow<Boolean> =
            flow {
                while (true) {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    emit(pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true)
                    delay(REFRESH_MS)
                }
            }

        private companion object {
            private const val REFRESH_MS = 10_000L
        }
    }
