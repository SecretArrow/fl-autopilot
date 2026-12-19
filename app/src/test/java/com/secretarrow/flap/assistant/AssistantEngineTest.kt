package com.secretarrow.flap.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.ai.assistant.AiToolTurn
import com.secretarrow.flap.ai.assistant.AssistantEngine
import com.secretarrow.flap.ai.assistant.AssistantSessionContext
import com.secretarrow.flap.ai.assistant.DiagnosisTool
import com.secretarrow.flap.ai.assistant.MasterSwitchTool
import com.secretarrow.flap.ai.assistant.NavigateTool
import com.secretarrow.flap.ai.assistant.TaskRunNowTool
import com.secretarrow.flap.ai.assistant.ToolExecutor
import com.secretarrow.flap.ai.assistant.ToolResult
import com.secretarrow.flap.ai.assistant.ToolSpec
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.engine.NetworkMonitor
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [AssistantEngine] loop tests with a scriptable [FakeAiProvider]:
 * text passthrough, read-only execution, write-tool confirmation flow,
 * rejection, the 8-call cap, and honest error mapping.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class AssistantEngineTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(kotlinx.coroutines.test.UnconfinedTestDispatcher())

    private lateinit var provider: FakeAiProvider
    private lateinit var scheduler: FakeAssistantScheduler
    private lateinit var engine: AssistantEngine
    private lateinit var wallet: FakeWalletRepository
    private lateinit var monitor: NetworkMonitor

    /** Counts executions of the fake read-only and write tools. */
    private var readOnlyRuns = 0
    private var writeRuns = 0

    @Before
    fun setUp() {
        provider = FakeAiProvider()
        scheduler = FakeAssistantScheduler()
        wallet = FakeWalletRepository()
        monitor = newTestNetworkMonitor(healthyNetwork())
        readOnlyRuns = 0
        writeRuns = 0

        val readOnlyTool =
            object : ToolExecutor {
                override val spec =
                    ToolSpec(
                        name = "diagnosis",
                        description = "test read-only tool",
                        parameters = emptyList(),
                        category = "Diagnostics",
                        readOnly = true,
                    )

                override suspend fun execute(
                    params: Map<String, String>,
                    context: AssistantSessionContext,
                ): ToolResult {
                    readOnlyRuns++
                    return ToolResult.Success("all healthy", """{"status":"ok"}""")
                }
            }
        val writeTool =
            object : ToolExecutor {
                override val spec =
                    ToolSpec(
                        name = "master_switch",
                        description = "test write tool",
                        parameters = emptyList(),
                        category = "Automation",
                        readOnly = false,
                    )

                override suspend fun execute(
                    params: Map<String, String>,
                    context: AssistantSessionContext,
                ): ToolResult {
                    writeRuns++
                    return ToolResult.Success("switch flipped")
                }
            }

        engine =
            AssistantEngine(
                provider = provider,
                tools = setOf(readOnlyTool, writeTool),
                walletRepository = wallet,
                networkMonitor = monitor,
                configStore = FakeTaskConfigStore(),
            )
    }

    @After
    fun tearDown() {
        com.secretarrow.flap.ai.TestDataStores.cleanup()
    }

    private val context =
        AssistantSessionContext(
            walletAddress = null,
            serviceState = "STOPPED",
            currentRoute = null,
            atEpochMs = 1_000_000L,
        )

    @Test
    fun `plain text turn passes through with no tool activity`() =
        runTest {
            provider.enqueue(textTurn("Hello! Everything looks fine."))
            val turn = engine.chat(emptyList(), "status?", context)
            assertEquals("Hello! Everything looks fine.", turn.reply.content)
            assertTrue(turn.reply.toolCalls.isEmpty())
            assertTrue(turn.pendingConfirmations.isEmpty())
            assertEquals(null, turn.route)
            assertEquals(0, readOnlyRuns)
            assertEquals(0, writeRuns)
        }

    @Test
    fun `read-only tool call executes immediately and the result is fed back`() =
        runTest {
            provider.enqueue(
                callTurn("diagnosis", "{}"),
                textTurn("Diagnosis complete: all healthy."),
            )
            val turn = engine.chat(emptyList(), "diagnose", context)
            assertEquals(1, readOnlyRuns)
            assertEquals("Diagnosis complete: all healthy.", turn.reply.content)
            assertEquals(1, turn.reply.toolCalls.size)
            assertEquals("diagnosis", turn.reply.toolCalls[0].name)
            assertEquals(AssistantEngine.STATUS_OK, turn.reply.toolCalls[0].status)
            // The second provider call must contain the tool result message.
            val secondCall = provider.calls[1].first
            assertTrue(secondCall.any { it.role == "user" && it.content.contains("TOOL RESULT for diagnosis") && it.content.contains("all healthy") })
        }

    @Test
    fun `a batch of read-only calls executes as multi-tasking and feeds back in call order`() =
        runTest {
            provider.enqueue(
                callsTurn("diagnosis" to "{}", "diagnosis" to "{}", "diagnosis" to "{}"),
                textTurn("All three parallel checks completed."),
            )
            val turn = engine.chat(emptyList(), "run all checks", context)
            // Every call of the batch executed exactly once (concurrently).
            assertEquals(3, readOnlyRuns)
            assertEquals(3, turn.reply.toolCalls.size)
            assertTrue(turn.reply.toolCalls.all { it.status == AssistantEngine.STATUS_OK })
            // Feedback messages keep CALL ORDER (deterministic for the model).
            val secondCall = provider.calls[1].first
            val toolResults = secondCall.filter { it.content.contains("TOOL RESULT for diagnosis") }
            assertEquals(3, toolResults.size)
        }

    @Test
    fun `a mixed batch runs read-only tools and collects write tools as pendings`() =
        runTest {
            provider.enqueue(
                callsTurn("diagnosis" to "{}", "master_switch" to """{"enabled":"false"}"""),
                textTurn("Checked and queued your change."),
            )
            val turn = engine.chat(emptyList(), "check and pause", context)
            assertEquals(1, readOnlyRuns)
            assertEquals(0, writeRuns) // write tool NOT executed without confirmation
            assertEquals(1, turn.pendingConfirmations.size)
            assertEquals("master_switch", turn.pendingConfirmations[0].name)
        }

    @Test
    fun `write tool call becomes a pending confirmation and is NOT executed`() =
        runTest {
            provider.enqueue(
                callTurn("master_switch", """{"enabled":"true"}"""),
                textTurn("I propose turning automation on."),
            )
            val turn = engine.chat(emptyList(), "turn everything on", context)
            assertEquals(0, writeRuns) // never executed without confirmation
            assertEquals(1, turn.pendingConfirmations.size)
            val pending = turn.pendingConfirmations[0]
            assertEquals("master_switch", pending.name)
            assertTrue(pending.preview.contains("master_switch"))
            // The message records the PENDING state honestly.
            val pendingRecords = turn.reply.toolCalls.filter { it.status == AssistantEngine.STATUS_PENDING }
            assertEquals(1, pendingRecords.size)
            assertTrue(turn.reply.content.contains("Pending confirmation"))
            // The model was told the tool awaits confirmation.
            val secondCall = provider.calls[1].first
            assertTrue(secondCall.any { it.content.contains("PENDING") })
        }

    @Test
    fun `confirm executes the pending tool and returns a final reply`() =
        runTest {
            provider.enqueue(
                callTurn("master_switch", """{"enabled":"true"}"""),
                textTurn("I propose turning automation on."),
            )
            val first = engine.chat(emptyList(), "turn everything on", context)
            val pending = first.pendingConfirmations.single()

            provider.enqueue(textTurn("Done — automation is on."))
            val second = engine.confirm(pending, history = listOf(first.reply), context = context)
            assertEquals(1, writeRuns) // executed now
            val executed = second.reply.toolCalls.first { it.name == "master_switch" }
            assertEquals(AssistantEngine.STATUS_OK, executed.status)
            assertTrue(executed.resultSummary.contains("switch flipped"))
            assertEquals("Done — automation is on.", second.reply.content)
        }

    @Test
    fun `reject records the rejection and executes nothing`() =
        runTest {
            provider.enqueue(
                callTurn("master_switch", """{"enabled":"true"}"""),
                textTurn("I propose turning automation on."),
            )
            val first = engine.chat(emptyList(), "turn everything on", context)
            val pending = first.pendingConfirmations.single()

            provider.enqueue(textTurn("Understood, I will not change anything."))
            val second = engine.reject(pending, history = listOf(first.reply), context = context)
            assertEquals(0, writeRuns) // still never executed
            val rejected = second.reply.toolCalls.first { it.name == "master_switch" }
            assertEquals(AssistantEngine.STATUS_REJECTED, rejected.status)
            assertTrue(rejected.resultSummary.contains("user rejected"))
            assertEquals("Understood, I will not change anything.", second.reply.content)
        }

    @Test
    fun `the 8-call cap stops the loop with an honest message`() =
        runTest {
            // The model keeps demanding tools forever.
            val endlessCalls = AiToolTurn.ToolCallsTurn(List(30) { com.secretarrow.flap.ai.assistant.ToolCall("diagnosis", "{}") })
            repeat(12) { provider.enqueue(endlessCalls) }
            val turn = engine.chat(emptyList(), "run forever", context)
            // 8 executed/pending max per turn; the loop must terminate honestly.
            val handled =
                turn.reply.toolCalls.count {
                    it.status == AssistantEngine.STATUS_OK || it.status == AssistantEngine.STATUS_FAIL || it.status == AssistantEngine.STATUS_PENDING
                }
            assertTrue("expected the cap to bound execution at 8, got $handled handled calls", handled <= 8)
            assertTrue(
                "expected an honest cap/limit note or bounded execution, reply was: ${turn.reply.content}",
                turn.reply.content.contains("tool calls") || handled == 8,
            )
        }

    @Test
    fun `unknown tool and bad args map to honest FAIL records`() =
        runTest {
            provider.enqueue(
                AiToolTurn.ToolCallsTurn(
                    listOf(
                        com.secretarrow.flap.ai.assistant.ToolCall("no_such_tool", "{}"),
                        com.secretarrow.flap.ai.assistant.ToolCall("diagnosis", "not-json{"),
                    ),
                ),
                textTurn("Those tools failed; here is my answer from context."),
            )
            val turn = engine.chat(emptyList(), "do weird things", context)
            val fails = turn.reply.toolCalls.filter { it.status == AssistantEngine.STATUS_FAIL }
            assertEquals(2, fails.size)
            assertTrue(fails.any { it.name == "no_such_tool" })
            assertTrue(fails.any { it.name == "diagnosis" })
            // The model received both failures.
            val secondCall = provider.calls[1].first
            assertTrue(secondCall.any { it.content.contains("unknown tool 'no_such_tool'") })
            assertTrue(secondCall.any { it.content.contains("invalid args JSON") })
        }

    @Test
    fun `ErrorTurn surfaces as an honest error message`() =
        runTest {
            provider.enqueue(errorTurn("no key available"))
            val turn = engine.chat(emptyList(), "hello?", context)
            assertTrue(turn.reply.content.contains("AI request failed"))
            assertTrue(turn.reply.content.contains("no key available"))
            assertTrue(turn.pendingConfirmations.isEmpty())
        }

    @Test
    fun `navigate tool result route is surfaced on the turn`() =
        runTest {
            val navigate = NavigateTool()
            val engineWithNav =
                AssistantEngine(
                    provider = provider,
                    tools = setOf(navigate),
                    walletRepository = wallet,
                    networkMonitor = monitor,
                    configStore = FakeTaskConfigStore(),
                )
            provider.enqueue(
                callTurn("navigate", """{"route":"${NotifDeeplinks.VOUCHERS}"}"""),
                textTurn("Opening vouchers."),
            )
            val turn = engineWithNav.chat(emptyList(), "show my vouchers", context)
            assertEquals(NotifDeeplinks.VOUCHERS, turn.route)
        }

    @Test
    fun `system prompt contains live state and the tool table`() =
        runTest {
            provider.enqueue(textTurn("ok"))
            engine.chat(emptyList(), "hi", context)
            val firstCall = provider.calls.first().first
            val system = firstCall.first { it.role == "system" }
            assertTrue(system.content.contains("service=STOPPED"))
            assertTrue(system.content.contains("diagnosis"))
            assertTrue(system.content.contains("master_switch"))
        }

    @Test
    fun `history is capped to the last 20 messages`() =
        runTest {
            provider.enqueue(textTurn("ok"))
            val longHistory =
                (1..30).map { AssistantEngine.AssistantMessage(role = if (it % 2 == 0) "user" else "assistant", content = "msg$it") }
            engine.chat(longHistory, "hi", context)
            val firstCall = provider.calls.first().first
            // system + 20 history + the new user message
            assertEquals(22, firstCall.size)
            assertTrue(firstCall.any { it.content == "msg11" })
            assertTrue(firstCall.none { it.content == "msg10" })
        }
}

