package com.secretarrow.flap.automation

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Global serialization of money-moving operations (faucet claims POSTs,
 * session purchases, transfer submissions, recovery resubmissions). A shared
 * per-app mutex keyed on the single wallet: two spending operations can
 * never race, which makes duplicate payments structurally impossible when
 * recovery code acquires the lock and reconciles on-chain state first.
 */
@Singleton
class WalletSpendLock
    @Inject
    constructor() : SpendLock {
        private val mutex = Mutex()

        override suspend fun <T> withLock(operation: suspend () -> T): T = mutex.withLock { operation() }
    }
