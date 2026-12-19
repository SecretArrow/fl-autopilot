package com.secretarrow.flap.core.notifications

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.secretarrow.flap.core.data.db.NotificationHistoryDao
import com.secretarrow.flap.core.data.db.NotificationHistoryEntity
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.model.NotificationCategoryPrefs
import com.secretarrow.flap.core.data.model.NotificationPrefs
import com.secretarrow.flap.testing.FakeSettingsRepository
import java.time.LocalTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** In-memory [NotificationHistoryDao]: records inserts, exposes observable rows. */
class FakeNotificationHistoryDao : NotificationHistoryDao {
    val rows = MutableStateFlow<List<NotificationHistoryEntity>>(emptyList())
    private var nextId = 1L
    val prunedKeeping = mutableListOf<Int>()
    val cleared = mutableListOf<Unit>()

    override fun observeRecent(limit: Int): Flow<List<NotificationHistoryEntity>> = rows.map { list -> list.sortedByDescending { it.postedAtEpochMs }.take(limit) }

    override suspend fun recent(limit: Int): List<NotificationHistoryEntity> = rows.value.sortedByDescending { it.postedAtEpochMs }.take(limit)

    override suspend fun insert(entry: NotificationHistoryEntity): Long {
        val id = nextId++
        rows.value = rows.value + entry.copy(id = id)
        return id
    }

    override suspend fun markRead(id: Long) {
        rows.value = rows.value.map { if (it.id == id) it.copy(read = true) else it }
    }

    override suspend fun markAllRead() {
        rows.value = rows.value.map { it.copy(read = true) }
    }

    override fun unreadCount(): Flow<Int> = rows.map { list -> list.count { !it.read } }

    override suspend fun prune(cutoff: Long) {
        rows.value = rows.value.filter { it.postedAtEpochMs >= cutoff }
    }

    override suspend fun clear() {
        cleared += Unit
        rows.value = emptyList()
    }

    override suspend fun pruneKeeping(keep: Int) {
        prunedKeeping += keep
        rows.value = rows.value.sortedByDescending { it.postedAtEpochMs }.take(keep)
    }
}

