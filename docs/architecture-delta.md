# FL GO — Architecture Delta (v2)

This document is the binding contract for all modules. The baseline is the ported
pure-Kotlin app (package `com.secretarrow.flgo`, single `:app` module, Hilt, Room,
DataStore, WorkManager, Navigation 3, Material 3, OkHttp). All new work fits this
structure. Shared files (Models.kt, Repos.kt, FlDatabase.kt, AppModule.kt, FlNav.kt,
strings.xml, KotlinFlCore.kt) are owned by the integrator; module agents own their
feature files listed below.

## Ground rules (from AGENTS.md, unchanged)

- Android is the only front-end; no local builds — GitHub Actions is the compiler.
- Never snackbars/toasts; use `InlineBanner` (core/designsystem/Components.kt).
- Consume `innerPadding`/`safeDrawingPadding` everywhere (edge-to-edge).
- English UI text only; dark-first Material 3 with light scheme.
- Crypto changes must keep existing vectors green.
- Seeds/keys only through `CryptoVault`; never logged, never transmitted.
- Never bypass CAPTCHA/anti-bot (web faucet fallback is the correct path for
  captcha-gated flows). The signed agent-claim route is officially documented and
  is the ONLY automated claim path.

## New capabilities (module map)

| # | Module | Owner files (new/edited) |
|---|--------|---------------------------|
| A | sr25519 signing (Keccak/STROBE/Merlin/schnorrkel) | `core/crypto/KeccakF1600.kt`, `Strobe128.kt`, `Merlin.kt`, `Sr25519Sign.kt`, `Sr25519Signing.kt`, test `core/crypto/Sr25519SignTest.kt` |
| B | Faucet v2 (signed claims) | `core/chain/FaucetClientV2.kt`, `core/data/repo/FaucetRepositoryImpl.kt`, `work/FaucetRetryScheduler.kt` interface impl `FaucetRetrySchedulerImpl.kt`, tests |
| C | Multi-wallet store (≤1000) | `core/data/repo/WalletRepositoryImpl.kt` (rework), `core/data/db/WalletDb.kt` entities/DAO (integrator-provided, C implements repo on top), `feature/wallet/BatchCreate*.kt` logic part, tests |
| D | AI tools | `core/ai/AiTools.kt`, `core/ai/AiClient.kt` (tools param), `core/data/repo/AiRepositoryImpl.kt`, tests |
| E | Campaigns + announcements | `core/data/repo/CampaignRepositoryImpl.kt`, `core/chain/AnnouncementClient.kt`, `core/data/repo/AnnouncementRepositoryImpl.kt`, `docs/content/*.json`, tests |
| F | Background services | `work/*.kt` extensions (FaucetAutoClaimWorker, AnnouncementWorker, ClaimReconcileWorker), `SyncScheduler.kt`, `core/notifications/*` extensions, tests |
| G | UI/UX | `feature/wallet/*` (list, switcher, batch create, detail), `feature/airdrop/*` v2, `feature/home/*` faucet card, `MainActivity.kt` (theme mode), `SettingsScreen.kt` (theme + notif additions), `strings.xml`, designsystem additions |
| H | Security/persistence | `core/util/BackupExporter.kt` (v2 multi-wallet), `res/xml/network_security_config.xml`, `core/designsystem/SecureReveal.kt` (biometric hold-to-reveal), tests |
| I | QA | cross-module Robolectric tests, `app/src/androidTest` E2E additions |
| J | Knowledge base + docs | `docs/content/guide.json`, `tasks.json`, `campaigns.json`, `README.md`, `AGENTS.md` refresh |

## Contracts (binding — do not change signatures; report needed changes)

### Data models (Models.kt — owned by integrator)

- `WalletAccount` gains: `orderIndex: Int`, `mnemonicWordCount: Int`,
  `claimState: FaucetClaimState?`.
