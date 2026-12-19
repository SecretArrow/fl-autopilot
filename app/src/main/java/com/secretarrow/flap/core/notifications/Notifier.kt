package com.secretarrow.flap.core.notifications

/**
 * Notification categories. Each maps to one Android notification channel and to
 * one [com.secretarrow.flap.core.data.model.NotificationCategoryPrefs] entry
 * (except [SERVICE], which is the foreground-service notification and is never
 * subject to per-category suppression).
 */
enum class NotifCategory { FAUCET, WALLET_BALANCE, COMPUTE_MINERS, TRANSACTIONS, VOUCHER, AUTOMATION, SERVICE }

/**
 * Title prefix engines use to mark a notification as a FAILURE. The
 * `failuresOnly` per-category preference keeps success notifications silent and
 * only lets titles (or bodies) starting with this prefix through.
 */
const val NOTIF_FAIL_PREFIX: String = "[FAIL]"

/**
 * Notification contract. Implementations must check the system permission, the
 * in-app per-category prefs, quiet hours and sensitive-info redaction before
 * posting, and reuse stable IDs per logical event so updates replace (never
 * stack) notifications. Every post is also persisted to the notification
 * history (Notification Center) even when the system notification is
 * suppressed.
 */
interface Notifier {
    /** Creates the notification channels (idempotent; call once at app start). */
    fun ensureChannels()

    /** True when the app may post system notifications at all. */
    fun areNotificationsEnabled(): Boolean

    /**
     * Posts one notification on the channel of [category].
     *
     * @param category channel + prefs bucket; [NotifCategory.SERVICE] is not
     *   postable here (use [postService]).
     * @param id stable id for this logical event — re-posting with the same id
     *   replaces the previous notification (dedupe). Use [NotifIds.eventId].
     * @param title headline; failures should start with [NOTIF_FAIL_PREFIX].
     * @param text body; FLOP amounts and SS58 addresses are redacted when the
     *   category pref `showSensitiveInfo` is false.
     * @param deeplink flap://… route opened on tap.
     * @param ongoing sticky (cannot be swiped away) — e.g. running sessions.
     * @param actions buttons rendered as deep-link PendingIntents.
     * @param progress optional (current, max) rendered as a progress bar.
     */
    fun post(
        category: NotifCategory,
        id: Int,
        title: String,
        text: String,
        deeplink: String,
        ongoing: Boolean = false,
        actions: List<NotifAction> = emptyList(),
        progress: Pair<Int, Int>? = null,
    )

    /**
     * Updates the foreground-service notification (channel `flap_service`, id
     * [NotifIds.ID_SERVICE], ongoing, low importance). Not subject to category
     * prefs, quiet hours or redaction gates — the system requires it while the
     * service runs. [paused] appends a marker to the title.
     */
    fun postService(
        title: String,
        text: String,
        paused: Boolean,
        actions: List<NotifAction>,
    )

    /** Cancels the notification with [id] (also cancels its group summary). */
    fun cancel(id: Int)

    /** Cancels every notification posted by the app. */
    fun cancelAll()
}

/**
 * One action button on a notification. [deeplinkOrAction] is a flap:// deep
 * link (see [NotifDeeplinks]); the MainActivity intent filter resolves it and
 * the UI navigates accordingly.
 */
data class NotifAction(
    val title: String,
    val deeplinkOrAction: String,
)

/**
 * Stable channel and notification ids.
 *
 * ID scheme:
 * - Each category owns a base id: FAUCET 1100, WALLET_BALANCE 1200,
 *   COMPUTE_MINERS 1300, TRANSACTIONS 1400, VOUCHER 1500, AUTOMATION 1600,
 *   SERVICE 2001 (the foreground-service notification uses the SERVICE base
 *   id directly, see [ID_SERVICE]).
 * - Per-event ids are `base + seq` where seq is a per-category rotating
 *   counter 0..99 (see [eventId]), so a category never collides with another.
 *   DEDUPE RULE: updates of the same logical event MUST reuse the SAME id —
 *   re-posting replaces the previous notification instead of stacking a new
 *   one. The rotating window simply bounds the worst case to 100 live
 *   notifications per category.
 * - Group summaries use [summaryId] (base + 1000) which never collides with
 *   event ids (1100..1699) or the service id (2001).
 */
