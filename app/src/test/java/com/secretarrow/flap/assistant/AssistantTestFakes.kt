package com.secretarrow.flap.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletion
import com.secretarrow.flap.ai.AiPurpose
import com.secretarrow.flap.ai.assistant.AiProvider
import com.secretarrow.flap.ai.assistant.AiToolTurn
import com.secretarrow.flap.ai.assistant.AssistantScheduler
import com.secretarrow.flap.ai.assistant.AssistantServiceController
import com.secretarrow.flap.ai.assistant.ToolCall
import com.secretarrow.flap.ai.assistant.ToolSpec
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.EndpointHealth
import com.secretarrow.flap.automation.model.NetworkHealth
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.engine.FakeAutomationLogDao
import com.secretarrow.flap.engine.FakeSessionDao
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.engine.FakeTransactionDao
import com.secretarrow.flap.engine.FakeVoucherDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/*
 * Fakes for the assistant tests. Reuses the shared engine/test doubles
 * wherever they exist; ONLY the assistant-specific seams
 * ([AssistantScheduler], [AssistantServiceController]) and a scriptable
 * [AiProvider] are new — names here are unique across the test tree.
 */

// ---------------------------------------------------------------------------
// Seams
// ---------------------------------------------------------------------------

/** Scriptable [AssistantScheduler]: preset outcomes per task, recorded calls. */
class FakeAssistantScheduler : AssistantScheduler {
    val outcomes = mutableMapOf<TaskId, TaskOutcome>()
    val runNowCalls = mutableListOf<TaskId>()
    var startAllCalls = 0
    var stopAllCalls = 0
    val resumeAutoPausedCalls = mutableListOf<TaskId>()

    override suspend fun runNow(taskId: TaskId): TaskOutcome {
        runNowCalls += taskId
        return outcomes[taskId] ?: TaskOutcome.Ok("default ok")
    }

    override suspend fun startAll() {
        startAllCalls++
    }

    override suspend fun stopAll() {
        stopAllCalls++
    }

    override suspend fun resumeAutoPaused(taskId: TaskId) {
        resumeAutoPausedCalls += taskId
    }
}

/** Scriptable [AssistantServiceController] with a presettable state string. */
class FakeAssistantServiceController : AssistantServiceController {
    val stateFlow = MutableStateFlow("STOPPED")
    val actions = mutableListOf<String>()

    override fun start() {
        actions += "start"
        stateFlow.value = "RUNNING"
    }

    override fun pause() {
        actions += "pause"
        stateFlow.value = "PAUSED"
    }

    override fun resume() {
        actions += "resume"
        stateFlow.value = "RUNNING"
    }

    override fun stop() {
        actions += "stop"
        stateFlow.value = "STOPPED"
    }

    override val state: String
        get() = stateFlow.value
}

// ---------------------------------------------------------------------------
// Network health (NetworkMonitor test factory)
// ---------------------------------------------------------------------------

/** In-memory [NetworkHealthDao]: only latest() matters for hydration. */
class FakeNetworkHealthDao : com.secretarrow.flap.core.data.db.NetworkHealthDao {
    var latestRow: com.secretarrow.flap.core.data.db.NetworkHealthEntity? = null
    val inserted = mutableListOf<com.secretarrow.flap.core.data.db.NetworkHealthEntity>()

    override fun observeLatest(): Flow<com.secretarrow.flap.core.data.db.NetworkHealthEntity?> = MutableStateFlow(latestRow)

    override suspend fun latest(): com.secretarrow.flap.core.data.db.NetworkHealthEntity? = latestRow

    override suspend fun insert(entry: com.secretarrow.flap.core.data.db.NetworkHealthEntity) {
        inserted += entry
    }

    override suspend fun prune(cutoff: Long) = Unit
}

/**
 * Builds a REAL [NetworkMonitor] under Robolectric with the given initial
 * health snapshot (hydration returns nothing; [NetworkMonitor.update] sets
 * the live value). The io dispatcher is Unconfined so the constructor's
 * runBlocking hydration never deadlocks.
 */
