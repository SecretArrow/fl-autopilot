package com.secretarrow.flap.testing

import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.FlCoreException
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.model.CampaignPhase
import com.secretarrow.flap.core.data.model.CampaignStatus
import com.secretarrow.flap.core.data.model.ClaimEligibility
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.model.CoreVersion
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimResult
import com.secretarrow.flap.core.data.model.FaucetClaimState
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetPerClientSnapshot
import com.secretarrow.flap.core.data.model.FaucetPoolSnapshot
import com.secretarrow.flap.core.data.model.FaucetStatus
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.data.model.NotificationPrefs
import com.secretarrow.flap.core.data.model.TaskCategory
import com.secretarrow.flap.core.data.model.TaskDifficulty
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.ActivityRepository
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NotifAction
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.Notifier
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Deterministic in-memory fakes for every injectable dependency of the app.
 * They never touch the network, the Android Keystore, or FlCore JNI.
 */
class FakeFlCoreBridge : FlCoreBridge {
    var versionResult: CoreVersion = testCoreVersion()
    var generateMnemonicResult: String = TEST_MNEMONIC_12
    var verifyMnemonicResult: Boolean = true
    var importWalletAddress: String = TEST_ADDRESS
    var balanceResult: AccountBalance = testBalance()
    var faucetStatusResult: FaucetStatus = testFaucetStatus()
    var faucetClaimResult: FaucetClaimResult =
        FaucetClaimResult(granted = true, amountFlop = "10", requiresWeb = false, url = "https://faucet.flop.network", message = "Granted 10 FLOP")
    var networkStatsResult: NetworkStats = testNetworkStats()
    var leaderboardResult: List<MinerInfo> = emptyList()
    var aiChatResult: AiChatResult = AiChatResult(content = "test answer", model = "test-model", promptTokens = 12, completionTokens = 34)
    var aiModelsResult: List<String> = listOf("model-a", "model-b")
    var didResult: DidKey = DidKey(did = "did:key:z6MkTest", secretHex = "001122")
    var faucetChainInfoResult: FaucetChainInfo =
        FaucetChainInfo(
            network = "testnet",
            chain = "FLOP Testnet",
            genesisHash = "0x" + "00".repeat(32),
            ss58Format = 42,
            decimals = 18,
            tokenSymbol = "FLOP",
            rpc = "https://rpc.flop.network",
        )
    var faucetStatusV2Result: FaucetStatusSnapshot =
        FaucetStatusSnapshot(
            status = "running",
            funded = true,
            balanceFlop = 1_000_000,
            minBalanceFlop = 100,
            dailyCapLimitFlop = 10,
            dailyCapUsedFlop = 0,
            dailyCapRemainingFlop = 10,
            grantFlop = 10,
            refillFlop = 10,
            rolling24hCapFlop = 10,
            minimumRefillSpendFlop = 0.5,
            cooldownSeconds = 86_400,
            pendingGrants = 0,
            chatStarterAvailable = true,
            asOfEpochMs = 0,
        )
    var faucetClaimSignedResult: FaucetClaimV2Result =
        FaucetClaimV2Result(
            kind = ClaimOutcomeKind.Granted,
            amountFlop = 10,
            txHash = "0x" + "ab".repeat(32),
            transferStatus = "included",
        )
    var faucetClaimStatusResult: FaucetClaimV2Result =
        FaucetClaimV2Result(
            kind = ClaimOutcomeKind.Unknown,
            reason = "grant_pending",
            receipt = "0x" + "11".repeat(16),
            message = "Claim status unavailable. Reconcile the original nonce.",
        )
    var sr25519SignResult: String = "0x" + "cd".repeat(64)
    var sr25519VerifyResult: Boolean = true

    /**
     * When true, [generateMnemonic] returns a UNIQUE per-call phrase and
     * [importWallet] derives the address deterministically from that phrase
     * (multi-wallet batch tests need distinct seeds). The phrases are NOT valid
     * BIP39 — they only need to be distinct.
     */
    var uniqueWallets: Boolean = false

    private var uniqueWalletCounter: Int = 0

    var generateMnemonicError: Throwable? = null
    var verifyMnemonicError: Throwable? = null
    var importWalletError: Throwable? = null
    var balanceError: Throwable? = null
    var faucetStatusError: Throwable? = null
    var faucetClaimError: Throwable? = null
    var networkStatsError: Throwable? = null
    var leaderboardError: Throwable? = null
    var aiChatError: Throwable? = null
    var aiModelsError: Throwable? = null

