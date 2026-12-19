# Keamanan Backup — Format `FLOP-AUTOPILOT-BACKUP-V1`

Implementasi: `core/util/BackupExporter.kt` (seal/open) dan
`wallet/BackupManager.kt` (orkestrasi, registry, verifikasi).

## Envelope

File backup adalah teks UTF-8 dengan baris-baris berikut (urutan tetap):

```
FLOP-AUTOPILOT-BACKUP-V1
salt:<base64 16 byte>
iv:<base64 12 byte>
payload:<base64 AES-256-GCM ciphertext + tag 128-bit>
vault:<base64 — OPSIONAL, hanya di perangkat pembuat>
```

- **Plaintext** = JSON `AutopilotBackupDocument`:
  `{"kind": …, "createdAtEpochMs": …, "address": …, "phrase": …}`
- **Kunci** = PBKDF2-HMAC-SHA256(passphrase UTF-8, salt, **210.000 iterasi**, dkLen 32)
- **Cipher** = AES-256-GCM, IV 12 byte, tag 128-bit. Salah passphrase atau
  payload yang dimodifikasi → kegagalan tag GCM → ditolak.
- Baris `vault:` adalah salinan plaintext yang dienkripsi Android Keystore
  milik perangkat pembuat — memungkinkan re-verifikasi lokal tanpa
  passphrase, **tidak bermakna** di perangkat lain, dan tidak mengurangi
  keamanan file (tidak ada kunci di dalamnya).

File disimpan di `filesDir/backups/autopilot-backup-<timestamp>.txt`
(permission 0600 best-effort), SHA-256 file dicatat ke registry Room
(`BackupRegistryEntity`) dan hanya ditandai **verified** setelah
round-trip decrypt + derivasi ulang alamat berhasil.

## Jaminan keamanan

1. Frasa pemulihan tidak pernah di-log dan tidak pernah keluar dari memori
   proses kecuali di dalam envelope tertutup.
2. Pembuatan backup ditolak bila belum ada wallet.
3. Restore **tidak pernah menimpa** wallet lain: alamat hasil derivasi
   frasa dilaporkan; bila sudah ada wallet dengan alamat berbeda, restore
   gagal dengan pesan eksplisit "remove it first" (`RestoreReport`
   membedakan `imported` / `alreadyPresent` / `matchedExisting`).
4. Salah passphrase / file asing / payload dimodifikasi → error stabil
   (`IllegalArgumentException`), tanpa kebocoran informasi.
5. `prune(keep=10)` menjaga maksimal 10 file backup terbaru.

## API

```kotlin
BackupManager.createEncryptedBackup(passphrase, kind): Result<BackupResult>
BackupManager.restoreFromBackup(body, passphrase): Result<RestoreReport>
BackupManager.restoreFromMnemonic(phrase): Result<RestoreReport>
BackupManager.backups(): Flow<List<BackupRegistryEntity>>
BackupManager.backupFreshness(): BackupFreshness?   // backup VERIFIED terbaru
```

## Interop

Format ini kompatibel dengan produk FL lainnya (Flop Native); konstanta
`importBackup`/`exportBackup` berbagi PBKDF2 210k + AES-GCM yang sama.
Tersedia juga kontainer v2 biner (magic + salt + IV + GCM) untuk jalur
share-share; detail byte-offset ada di KDoc `BackupExporter`.