fun newTestNetworkMonitor(health: NetworkHealth): com.secretarrow.flap.engine.NetworkMonitor {
    val monitor =
        com.secretarrow.flap.engine.NetworkMonitor(
            context =
                androidx.test.core.app.ApplicationProvider
                    .getApplicationContext(),
            networkHealthDao = FakeNetworkHealthDao(),
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
    monitor.update(health)
    return monitor
}

// ---------------------------------------------------------------------------
// AI provider
// ---------------------------------------------------------------------------

/**
 * Scriptable [AiProvider]: [turns] is a FIFO queue of [AiToolTurn] replies
 * (the last entry repeats when the queue drains). Every call records the
 * messages it received so tests can assert on the conversation shape.
 */
class FakeAiProvider : AiProvider {
    val turns = ArrayDeque<AiToolTurn>()
    val calls = mutableListOf<Pair<List<AiChatMessage>, List<ToolSpec>>>()
    var configured = true

    override suspend fun isConfigured(): Boolean = configured

    override suspend fun complete(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        overrideModelId: String?,
        temperature: Double?,
        maxTokens: Long?,
    ): AiCompletion =
        AiCompletion(
            content = (turns.removeFirstOrNull() as? AiToolTurn.TextTurn)?.content ?: "ok",
            model = "fake/model",
            tokensIn = 0,
            tokensOut = 0,
            costUsd = 0.0,
            keyIdUsed = "fake-key",
            durationMs = 0,
        )

    override suspend fun completeWithTools(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        tools: List<ToolSpec>,
    ): AiToolTurn {
        calls += messages to tools
        return turns.removeFirstOrNull() ?: AiToolTurn.TextTurn("done")
    }

    fun enqueue(vararg replies: AiToolTurn) {
        replies.forEach { turns += it }
    }
}

/** Convenience builders for [FakeAiProvider] scripts. */
fun textTurn(content: String) = AiToolTurn.TextTurn(content)

fun callsTurn(vararg calls: Pair<String, String>) =
    AiToolTurn.ToolCallsTurn(
        calls.map { (name, argsJson) -> ToolCall(name = name, argsJson = argsJson) },
    )

fun callTurn(
    name: String,
    argsJson: String,
) = AiToolTurn.ToolCallsTurn(listOf(ToolCall(name = name, argsJson = argsJson)))

fun errorTurn(message: String) = AiToolTurn.ErrorTurn(message)

// ---------------------------------------------------------------------------
// Fixtures
// ---------------------------------------------------------------------------

/** A healthy all-online network snapshot. */
fun healthyNetwork(): NetworkHealth =
    NetworkHealth(
        rpcOnline = true,
        faucetOnline = true,
        flopmeshOnline = true,
        headBlock = 1234,
        chainName = "FLOP Testnet",
        checkedAtEpochMs = 0,
        endpoints =
            listOf(
                EndpointHealth("https://rpc.flop.network", online = true, latencyMs = 120, lastCheckedEpochMs = 0),
                EndpointHealth("https://faucet.flop.network", online = true, latencyMs = 80, lastCheckedEpochMs = 0),
                EndpointHealth("https://mesh.flop.network", online = true, latencyMs = 150, lastCheckedEpochMs = 0),
            ),
    )

/** An all-offline network snapshot. */
fun offlineNetwork(): NetworkHealth =
    NetworkHealth(
        rpcOnline = false,
        faucetOnline = false,
        flopmeshOnline = false,
        endpoints =
            listOf(
                EndpointHealth("https://rpc.flop.network", online = false, lastCheckedEpochMs = 0),
                EndpointHealth("https://faucet.flop.network", online = false, lastCheckedEpochMs = 0),
            ),
    )

/** An ERROR log row fixture. */
fun errorLogRow(
    taskId: String?,
    message: String,
    atEpochMs: Long = 0,
) = AutomationLogEntity(taskId = taskId, level = "ERROR", message = message, atEpochMs = atEpochMs)

/** Aggregate holder reusing the shared in-memory DAO fakes. */
class AssistantDaoBundle {
    val logs = FakeAutomationLogDao()
    val sessions = FakeSessionDao()
    val transactions = FakeTransactionDao()
    val vouchers = FakeVoucherDao()
    val configs = FakeTaskConfigStore()
}