    val generateMnemonicCalls = mutableListOf<Int>()
    val verifyMnemonicCalls = mutableListOf<String>()
    val importWalletCalls = mutableListOf<String>()
    val balanceCalls = mutableListOf<String>()
    val faucetStatusCalls = mutableListOf<Unit>()
    val faucetClaimCalls = mutableListOf<String>()
    val networkStatsCalls = mutableListOf<Unit>()
    val leaderboardCalls = mutableListOf<Unit>()
    val aiChatCalls = mutableListOf<Pair<AiProviderConfig, List<AiMessage>>>()
    val aiModelsCalls = mutableListOf<AiProviderConfig>()
    val faucetChainInfoCalls = mutableListOf<Unit>()
    val faucetStatusV2Calls = mutableListOf<Unit>()
    val faucetClaimSignedCalls = mutableListOf<Triple<String, String, String>>()
    val faucetClaimSignedAsyncClaims = mutableListOf<Boolean>()
    val faucetClaimStatusCalls = mutableListOf<String>()
    val sr25519SignCalls = mutableListOf<Pair<String, String>>()
    val sr25519VerifyCalls = mutableListOf<Triple<String, String, String>>()
    var createDidCalls: Int = 0

    override suspend fun version(): CoreVersion = versionResult

    override suspend fun generateMnemonic(words: Int): String {
        generateMnemonicCalls += words
        generateMnemonicError?.let { throw it }
        if (uniqueWallets) {
            uniqueWalletCounter++
            return "unique test seed phrase number $uniqueWalletCounter"
        }
        return generateMnemonicResult
    }

    override suspend fun verifyMnemonic(mnemonic: String): Boolean {
        verifyMnemonicCalls += mnemonic
        verifyMnemonicError?.let { throw it }
        return verifyMnemonicResult
    }

    override suspend fun importWallet(mnemonic: String): String {
        importWalletCalls += mnemonic
        importWalletError?.let { throw it }
        if (uniqueWallets) return "5Unique${mnemonic.hashCode()}"
        return importWalletAddress
    }

    override suspend fun balance(address: String): AccountBalance {
        balanceCalls += address
        balanceError?.let { throw it }
        return balanceResult
    }

    override suspend fun faucetStatus(): FaucetStatus {
        faucetStatusCalls += Unit
        faucetStatusError?.let { throw it }
        return faucetStatusResult
    }

    override suspend fun faucetClaim(address: String): FaucetClaimResult {
        faucetClaimCalls += address
        faucetClaimError?.let { throw it }
        return faucetClaimResult
    }

    override suspend fun networkStats(): NetworkStats {
        networkStatsCalls += Unit
        networkStatsError?.let { throw it }
        return networkStatsResult
    }

    override suspend fun leaderboard(): List<MinerInfo> {
        leaderboardCalls += Unit
        leaderboardError?.let { throw it }
        return leaderboardResult
    }

    override suspend fun aiChat(
        config: AiProviderConfig,
        messages: List<AiMessage>,
    ): AiChatResult {
        aiChatCalls += config to messages
        aiChatError?.let { throw it }
        return aiChatResult
    }

    override suspend fun aiModels(config: AiProviderConfig): List<String> {
        aiModelsCalls += config
        aiModelsError?.let { throw it }
        return aiModelsResult
    }

    override suspend fun createDid(): DidKey {
        createDidCalls++
        return didResult
    }

    override suspend fun didSign(
        secretHex: String,
        message: String,
    ): String = "test-signature"

    override suspend fun technocoreSignedUrl(
        secretHex: String,
        room: String,
        nick: String,
        text: String,
    ): String = "https://technocore.chat/r/$room/say-signed/test/$text"

    override suspend fun faucetChainInfo(): FaucetChainInfo {
        faucetChainInfoCalls += Unit
        return faucetChainInfoResult
    }

    override suspend fun faucetStatusV2(): FaucetStatusSnapshot {
        faucetStatusV2Calls += Unit
        return faucetStatusV2Result
    }

    override suspend fun faucetClaimSigned(
        address: String,
        nonce: String,
        signatureHex: String,
        asyncClaims: Boolean,
    ): FaucetClaimV2Result {
        faucetClaimSignedCalls += Triple(address, nonce, signatureHex)
        faucetClaimSignedAsyncClaims += asyncClaims
        return faucetClaimSignedResult
    }

