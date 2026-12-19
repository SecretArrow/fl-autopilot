package com.secretarrow.flap.core.notifications

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.secretarrow.flap.core.data.db.NotificationHistoryDao
import com.secretarrow.flap.core.data.db.NotificationHistoryEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow

/**
 * Facade for the in-app Notification Center screen: observable history, the
 * unread badge count, read-state mutations and "clear all". System
 * notifications themselves are posted through [SystemNotifier] — this class
 * only reads/writes the history.
 *
 * Runtime permission: `registerForActivityResult` launchers cannot live in a
 * plain singleton, so the screen owns the launcher and this facade exposes the
 * predicate. Usage from the Compose screen:
 * ```
 * val center: NotificationCenter = ...
 * val context = LocalContext.current
 * val launcher = rememberLauncherForActivityResult(
 *     ActivityResultContracts.RequestPermission(),
 * ) { granted -> if (granted) notifier.ensureChannels() }
 * if (center.needsPermission(context)) {
 *     // show an InlineBanner with a button:
 *     // launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
 * }
 * ```
 * On Android < 13 [needsPermission] is always false (no runtime permission).
 */
@Singleton
class NotificationCenter
    @Inject
    constructor(
        private val notificationHistoryDao: NotificationHistoryDao,
    ) {
        /** Newest-first notification history (bounded by the DAO, default 200 rows). */
        val history: Flow<List<NotificationHistoryEntity>> = notificationHistoryDao.observeRecent()

        /** Live unread count for badges. */
        val unreadCount: Flow<Int> = notificationHistoryDao.unreadCount()

        /** Marks one history row as read (row tapped in the center). */
        suspend fun markRead(id: Long) = notificationHistoryDao.markRead(id)

        /** Marks every history row as read. */
        suspend fun markAllRead() = notificationHistoryDao.markAllRead()

        /** Deletes the whole history ("Clear all" action). */
        suspend fun clear() = notificationHistoryDao.clear()

        /** True while Android 13+ has not granted POST_NOTIFICATIONS. */
        fun needsPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
    }
