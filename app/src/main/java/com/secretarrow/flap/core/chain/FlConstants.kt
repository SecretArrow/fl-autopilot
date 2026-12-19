package com.secretarrow.flap.core.chain

/**
 * Verified FLOP Network endpoints and chain constants (validated live
 * 2026-12-07; see README and the docs/ knowledge base).
 */
object FlConstants {
    /** Latest stable Chrome UA (reduced format, Android). */
    const val UA_CHROME_ANDROID: String =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"

    /** Token decimals of the FLOP chain (from system_properties). */
    const val FLOP_DECIMALS: Int = 18

    /** SS58 prefix of the FLOP testnet (42). */
    const val FLOP_SS58_FORMAT: Int = 42

    /** Signed D10 Testnet genesis — binds faucet /chain identity and claim messages. */
    const val D10_GENESIS_HASH: String = "0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800"

    /** Public RPC endpoint (HTTP; WebSocket also exists at wss://testnet.flop.network/). */
    const val FLOP_RPC: String = "https://testnet.flop.network/"

    /** Faucet base URL. */
    const val FAUCET_URL: String = "https://faucet.flop.network"

    /** Community indexer endpoints (flopmesh) + GPU market snapshot. */
    const val FLOPMESH_URL: String = "https://flopmesh.com"
    const val MINERS_URL: String = "https://flopmesh.com/api/miners"
    const val LIVE_URL: String = "https://flopmesh.com/live"
    const val GPUS_SNAPSHOT_URL: String = "https://gpus.flop.finance/api/snapshot.csv"

    /** Official gateway model catalog (read-only reference). */
    const val GATEWAY_MODELS_URL: String = "https://gateway.testnet.flop.network/v1/models"

    /** Operator docs + faucet web UI (openable in a browser, never automated around). */
    const val DOCS_URL: String = "https://docs.flop.network"
    const val FAUCET_WEB_URL: String = "https://faucet.flop.network"

    /** Chain identity defaults (system_chain / system_properties fallbacks). */
    const val CHAIN_NAME: String = "FLOP Testnet"
    const val TOKEN_SYMBOL: String = "FLOP"
    const val NETWORK: String = "flop_testnet"
}