    override suspend fun faucetClaimStatus(receipt: String): FaucetClaimV2Result {
        faucetClaimStatusCalls += receipt
        return faucetClaimStatusResult
    }

    override suspend fun sr25519SignMessage(
        mnemonic: String,
        message: String,
    ): String {
        sr25519SignCalls += mnemonic to message
        return sr25519SignResult
    }

    override suspend fun sr25519VerifySignature(
        signatureHex: String,
        message: String,
        publicKeyHex: String,
    ): Boolean {
        sr25519VerifyCalls += Triple(signatureHex, message, publicKeyHex)
        return sr25519VerifyResult
    }
}

class FakeWalletRepository : WalletRepository {
    val accountsFlow = MutableStateFlow<List<WalletAccount>>(emptyList())
    val activeIdFlow = MutableStateFlow<String?>(null)
    val seeds = mutableMapOf<String, String>()
    val didSignCalls = mutableListOf<Pair<String, String>>()
    val didUrlCalls = mutableListOf<Triple<String, String, String>>()
    var didSignatureResult: String = "test-signature"
    var didError: Throwable? = null

    /** When set, [accounts] throws instead of emitting (used for Error-state UI tests). */
    var failAccounts: Boolean = false

    override val accounts: Flow<List<WalletAccount>>
        get() = if (failAccounts) flow { throw IllegalStateException("datastore broken") } else accountsFlow

    override val activeAccount: Flow<WalletAccount?> =
        combine(accounts, activeIdFlow) { accounts, activeId ->
            accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()
        }

    var nextAccountIndex: Int = 0
    var createWalletError: Throwable? = null
    var importWalletError: Throwable? = null
    var refreshBalanceError: Throwable? = null
    var didResult: DidKey = DidKey(did = "did:key:z6MkFake", secretHex = "aabb")

    val createWalletCalls = mutableListOf<Pair<String, Int>>()
    val importWalletCalls = mutableListOf<Pair<String, String>>()
    val setActiveCalls = mutableListOf<String>()
    val deleteCalls = mutableListOf<String>()
    val revealMnemonicCalls = mutableListOf<String>()
    val refreshBalanceCalls = mutableListOf<String>()
    val didCalls = mutableListOf<String>()

    override suspend fun createWallet(
        name: String,
        words: Int,
    ): WalletAccount {
        createWalletCalls += name to words
        createWalletError?.let { throw it }
        return addAccount(name)
    }

    val createWalletsCalls = mutableListOf<Triple<Int, Int, String>>()
    var createWalletsError: Throwable? = null

    override suspend fun createWallets(
        count: Int,
        words: Int,
        namePrefix: String,
    ): List<WalletAccount> {
        createWalletsCalls += Triple(count, words, namePrefix)
        createWalletsError?.let { throw it }
        check(accountsFlow.value.size + count <= WalletRepository.MAX_WALLETS) { "wallet limit reached" }
        return (1..count).map { addAccount(namePrefix.ifBlank { "Account" }) }
    }

    override suspend fun importWallet(
        name: String,
        mnemonic: String,
    ): WalletAccount {
        importWalletCalls += name to mnemonic
        importWalletError?.let { throw it }
        return addAccount(name)
    }

    override suspend fun setActive(id: String) {
        setActiveCalls += id
        activeIdFlow.value = id
    }

    override suspend fun delete(id: String) {
        deleteCalls += id
        accountsFlow.value = accountsFlow.value.filterNot { it.id == id }
        seeds.remove(id)
        if (activeIdFlow.value == id) activeIdFlow.value = null
    }

    val renameCalls = mutableListOf<Pair<String, String>>()

    override suspend fun rename(
        id: String,
        name: String,
    ) {
        renameCalls += id to name
        accountsFlow.value = accountsFlow.value.map { if (it.id == id) it.copy(name = name) else it }
    }

    override suspend fun walletCount(): Int = accountsFlow.value.size

    override suspend fun revealMnemonic(id: String): String {
        revealMnemonicCalls += id
        return seeds[id] ?: throw FlCoreException("No recovery phrase stored for this account")
    }

    override suspend fun refreshBalance(id: String): WalletAccount {
        refreshBalanceCalls += id
        refreshBalanceError?.let { throw it }
        val account =
            accountsFlow.value.firstOrNull { it.id == id }
                ?: throw FlCoreException("Account not found")
        val updated = account.copy(balance = testBalance(address = account.address))
        accountsFlow.value = accountsFlow.value.map { if (it.id == id) updated else it }
        return updated
    }

