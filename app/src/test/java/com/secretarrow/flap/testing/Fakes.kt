package com.secretarrow.flap.testing

import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.FlCoreException
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.WalletKeys
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.CoreVersion
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/** Deterministic phrase used by tests (does not need a valid BIP39 checksum). */
const val TEST_MNEMONIC_12: String = "absurd avoid scissors anxiety gather lottery category door army half long camera"

/** A fixed SS58-format-42-looking address for tests. */
const val TEST_ADDRESS: String = "5GrwvaJSiuBh7mPWvNfX6HmA2VrL9GHvTaQWJ3Ltm6D5U8Qv"

fun testCoreVersion() =
    CoreVersion(
        version = "test",
        network = "flop_testnet",
        chain = "FLOP Testnet",
        ss58Format = 42,
        tokenSymbol = "FLOP",
        tokenDecimals = 18,
    )

fun testBalance(
    free: String = "10",
    reserved: String = "0",
) = AccountBalance(
    address = TEST_ADDRESS,
    freeFlop = free,
    reservedFlop = reserved,
    nonce = 0,
)

fun testFaucetChainInfo() =
    FaucetChainInfo(
        network = "testnet",
        chain = "FLOP Testnet",
        genesisHash = "0x" + "00".repeat(32),
        ss58Format = 42,
        decimals = 18,
        tokenSymbol = "FLOP",
        rpc = "https://testnet.flop.network",
    )

fun testFaucetStatusSnapshot() =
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

fun testWalletAccount(
    id: String = "wallet-1",
    address: String = TEST_ADDRESS,
) = WalletAccount(
    id = id,
    name = "Autopilot Wallet",
    address = address,
    publicKeyHex = "0x" + "11".repeat(32),
    createdAt = 0,
)

/** Fake core bridge: every result is presettable; calls are recorded. */
class FakeFlCoreBridge : FlCoreBridge {
    var versionResult: CoreVersion = testCoreVersion()
    var generateMnemonicResult: String = TEST_MNEMONIC_12
    var verifyMnemonicResult: Boolean = true
    var importWalletAddress: String = TEST_ADDRESS
    var balanceResult: AccountBalance = testBalance()
    var balanceError: Throwable? = null
    var faucetChainInfoResult: FaucetChainInfo = testFaucetChainInfo()
    var faucetStatusV2Result: FaucetStatusSnapshot = testFaucetStatusSnapshot()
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
            message = "pending",
        )
    var sr25519SignResult: String = "0x" + "cd".repeat(64)
    var sr25519VerifyResult: Boolean = true

    val balanceCalls = mutableListOf<String>()
    val generateMnemonicCalls = mutableListOf<Int>()
    val importWalletCalls = mutableListOf<String>()
    val claimSignedCalls = mutableListOf<Triple<String, String, Boolean>>()
    val claimStatusCalls = mutableListOf<String>()

    override suspend fun version(): CoreVersion = versionResult

    override suspend fun generateMnemonic(words: Int): String {
        generateMnemonicCalls += words
        return generateMnemonicResult
    }

    override suspend fun verifyMnemonic(mnemonic: String): Boolean = verifyMnemonicResult

    override suspend fun importWallet(mnemonic: String): String {
        importWalletCalls += mnemonic
        return importWalletAddress
    }

    override suspend fun balance(address: String): AccountBalance {
        balanceCalls += address
        balanceError?.let { throw it }
        return balanceResult
    }

    override suspend fun faucetChainInfo(): FaucetChainInfo = faucetChainInfoResult

    override suspend fun faucetStatusV2(): FaucetStatusSnapshot = faucetStatusV2Result

    override suspend fun faucetClaimSigned(
        address: String,
        nonce: String,
        signatureHex: String,
        asyncClaims: Boolean,
    ): FaucetClaimV2Result {
        claimSignedCalls += Triple(address, nonce, asyncClaims)
        return faucetClaimSignedResult
    }

    override suspend fun faucetClaimStatus(receipt: String): FaucetClaimV2Result {
        claimStatusCalls += receipt
        return faucetClaimStatusResult
    }

    override suspend fun sr25519SignMessage(
        mnemonic: String,
        message: String,
    ): String = sr25519SignResult

    override suspend fun sr25519VerifySignature(
        signatureHex: String,
        message: String,
        publicKeyHex: String,
    ): Boolean = sr25519VerifyResult
}

