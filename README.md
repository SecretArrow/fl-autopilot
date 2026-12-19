# Flop AutoPilot

Aplikasi Android native (Kotlin + Jetpack Compose) untuk otomatisasi jaringan
FLOP: **satu wallet permanen**, klaim faucet terjadwal, sesi inferensi
ber-escrow, strategi farm 4-turn opsional, pemulihan transaksi, dan asisten
AI OpenRouter dengan 17 tool nyata — semuanya dengan spending guard dan
hasil yang dilaporkan secara jujur.

- **Paket:** `com.secretarrow.flap` · **Versi:** 0.2.0 · **Lisensi:** MIT
- 150 file Kotlin utama (±29.000 baris) · 41 file test (±8.500 baris) · **367 unit test hijau**

## Fitur

| Area | Isi |
|---|---|
| Wallet | BIP39 12/24 kata (fl-kotlin), SS58 FLOP address, keystore terenkripsi, backup tertutup passphrase, restore dengan guard anti-replace |
| Faucet | Cek eligibility lokal → klaim bertanda tangan → verifikasi status async (202) → rekonsiliasi Unknown → refill otomatis |
| Compute | Discovery + pemilihan miner (harga/ketersediaan/reliabilitas), sesi ber-escrow, monitor settlement, voucher sync |
| Farm | Playbook `offer-4turn-parallel`: mailbox offer gates → capacity wait → channel open → 4 turn inferensi → allowance wait → cooperative close → flopscan verify. **Opt-in, default OFF** (±3,1 FLOP/sesi) |
| Recovery | 3 lane read-only (claim Unknown, sesi stuck, settlement gagal) + tombol "run recovery" dengan laporan jujur |
| Prompt | PromptForge struktural 3,09 miliar kombinasi + ledger SHA-256 + gerbang verifikasi AI — menggantikan korpus statis |
| AI Assistant | 17 tool eksekutor (status, klaim, sesi, wallet, task, recovery, dsb.), konfirmasi untuk aksi tulis, kunci API terenkripsi, katalog model OpenRouter, FREE MODE, failover |
| Otomasi | 18 task terjadwal dengan floor interval, autostart setelah reboot, foreground service, notifikasi + deep link `flap://` |

## Build

```bash
export ANDROID_HOME=<sdk> JAVA_HOME=<jdk21>
./gradlew :app:testDebugUnitTest    # 367 unit test
./gradlew :app:assembleRelease      # 4 APK (arm64-v8a, armeabi-v7a, x86_64, universal)
```

Artifact: `app/build/outputs/apk/**/fl-autopilot_<version>_<abi>.apk` (exact `repository_version_abi` naming, e.g. `fl-autopilot_0.2.0_arm64-v8a.apk`).

Signing rilis: set env `FL_STORE_FILE`, `FL_STORE_PASSWORD`, `FL_KEY_ALIAS`,
`FL_KEY_PASSWORD`; tanpa itu build rilis di-sign debug key.
Versi via `FL_VERSION_CODE` / `FL_VERSION_NAME`.

## Struktur

```
app/src/main/java/com/secretarrow/flap/
├── ai/          # platform OpenRouter (keyring, katalog, failover, usage)
│   └── assistant/ # engine asisten, 17 tool, autonomous jobs, sheet UI
├── automation/  # TaskId (18), SchedulerEngine, config store, spend lock
├── chain/       # RPC client, faucet client, flopmesh client, flopscan
├── core/        # design system, crypto vault, Room DB (7), repos, notifikasi
├── engine/      # faucet, compute, farm, recovery, network, prompt forge
├── nav/         # FlRoot (navigation3, deep link, bottom bar)
├── service/     # AutopilotService (FGS) + ServiceController
├── ui/          # 8 layar Compose + ViewModel
└── wallet/      # WalletRepository, BackupManager, replace guard
docs/            # panduan, kampanye, compliance, format backup
```

Dokumen teknis: [ARCHITECTURE](docs/ARCHITECTURE.md) ·
[COMPLIANCE](docs/COMPLIANCE.md) · [BACKUP_FORMAT](docs/BACKUP_FORMAT.md) ·
kontrak gelombang pengerjaan: [WAVE_CONTRACTS.md](WAVE_CONTRACTS.md).

## Keamanan

- Frasa pemulihan tidak pernah keluar dari proses aplikasi kecuali di dalam
  envelope backup tertutup (AES-256-GCM, PBKDF2 210k) — lihat
  [BACKUP_FORMAT](docs/BACKUP_FORMAT.md).
- Restore **tidak pernah** menimpa wallet lain: alamat hasil derivasi
  dilaporkan dan proses gagal eksplisit bila berbeda.
- Kunci API OpenRouter disimpan terenkripsi; klaim faucet hanya dikirim saat
  eligible secara lokal; semua pengeluaran escrow melewati SpendingGuard.

## Status

v0.1.0 — vertical slice lengkap: semua modul inti + UI + test. Rincian
gelombang pengerjaan, artefak APK, dan utang teknis ada di
[docs/STATUS.md](docs/STATUS.md); APK tersedia di GitHub Releases.