    override suspend fun getAccount(id: String): WalletAccount? = accountsFlow.value.firstOrNull { it.id == id }

    override suspend fun did(id: String): DidKey {
        didCalls += id
        didError?.let { throw it }
        return didResult
    }

    override suspend fun didSign(
        id: String,
        message: String,
    ): String {
        didSignCalls += id to message
        return didSignatureResult
    }

    override suspend fun technocoreSayUrl(
        id: String,
        room: String,
        nick: String,
        text: String,
    ): String {
        didUrlCalls += Triple(id, room, text)
        return "https://technocore.chat/r/$room/say-signed/test/$text"
    }

    private fun addAccount(name: String): WalletAccount {
        val account = testAccount(id = "account-${nextAccountIndex++}", name = name.ifBlank { "Account $nextAccountIndex" })
        accountsFlow.value = accountsFlow.value + account
        seeds[account.id] = TEST_MNEMONIC_12
        activeIdFlow.value = account.id
        return account
    }
}

class FakeSettingsRepository : SettingsRepository {
    val settingsFlow = MutableStateFlow(AppSettings())

    /** When set, [settings] throws instead of emitting (defensive-code tests). */
    private var failing = false

    override val settings: Flow<AppSettings>
        get() = if (failing) flow { throw IllegalStateException("settings store broken") } else settingsFlow

    val updateCalls = mutableListOf<(AppSettings) -> AppSettings>()
    var updateError: Throwable? = null

    fun failSettings() {
        failing = true
    }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        updateCalls += transform
        updateError?.let { throw it }
        settingsFlow.value = transform(settingsFlow.value)
    }
}

/**
 * In-memory [FaucetRepository] double: configurable status snapshot, eligibility
 * estimate, claim outcome and an observable per-account claim history. Never
 * touches the network or the signing core.
 */
class FakeFaucetRepository : FaucetRepository {
    val statusFlow = MutableStateFlow<FaucetStatusSnapshot?>(null)

    override val status: StateFlow<FaucetStatusSnapshot?> = statusFlow

    val refreshStatusCalls = mutableListOf<Unit>()
    var refreshStatusError: Throwable? = null
    var refreshStatusImpl: suspend () -> FaucetStatusSnapshot = { testFaucetStatusSnapshot() }

    override suspend fun refreshStatus(): FaucetStatusSnapshot {
        refreshStatusCalls += Unit
        refreshStatusError?.let { throw it }
        val snapshot = refreshStatusImpl()
        statusFlow.value = snapshot
        return snapshot
    }

    val eligibilityCalls = mutableListOf<String>()
    var eligibilityResult: ClaimEligibility = testClaimEligibility()

    override suspend fun claimEligibility(accountId: String): ClaimEligibility {
        eligibilityCalls += accountId
        return eligibilityResult
    }

    val claimCalls = mutableListOf<Pair<String, Boolean>>()
    var claimError: Throwable? = null
    var claimImpl: suspend (accountId: String, autoTriggered: Boolean) -> ClaimRecord = { accountId, _ ->
        testClaimRecord(accountId = accountId, kind = ClaimOutcomeKind.Granted)
    }

    override suspend fun claim(
        accountId: String,
        autoTriggered: Boolean,
    ): ClaimRecord {
        claimCalls += accountId to autoTriggered
        claimError?.let { throw it }
        return claimImpl(accountId, autoTriggered)
    }

    /** accountId -> claim history (set whole lists per account; newest first is applied). */
    val claimsByAccount = MutableStateFlow<Map<String, List<ClaimRecord>>>(emptyMap())

    override fun claimsFor(accountId: String): Flow<List<ClaimRecord>> = claimsByAccount.map { map -> map[accountId].orEmpty().sortedByDescending { it.requestedAtEpochMs } }

    override fun recentClaims(): Flow<List<ClaimRecord>> = claimsByAccount.map { map -> map.values.flatten().sortedByDescending { it.requestedAtEpochMs } }

    val reconcileCalls = mutableListOf<Unit>()
    var reconcileResult: Int = 0

    override suspend fun reconcile(): Int {
        reconcileCalls += Unit
        return reconcileResult
    }
}

/** One recorded [Notifier.post] call (inputs as given, before redaction). */
data class PostedNotification(
    val category: NotifCategory,
    val id: Int,
    val title: String,
    val text: String,
    val deeplink: String,
    val ongoing: Boolean,
    val actions: List<NotifAction>,
    val progress: Pair<Int, Int>?,
)

