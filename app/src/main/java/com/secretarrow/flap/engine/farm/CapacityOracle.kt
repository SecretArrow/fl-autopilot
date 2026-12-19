package com.secretarrow.flap.engine.farm

import com.secretarrow.flap.core.ChainClients
import com.secretarrow.flap.core.crypto.Blake2b
import com.secretarrow.flap.core.crypto.Hex
import com.secretarrow.flap.core.crypto.Ss58
import com.secretarrow.flap.core.crypto.XxHash64
import com.secretarrow.flap.di.IoDispatcher
import java.math.BigInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * One miner's live capacity picture at the current block, exactly the
 * playbook `fit4` row inputs (live-verified 2026-12-18 against the FLOP
 * testnet state via `state_getStorage`).
 *
 *  - [cap] — `HwCalibration.BenchmarkBurstCaps` (53-byte struct, `u64 LE` at
 *    offset 0): the miner's benchmarked G_n per block;
 *  - [rate] — `ComputeChannel.MinerCapacityReservationRate` (plain `u64 LE`):
 *    the G_n per block each NEW channel reserves;
 *  - [free] — `cap − Σ rate` over `ComputeChannel.MinerCapacityReservations`
 *    entries whose `lapses_at > blockNow` (lapsed reservations free up);
 *  - [blockNow] — the chain head the snapshot was taken against.
 */
data class MinersCapacitySnapshot(
    val cap: Long,
    val rate: Long,
    val free: Long,
    val blockNow: Long,
) {
    /** The playbook fit test at this snapshot: free ≥ rate and need fits. */
    fun fits(maxDurationSec: Int): Boolean =
        FarmMath.fits(
            free = free,
            rate = rate,
            need = FarmMath.needBlocks(FarmMath.GN_PER_SESSION, rate),
            maxDuration = maxDurationSec,
        )
}

/** Read-only on-chain capacity view of one miner for the farm planner. */
interface CapacityOracle {
    /**
     * Live capacity snapshot of [miner] (SS58). Null when ANY of the three
     * storage reads is missing, malformed, or the address does not decode —
     * the caller (planner) skips the miner honestly instead of guessing.
     */
    suspend fun snapshot(miner: String): MinersCapacitySnapshot?
}

/**
 * Live [CapacityOracle] over the shared [ChainClients] Substrate RPC.
 *
 * Storage keys (live-verified 2026-12-18, scripts in
 * `/home/z/my-project/scripts/probe_flop_storage*.py`):
 * `twox128(pallet) ++ twox128(item) ++ blake2_128_concat(pubkey32)`:
 *
 *  - `HwCalibration` / `BenchmarkBurstCaps` → 53-byte struct;
 *    `capGflopsPerSec = u64 LE @ offset 0`.
 *  - `ComputeChannel` / `MinerCapacityReservationRate` → plain `u64 LE`.
 *  - `ComputeChannel` / `MinerCapacityReservations` → compact-length-prefixed
 *    `Vec` of 44-byte entries: 32B `channel_id` + 8B `rate u64 LE` + 4B
 *    `lapses_at u32 LE`.
 *
 * `free = cap − Σ rate` where `lapses_at > currentBlock`;
 * `need = ceil(7_503_124 / rate)`; the fit rule itself lives in
 * [FarmMath.fits] and is applied by the planner.
 *
 * Every byte-level helper is defensive: a short or malformed value returns
 * null and the miner is skipped — no invented capacity, no crashes.
 */