- New: `FaucetClaimState(lastOutcomeKind: String, lastClaimAtEpochMs: Long,
  nextEligibleAtEpochMs: Long?, lifetimeGrantedFlop: String, claimCount: Int,
  refillEligible: Boolean?)`.
- New: `ClaimOutcomeKind { Granted, Refused, Unknown, RequiresWeb }`.
- New: `ClaimRecord(...)` — one persisted claim attempt (see `FaucetClaimEntity`).
- New: `CampaignPhase { Unscored, Scored, Completed }`, `Campaign`,
  `CampaignChecklistItem`, `Announcement(id, source, title, summary, url,
  publishedAtEpochMs, category, seen)`, `AnnouncementSource { DOCS, RELEASES, FAUCET }`.
- New: `ThemeMode { System, Dark, Light }` + `AppSettings.themeMode`.
- `NotificationPrefs` gains: `faucetReadyAlerts: Boolean = true`,
  `announcementAlerts: Boolean = true`, `autoClaimEnabled: Boolean = false`.

### Faucet claim protocol (module B) — official @flop-labs/sdk contract

1. `GET {FAUCET}/chain` → `{network, chain, genesisHash, caip2, ss58Format,
   decimals, tokenSymbol, rpc, walletConnect, technocoreBot}`. Verify
   `network == "testnet"` and `genesisHash == D10_GENESIS` before any claim.
2. Message = `["flop-faucet-agent/v1", GENESIS, address, nonce].join("|")`
   (UTF-8). `nonce` = canonical decimal (ms clock), 1–19 digits.
3. Signature = sr25519 over the message with SigningContext "substrate"
   (polkadot.js-compatible), raw 64 bytes as `0x` + 128 lowercase hex.
4. `POST {FAUCET}/v1/testnet/agent-claims` body
   `{"address": ss58, "nonce": "…", "signature": "0x…", "chatStarterToken": optional}`.
5. Success (2xx): `{success: true, amount: number, txHash: "0x…64hex",
   status: "included"|"finalized", rewardGuidance?, inferenceSpendUrl?}` —
   still "unconfirmed" until balance/tx observed; keep nonce for reconciliation.
6. Error body: `{success: false, reason, action: "retry_later"|"fix_request"|
   "report_to_operator", error, details? {nextEligibleAt?, nextFreeAt?}}`;
   HTTP 429 `daily_cap` (shared cap; honor `Retry-After`), `agent_daily_cap`
   (per-wallet 24h; `details.nextEligibleAt`), 503 `low_balance` (faucet empty),
   503 `faucet_busy` (queue full; Retry-After; definitive refusal — new nonce ok),
   `signing_held` / `transfer_failed` / `transfer_preparation_failed` definitive.
7. Ambiguous outcomes (other 5xx / 408 without definitive reason): `Unknown` —
   reconcile by repeating the SAME address+nonce+signature, never a new nonce.
8. Limits (GET /limits, GET /health): per-wallet 10 FLOP rolling 24h cap,
   24h cooldown; first claim 1 FLOP; refill 10 FLOP once the previous grant
   paid ≥ `minimumRefillSpendFlop` (0.5 FLOP) for inference (`rolloverRequiresSpend`);
   per-IP 3 GRANTED grants/day (refused attempts never consume the budget),
   per-IP-range 20/day. The shared `dailyCap` and each agent pool report a
   rolling-24h `nextFreeAt` window when drained. Chat-starter pool is
   Turnstile-gated → web fallback only. The local eligibility engine mirrors
   all of these rules (v1.2.0) so predictable refusals are never POSTed.
9. `FaucetRepository.claim(accountId, autoTriggered)` orchestrates: chain check →
   local cooldown/eligibility check → sign (via `FlCoreBridge.sr25519SignMessage`) →
   POST → persist `ClaimRecord` → update wallet `claimState` → schedule follow-up
   (retry at Retry-After/nextEligibleAt via `FaucetRetryScheduler`).
