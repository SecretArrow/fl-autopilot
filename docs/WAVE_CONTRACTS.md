# Wave 1+2 Implementation Contracts (for subagents)

READ THIS FULLY BEFORE WRITING CODE. Repo root: /home/z/my-project/fl-autopilot.
App package: `com.secretarrow.flap`. All UI text in English. No Toast/Snackbar
anywhere (use InlineBanner in `core/designsystem/Components.kt`). No local
builds — code must be correct by construction; CI (ktlint 1.5.0 style, 4-space
indent, 120-col, trailing comma where multiline) validates.

## Existing backbone (DO NOT duplicate; code against these)

- `automation/TaskId.kt` — TaskId enum (17 tasks), TaskCategory, TaskConfig,
  TaskMode, StartMode, AutomationDefaults.config(task)
- `automation/AutomationTask.kt` — AutomationTask interface { taskId, execute(TaskContext): TaskOutcome },
  TaskRuntime, TaskOutcome (Ok/Error/Skipped), TaskConfigStore interface,
  SpendLock interface, AutomationJson
- `automation/TaskConfigStore.kt` — TaskConfigStoreImpl (DataStore+Room)
- `automation/model/AutomationModels.kt` — MinerEntry, SessionOffer, MinerScore,
  InferenceSession, SessionStatus, TransactionRecord, TxKind, Direction,
  VoucherRecord, VoucherStatus, EndpointHealth, NetworkHealth
- `core/data/db/AutomationDb.kt` — entities + DAOs: AutomationStateDao,
  MinerDao, SessionDao, TransactionDao, VoucherDao, NetworkHealthDao,
  NotificationHistoryDao, AutomationLogDao, BackupRegistryDao (+ toModel/toEntity)
- `core/data/db/FlDatabase.kt` — Room DB v1, all DAOs
- `core/data/db/WalletDb.kt` — WalletDao (getByAddress, insertWalletWithSecret,
  updateBalance, updateClaimState...), WalletAccountEntity, WalletSecretEntity
- `core/data/db/FaucetDb.kt` — FaucetClaimDao (insert, latestUnreconciled,
  allUnreconciled, update, observeForAccount...)
- `core/data/model/Models.kt` — CoreVersion, AccountBalance, ClaimOutcomeKind,
  FaucetStatusSnapshot, FaucetChainInfo, FaucetClaimV2Result, ClaimRecord,
  ClaimEligibility, WalletAccount, NotificationCategoryPrefs, NotificationPrefs,
  AppSettings (dailySpendBudgetFlop, lowBalanceThresholdFlop, refillTargetFlop,
  maxDailyRefills, preferredMinerAddress, maxSessionEscrowFlop, inferenceModel,
  inferenceMaxTokens, inferencePromptMode, inferenceFixedPrompt)
- `core/data/repo/Repos.kt` — WalletRepository (SINGLE permanent wallet,
  MAX_WALLETS=1), ActivityRepository, FaucetRepository (refreshStatus,
  claimEligibility, claim(accountId, autoTriggered), claimsFor, recentClaims,
  reconcile), FaucetRetryScheduler, SettingsRepository
- `core/data/repo/FaucetRepositoryImpl.kt` — proven 694-line claim pipeline
- `core/data/repo/WalletRepositoryImpl.kt` — single-wallet impl (vault-encrypted seed)
- `core/chain/SubstrateRpc.kt` — getBalance, chainInfo, runtimeInfo,
  genesisHash, headBlock, nextIndex, submitExtrinsic, estimateTransferFeeFlop
- `core/chain/TransferEngine.kt` — buildTransferCall, buildSigningPayload,
  buildSignedExtrinsic, extrinsicSubmitHex, signTransfer, compactBigInt/Long,
  flopToPlanck, checkMetadataHashRequired (SPEC_CHECK_METADATA_HASH=1014056)
- `core/chain/FaucetClientV2.kt` + `FaucetClaimProtocol.kt` — claim/claimStatus/
  chainInfo/status; ClaimOutcomeKind {Granted, Refused, Unknown, RequiresWeb}