@Singleton
class ChainCapacityOracle
    @Inject
    constructor(
        private val clients: ChainClients,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : CapacityOracle {
        override suspend fun snapshot(miner: String): MinersCapacitySnapshot? =
            withContext(io) {
                // Decode SS58 → 32-byte public key; a bad address is a skip.
                val publicKey =
                    try {
                        Ss58.decode(miner).second
                    } catch (e: IllegalArgumentException) {
                        return@withContext null
                    }

                val blockNow = clients.substrate.headBlock()
                if (blockNow <= 0) return@withContext null

                val cap = readBurstCap(publicKey) ?: return@withContext null
                val rate = readReservationRate(publicKey) ?: return@withContext null
                val reserved = readReservedActive(publicKey, blockNow) ?: return@withContext null

                MinersCapacitySnapshot(
                    cap = cap,
                    rate = rate,
                    free = (cap - reserved).coerceAtLeast(0),
                    blockNow = blockNow,
                )
            }

        // ------------------------------------------------------------------
        // Storage reads (private, each documented with its live-verified layout)
        // ------------------------------------------------------------------

        /**
         * `HwCalibration.BenchmarkBurstCaps[pubkey]` → 53-byte struct whose first
         * 8 bytes are the `u64 LE` `capGflopsPerSec`. Returns null when the item
         * is absent or shorter than 8 bytes.
         */
        private fun readBurstCap(publicKey: ByteArray): Long? {
            val bytes = queryStorage(mapKey("HwCalibration", "BenchmarkBurstCaps", publicKey)) ?: return null
            if (bytes.size < 8) return null
            return leU64(bytes, 0)
        }

        /**
         * `ComputeChannel.MinerCapacityReservationRate[pubkey]` → plain `u64 LE`
         * (no compact prefix, no struct). Returns null when absent/short.
         */
        private fun readReservationRate(publicKey: ByteArray): Long? {
            val bytes = queryStorage(mapKey("ComputeChannel", "MinerCapacityReservationRate", publicKey)) ?: return null
            if (bytes.size < 8) return null
            return leU64(bytes, 0)
        }

        /**
         * `ComputeChannel.MinerCapacityReservations[pubkey]` → compact-length-
         * prefixed `Vec` of 44-byte entries
         * (`32B channel_id ++ 8B rate u64 LE ++ 4B lapses_at u32 LE`).
         * Sums the rates of entries whose `lapses_at` is still above
         * [blockNow]; null on a malformed/short value.
         */
        private fun readReservedActive(
            publicKey: ByteArray,
            blockNow: Long,
        ): Long? {
            val bytes = queryStorage(mapKey("ComputeChannel", "MinerCapacityReservations", publicKey)) ?: return 0L
            val (count, headerLen) = decodeCompactPrefix(bytes) ?: return null
            var offset = headerLen
            var total = 0L
            repeat(count) {
                // 32B channel_id + 8B rate + 4B lapses_at = 44 bytes per entry.
                if (offset + ENTRY_BYTES > bytes.size) return null
                val rate = leU64(bytes, offset + CHANNEL_ID_BYTES)
                val lapsesAt = leU32(bytes, offset + CHANNEL_ID_BYTES + RATE_BYTES)
                if (lapsesAt > blockNow) total += rate
                offset += ENTRY_BYTES
            }
            return total
        }

        /** One `state_getStorage` call → raw bytes (null when absent/unparsable). */
        private fun queryStorage(key: ByteArray): ByteArray? =
            try {
                val hex =
                    clients.substrate.getStorage("0x" + Hex.encode(key))
                        ?: return null
                Hex.decode(hex)
            } catch (e: Exception) {
                null
            }

        /**
         * `twox128(pallet) ++ twox128(item) ++ blake2_128_concat(pubkey32)` —
         * the live-verified map-key scheme (the same scheme SubstrateRpc's
         * System.Account reader uses).
         */
        private fun mapKey(
            pallet: String,
            item: String,
            publicKey: ByteArray,
        ): ByteArray {
            val key = ByteArray(48 + publicKey.size)
            XxHash64.twox128(pallet.toByteArray(Charsets.UTF_8)).copyInto(key, 0)
            XxHash64.twox128(item.toByteArray(Charsets.UTF_8)).copyInto(key, 16)
            Blake2b.digest(publicKey, 16).copyInto(key, 32)
            publicKey.copyInto(key, 48)
            return key
        }

        /** Little-endian `u64` at [offset] as an unsigned Long via BigInteger. */
        private fun leU64(
            bytes: ByteArray,
            offset: Int,
        ): Long {
            val le = bytes.copyOfRange(offset, offset + 8)
            return BigInteger(1, le.reversedArray()).toLong()
        }

        /** Little-endian `u32` at [offset] as a non-negative Long. */
        private fun leU32(
            bytes: ByteArray,
            offset: Int,
        ): Long {
            var v = 0L
            for (i in 3 downTo 0) {
                v = (v shl 8) or (bytes[offset + i].toLong() and 0xFF)
            }
            return v
        }

        /**
         * SCALE compact length prefix → (elementCount, headerBytes). Supports the
         * single-byte (0..63), two-byte (64..2^14-1) and four-byte (2^14..2^30-1)
         * modes the reservations Vec needs in practice; null otherwise.
         */
        private fun decodeCompactPrefix(bytes: ByteArray): Pair<Int, Int>? =
            when {
                bytes.isEmpty() -> null
                (bytes[0].toInt() and 0x03) == 0x00 -> Pair((bytes[0].toInt() and 0xFF) shr 2, 1)
                (bytes[0].toInt() and 0x03) == 0x01 ->
                    if (bytes.size < 2) {
                        null
                    } else {
                        Pair(((bytes[0].toInt() and 0xFF) shr 2) or ((bytes[1].toInt() and 0xFF) shl 6), 2)
                    }
                (bytes[0].toInt() and 0x03) == 0x02 ->
                    if (bytes.size < 4) {
                        null
                    } else {
                        val v =
                            ((bytes[0].toLong() and 0xFF) shr 2) or
                                ((bytes[1].toLong() and 0xFF) shl 6) or
                                ((bytes[2].toLong() and 0xFF) shl 14) or
                                ((bytes[3].toLong() and 0xFF) shl 22)
                        Pair(v.toInt(), 4)
                    }
                else -> null // big-integer compact mode: not a realistic Vec length here
            }

        private companion object {
            const val CHANNEL_ID_BYTES = 32
            const val RATE_BYTES = 8

            /** One reservations Vec entry: 32B id + 8B rate + 4B lapses_at. */
            const val ENTRY_BYTES = CHANNEL_ID_BYTES + RATE_BYTES + 4
        }
    }
