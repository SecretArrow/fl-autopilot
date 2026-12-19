# FLOP AutoPilot — Status Proyek v0.1.0

**Tanggal:** 19 Desember 2026 · **Tag:** `v0.1.0` · **Remote:** `github.com/SecretArrow/fl-autopilot`
**Status build:** compile ✅ · unit test 367/367 ✅ · APK debug + release ✅

---

## 1. Ringkasan

FLOP AutoPilot ("FL GO") — aplikasi Android otomatis untuk jaringan FLOP: satu
wallet permanen, klaim faucet terjadwal, sesi inferensi ber-escrow, strategi
farm 4-turn, pemulihan transaksi, dan asisten AI berbasis OpenRouter dengan
17 tool nyata. Seluruh vertical slice selesai pada v0.1.0: 150 file Kotlin
utama (29.008 baris) + 41 file test (8.521 baris), 367 unit test hijau.

| Lapisan | Isi | Commit kunci |
|---|---|---|
| Kontrak inti | TaskId (18 tugas), model, Room (7 DB), chain clients, DI Hilt | scaffold wave |
| Otomasi | SchedulerEngine, FGS AutopilotService, autostart, WorkManager retry | wave 1 |
| Wallet & backup | BIP39 (fl-kotlin), BackupManager terenkripsi + registry SHA-256 | wave 1 |
| Faucet | klaim bertanda tangan, rekonsiliasi 202-async, refill otomatis | wave 2 |
| Compute | pemilihan miner, sesi ber-escrow, SpendingGuard 6 aturan | wave 2 |
| Prompt | PromptForge 3,09 miliar kombinasi struktural + ledger SHA-256 + gerbang AI | c58fbc6 |
| Farm | mailbox paginasi, capacity oracle, planner, session runner, shooter | c58fbc6 |
| Recovery | TxRecoveryTask 3 lane read-only + RecoveryCenter | c58fbc6 |
| AI platform | OpenRouter: kunci terenkripsi, katalog model, failover, usage | cf4f89a |
| Asisten | 17 tool eksekutor, engine confirm/reject, sheet UI, autonomous jobs | 233fdbb |
| UI | 8 layar Compose + nav3 + deep link + integrasi asisten | d0f65b1 |
| Docs | README, ARCHITECTURE, COMPLIANCE, BACKUP_FORMAT, STATUS | 5925804 |

## 2. Gelombang pengerjaan

1. **Wave 3 UI** (commit `d0f65b1`): 16 file — Dashboard (service state,
   wallet, network, statistik, aktivitas), Tasks (18 tugas per kategori:
   switch, interval floor-clamped, run-now, auto-pause resume), Wallet
   (onboarding create/import, QR, reveal, backup terenkripsi, delete
   terkonfirmasi), Faucet (status, eligibility, klaim, riwayat), Recovery
   (pending items, run-now), Activity (3 tab: transaksi/voucher/log dengan
   filter), Settings (general/spending/inference/AI/kunci API), nav/FlRoot
   (NavDisplay nav3, bottom bar 5 tab, deep link flap:// + aksi
   PAUSE/RESUME/STOP, FAB asisten full-screen overlay).
2. **Build APK**: 4 debug (24,7MB) + 4 release R8-minified (2,4MB per ABI,
   universal 2,5MB). Naming otomatis `fl-autopilot-v0.1.0-<abi>-<type>.apk`.
   Release di-sign debug key (tidak ada keystore rilis di sandbox — untuk
   rilis publik, set env `FL_STORE_FILE/FL_STORE_PASSWORD/FL_KEY_ALIAS/
   FL_KEY_PASSWORD` lalu `assembleRelease` ulang).
3. **Verifikasi**: aapt2 badging (package, launchable-activity, native-code
   benar), apksigner verify (cert SHA-256 tercetak), 367/367 test.
4. **Tag** `v0.1.0` + push ke GitHub + Release dengan 5 APK sebagai aset.

## 3. Artefak

Semua APK tersedia sebagai aset **GitHub Release v0.1.0**:

- `fl-autopilot-v0.1.0-arm64-v8a-release.apk` — arm64 (perangkat modern)
- `fl-autopilot-v0.1.0-armeabi-v7a-release.apk` — armv7
- `fl-autopilot-v0.1.0-x86_64-release.apk` — emulator/x86_64
- `fl-autopilot-v0.1.0-universal-release.apk` — semua ABI
- `fl-autopilot-v0.1.0-universal-debug.apk` — debug, untuk logcat

## 4. Cara membangun ulang

```bash
./gradlew :app:testDebugUnitTest   # 367 test
./gradlew :app:assembleRelease     # 4 APK → app/build/outputs/apk/release/
```

Kendala memori CI 4GB: bila daemon mati ("daemon disappeared"),
`pkill -9 -f org.gradle.launcher.daemon; pkill -9 -f org.jetbrains.kotlin.daemon`
lalu retry dengan `-Dorg.gradle.jvmargs="-Xmx2600m …"`.
Mirror repository Aliyun sudah dikonfigurasi di `settings.gradle.kts`
(mitigasi rate-limit Maven Central).

## 5. Utang teknis / langkah berikutnya

- Keystore rilis + versioning CI (env `FL_VERSION_CODE/FL_VERSION_NAME` sudah didukung).
- Instrumented test (UI wave diuji unit-level; belum ada Espresso).
- FARM_SESSION default OFF (agresif, escrow 0.5+fee ≈ 3.1 FLOP/sesi) —
  aktifkan sadar lewat layar Tasks.
- Smoke test di device/emulator nyata: deep link, FGS reboot, klaim faucet
  live.