/** One recorded [Notifier.postService] call. */
data class PostedServiceNotification(
    val title: String,
    val text: String,
    val paused: Boolean,
    val actions: List<NotifAction>,
)

class FakeNotifier : Notifier {
    var channelsEnsured: Boolean = false
    var notificationsEnabled: Boolean = true
    val cancelled = mutableListOf<Int>()
    var cancelAllCount: Int = 0

    val posted = mutableListOf<PostedNotification>()
    val servicePosts = mutableListOf<PostedServiceNotification>()

    override fun ensureChannels() {
        channelsEnsured = true
    }

    override fun areNotificationsEnabled(): Boolean = notificationsEnabled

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
        posted += PostedNotification(category, id, title, text, deeplink, ongoing, actions, progress)
    }

    override fun postService(
        title: String,
        text: String,
        paused: Boolean,
        actions: List<NotifAction>,
    ) {
        servicePosts += PostedServiceNotification(title, text, paused, actions)
    }

    override fun cancel(id: Int) {
        cancelled += id
    }

    override fun cancelAll() {
        cancelAllCount++
    }

    /** Last posted notification, or null. */
    val last: PostedNotification?
        get() = posted.lastOrNull()
}

/**
 * Deterministic AES-GCM vault (fixed key derived from a constant, so round-trips
 * are stable). Mirrors the KeystoreVault blob contract without the Android Keystore.
 */
class FakeCryptoVault : CryptoVault {
    private val key =
        SecretKeySpec(
            MessageDigest.getInstance("SHA-256").digest("fl-test-vault-key".toByteArray(Charsets.UTF_8)),
            "AES",
        )

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return byteArrayOf(MAGIC) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        check(blob.firstOrNull() == MAGIC) { "Unknown vault blob" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, IV_LEN + 1)))
        return cipher.doFinal(blob.copyOfRange(IV_LEN + 1, blob.size))
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val MAGIC: Byte = 0x46
        const val IV_LEN = 12
    }
}

/** In-memory [ActivityRepository] double with the same observable semantics. */
class FakeActivityRepository : com.secretarrow.flap.core.data.repo.ActivityRepository {
    private val events = MutableStateFlow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>>(emptyList())
    val recorded = mutableListOf<com.secretarrow.flap.core.data.db.ActivityEventEntity>()

    override val recent: Flow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>> get() = events

    override fun forAccount(accountId: String): Flow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>> =
        combine(events, flowOf(accountId)) { list, id -> list.filter { it.accountId == id } }

    override suspend fun record(
        accountId: String,
        address: String,
        kind: String,
        detail: String,
        freeFlop: String?,
        nonce: Long?,
    ) {
        val event =
            com.secretarrow.flap.core.data.db.ActivityEventEntity(
                id = events.value.size + 1L,
                accountId = accountId,
                address = address,
                kind = kind,
                detail = detail,
                freeFlop = freeFlop,
                nonce = nonce,
                occurredAt = System.currentTimeMillis(),
            )
        recorded += event
        events.value = listOf(event) + events.value
    }

    override suspend fun faucetClaimCount(accountId: String): Int = events.value.count { it.accountId == accountId && it.kind == com.secretarrow.flap.core.data.repo.ActivityKinds.FAUCET_CLAIM }

    override suspend fun clear(accountId: String) {
        events.value = events.value.filterNot { it.accountId == accountId }
    }
}

/**
 * Pure in-memory DAO doubles for the Room layer, so unit tests never need the
 * Room runtime or a Robolectric database. Same observable semantics as Room.
 */
class FakeTaskStateDao : com.secretarrow.flap.core.data.db.TaskStateDao {
    private val rows = MutableStateFlow<List<com.secretarrow.flap.core.data.db.TaskStateEntity>>(emptyList())

    override fun observeAll(): Flow<List<com.secretarrow.flap.core.data.db.TaskStateEntity>> = rows

    override suspend fun get(taskId: String): com.secretarrow.flap.core.data.db.TaskStateEntity? = rows.value.firstOrNull { it.taskId == taskId }

    override suspend fun upsert(entity: com.secretarrow.flap.core.data.db.TaskStateEntity) {
        rows.value = rows.value.filterNot { it.taskId == entity.taskId } + entity
    }

    override suspend fun delete(taskId: String) {
        rows.value = rows.value.filterNot { it.taskId == taskId }
    }

