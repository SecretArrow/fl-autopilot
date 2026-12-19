package com.secretarrow.flap.core.notifications

import com.secretarrow.flap.core.data.model.NotificationPrefs
import java.time.LocalTime

/**
 * Notification timing rules shared by the workers: quiet hours and cadence.
 * Notifications inside the quiet window are skipped entirely (state is not
 * lost — the next scheduled run surfaces it again).
 */
object NotificationTiming {
    /** True when [now] falls inside the configured quiet window. */
    fun isQuietHours(
        prefs: NotificationPrefs,
        now: LocalTime = LocalTime.now(),
    ): Boolean {
        if (!prefs.quietHoursEnabled) return false
        val start = LocalTime.of(prefs.quietStartHour.coerceIn(0, 23), 0)
        val end = LocalTime.of(prefs.quietEndHour.coerceIn(0, 23), 0)
        if (start == end) return false
        return if (start < end) {
            now >= start && now < end
        } else {
            // Window crosses midnight (e.g. 22:00 → 08:00).
            now >= start || now < end
        }
    }
}
