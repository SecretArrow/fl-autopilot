package com.secretarrow.flap.core

import com.secretarrow.flap.core.chain.FaucetClientV2
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.chain.FlopMeshClient
import com.secretarrow.flap.core.chain.SubstrateRpc
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.CoreVersion
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.net.FlHttp

/**
 * Provider-agnostic gateway to the pure-Kotlin core. Production binds
 * [KotlinFlCore]; tests inject fakes. All functions are safe to call from
 * coroutines; failures surface as typed [FlCoreException] or typed client
 * results — never raw crashes.
 */
interface FlCoreBridge {
    suspend fun version(): CoreVersion

    suspend fun generateMnemonic(words: Int = 12): String

    suspend fun verifyMnemonic(mnemonic: String): Boolean

    suspend fun importWallet(mnemonic: String): String // returns SS58 address; throws on invalid

    suspend fun balance(address: String): AccountBalance

    /** GET /chain — faucet identity, verified before any signed claim. */
    suspend fun faucetChainInfo(): FaucetChainInfo

    /** GET /limits — full pools / caps / cooldown snapshot. */
    suspend fun faucetStatusV2(): FaucetStatusSnapshot

    /**
     * POST /v1/testnet/agent-claims with a wallet-signed claim (typed outcome).
     * [asyncClaims] mirrors the /chain flag: when true the POST carries
     * `async: true` and 202 pending receipts are followed on the status lane.
     */
    suspend fun faucetClaimSigned(
        address: String,
        nonce: String,
        signatureHex: String,
        asyncClaims: Boolean = false,
    ): FaucetClaimV2Result

    /**
     * GET {claimPath}/status with a held claim receipt — settles an
     * asynchronous `grant_pending` record without re-POSTing anything.
     */
    suspend fun faucetClaimStatus(receipt: String): FaucetClaimV2Result

    /** sr25519-signs [message] with the wallet key derived from [mnemonic] (0x-hex). */
    suspend fun sr25519SignMessage(
        mnemonic: String,
        message: String,
    ): String

    /** Verifies an sr25519 0x-hex signature against a 0x-hex public key. */
    suspend fun sr25519VerifySignature(
        signatureHex: String,
        message: String,
        publicKeyHex: String,
    ): Boolean
}

/** Uniform failure from the core. */
class FlCoreException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Direct client surface for the automation engines (no bridge indirection
 * for the new chain/flopmesh features). Bound in DI as a singleton; every
 * method runs blocking IO and must be called from Dispatchers.IO.
 *
 * [rpcUrlsProvider] returns the ordered multi-node candidate list (best
 * endpoint first) from the [com.secretarrow.flap.core.chain.RpcNodeRegistry]
 * — the SubstrateRpc client transparently fails over across it.
 */
class ChainClients(
    val http: FlHttp,
    val rpcUrlsProvider: () -> List<String>,
) {
    val substrate: SubstrateRpc by lazy {
        val urls = rpcUrlsProvider()
        SubstrateRpc(
            http = http,
            rpcUrl = urls.firstOrNull() ?: FlConstants.FLOP_RPC,
            failoverUrls = urls.drop(1),
        )
    }
    val faucet: com.secretarrow.flap.core.chain.FaucetClientV2 by lazy { FaucetClientV2(http) }
    val flopmesh: FlopMeshClient by lazy { FlopMeshClient(http) }
}
