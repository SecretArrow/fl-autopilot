package com.secretarrow.flap.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.secretarrow.flap.BuildConfig
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.chain.RpcNodeRegistry
import com.secretarrow.flap.core.chain.SubstrateRpc
import com.secretarrow.flap.core.crypto.Sr25519Signing
import com.secretarrow.flap.core.crypto.WalletKeys
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.CoreVersion
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.net.FlHttp
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** DataStore key for the optional custom Substrate RPC endpoint (Settings → Network). */
object RpcKeys {
    val CUSTOM_RPC_URL = stringPreferencesKey("custom_rpc_url")
}

/**
 * Pure-Kotlin implementation of [FlCoreBridge] — no Rust, no JNI. All wallet
 * cryptography (BIP39, sr25519, SS58) and chain clients are Kotlin,
 * validated against the same golden vectors as the reference core.
 */
@Singleton
class KotlinFlCore
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
        private val rpcNodes: RpcNodeRegistry,
    ) : FlCoreBridge {
        private val http = FlHttp()
        private val faucet =
            com.secretarrow.flap.core.chain
                .FaucetClientV2(http)

        /**
         * Claim route advertised by the latest /limits snapshot (see
         * [faucetStatusV2]); null until then — claims fall back to the
         * official agent-claim path constant.
         */
        private var advertisedClaimPath: String? = null

        /**
         * The ordered multi-node RPC candidate list: the user's custom endpoints
         * (when configured) come first, then the auto-selected/verified default
         * endpoints. The [SubstrateRpc] built below fails over transparently.
         */
        private suspend fun rpcUrls(): List<String> {
            val custom =
                RpcNodeRegistry.parseEndpoints(
                    runCatching { dataStore.data.first()[RpcKeys.CUSTOM_RPC_URL] }.getOrNull(),
                )
            rpcNodes.setCustomUrls(custom.joinToString("\n"))
            return rpcNodes.orderedForFailover()
        }

        private suspend fun rpc(): SubstrateRpc {
            val urls = rpcUrls()
            return SubstrateRpc(
                http = http,
                rpcUrl = urls.firstOrNull() ?: FlConstants.FLOP_RPC,
                failoverUrls = urls.drop(1),
                onEndpointFailure = rpcNodes::reportFailure,
                onEndpointRecovered = { url, latency -> rpcNodes.reportSuccess(url, latency) },
            )
        }

        override suspend fun version(): CoreVersion =
            withContext(Dispatchers.IO) {
                CoreVersion(
                    version = BuildConfig.VERSION_NAME,
                    network = FlConstants.NETWORK,
                    chain = FlConstants.CHAIN_NAME,
                    ss58Format = FlConstants.FLOP_SS58_FORMAT,
                    tokenSymbol = FlConstants.TOKEN_SYMBOL,
                    tokenDecimals = FlConstants.FLOP_DECIMALS,
                )
            }

        override suspend fun generateMnemonic(words: Int): String =
            withContext(Dispatchers.IO) {
                WalletKeys.generateMnemonic(words)
            }

        override suspend fun verifyMnemonic(mnemonic: String): Boolean =
            withContext(Dispatchers.IO) {
                WalletKeys.verifyMnemonic(mnemonic)
            }

        override suspend fun importWallet(mnemonic: String): String =
            withContext(Dispatchers.IO) {
                WalletKeys.importWallet(mnemonic).address
            }

        override suspend fun balance(address: String): AccountBalance =
            withContext(Dispatchers.IO) {
                val info = rpc().getBalance(address)
                AccountBalance(
                    address = info.address,
                    freeFlop = info.freeFlop,
                    reservedFlop = info.reservedFlop,
                    nonce = info.nonce,
                )
            }

        override suspend fun faucetChainInfo(): FaucetChainInfo =
            withContext(Dispatchers.IO) {
                try {
                    faucet.chainInfo()
                } catch (e: java.io.IOException) {
                    throw FlCoreException("network error: ${e.message ?: "chain query failed"}")
                } catch (e: SerializationException) {
                    throw FlCoreException("invalid /chain payload: ${e.message ?: "unparseable response"}")
                } catch (e: IllegalArgumentException) {
                    throw FlCoreException("invalid /chain payload: ${e.message ?: "unrecognized response shape"}")
                }
            }

        override suspend fun faucetStatusV2(): FaucetStatusSnapshot =
            withContext(Dispatchers.IO) {
                try {
                    val snapshot = faucet.status()
                    advertisedClaimPath = snapshot.claimPath
                    snapshot
                } catch (e: java.io.IOException) {
                    throw FlCoreException("network error: ${e.message ?: "limits query failed"}")
                } catch (e: SerializationException) {
                    throw FlCoreException("invalid /limits payload: ${e.message ?: "unparseable response"}")
                } catch (e: IllegalArgumentException) {
                    throw FlCoreException("invalid /limits payload: ${e.message ?: "unrecognized response shape"}")
                } catch (e: IllegalStateException) {
                    throw FlCoreException(e.message ?: "invalid /limits payload")
                }
            }

        override suspend fun faucetClaimSigned(
            address: String,
            nonce: String,
            signatureHex: String,
            asyncClaims: Boolean,
        ): FaucetClaimV2Result =
            withContext(Dispatchers.IO) {
                // POST to the server-advertised claim route when the last
                // /limits snapshot advertised one, else the official constant.
                faucet.claim(address, nonce, signatureHex, claimPath = advertisedClaimPath, asyncClaims = asyncClaims)
            }

        override suspend fun faucetClaimStatus(receipt: String): FaucetClaimV2Result =
            withContext(Dispatchers.IO) {
                faucet.claimStatus(receipt, claimPath = advertisedClaimPath)
            }

        override suspend fun sr25519SignMessage(
            mnemonic: String,
            message: String,
        ): String =
            withContext(Dispatchers.IO) {
                try {
                    Sr25519Signing.signMnemonic(mnemonic, message)
                } catch (e: IllegalArgumentException) {
                    throw FlCoreException(e.message ?: "invalid mnemonic")
                }
            }

        override suspend fun sr25519VerifySignature(
            signatureHex: String,
            message: String,
            publicKeyHex: String,
        ): Boolean =
            withContext(Dispatchers.IO) {
                Sr25519Signing.verify(signatureHex, message, publicKeyHex)
            }
    }