object NotifIds {
    const val CHANNEL_FAUCET = "flap_faucet"
    const val CHANNEL_WALLET_BALANCE = "flap_wallet_balance"
    const val CHANNEL_COMPUTE_MINERS = "flap_compute_miners"
    const val CHANNEL_TRANSACTIONS = "flap_transactions"
    const val CHANNEL_VOUCHER = "flap_voucher"
    const val CHANNEL_AUTOMATION = "flap_automation"
    const val CHANNEL_SERVICE = "flap_service"

    const val BASE_FAUCET = 1100
    const val BASE_WALLET_BALANCE = 1200
    const val BASE_COMPUTE_MINERS = 1300
    const val BASE_TRANSACTIONS = 1400
    const val BASE_VOUCHER = 1500
    const val BASE_AUTOMATION = 1600
    const val BASE_SERVICE = 2001

    /** The foreground-service notification id ([BASE_SERVICE]). */
    const val ID_SERVICE = BASE_SERVICE

    /** Size of the rotating per-category event window (seq 0..99). */
    const val SEQ_RANGE = 100
    private const val SUMMARY_OFFSET = 1000

    /** Channel id for [category]. */
    fun channel(category: NotifCategory): String =
        when (category) {
            NotifCategory.FAUCET -> CHANNEL_FAUCET
            NotifCategory.WALLET_BALANCE -> CHANNEL_WALLET_BALANCE
            NotifCategory.COMPUTE_MINERS -> CHANNEL_COMPUTE_MINERS
            NotifCategory.TRANSACTIONS -> CHANNEL_TRANSACTIONS
            NotifCategory.VOUCHER -> CHANNEL_VOUCHER
            NotifCategory.AUTOMATION -> CHANNEL_AUTOMATION
            NotifCategory.SERVICE -> CHANNEL_SERVICE
        }

    /** Base id for [category]. */
    fun base(category: NotifCategory): Int =
        when (category) {
            NotifCategory.FAUCET -> BASE_FAUCET
            NotifCategory.WALLET_BALANCE -> BASE_WALLET_BALANCE
            NotifCategory.COMPUTE_MINERS -> BASE_COMPUTE_MINERS
            NotifCategory.TRANSACTIONS -> BASE_TRANSACTIONS
            NotifCategory.VOUCHER -> BASE_VOUCHER
            NotifCategory.AUTOMATION -> BASE_AUTOMATION
            NotifCategory.SERVICE -> BASE_SERVICE
        }

    /**
     * Event id for [category] and the rotating counter [seq] (negative seq is
     * wrapped). Same category + same seq = same id = notification replaced.
     */
    fun eventId(
        category: NotifCategory,
        seq: Int,
    ): Int = base(category) + (((seq % SEQ_RANGE) + SEQ_RANGE) % SEQ_RANGE)

    /** Group summary id for [category] (never collides with event ids). */
    fun summaryId(category: NotifCategory): Int = base(category) + SUMMARY_OFFSET
}

/**
 * Deep links used by notification content taps and action buttons. The
 * pause/resume/stop links drive the automation service (Wave 3 UI handles
 * them); all of them resolve through the MainActivity `flap://` intent filter.
 */
object NotifDeeplinks {
    const val DASHBOARD = "flap://dashboard"
    const val SETTINGS = "flap://settings"
    const val PAUSE = "flap://pause"
    const val RESUME = "flap://resume"
    const val STOP = "flap://stop"
    const val TRANSACTIONS = "flap://transactions"
    const val RECOVERY = "flap://recovery"
    const val VOUCHERS = "flap://vouchers"
}
