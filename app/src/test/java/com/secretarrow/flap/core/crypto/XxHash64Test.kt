package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Test

/** XXH64 validated against the canonical constant and Substrate twox128 prefixes. */
class XxHash64Test {
    @Test
    fun `empty input matches the canonical xxh64 constant`() {
        // xxh64("", seed 0) == 0xEF46DB3751D8E999 (canonical xxHash constant).
        assertEquals(0xEF46DB3751D8E999UL.toLong(), XxHash64.hash(ByteArray(0), 0L))
    }

    @Test
    fun `twox128 reproduces the famous Substrate storage prefixes`() {
        assertEquals(
            "26aa394eea5630e07c48ae0c9558cef7",
            Hex.encode(XxHash64.twox128("System".toByteArray())),
        )
        assertEquals(
            "b99d880ec681799c0cf30e8886371da9",
            Hex.encode(XxHash64.twox128("Account".toByteArray())),
        )
    }

    @Test
    fun `seed 1 digest matches the little-endian reference`() {
        // python3 reference: xxh64("System", seed 1) little-endian hex 7c48ae0c9558cef7.
        assertEquals(0xF7CE58950CAE487CUL.toLong(), XxHash64.hash("System".toByteArray(), 1L))
    }

    @Test
    fun `extra generated vectors stay stable`() {
        // python3 reference (scripts/gen_vectors.py output).
        assertEquals("580219c121f52d60f6fba6ab8ce606a7", Hex.encode(XxHash64.twox128("Fello".toByteArray())))
        assertEquals(0x24C8CD2795C31A0FUL.toLong(), XxHash64.hash("FLOP Network".toByteArray(), 0L))
    }

    @Test
    fun `input longer than 32 bytes uses the four-lane path`() {
        // 64 zero bytes: python3 reference xxh64(b'\x00'*64) == 0x257B09A147B82A19.
        val expected = 0x257B09A147B82A19UL.toLong()
        assertEquals(expected, XxHash64.hash(ByteArray(64), 0L))
    }
}