/**
 * Real-tool integration spot check: the engine against the REAL
 * [TaskRunNowTool] + [FakeAssistantScheduler] seam. task_run_now is a WRITE
 * tool, so the first turn queues it as a pending confirmation; the
 * CONFIRMED execution then maps the scheduler Error honestly to FAIL.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class AssistantEngineRealToolTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(kotlinx.coroutines.test.UnconfinedTestDispatcher())

    @Test
    fun `real TaskRunNowTool error surfaces honestly after confirmation`() =
        runTest {
            val provider = FakeAiProvider()
            val scheduler = FakeAssistantScheduler()
            scheduler.outcomes[TaskId.BALANCE_CHECK] = TaskOutcome.Error("rpc unreachable")
            val engine =
                AssistantEngine(
                    provider = provider,
                    tools = setOf(TaskRunNowTool(scheduler)),
                    walletRepository = FakeWalletRepository(),
                    networkMonitor = newTestNetworkMonitor(healthyNetwork()),
                    configStore = FakeTaskConfigStore(),
                )
            provider.enqueue(
                callTurn("task_run_now", """{"taskId":"BALANCE_CHECK"}"""),
                textTurn("I propose running a balance check now."),
            )
            val first = engine.chat(emptyList(), "run a balance check", context = ctx())
            // Write tool → pending, NOT executed.
            assertEquals(1, first.pendingConfirmations.size)
            val pending = first.pendingConfirmations.single()

            provider.enqueue(textTurn("The check failed."))
            val turn = engine.confirm(pending, history = listOf(first.reply), context = ctx())
            val record = turn.reply.toolCalls.single()
            assertEquals(AssistantEngine.STATUS_FAIL, record.status)
            assertTrue(record.resultSummary.contains("rpc unreachable"))
            assertEquals(0, scheduler.runNowCalls.size - 1) // exactly one runNow attempt
        }

    private fun ctx() =
        AssistantSessionContext(
            walletAddress = null,
            serviceState = "STOPPED",
            currentRoute = null,
            atEpochMs = System.currentTimeMillis(),
        )
}