10. Auto-claim (opt-in per notification prefs) respects quiet hours, per-IP caps
    (never more than `ipGrantsPerDay` GRANTED grants per rolling day — refused
    attempts do not consume the server budget; tracked as a local estimate),
    and never bypasses captcha-gated pools.

### sr25519 signing (module A) — polkadot.js-compatible

- SigningContext label: `"substrate"` (polkadot default), schnorrkel
  `sign_simple` semantics: transcript domain `"SigningContext"`, then
  context bytes, message under label `"sign-bytes"`; protocol name
  `"Schnorr-sig"`; pk committed as `"pk:pk"`; nonces from `"sk:nonces"`
  challenge `"nonce:nonces"`; point commit `"R"`; challenge `"challenge:challenge"`
  — port exactly from w3f/schnorrkel + zkcrypto/merlin + strobe-rs sources.
- Secret expansion: mini secret → SHA512 → Ed25519 expansion mode (matches the
  existing `Sr25519.publicKeyFromMiniSecret` derivation; secret scalar used for
  signing must mirror schnorrkel `MiniSecretKey::expand(Ed25519)`).
- Public API (used via FlCoreBridge): `Sr25519Signing.signMnemonic(mnemonic,
  message): String (0x hex)` and `.verify(signatureHex, message, publicKeyHex):
  Boolean` + `signSeed(miniSecretHex, message)`.
- Test vectors: `research/faucet/claim-vectors.json` → `fixedSet[]`
  (miniSecretHex, publicKeyHex, address, message, signatureHex) must verify
  byte-exact; also capture/replicate additional schnorrkel crate vectors.
- Live reference: `live*` entries contain a real claim message + server-accepted
  signature.

### Multi-wallet (module C)

- Room-backed storage: `wallet_account` + `wallet_secret` (vault-encrypted seed
  and DID blobs). Cap `MAX_WALLETS = 1000`, enforced in repo and UI.
- Batch create: `createWallets(count, words, namePrefix)` generates one UNIQUE
  BIP39 mnemonic per wallet, inserts in chunks (transaction per chunk), emits
  progress via returned Flow for the UI (progress + cancellation support).
- Manual switching only (user taps a wallet → `setActive`); the active wallet is
  the faucet/dashboard context. No automatic rotation.
- Duplicate address import → typed error (existing behavior preserved).
- Balance cache moves into the `wallet_account` row (per-row updates, no more
  full-list rewrites). Activity log semantics unchanged.
- Legacy single-account DataStore format is NOT migrated (fresh app id).

### AI tools (module D)

- Tool calling with OpenAI-compatible `tools`/`tool_choice` (works on OpenRouter
  and NIM; custom providers may ignore tools — degrade gracefully).
- Registered tools (all read-only; the AI never signs, never claims, never sees
  seeds): `get_faucet_status`, `get_wallet_overview` (addresses + balances +
  claim states), `get_task_progress`, `get_campaigns`, `get_guide_sections`,
  `get_network_stats`, `get_claim_history`, `get_announcements`,
  `prepare_faucet_claim` (returns a claim PLAN with eligibility + countdown
  that the user must confirm in the UI — execution is not part of the tool).
- Tool loop ≤ 3 iterations; failures return a tool error message to the model.
- Provider presets + connection test unchanged; keys stay encrypted.

### Campaigns & announcements (module E)

- `Campaign` model: id, title, phase (Unscored opening / Scored voucher
  campaign / Completed devnet), status (Active/Upcoming/Completed), summary,
  sourceUrl, tasks (ids from tasks.json), rewardSummary, keyDates,
  verificationSource. Content bundled in `docs/content/campaigns.json`
  (source: official docs only; estimates labeled `estimate: true`).