- `core/chain/FlopMeshClient.kt` — miners(), offers(), live(), buySession(
  address, offerId, maxFlop, model, maxTokens, prompt): SessionResponse{code,ok,body},
  voucherSummary(address): VoucherSummary{totalFlop, streams, head, raw}
- `core/chain/FlConstants.kt` — FLOP_RPC, FAUCET_URL, FLOPMESH_URL,
  D10_GENESIS_HASH, FLOP_DECIMALS=18, FLOP_SS58_FORMAT=42
- `core/FlCoreBridge.kt` — FlCoreBridge (version/generateMnemonic/verifyMnemonic/
  importWallet/balance/faucetChainInfo/faucetStatusV2/faucetClaimSigned/
  faucetClaimStatus/sr25519SignMessage/sr25519VerifySignature), FlCoreException,
  ChainClients(http, rpcUrlProvider){substrate, faucet, flopmesh}
- `core/net/FlHttp.kt` — getText/postJson/getRaw/getJson, HttpResponse
- `core/crypto/*` — KeystoreVault (CryptoVault), WalletKeys, Ss58, Sr25519Signing
- `core/notifications/Notifier.kt` — OLD (to be replaced by Wave 1 notif agent)
- `core/util/BackupExporter.kt` — FLOP-BACKUP-V1 passphrase envelope (PBKDF2 210k)
- `core/util/Formatters.kt` — formatFlop etc.
- `core/designsystem/*` — FlTheme, Color, Type, Components (SectionHeader,
  StatCard, InlineBanner), FlButton, QrCode, SecureReveal
- `di/AppModule.kt` — all providers; ChainClients provided
- `service/` — AutopilotService + BootReceiver declared in manifest (Wave 1 implements)
- Manifest declares: AutopilotService (specialUse FGS), BootReceiver
  (BOOT_COMPLETED, MY_PACKAGE_REPLACED), flap:// deep links, POST_NOTIFICATIONS,
  FOREGROUND_SERVICE_SPECIAL_USE, RECEIVE_BOOT_COMPLETED, WAKE_LOCK.

## Hard rules

1. Engines NEVER throw out of execute(); map failures to TaskOutcome.Error.
2. Money-moving ops (faucet claim POST, session buy, transfer submit) MUST run
   inside `spendLock.withLock { }` and consult SpendingGuard first.
3. Recovery MUST reconcile network state (nonce/txHash on-chain) BEFORE any
   resubmission; never resubmit a payment that may have landed.
4. Every engine records an AutomationLogEntity row (INFO/OK/WARN/ERROR) and
   updates TaskRuntime via TaskConfigStore.updateState.
5. All IO via injected dispatchers/withContext(Dispatchers.IO); UI-safe models only.
6. ktlint style: 4-space indent, 120 cols, no wildcard imports except
   kotlinx.serialization.json content the repo already uses, trailing commas
   on multiline params.
7. Hilt: @Singleton class with @Inject constructor; inject DAOs/clients/repos —
   never construct them inline.
8. Notification posting goes through the Notifier interface (Wave 1 builds it);
   engines call `notifier.post(category, ...)`-style APIs.
9. Do not touch files outside your assigned scope. Do not reformat the backbone.
10. TaskContext currently exposes walletAddress + spendLock — extend it (in
    `automation/AutomationTask.kt`) ONLY by adding nullable constructor params
    with defaults, so other waves' code keeps compiling.

## TaskOutcome usage

- Ok(message, spentFlop, mutated) — success (spentFlop>0 only for real spends)
- Error(message, terminal) — terminal=true means "fix config, don't retry"
- Skipped(reason) — e.g. "cooldown active", "no eligible offer", "master off"

## Voucher status discipline

PENDING (synced, unverified) / ESTIMATED (formula min(paid, G_n*2e-8), never
confirmed) / ELIGIBLE (recorded for wallet in flopmesh ledger) / CONFIRMED
(on-chain voucher ledger delta observed). Never report ESTIMATED as confirmed.
