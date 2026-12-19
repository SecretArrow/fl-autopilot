# Compliance & Batasan Scope — FL GO / FLOP AutoPilot

Dokumen ini merangkum keputusan kepatuhan yang sudah disepakati sebelum
implementasi, dan menjadi acuan review.

## Prinsip dasar

Aplikasi ini adalah **klien otomatis untuk satu wallet milik pengguna
sendiri** di jaringan FLOP (testnet/incentivized). Ia TIDAK:

- melakukan spam atau flood transaksi — setiap task punya interval minimum
  (`floorSeconds`, mis. klaim faucet ≥ 1 jam) dan daily cap;
- mendaftarkan banyak wallet (sybil) — **satu wallet permanen** per
  instalasi, restore pun menolak menimpa wallet berbeda;
- menambang voucher palsu — voucher disinkronkan dari flopmesh dan
  diverifikasi on-chain;
- melewati kontrol manusia untuk pengeluaran — semua jalur escrow
  melewati SpendingGuard (budget harian, max escrow, saldo minimum,
  max refills/hari), dan strategi agresif (FARM) default OFF.

## Batasan scope yang disepakati (dan dihormati)

1. **PromptCorpus statis 1,93 miliar baris DITOLAK** — tidak akan pernah
   masuk repo (ukuran, lisensi data, dan tidak ada nilai tambah). Digantikan
   **PromptForge**: generator prompt struktural di-memori (3,09 miliar
   kombinasi template×section×varian, seeded deterministik, nonce
   anti-repeat, normalisasi band 200–320 karakter) + ledger SHA-256 untuk
   audit + gerbang verifikasi AI. Tidak ada korpus data yang dikirim atau
   disimpan.
2. **Tidak ada multi-wallet / rotation** — by design (lihat di atas).
3. **Tidak ada modifikasi device / emulator fingerprint** — aplikasi hanya
   berbicara dengan endpoint publik FLOP (RPC, faucet, flopmesh, flopscan)
   dengan identitas wallet yang jujur.
4. **Rate-limit dihormati** — 429 dari endpoint tidak di-retry storm;
   backoff terjadwal via WorkManager (`FaucetRetryScheduler`).

## Kepatuhan teknis per area

| Area | Kontrol |
|---|---|
| Faucet | Klaim hanya saat eligible lokal (cooldown, kuota IP, pool); resi async diikuti, bukan di-bomb; Unknown direkonsiliasi dengan nonce sama |
| Compute | Escrow ≤ `maxSessionEscrowFlop`; pemilihan miner transparan (harga/latency/reliabilitas dicatat) |
| Farm | Opt-in eksplisit di layar Tasks; peringatan biaya (±3,1 FLOP/sesi) ditampilkan sebelum aktif |
| Notifikasi | Hanya informasional + aksi lokal (pause/resume/stop); tidak ada notifikasi menipu |
| Data | Semua data lokal (Room/DataStore); tidak ada telemetri; `collectUsageStats` AI default ON hanya menghitung token lokal untuk estimasi biaya |
| Backup | Envelope terenkripsi (lihat [BACKUP_FORMAT](BACKUP_FORMAT.md)); frasa tidak pernah keluar tanpa enkripsi |
| Kunci API | Disimpan terenkripsi (EncryptedSharedPreferences/Keystore), tidak pernah di-log |

## Hak pihak ketiga

- **Kode:** MIT License (lihat [LICENSE](../LICENSE)).
- **Dependensi utama:** fl-kotlin (SDK FLOP), Jetpack Compose, Hilt, Room,
  Retrofit/OkHttp, kotlinx.serialization — lisensi per-pustakaan tercantum
  di build scan; tidak ada dependensi yang disalin sumbernya ke dalam repo.
- **Konten prompt:** dihasilkan generator (PromptForge), bukan korpus
  pihak ketiga — tidak ada teks berlisensi yang disematkan.
- `docs/content/*.json` (tasks, guide, campaigns, stats fallback) adalah
  snapshot metadata jaringan FLOP publik untuk fallback offline, bukan
  materi berhak cipta pihak lain.

## Cara audit

1. `git log` — setiap wave punya commit + pesan detail.
2. Jalankan `./gradlew :app:testDebugUnitTest` — 367 test mencakup guard
   spending, eligibility, replace-guard wallet, determinisme PromptForge,
   rekonsiliasi recovery, dsb.
3. `docs/` + `WAVE_CONTRACTS.md` memetakan kontrak → implementasi.
