package com.secretarrow.flap.core.crypto

import java.security.MessageDigest

/** SHA-512 helper (JCE-backed). */
internal object Sha512 {
    fun digest(vararg inputs: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        inputs.forEach { md.update(it) }
        return md.digest()
    }
}