    override suspend fun doneCount(): Int = rows.value.count { it.done }

    override suspend fun totalCount(): Int = rows.value.size
}

class FakeChatSessionDao : com.secretarrow.flap.core.data.db.ChatSessionDao {
    private val rows = MutableStateFlow<List<com.secretarrow.flap.core.data.db.ChatSessionEntity>>(emptyList())

    override fun observeAll(): Flow<List<com.secretarrow.flap.core.data.db.ChatSessionEntity>> = rows

    override suspend fun get(id: String): com.secretarrow.flap.core.data.db.ChatSessionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun upsert(entity: com.secretarrow.flap.core.data.db.ChatSessionEntity) {
        rows.value = listOf(entity) + rows.value.filterNot { it.id == entity.id }
    }

    override suspend fun delete(id: String) {
        rows.value = rows.value.filterNot { it.id == id }
    }
}

class FakeActivityEventDao : com.secretarrow.flap.core.data.db.ActivityEventDao {
    private val rows = MutableStateFlow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>>(emptyList())
    private var nextId = 1L

    override fun observeRecent(): Flow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>> = rows

    override fun observeForAccount(accountId: String): Flow<List<com.secretarrow.flap.core.data.db.ActivityEventEntity>> =
        combine(rows, flowOf(accountId)) { list, id -> list.filter { it.accountId == id } }

    override suspend fun latestForAccount(accountId: String): com.secretarrow.flap.core.data.db.ActivityEventEntity? = rows.value.firstOrNull { it.accountId == accountId }

    override suspend fun insert(event: com.secretarrow.flap.core.data.db.ActivityEventEntity): Long {
        val stored = event.copy(id = nextId++)
        rows.value = listOf(stored) + rows.value
        return stored.id
    }

    override suspend fun clearForAccount(accountId: String) {
        rows.value = rows.value.filterNot { it.accountId == accountId }
    }

    override suspend fun faucetClaimCount(accountId: String): Int = rows.value.count { it.accountId == accountId && it.kind == com.secretarrow.flap.core.data.repo.ActivityKinds.FAUCET_CLAIM }
}

class RecordingNav : com.secretarrow.flap.nav.Nav {
    val opened = mutableListOf<String>()
    val openedExternalUrls = mutableListOf<String>()

    override fun openGuide() {
        opened += "guide"
    }

    override fun openSettings() {
        opened += "settings"
    }

    override fun openWallet() {
        opened += "wallet"
    }

    override fun openAirdrop() {
        opened += "airdrop"
    }

    override fun openStats() {
        opened += "stats"
    }

    override fun openAi() {
        opened += "ai"
    }

    override fun openCreateWallet() {
        opened += "create-wallet"
    }

    override fun openImportWallet() {
        opened += "import-wallet"
    }

    override fun openBatchCreate() {
        opened += "batch-create"
    }

    override fun openAccount(accountId: String) {
        opened += "account:$accountId"
    }

    override fun openExternal(url: String) {
        openedExternalUrls += url
    }

    override fun popSelf() {
        opened += "pop"
    }
}

// ---------------------------------------------------------------------------
// Test data builders
// ---------------------------------------------------------------------------

const val TEST_MNEMONIC_12 = "legal winner thank year wave sausage worth useful legal winner thank yellow"
const val TEST_ADDRESS = "5GrwmaFNkTzQ2AbCdEfGh"
const val DAY_MS = 86_400_000L

fun testCoreVersion() =
    CoreVersion(
        version = "0.1.0-test",
        network = "flop_testnet",
        chain = "FLOP Testnet",
        ss58Format = 42,
        tokenSymbol = "FLOP",
        tokenDecimals = 18,
    )

fun testBalance(
    address: String = TEST_ADDRESS,
    freeFlop: String = "1.5",
    reservedFlop: String = "0",
    nonce: Long = 3,
) = AccountBalance(address = address, freeFlop = freeFlop, reservedFlop = reservedFlop, nonce = nonce)

fun testFaucetStatus(
    status: String = "running",
    minimumRefillSpendFlop: String = "0.5",
    refillFlop: String = "10",
    rolling24hCapFlop: String = "10",
    cooldownSeconds: Long = 86_400L,
) = FaucetStatus(
    status = status,
    balanceFlop = "1000000",
    dailyCapUsedFlop = "0.5",
    dailyCapLimitFlop = "10",
    dailyCapRemainingFlop = "9.5",
    grantFlop = "10",
    refillFlop = refillFlop,
    rolling24hCapFlop = rolling24hCapFlop,
    minimumRefillSpendFlop = minimumRefillSpendFlop,
    chatStarterAvailable = true,
    chatStarterUrl = "https://chat.flop.network",
    cooldownSeconds = cooldownSeconds,
    faucetUrl = "https://faucet.flop.network",
)

