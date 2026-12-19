package com.secretarrow.flap.core.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.secretarrow.flap.MainActivity
import com.secretarrow.flap.R
import com.secretarrow.flap.core.data.db.NotificationHistoryDao
import com.secretarrow.flap.core.data.db.NotificationHistoryEntity
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.model.NotificationCategoryPrefs
import com.secretarrow.flap.core.data.repo.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** FLOP amounts like "12.5 FLOP" / "25 FLOP" (optional space, case-insensitive). */
private val FLOP_AMOUNT_REGEX = Regex("""\d+(?:\.\d+)? ?FLOP""", RegexOption.IGNORE_CASE)

/** SS58 address (format 42): a leading '5' followed by 40+ base58 characters. */
private val SS58_ADDRESS_REGEX = Regex("""5[1-9A-HJ-NP-Za-km-z]{40,}""")

/**
 * Redacts sensitive details from a notification body: FLOP amounts become
 * "N FLOP" and SS58 addresses are truncated to their first and last 6
 * characters ("5Grwms…tJhrX"). Pure function — unit tested in
 * [SystemNotifierTest]. Applied to bodies whenever the category pref
 * `showSensitiveInfo` is false.
 */
fun redactSensitive(text: String): String =
    SS58_ADDRESS_REGEX.replace(FLOP_AMOUNT_REGEX.replace(text, "N FLOP")) { match ->
        val address = match.value
        address.take(6) + "…" + address.takeLast(6)
    }

/**
 * Production [Notifier]. Each post:
 * 1. persists a history row (ALWAYS — suppression never loses the event),
 * 2. checks POST_NOTIFICATIONS (33+) + system-level notifications enabled,
 * 3. checks the per-category prefs (enabled, failuresOnly),
 * 4. checks quiet hours ([NotificationTiming]),
 * 5. redacts amounts/addresses when `showSensitiveInfo` is false, then posts.
 *
 * Notifications are posted from engine worker threads, so the synchronous
 * settings read and history insert (runBlocking) are acceptable; the settings
 * snapshot is cached for [PREFS_TTL_MS] to keep posts cheap.
 */