/** In-memory wallet repository enforcing the single-permanent-wallet rule. */
class FakeWalletRepository : WalletRepository {
    val accountsFlow = MutableStateFlow<List<WalletAccount>>(emptyList())
    val activeIdFlow = MutableStateFlow<String?>(null)
    val seeds = mutableMapOf<String, String>()
    var createWalletError: Throwable? = null
    var importWalletError: Throwable? = null

    val createWalletCalls = mutableListOf<Pair<String, Int>>()
    val importWalletCalls = mutableListOf<Pair<String, String>>()
    val deleteCalls = mutableListOf<String>()
    val revealMnemonicCalls = mutableListOf<String>()

    override val accounts: Flow<List<WalletAccount>> = accountsFlow

    override val activeAccount: Flow<WalletAccount?> =
        combine(accountsFlow, activeIdFlow) { accounts, activeId ->
            accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()
        }

    override suspend fun createWallet(
        name: String,
        words: Int,
    ): WalletAccount {
        createWalletCalls += name to words
        createWalletError?.let { throw it }
        if (accountsFlow.value.isNotEmpty()) {
            throw FlCoreException(
                "A wallet already exists. FLOP AutoPilot keeps exactly one permanent wallet.",
            )
        }
        val account = testWalletAccount(id = "wallet-${createWalletCalls.size}")
        accountsFlow.value = listOf(account)
        activeIdFlow.value = account.id
        seeds[account.id] = TEST_MNEMONIC_12
        return account
    }

    override suspend fun importWallet(
        name: String,
        mnemonic: String,
    ): WalletAccount {
        importWalletCalls += name to mnemonic
        importWalletError?.let { throw it }
        if (accountsFlow.value.isNotEmpty()) {
            throw FlCoreException(
                "A wallet already exists. FLOP AutoPilot keeps exactly one permanent wallet.",
            )
        }
        // Real derivation: the same phrase must yield the same address, so
        // restore flows can honestly detect "already present".
        val account = testWalletAccount(id = "wallet-imported", address = WalletKeys.importWallet(mnemonic).address)
        accountsFlow.value = listOf(account)
        activeIdFlow.value = account.id
        seeds[account.id] = mnemonic
        return account
    }

    override suspend fun setActive(id: String) {
        activeIdFlow.value = id
    }

    override suspend fun delete(id: String) {
        deleteCalls += id
        accountsFlow.value = accountsFlow.value.filterNot { it.id == id }
        if (activeIdFlow.value == id) activeIdFlow.value = null
        seeds.remove(id)
    }

    override suspend fun rename(
        id: String,
        name: String,
    ) {
        accountsFlow.value =
            accountsFlow.value.map { if (it.id == id) it.copy(name = name) else it }
    }

    override suspend fun walletCount(): Int = accountsFlow.value.size

    override suspend fun revealMnemonic(id: String): String {
        revealMnemonicCalls += id
        return seeds[id] ?: throw FlCoreException("no seed for $id")
    }

    /** Presettable readability (default: every seed is readable). */
    var phraseReadable: Boolean = true

    override suspend fun isPhraseReadable(id: String): Boolean =
        if (seeds.containsKey(id)) phraseReadable else false

    override suspend fun refreshBalance(id: String): WalletAccount {
        val account = accountsFlow.value.firstOrNull { it.id == id } ?: throw FlCoreException("no wallet $id")
        // Tests can preset the balance the chain reports (defaults to 10 free).
        val updated = account.copy(balance = nextBalance ?: testBalance())
        accountsFlow.value = accountsFlow.value.map { if (it.id == id) updated else it }
        return updated
    }

    /** Presettable balance returned by [refreshBalance] (null = default 10 free). */
    var nextBalance: AccountBalance? = null

    override suspend fun getAccount(id: String): WalletAccount? = accountsFlow.value.firstOrNull { it.id == id }
}

/** In-memory settings repository. */
class FakeSettingsRepository(
    initial: AppSettings = AppSettings(),
) : SettingsRepository {
    val flow = MutableStateFlow(initial)

    override val settings: Flow<AppSettings> = flow

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        flow.value = transform(flow.value)
    }
}

/** In-memory CryptoVault double (identity transform — no Android Keystore). */
class FakeCryptoVault : CryptoVault {
    val encrypted = mutableListOf<ByteArray>()

    override fun encrypt(plain: ByteArray): ByteArray = plain.also { encrypted += it }

    override fun decrypt(blob: ByteArray): ByteArray = blob
}
