package com.secretarrow.flap.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * Sets [Dispatchers.Main] to a test dispatcher so `viewModelScope` coroutines run on the
 * shared virtual-time scheduler of `runTest`.
 *
 * Because `runTest` adopts the scheduler of the Main test dispatcher, `advanceUntilIdle()`
 * inside a `runTest` block also advances every coroutine a ViewModel launched on Main.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}
