# Arsitektur — FL GO / FLOP AutoPilot

Satu activity (`MainActivity`) + Compose edge-to-edge; semua state mengalir
dari Room/DataStore melalui repository → ViewModel (Hilt) → Compose. Tidak
ada proses kedua; background work berjalan di foreground service + WorkManager.

```
┌─────────────────────────── UI (Compose) ───────────────────────────┐
│ nav/FlRoot (navigation3, bottom bar, deep link flap://)           │
│ ui/*Screen + *ViewModel (8 layar)   ai/ui/AssistantSheet          │
└──────────────┬────────────────────────────────────────────────────┘
               │ StateFlow / suspend calls
┌──────────────▼──────────── Orkestrasi ────────────────────────────┐
│ automation/SchedulerEngine — tick loop, mutex per task, floor      │
│ service/AutopilotService (FGS) + ServiceController (start/pause/…) │
│ engine/RecoveryCenter — 3 lane read-only + runRecoveryNow          │
│ ai/assistant/AssistantEngine — 17 tool, konfirmasi aksi tulis      │
└──────────────┬────────────────────────────────────────────────────┘
               │
┌──────────────▼──────────── Domain engines ────────────────────────┐
│ engine/FaucetClaimPipeline   engine/SessionManager (escrow)       │
│ engine/MinerSelector         engine/FarmStrategy (opt-in)         │
│ engine/PromptForge           engine/TxRecoveryTask               │
│ automation/WalletSpendLock (SpendingGuard: 6 aturan)              │
└──────────────┬────────────────────────────────────────────────────┘
               │
┌──────────────▼──────────── Data & chain ──────────────────────────┐
│ core/data/repo/*Repository   core/data/db/AutomationDb (7 entitas) │
│ chain/*Client (RPC, faucet, flopmesh, flopscan)   wallet/Backup*  │
│ core/crypto/CryptoVault (Android Keystore)   DataStore settings   │
└───────────────────────────────────────────────────────────────────┘
```

## Komponen kunci

**SchedulerEngine** (`automation/`) — satu-satunya penggerak 18 `TaskId`.
Setiap tick: baca config+state → hitung task yang due (interval efektif =
config di-clamp floor) → eksekusi serial dengan `Mutex` per task → tulis
`TaskRuntime` (lastRun, nextRun, consecutiveFailures, autoPaused) + log.
Task spending (`INFERENCE_RUN`, `FARM_SESSION`) tambah melewati
`WalletSpendLock` (budget harian, max escrow, saldo minimum) dan FARM hanya
jalan bila eksplisit diaktifkan.

**AutopilotService** (FGS) — memegang scope coroutine engine, notification
dengan aksi pause/resume/stop (deep link `flap://pause` dll.), restart saat
reboot (`BOOT_COMPLETED`) selama master switch nyala. `ServiceController`
adaper intent-based sehingga UI tidak bergantung lifecycle service.

**Faucet pipeline** — cek `/limits` + eligibility lokal (cooldown, kuota
IP, pool) → sign claim → POST → hasil bisa sinkron (Granted/Refused) atau
async 202 (resi → `FAUCET_STATUS_VERIFY` mengikuti) → `TX_RECOVERY`
merekonsiliasi yang Unknown dengan nonce+signature sama. UI dan worker
memanggil pipeline yang sama; tombol Claim tidak pernah mengirim saat
tidak eligible.

**Compute & escrow** — `MINER_DISCOVERY`/`MINER_SELECTION` memilih miner
(model hash, harga, free slots, latency, riwayat settled/failed);
`INFERENCE_RUN` membuka sesi dengan escrow ≤ `maxSessionEscrowFlop`;
`SESSION_MONITOR` mengikuti sampai settled; `SETTLEMENT_CHECK` memverifikasi
delta voucher on-chain; `VOUCHER_SYNC` menyinkronkan ledger flopmesh.

**Wallet** — satu wallet permanen (`WalletRepository`); frasa disimpan
terenkripsi Android Keystore via `CryptoVault`; `BackupManager` menyegel
backup (lihat BACKUP_FORMAT) dan restore menolak menimpa wallet berbeda.

**Asisten AI** — `AssistantEngine` memetakan intent → 17 tool eksekutor
yang sama dengan yang dipakai scheduler (single source of truth); aksi
tulis (klaim, sesi, task toggle) menghasilkan kartu konfirmasi Confirm/Reject;
`navigateEvents` mengarahkan navigasi; `AutonomousJobs` menjalankan ringkasan
terjadwal memakai katalog model OpenRouter (FREE MODE default, failover
otomatis, usage tracker).

## Keputusan desain

1. **Jujur, bukan optimis** — semua outcome task adalah `Ok/Error/Skipped`
   dengan pesan nyata; UI menampilkan apa adanya (termasuk "belum ada
   wallet", "tidak eligible", "miner tidak tersedia").
2. **Satu jalur eksekusi** — UI "Run now", scheduler, dan tool asisten
   memanggil fungsi domain yang sama; tidak ada logika duplikat.
3. **Konservatif uang** — budget harian, max escrow, saldo minimum, daily
   refill cap; FARM opt-in; tidak ada tx tanpa sinyal lokal.
4. **Testabilitas** — domain murni Kotlin (tanpa Android framework) sehingga
   367 test JVM; fakes terpusat di `testing/Fakes.kt` + `engine/ComputeTestFakes.kt`.
5. **navigation3** — backstack `@Serializable NavKey`; deep link notifikasi
   di-mapping di `FlRoot` (PAUSE/RESUME/STOP = aksi, bukan layar).

## CI (`.github/workflows/`)

- `android-ci.yml` — lint + unit test setiap push
- `android-e2e.yml` — instrumented test (emulator x86_64)
- `release.yml` — build + sign APK via env, attach ke GitHub Releases
- `auto-fix.yml` — label issue otomatis

Mirror repository Aliyun sudah dikonfigurasi di `settings.gradle.kts`
(mitigasi rate-limit Maven Central di CI).