@Singleton
class SystemNotifier
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val settingsRepository: SettingsRepository,
        private val notificationHistoryDao: NotificationHistoryDao,
    ) : Notifier {
        private val manager = NotificationManagerCompat.from(context)

        /** Guards [cachedSettings]/[cachedAtMs] and [appliedChannelPrefs]. */
        private val prefsLock = Any()

        @Volatile
        private var cachedSettings: AppSettings? = null

        @Volatile
        private var cachedAtMs: Long = 0L

        /** Last sound/vibration prefs pushed into the channel (avoids redundant system calls). */
        private val appliedChannelPrefs = mutableMapOf<NotifCategory, NotificationCategoryPrefs>()

        /** Guards [groupedIds] (stacked-notification grouping bookkeeping). */
        private val groupsLock = Any()
        private val groupedIds = mutableMapOf<NotifCategory, MutableSet<Int>>()

        private val insertCount = AtomicLong(0)

        override fun ensureChannels() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

            fun channel(
                id: String,
                nameRes: Int,
                descRes: Int,
                importance: Int,
            ) = NotificationChannel(id, context.getString(nameRes), importance).apply {
                description = context.getString(descRes)
            }
            val channels =
                listOf(
                    channel(
                        NotifIds.CHANNEL_FAUCET,
                        R.string.notif_channel_faucet,
                        R.string.notif_channel_faucet_desc,
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                    channel(
                        NotifIds.CHANNEL_WALLET_BALANCE,
                        R.string.notif_channel_wallet_balance,
                        R.string.notif_channel_wallet_balance_desc,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                    channel(
                        NotifIds.CHANNEL_COMPUTE_MINERS,
                        R.string.notif_channel_compute_miners,
                        R.string.notif_channel_compute_miners_desc,
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                    channel(
                        NotifIds.CHANNEL_TRANSACTIONS,
                        R.string.notif_channel_transactions,
                        R.string.notif_channel_transactions_desc,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                    channel(
                        NotifIds.CHANNEL_VOUCHER,
                        R.string.notif_channel_voucher,
                        R.string.notif_channel_voucher_desc,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                    channel(
                        NotifIds.CHANNEL_AUTOMATION,
                        R.string.notif_channel_automation,
                        R.string.notif_channel_automation_desc,
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                    channel(
                        NotifIds.CHANNEL_SERVICE,
                        R.string.notif_channel_service,
                        R.string.notif_channel_service_desc,
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            manager.createNotificationChannels(channels)
        }

        override fun areNotificationsEnabled(): Boolean = manager.areNotificationsEnabled()

        override fun post(
            category: NotifCategory,
            id: Int,
            title: String,
            text: String,
            deeplink: String,
            ongoing: Boolean,
            actions: List<NotifAction>,
            progress: Pair<Int, Int>?,
        ) {
            val settings = currentSettings()
            val prefs = categoryPrefs(settings, category)
            val body = if (prefs?.showSensitiveInfo == true) text else redactSensitive(text)

            // History ALWAYS records the event — suppression below only affects
            // the system notification, never the Notification Center.
            persistHistory(category, title, body, deeplink)

            applyChannelPrefs(category, prefs)

            if (!hasPostPermission()) return
            if (!hasPostPermission() || !manager.areNotificationsEnabled()) return
            if (prefs != null) {
                if (!prefs.enabled) return
                if (prefs.failuresOnly && !isFailure(title, text)) return
            }
            if (NotificationTiming.isQuietHours(settings.notifications, LocalTime.now())) return

            val builder =
                NotificationCompat
                    .Builder(context, NotifIds.channel(category))
                    .setSmallIcon(R.drawable.ic_stat_fl)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setContentIntent(deeplinkIntent(deeplink, id))
                    .setAutoCancel(!ongoing)
                    .setOngoing(ongoing)
                    .setOnlyAlertOnce(true)
                    .setPriority(
                        if (prefs?.highPriority == true) {
                            NotificationCompat.PRIORITY_HIGH
                        } else {
                            NotificationCompat.PRIORITY_DEFAULT
                        },
                    )
            progress?.let { (current, max) -> builder.setProgress(max, current, false) }
            actions.forEachIndexed { index, action ->
                builder.addAction(0, action.title, deeplinkIntent(action.deeplinkOrAction, actionRequestCode(id, index)))
            }

            // Stack plain alerts into a per-category group; post a summary once
            // more than one is live. Ongoing/action notifications stay ungrouped.
            if (!ongoing && actions.isEmpty()) {
                val groupKey = "flap_" + category.name.lowercase()
                builder.setGroup(groupKey)
                val active =
                    synchronized(groupsLock) {
                        groupedIds.getOrPut(category) { mutableSetOf() }.also { it.add(id) }
                    }
                if (active.size > 1) postGroupSummary(category, groupKey, active.size)
            }
            postIfPermitted(id, builder.build())
        }

        override fun postService(
            title: String,
            text: String,
            paused: Boolean,
            actions: List<NotifAction>,
        ) {
            val displayTitle =
                if (paused) title + context.getString(R.string.notif_service_paused_suffix) else title
            val builder =
                NotificationCompat
                    .Builder(context, NotifIds.CHANNEL_SERVICE)
                    .setSmallIcon(R.drawable.ic_stat_fl)
                    .setContentTitle(displayTitle)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(deeplinkIntent(NotifDeeplinks.DASHBOARD, NotifIds.ID_SERVICE))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
            actions.forEachIndexed { index, action ->
                builder.addAction(
                    0,
                    action.title,
                    deeplinkIntent(action.deeplinkOrAction, actionRequestCode(NotifIds.ID_SERVICE, index)),
                )
            }
            // Not gated by category prefs or quiet hours — the system requires a
            // visible notification while the foreground service runs. Still skip
            // (never crash) when POST_NOTIFICATIONS is missing on 33+.
            if (!hasPostPermission()) return
            postIfPermitted(NotifIds.ID_SERVICE, builder.build())
        }

        override fun cancel(id: Int) {
            runCatching { manager.cancel(id) }
            var summaryToCancel: Int? = null
            synchronized(groupsLock) {
                val entry = groupedIds.entries.firstOrNull { id in it.value } ?: return
                entry.value.remove(id)
                if (entry.value.size <= 1) {
                    groupedIds.remove(entry.key)
                    summaryToCancel = NotifIds.summaryId(entry.key)
                }
            }
            summaryToCancel?.let { runCatching { manager.cancel(it) } }
        }

        override fun cancelAll() {
            runCatching { manager.cancelAll() }
            synchronized(groupsLock) { groupedIds.clear() }
        }

        // -----------------------------------------------------------------
        // Internals
        // -----------------------------------------------------------------

        /** Latest [AppSettings], cached for [PREFS_TTL_MS] to avoid a DataStore read per post. */
        private fun currentSettings(): AppSettings {
            val now = SystemClock.elapsedRealtime()
            synchronized(prefsLock) {
                cachedSettings?.let { cached ->
                    if (now - cachedAtMs < PREFS_TTL_MS) return cached
                }
            }
            val fresh = runCatching { runBlocking { settingsRepository.settings.first() } }.getOrNull()
            val effective = fresh ?: synchronized(prefsLock) { cachedSettings } ?: AppSettings()
            synchronized(prefsLock) {
                cachedSettings = effective
                cachedAtMs = now
            }
            return effective
        }

        /** Per-category prefs; null for [NotifCategory.SERVICE] (no user-facing pref). */
        private fun categoryPrefs(
            settings: AppSettings,
            category: NotifCategory,
        ): NotificationCategoryPrefs? =
            when (category) {
                NotifCategory.FAUCET -> settings.notifications.faucet
                NotifCategory.WALLET_BALANCE -> settings.notifications.walletBalance
                NotifCategory.COMPUTE_MINERS -> settings.notifications.computeMiners
                NotifCategory.TRANSACTIONS -> settings.notifications.transactions
                NotifCategory.VOUCHER -> settings.notifications.voucher
                NotifCategory.AUTOMATION -> settings.notifications.automation
                NotifCategory.SERVICE -> null
            }

        /**
         * Failures are marked by engines with a "[FAIL]" title prefix (see
         * [NOTIF_FAIL_PREFIX]); `failuresOnly` categories keep everything else
         * silent. The body prefix is honored too as a defensive fallback.
         */
        private fun isFailure(
            title: String,
            text: String,
        ): Boolean = title.startsWith(NOTIF_FAIL_PREFIX) || text.startsWith(NOTIF_FAIL_PREFIX)

        private fun hasPostPermission(): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        /**
         * Posts one notification ONLY when POST_NOTIFICATIONS is granted (or
         * unnecessary below API 33). The runtime-permission check sits inline
         * so Android Lint can verify it; transport failures never throw.
         */
        private fun postIfPermitted(
            id: Int,
            notification: android.app.Notification,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { manager.notify(id, notification) }
            }
        }

        /**
         * Pushes the sound/vibration prefs into the channel. Channel importance
         * is fixed per category at creation time (the system owns it from then
         * on), but sound/vibration can still be tuned unless the user changed
         * them manually. Skipped when the prefs are unchanged since last post.
         */
        private fun applyChannelPrefs(
            category: NotifCategory,
            prefs: NotificationCategoryPrefs?,
        ) {
            if (prefs == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            synchronized(prefsLock) {
                if (appliedChannelPrefs[category] == prefs) return
            }
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = nm.getNotificationChannel(NotifIds.channel(category)) ?: return
            if (prefs.sound) {
                channel.setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
            } else {
                channel.setSound(null, null)
            }
            channel.enableVibration(prefs.vibration)
            runCatching { nm.createNotificationChannel(channel) }
            synchronized(prefsLock) { appliedChannelPrefs[category] = prefs }
        }

        private fun persistHistory(
            category: NotifCategory,
            title: String,
            body: String,
            deeplink: String,
        ) {
            val entry =
                NotificationHistoryEntity(
                    category = category.name,
                    title = title,
                    body = body,
                    postedAtEpochMs = System.currentTimeMillis(),
                    deeplink = deeplink,
                )
            runCatching {
                runBlocking {
                    notificationHistoryDao.insert(entry)
                    if (insertCount.incrementAndGet() % PRUNE_EVERY == 0L) {
                        notificationHistoryDao.pruneKeeping(HISTORY_KEEP)
                    }
                }
            }
        }

        private fun postGroupSummary(
            category: NotifCategory,
            groupKey: String,
            count: Int,
        ) {
            val summary =
                NotificationCompat
                    .Builder(context, NotifIds.channel(category))
                    .setSmallIcon(R.drawable.ic_stat_fl)
                    .setContentTitle(context.getString(channelNameRes(category)))
                    .setContentText(context.getString(R.string.notif_group_summary_text, count))
                    .setContentIntent(deeplinkIntent(NotifDeeplinks.DASHBOARD, NotifIds.summaryId(category)))
                    .setAutoCancel(true)
                    .setGroup(groupKey)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .build()
            postIfPermitted(NotifIds.summaryId(category), summary)
        }

        private fun channelNameRes(category: NotifCategory): Int =
            when (category) {
                NotifCategory.FAUCET -> R.string.notif_channel_faucet
                NotifCategory.WALLET_BALANCE -> R.string.notif_channel_wallet_balance
                NotifCategory.COMPUTE_MINERS -> R.string.notif_channel_compute_miners
                NotifCategory.TRANSACTIONS -> R.string.notif_channel_transactions
                NotifCategory.VOUCHER -> R.string.notif_channel_voucher
                NotifCategory.AUTOMATION -> R.string.notif_channel_automation
                NotifCategory.SERVICE -> R.string.notif_channel_service
            }

        private fun deeplinkIntent(
            deeplink: String,
            requestCode: Int,
        ): PendingIntent {
            val intent =
                Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = Uri.parse(deeplink)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        /** Unique, stable action-button request code for one notification id + slot. */
        private fun actionRequestCode(
            id: Int,
            index: Int,
        ): Int = id * 1000 + index

        private companion object {
            /** Settings snapshot cache TTL. */
            const val PREFS_TTL_MS = 5_000L

            /** Prune the history table every N inserts. */
            const val PRUNE_EVERY = 50L

            /** History rows kept after a prune. */
            const val HISTORY_KEEP = 500
        }
    }