- Announcement detection: poll `https://docs.flop.network/llms.txt` (titles +
  lastmod diff) and `https://github.com/flop-labs/network/releases.atom`
  (id/updated/links), normalize into `Announcement`, dedupe by id, mark unseen.
  Faucet pool-state changes (daily cap exhausted / refilled) surface as
  FAUCET-source announcements.
- Eligibility monitoring is LOCAL and honest: task checklist %, claim counts,
  detected spend (balance decrease after a claim ⇒ refill eligibility), and the
  OFFICIAL statement that current phase is unscored (no voucher credit yet,
  earning starts at an announced activation block ≥ 448,897).

### Background (module F)

- New workers: `AnnouncementWorker` (periodic 6h), `ClaimReconcileWorker`
  (periodic 6h: retries Unknown-outcome claims with same nonce+signature,
  refreshes claim states), `FaucetReadyWorker` (one-time at
  Retry-After/nextEligibleAt; optional auto-claim when enabled).
- All unique work names; UPDATE policy; survives restart via scheduleAll on app
  start; quiet hours respected for notifications (jobs still run).
- Existing workers keep their cadence; BalanceSyncWorker extends to all wallets
  (bounded concurrency, e.g. 8 parallel RPC calls, respects battery).

### UI (module G) — screens & states

- Wallet tab: searchable list (address/name), count badge `n/1000`, active
  wallet header with claim state + countdown, batch-create screen
  (1–50 per batch, total cap 1000, progress with cancel), rename, delete with
  confirm, per-wallet detail (DID, activity, claims, explorer link).
- Faucet section: status card (pools, per-IP caps, health), claim button with
  full pre-claim review (address, expected grant, cooldown), typed failure
  states with countdowns, web fallback link for captcha-gated pools.
- Airdrop tab: campaigns list (phase badges), personalized checklist,
  announcements list with seen-state, eligibility panel (honest, labeled).
- Settings: ThemeMode (System/Dark/Light), notifications additions
  (faucet-ready, announcements, auto-claim opt-in with clear warning),
  network (custom RPC) unchanged.
- Home: faucet readiness + next-claim countdown for active wallet, campaign
  phase card, latest announcements, task progress.
- Skeleton loading for lists, empty states with CTA, InlineBanner errors.
- No new permissions beyond POST_NOTIFICATIONS (already handled in baseline).

### Security (module H)

- `BackupExporter` v2: encrypted multi-wallet export (user passphrase →
  PBKDF2 → AES-GCM over JSON with account metadata + encrypted seeds), import
  with validation; export is explicit user action only.
- `network_security_config.xml`: cleartext disabled; documented domains.
- `SecureReveal` composable: biometric/hold-to-reveal for seeds + DID secrets.
- No secrets in logs; AI keys masked (existing).

## CI/CD (integrator-owned, module J verifies)

- `android-ci.yml` (ktlint, detekt, lint, unit+Robolectric, assembleDebug,
  dependencies job), `android-e2e.yml` (API 35 arm64 emulator), `auto-fix.yml`
  (ktlint -F), `release.yml` (tag vX.Y.Z → unzip archive with
  FL_KEYSIGN_ZIP_PASSWORD → signed per-ABI APKs arm64-v8a/armeabi-v7a/x86_64 +
  universal → apksigner verify → SHA256SUMS → GitHub Release).
- Secrets: FL_KEYSIGN_ZIP_PASSWORD, FL_STORE_PASSWORD, FL_KEY_ALIAS,
  FL_KEY_PASSWORD (already set in the repo).
- Versions: v1.1.0 was the first feature release; v1.2.0 adds the faucet success-rate engine.

## Integration checklist (integrator)

1. Wave-0 contracts compile on CI (this baseline).
2. Module A replaces the `Sr25519Signing` stub → vectors green.
3. B..H modules land on their own branches/patches; integrator merges,
   wires DI (AppModule), nav entries (FlNav), strings, and pushes.
4. QA (I) additions land; full CI green including e2e.
5. Tag v1.1.0 → release workflow publishes signed APKs.