/** Live faucet v2 status snapshot (GET /limits + /health summarized). */
fun testFaucetStatusSnapshot(
    status: String = "ok",
    funded: Boolean = true,
    balanceFlop: Long = 100_000L,
    minBalanceFlop: Long = 50L,
    dailyCapUsedFlop: Long = 4L,
    dailyCapLimitFlop: Long = 500L,
    grantFlop: Long = 1L,
    refillFlop: Long = 10L,
    minimumRefillSpendFlop: Double = 0.5,
    cooldownSeconds: Long = 86_400L,
    pendingGrants: Int = 0,
) = FaucetStatusSnapshot(
    status = status,
    funded = funded,
    balanceFlop = balanceFlop,
    minBalanceFlop = minBalanceFlop,
    dailyCapLimitFlop = dailyCapLimitFlop,
    dailyCapUsedFlop = dailyCapUsedFlop,
    dailyCapRemainingFlop = dailyCapLimitFlop - dailyCapUsedFlop,
    grantFlop = grantFlop,
    refillFlop = refillFlop,
    rolling24hCapFlop = 10L,
    minimumRefillSpendFlop = minimumRefillSpendFlop,
    cooldownSeconds = cooldownSeconds,
    pendingGrants = pendingGrants,
    chatStarterAvailable = true,
    chatStarterSitekey = null,
    ordinaryStarterPool = FaucetPoolSnapshot(limitFlop = 500L, usedFlop = dailyCapUsedFlop, remainingFlop = 500L - dailyCapUsedFlop),
    refillPool = FaucetPoolSnapshot(limitFlop = 500L, usedFlop = 0L, remainingFlop = 500L),
    chatStarterPool = FaucetPoolSnapshot(limitFlop = 100L, usedFlop = 0L, remainingFlop = 100L),
    perClient = FaucetPerClientSnapshot(ipGrantsPerDay = 3, ipRangeGrantsPerDay = 20, ipCooldownSeconds = 86_400L),
    asOfEpochMs = 0L,
)

/** One persisted claim attempt with sensible defaults for UI/VM tests. */
fun testClaimRecord(
    accountId: String = "account-1",
    kind: ClaimOutcomeKind = ClaimOutcomeKind.Granted,
    amountFlop: Long? = 10L,
    txHash: String? = "0xdeadbeef",
    reason: String? = null,
    message: String? = null,
    requestedAtEpochMs: Long = 0L,
    retryAfterSeconds: Long? = null,
    nextEligibleAtEpochMs: Long? = null,
    nextFreeAtEpochMs: Long? = null,
) = ClaimRecord(
    id = 1L,
    accountId = accountId,
    address = TEST_ADDRESS,
    nonce = "1700000000000",
    signatureHex = "0x00",
    requestedAtEpochMs = requestedAtEpochMs,
    kind = kind,
    amountFlop = amountFlop,
    txHash = txHash,
    reason = reason,
    message = message,
    retryAfterSeconds = retryAfterSeconds,
    nextEligibleAtEpochMs = nextEligibleAtEpochMs,
    nextFreeAtEpochMs = nextFreeAtEpochMs,
)

/** Local, honest eligibility estimate for tests (never a reward promise). */
fun testClaimEligibility(
    eligible: Boolean = true,
    reason: String = "Starter grant available",
    nextEligibleAtEpochMs: Long? = null,
    expectedKind: String = "starter",
) = ClaimEligibility(
    eligible = eligible,
    reason = reason,
    nextEligibleAtEpochMs = nextEligibleAtEpochMs,
    expectedKind = expectedKind,
)

/** Per-wallet faucet claim state cached on the wallet row. */
fun testClaimState(
    lastOutcomeKind: String = "Granted",
    nextEligibleAtEpochMs: Long? = null,
    lifetimeGrantedFlop: Long = 0L,
    claimCount: Int = 0,
    refillEligible: Boolean? = null,
) = FaucetClaimState(
    lastOutcomeKind = lastOutcomeKind,
    lastClaimAtEpochMs = 0L,
    nextEligibleAtEpochMs = nextEligibleAtEpochMs,
    lifetimeGrantedFlop = lifetimeGrantedFlop,
    claimCount = claimCount,
    refillEligible = refillEligible,
)

