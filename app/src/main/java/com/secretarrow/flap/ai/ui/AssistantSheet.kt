package com.secretarrow.flap.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.ai.assistant.AssistantEngine
import com.secretarrow.flap.ai.assistant.AssistantUiState
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.FlOutlinedButton
import com.secretarrow.flap.core.designsystem.FlTheme

/**
 * Assistant chat surface (ModalBottomSheet-style). Deliberately STATELESS:
 * all state arrives via [state] and every interaction goes back through the
 * four callbacks, so the navigation wave wires it to a ViewModel without
 * touching this file.
 *
 * - user messages right-aligned, assistant messages left-aligned;
 * - tool activity renders as compact cards with an OK/FAIL/PENDING chip;
 * - pending write actions render as confirmation cards (Confirm / Reject);
 * - busy → progress indicator + locked input;
 * - no AI key → honest not-configured hint card.
 */
@Composable
fun AssistantSheet(
    state: AssistantUiState,
    onSend: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onReject: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    // Keep the newest message visible as the conversation grows.
    LaunchedEffect(state.messages.size, state.pendingConfirmations.size, state.busy) {
        if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.size - 1)
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
        ) {
            // ---------- Header ----------
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = "Assistant",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (state.busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = onClear, enabled = state.messages.isNotEmpty() && !state.busy) {
                    Icon(
                        Icons.Default.DeleteSweep,
                        contentDescription = "Clear conversation",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ---------- Messages ----------
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("assistantMessages"),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!state.isConfigured) {
                    item { NotConfiguredCard() }
                }
                state.errorHint?.let { hint ->
                    item { ErrorHintCard(hint) }
                }
                items(state.messages) { message ->
                    MessageBubble(message)
                }
                items(state.pendingConfirmations, key = { it.id }) { pending ->
                    PendingConfirmationCard(
                        pending = pending,
                        enabled = !state.busy,
                        onConfirm = { onConfirm(pending.id) },
                        onReject = { onReject(pending.id) },
                    )
                }
                if (state.messages.isEmpty() && state.isConfigured) {
                    item {
                        Text(
                            text = "Ask anything about your wallet, automation, sessions or settings.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = 32.dp, bottom = 8.dp),
                        )
                    }
                }
            }

            // ---------- Input ----------
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier =
                        Modifier
                            .weight(1f)
                            .testTag("assistantInput"),
                    placeholder = { Text(if (state.busy) "Assistant is thinking…" else "Message the assistant") },
                    enabled = !state.busy,
                    maxLines = 4,
                    shape = RoundedCornerShape(20.dp),
                )
                IconButton(
                    onClick = {
                        val text = input.trim()
                        if (text.isNotEmpty()) {
                            onSend(text)
                            input = ""
                        }
                    },
                    enabled = input.isNotBlank() && !state.busy,
                    modifier =
                        Modifier
                            .size(48.dp)
                            .background(
                                if (input.isNotBlank() && !state.busy) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                CircleShape,
                            )
                            .testTag("assistantSend"),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        tint =
                            if (input.isNotBlank() && !state.busy) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                }
            }
        }
    }
}

/** One chat bubble: right-aligned user text, left-aligned assistant text. */
@Composable
private fun MessageBubble(message: AssistantEngine.AssistantMessage) {
    val isUser = message.role == "user"
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = if (isUser) 48.dp else 0.dp, end = if (isUser) 0.dp else 48.dp),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Box(
            modifier =
                Modifier
                    .widthIn(max = 320.dp)
                    .background(
                        if (isUser) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                        RoundedCornerShape(
                            topStart = 16.dp,
                            topEnd = 16.dp,
                            bottomStart = if (isUser) 16.dp else 4.dp,
                            bottomEnd = if (isUser) 4.dp else 16.dp,
                        ),
                    )
                    .border(
                        1.dp,
                        if (isUser) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(16.dp),
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                text = message.content,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isUser) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            )
        }
        message.toolCalls.forEach { tool ->
            ToolCard(tool)
        }
    }
}