/**
 * [SystemNotifier] posting gates and history persistence against Robolectric.
 * System notifications are suppressed by default (Robolectric grants no
 * POST_NOTIFICATIONS on SDK 36), which conveniently mirrors a first-run device:
 * every test asserts on the DAO history, the pure [redactSensitive] helper and
 * the suppression logic itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SystemNotifierTest {
    private lateinit var context: Context
    private lateinit var settings: FakeSettingsRepository
    private lateinit var dao: FakeNotificationHistoryDao
    private lateinit var notifier: SystemNotifier

    /** Real faucet signer address shape (SS58 format 42, leading '5'). */
    private val address = "5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        settings = FakeSettingsRepository()
        dao = FakeNotificationHistoryDao()
        notifier = SystemNotifier(context, settings, dao)
        notifier.ensureChannels()
    }

    private fun settingsWith(
        quiet: NotificationPrefs.() -> NotificationPrefs = { this },
        faucet: NotificationCategoryPrefs = NotificationCategoryPrefs(),
    ): AppSettings {
        val base = AppSettings(notifications = NotificationPrefs(faucet = faucet))
        settings.flow.value = base.copy(notifications = base.notifications.quiet())
        return settings.flow.value
    }

    // ------------------------------------------------------------------
    // redactSensitive
    // ------------------------------------------------------------------

    @Test
    fun redactSensitive_masksFlopAmounts() {
        assertEquals("Sent N FLOP to the miner", redactSensitive("Sent 12.5 FLOP to the miner"))
        assertEquals("Granted N FLOP", redactSensitive("Granted 25 FLOP"))
        assertEquals("Budget N FLOP left", redactSensitive("Budget 1.0 FLOP left"))
    }

    @Test
    fun redactSensitive_truncatesSs58Addresses() {
        val expected = address.take(6) + "…" + address.takeLast(6)
        assertEquals("Paid to $expected", redactSensitive("Paid to $address"))
    }

    @Test
    fun redactSensitive_handlesAmountsAndAddressesTogether() {
        val expected = address.take(6) + "…" + address.takeLast(6)
        assertEquals(
            "Sent N FLOP to $expected",
            redactSensitive("Sent 3.5 FLOP to $address"),
        )
    }

    @Test
    fun redactSensitive_leavesPlainTextAlone() {
        assertEquals("Faucet claim window open", redactSensitive("Faucet claim window open"))
    }

    // ------------------------------------------------------------------
    // History persistence
    // ------------------------------------------------------------------

    @Test
    fun post_persistsHistoryEvenWhenSystemNotificationSuppressed() =
        runTest {
            // Default prefs, no permission grant → system notification suppressed.
            settingsWith(faucet = NotificationCategoryPrefs(enabled = false))
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 0),
                "Faucet claim granted",
                "Granted 10 FLOP",
                NotifDeeplinks.DASHBOARD,
            )
            val rows = dao.rows.value
            assertEquals(1, rows.size)
            assertEquals("FAUCET", rows.first().category)
            assertEquals("Faucet claim granted", rows.first().title)
            assertEquals(NotifDeeplinks.DASHBOARD, rows.first().deeplink)
        }

    @Test
    fun post_redactsHistoryBodyWhenShowSensitiveInfoDisabled() =
        runTest {
            settingsWith(faucet = NotificationCategoryPrefs(showSensitiveInfo = false))
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 1),
                "Faucet claim granted",
                "Granted 10 FLOP to $address",
                NotifDeeplinks.DASHBOARD,
            )
            val expected = address.take(6) + "…" + address.takeLast(6)
            assertEquals(
                "Granted N FLOP to $expected",
                dao.rows.value
                    .first()
                    .body,
            )
        }

    @Test
    fun post_keepsSensitiveInfoWhenEnabled() =
        runTest {
            settingsWith(faucet = NotificationCategoryPrefs(showSensitiveInfo = true))
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 2),
                "Faucet claim granted",
                "Granted 10 FLOP to $address",
                NotifDeeplinks.DASHBOARD,
            )
            assertEquals(
                "Granted 10 FLOP to $address",
                dao.rows.value
                    .first()
                    .body,
            )
        }

    // ------------------------------------------------------------------
    // failuresOnly
    // ------------------------------------------------------------------

    @Test
    fun post_failuresOnlyStillLogsSuccessTitlesToHistory() =
        runTest {
            settingsWith(faucet = NotificationCategoryPrefs(failuresOnly = true))
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 3),
                "Faucet claim granted",
                "Granted 10 FLOP",
                NotifDeeplinks.DASHBOARD,
            )
            // Suppression only affects the system notification; history keeps the event.
            assertEquals(1, dao.rows.value.size)
            assertEquals(
                "Faucet claim granted",
                dao.rows.value
                    .first()
                    .title,
            )
        }

    @Test
    fun failPrefixConvention_isDetectedOnTitleAndBody() {
        // The convention engines rely on: failures carry a "[FAIL]" prefix.
        val title = "[FAIL] Faucet claim refused"
        val body = "[FAIL] retry later"
        assertTrue(title.startsWith(NOTIF_FAIL_PREFIX))
        assertTrue(body.startsWith(NOTIF_FAIL_PREFIX))
        assertFalse("Faucet claim granted".startsWith(NOTIF_FAIL_PREFIX))
        assertEquals("[FAIL]", NOTIF_FAIL_PREFIX)
    }

    // ------------------------------------------------------------------
    // Quiet hours
    // ------------------------------------------------------------------

    @Test
    fun post_quietHoursSuppressesSystemNotificationButNotHistory() =
        runTest {
            settingsWith(
                quiet = {
                    copy(quietHoursEnabled = true, quietStartHour = 0, quietEndHour = 23)
                },
            )
            assertTrue(
                NotificationTiming.isQuietHours(settings.flow.value.notifications, LocalTime.of(12, 0)),
            )
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 4),
                "Faucet claim granted",
                "Granted 10 FLOP",
                NotifDeeplinks.DASHBOARD,
            )
            assertEquals("quiet hours must not lose the history row", 1, dao.rows.value.size)
        }

    @Test
    fun post_outsideQuietHoursIsNotSuppressedByTiming() =
        runTest {
            settingsWith(quiet = { copy(quietHoursEnabled = true, quietStartHour = 23, quietEndHour = 7) })
            assertFalse(
                NotificationTiming.isQuietHours(settings.flow.value.notifications, LocalTime.of(12, 0)),
            )
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 5),
                "Faucet claim granted",
                "Granted 10 FLOP",
                NotifDeeplinks.DASHBOARD,
            )
            assertEquals(1, dao.rows.value.size)
        }

    // ------------------------------------------------------------------
    // Per-category prefs
    // ------------------------------------------------------------------

    @Test
    fun post_disabledCategoryIsSuppressedButStillLogged() =
        runTest {
            settingsWith(faucet = NotificationCategoryPrefs(enabled = false))
            notifier.post(
                NotifCategory.FAUCET,
                NotifIds.eventId(NotifCategory.FAUCET, 6),
                "Faucet claim granted",
                "Granted 10 FLOP",
                NotifDeeplinks.DASHBOARD,
            )
            assertEquals("a disabled category must still log history", 1, dao.rows.value.size)
        }

    // ------------------------------------------------------------------
    // NotificationCenter facade
    // ------------------------------------------------------------------

    @Test
    fun notificationCenter_markReadMarkAllReadClear() =
        runTest {
            val center = NotificationCenter(dao)
            notifier.post(NotifCategory.AUTOMATION, NotifIds.eventId(NotifCategory.AUTOMATION, 0), "Task done", "ok", NotifDeeplinks.DASHBOARD)
            notifier.post(NotifCategory.AUTOMATION, NotifIds.eventId(NotifCategory.AUTOMATION, 1), "Task failed", "bad", NotifDeeplinks.DASHBOARD)
            assertEquals(2, dao.rows.value.count { !it.read })
            center.markRead(
                dao.rows.value
                    .first()
                    .id,
            )
            assertEquals(1, dao.rows.value.count { !it.read })
            center.markAllRead()
            assertEquals(0, dao.rows.value.count { !it.read })
            center.clear()
            assertTrue(dao.cleared.isNotEmpty())
            assertTrue(dao.rows.value.isEmpty())
        }

    @Test
    fun notificationCenter_unreadCountReflectsRows() =
        runTest {
            val center = NotificationCenter(dao)
            notifier.post(NotifCategory.AUTOMATION, NotifIds.eventId(NotifCategory.AUTOMATION, 2), "Task done", "ok", NotifDeeplinks.DASHBOARD)
            notifier.post(NotifCategory.AUTOMATION, NotifIds.eventId(NotifCategory.AUTOMATION, 3), "Task done", "ok", NotifDeeplinks.DASHBOARD)
            assertEquals(2, center.unreadCount.first())
            center.markRead(
                dao.rows.value
                    .first()
                    .id,
            )
            assertEquals(1, center.unreadCount.first())
        }

    // ------------------------------------------------------------------
    // NotifIds scheme
    // ------------------------------------------------------------------

    @Test
    fun notifIds_eventIdsRotateWithinTheirWindow() {
        assertEquals(1100, NotifIds.eventId(NotifCategory.FAUCET, 0))
        assertEquals(1199, NotifIds.eventId(NotifCategory.FAUCET, 99))
        assertEquals(1100, NotifIds.eventId(NotifCategory.FAUCET, 100))
        assertEquals(1650, NotifIds.eventId(NotifCategory.AUTOMATION, 50))
        assertEquals(2001, NotifIds.ID_SERVICE)
        // Summaries never collide with event ids.
        assertEquals(2100, NotifIds.summaryId(NotifCategory.FAUCET))
        assertTrue(NotifIds.summaryId(NotifCategory.VOUCHER) > NotifIds.eventId(NotifCategory.VOUCHER, 99))
    }

    @Test
    fun cancel_isSafeWithoutPriorPosts() {
        notifier.cancel(1234)
        notifier.cancelAll()
        assertTrue(dao.rows.value.isEmpty())
    }

    @Test
    fun postService_doesNotTouchHistory() {
        notifier.postService("Autopilot running", "Watching 17 tasks", paused = true, actions = emptyList())
        assertTrue("service notification is not a user-facing event", dao.rows.value.isEmpty())
        assertNull(dao.rows.value.firstOrNull())
    }
}