/** One tracked campaign with sensible defaults for participation-center tests. */
fun testCampaign(
    id: String = "genesis",
    title: String = "Genesis airdrop",
    status: CampaignStatus = CampaignStatus.Active,
    phase: CampaignPhase = CampaignPhase.Unscored,
    summary: String = "Official testnet campaign tracked from the docs.",
    sourceUrl: String = "https://docs.flop.network",
    sourceLabel: String = "FLOP docs",
    checklistTaskIds: List<String> = emptyList(),
    rewardSummary: String? = "Rewards are not published yet — no conversion ratios exist.",
    keyDates: List<TaskLink> = emptyList(),
    estimate: Boolean = true,
) = Campaign(
    id = id,
    title = title,
    status = status,
    phase = phase,
    summary = summary,
    detail = null,
    sourceUrl = sourceUrl,
    sourceLabel = sourceLabel,
    checklistTaskIds = checklistTaskIds,
    rewardSummary = rewardSummary,
    keyDates = keyDates,
    estimate = estimate,
)

/** One detected ecosystem announcement with sensible defaults. */
fun testAnnouncement(
    id: String = "ann-1",
    source: AnnouncementSource = AnnouncementSource.DOCS,
    title: String = "Docs updated",
    summary: String = "The official docs changed.",
    url: String? = "https://docs.flop.network/airdrop",
    publishedAtEpochMs: Long = 0L,
    seen: Boolean = false,
) = Announcement(
    id = id,
    source = source,
    title = title,
    summary = summary,
    url = url,
    publishedAtEpochMs = publishedAtEpochMs,
    seen = seen,
)

fun testNetworkStats(
    headBlock: Long = 980_903L,
    readyMiners: Int = 204,
) = NetworkStats(
    headBlock = headBlock,
    feeMultiplier = 1.25,
    readyMiners = readyMiners,
    minEscrowFlop = "100",
    recommendedDailyGrantFlop = "10",
    updatedAt = "2026-12-07T00:00:00Z",
    gpusH100e = 1_234.5,
    gpuProviders = 12,
)

fun testMinerInfo(name: String = "miner-1") =
    MinerInfo(
        name = name,
        operator = "operator-$name",
        address = TEST_ADDRESS,
        model = "H100e",
        ready = true,
        inProgress = 2,
        latencyMs = 42,
        minEscrowFlop = "100",
    )

fun testAccount(
    id: String = "account-1",
    name: String = "Account 1",
    address: String = TEST_ADDRESS,
    balance: AccountBalance? = null,
) = WalletAccount(id = id, name = name, address = address, publicKeyHex = "", createdAt = 0L, balance = balance)

fun testTask(
    id: String,
    category: TaskCategory = TaskCategory.Setup,
    title: String = "Task $id",
    description: String = "Description $id",
    detail: String? = null,
    difficulty: TaskDifficulty = TaskDifficulty.Easy,
    links: List<TaskLink> = emptyList(),
) = AirdropTask(
    id = id,
    category = category,
    title = title,
    description = description,
    detail = detail,
    links = links,
    difficulty = difficulty,
)

fun testTaskState(
    taskId: String,
    done: Boolean = true,
) = TaskState(taskId = taskId, done = done, doneAtEpochMs = if (done) 0L else null)

fun testAiProviderConfig(
    id: String = "config-1",
    apiKey: String = "sk-test-1234",
    model: String = "test-model",
) = AiProviderConfig(
    id = id,
    type = AiProviderType.OpenRouter,
    baseUrl = "https://openrouter.ai/api/v1",
    apiKey = apiKey,
    model = model,
    temperature = 0.4,
    maxTokens = 2048,
)

fun testNotifications(
    dailyReminderEnabled: Boolean = true,
    reminderHour: Int = 9,
    reminderMinute: Int = 0,
    faucetReminderEnabled: Boolean = true,
    snapshotAlertsEnabled: Boolean = true,
) = NotificationPrefs(
    dailyReminderEnabled = dailyReminderEnabled,
    reminderHour = reminderHour,
    reminderMinute = reminderMinute,
    faucetReminderEnabled = faucetReminderEnabled,
    snapshotAlertsEnabled = snapshotAlertsEnabled,
)

fun networkError(): IOException = IOException("offline (test)")