/** Compact tool-activity card with a status chip. */
@Composable
private fun ToolCard(tool: AssistantEngine.ExecutedTool) {
    Row(
        modifier =
            Modifier
                .padding(top = 6.dp)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusChip(tool.status)
        Column(Modifier.weight(1f)) {
            Text(
                text = tool.name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tool.resultSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
            )
        }
    }
}

/** OK / FAIL / PENDING / REJECTED chip. */
@Composable
private fun StatusChip(status: String) {
    val (bg, fg) =
        when (status) {
            "OK" -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.tertiary
            "PENDING" -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.secondary
            "REJECTED" -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        }
    Text(
        text = status,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier =
            Modifier
                .background(bg, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** Confirmation card for a pending write tool. */
@Composable
private fun PendingConfirmationCard(
    pending: AssistantEngine.PendingToolCall,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusChip("PENDING")
            Text(
                text = "Action needs your confirmation",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = pending.preview,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FlButton(text = "Confirm", onClick = onConfirm, enabled = enabled)
            FlOutlinedButton(text = "Reject", onClick = onReject, enabled = enabled)
        }
    }
}

/** Honest hint when no AI key is configured. */
@Composable
private fun NotConfiguredCard() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "No AI key configured",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "Add an OpenRouter API key in AI settings to enable the assistant.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Transient error hint card. */
@Composable
private fun ErrorHintCard(hint: String) {
    Text(
        text = hint,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onErrorContainer,
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

/**
 * Small floating launcher for the assistant. The navigation wave places it
 * and wires [onClick] to open [AssistantSheet].
 */
@Composable
fun FlFloatingAssistant(onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier =
            Modifier
                .size(52.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .testTag("assistantFab"),
    ) {
        Icon(
            Icons.Default.AutoAwesome,
            contentDescription = "Open assistant",
            tint = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

// ---------------------------------------------------------------------------
// Previews
// ---------------------------------------------------------------------------

@Preview(name = "Conversation", showBackground = true)
@Composable
private fun AssistantSheetPreview() {
    val fakeState =
        AssistantUiState(
            messages =
                listOf(
                    AssistantEngine.AssistantMessage(role = "user", content = "How is my wallet doing?"),
                    AssistantEngine.AssistantMessage(
                        role = "assistant",
                        content = "Your wallet holds 12.5 FLOP free; network is fully online.",
                        toolCalls =
                            listOf(
                                AssistantEngine.ExecutedTool(
                                    name = "wallet_status",
                                    argsSummary = "{}",
                                    resultSummary = "free 12.5 FLOP, all endpoints online",
                                    status = "OK",
                                ),
                            ),
                    ),
                ),
            busy = false,
            isConfigured = true,
            pendingConfirmations =
                listOf(
                    AssistantEngine.PendingToolCall(
                        id = "pending-1",
                        name = "task_toggle",
                        argsJson = """{"taskId":"FAUCET_CLAIM","enabled":"true"}""",
                        preview = "task_toggle(taskId=FAUCET_CLAIM, enabled=true)",
                    ),
                ),
        )
    FlTheme {
        AssistantSheet(
            state = fakeState,
            onSend = {},
            onConfirm = {},
            onReject = {},
            onClear = {},
        )
    }
}

@Preview(name = "Not configured", showBackground = true)
@Composable
private fun AssistantSheetNotConfiguredPreview() {
    FlTheme {
        AssistantSheet(
            state = AssistantUiState(isConfigured = false, busy = true),
            onSend = {},
            onConfirm = {},
            onReject = {},
            onClear = {},
        )
    }
}

@Preview(name = "FAB", showBackground = true)
@Composable
private fun FlFloatingAssistantPreview() {
    FlTheme {
        androidx.compose.foundation.layout.Box(Modifier.padding(24.dp)) {
            FlFloatingAssistant(onClick = {})
        }
    }
}
