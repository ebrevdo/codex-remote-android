package com.codex.remote.ui.screens

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.codex.remote.domain.AppUiState
import com.codex.remote.domain.ConnectionStatus
import com.codex.remote.domain.MAIN_AGENT_NAME
import com.codex.remote.domain.Subagent
import com.codex.remote.domain.SubagentReader
import com.codex.remote.domain.SubagentTranscript
import com.codex.remote.domain.mergeSubagentSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class SubagentNavigation {
    var showPicker by mutableStateOf(false)
    var lastViewedId by mutableStateOf<String?>(null)
        private set
    private var showingSubagent by mutableStateOf(false)
    val selectedId: String? get() = if (showingSubagent) lastViewedId else null
    var listedAgents by mutableStateOf(emptyList<Subagent>())
        private set
    var listError by mutableStateOf<String?>(null)
        private set
    var isListing by mutableStateOf(false)
        private set
    private val viewports = mutableMapOf<String, SubagentViewport>()

    fun showMain() {
        showingSubagent = false
    }

    fun select(id: String) {
        showPicker = false
        lastViewedId = id
        showingSubagent = true
    }

    fun viewport(id: String) = viewports.getOrPut(id) { SubagentViewport(id) }

    suspend fun refreshList(load: suspend () -> List<Subagent>) {
        isListing = true
        try {
            listedAgents = load()
            listError = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            listError = error.message ?: "Could not load the agent list."
        } finally {
            isListing = false
        }
    }
}

@Composable
internal fun RefreshSubagentList(
    mainId: String,
    navigation: SubagentNavigation,
    reader: SubagentReader,
    observedAgents: List<Subagent>,
    hasAgentMessages: Boolean,
) {
    val observedIds = remember(observedAgents) { observedAgents.mapTo(mutableSetOf(), Subagent::threadId) }
    val pickerOpen = navigation.showPicker
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(mainId, navigation, reader, observedIds, hasAgentMessages, pickerOpen, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val listed = navigation.listedAgents
            val shouldRefresh = pickerOpen ||
                observedIds.any { id -> listed.none { it.threadId == id } } ||
                (hasAgentMessages && listed.isEmpty())
            if (!shouldRefresh) return@repeatOnLifecycle
            while (true) {
                navigation.refreshList { reader.list(mainId) }
                if (!pickerOpen) break
                delay(5_000)
            }
        }
    }
}

internal class SubagentViewport(id: String) {
    val list = LazyListState()
    var followLatest by mutableStateOf(true)
    var positioned by mutableStateOf(false)
    var cwd by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var loaded = false
    val state = MutableStateFlow(AppUiState(
        selectedThreadId = id,
        connectionStatus = ConnectionStatus.CONNECTED,
        isBusy = true,
    ))

    suspend fun refresh(load: suspend () -> SubagentTranscript) {
        try {
            publish(load())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "Could not read this agent's conversation."
            state.update { it.copy(isBusy = false) }
        }
    }

    private fun publish(snapshot: SubagentTranscript) {
        cwd = snapshot.cwd?.takeIf(String::isNotBlank) ?: cwd
        error = null
        state.update { current ->
            val newest = snapshot.history
            val cursor = if (loaded) current.olderHistoryCursor else newest.nextCursor
            current.copy(
                timeline = mergeSubagentSnapshot(current.timeline, newest.timeline),
                isTurnRunning = snapshot.isRunning,
                isBusy = false,
                olderHistoryCursor = cursor,
                hasOlderHistory = cursor != null,
            )
        }
        loaded = true
    }
}

internal fun Modifier.swipeAgentConversation(
    showingSubagent: Boolean,
    showOtherConversation: (() -> Unit)?,
): Modifier = if (showOtherConversation == null) this else pointerInput(showingSubagent, showOtherConversation) {
    val threshold = 56.dp.toPx()
    var distance = 0f
    detectHorizontalDragGestures(
        onDragStart = { distance = 0f },
        onDragEnd = {
            if ((showingSubagent && distance >= threshold) || (!showingSubagent && distance <= -threshold)) {
                showOtherConversation()
            }
        },
    ) { _, delta -> distance += delta }
}

@Composable
internal fun SubagentPageTabs(lastViewed: Subagent, showingSubagent: Boolean, onMain: () -> Unit, onAgent: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SubagentTab(MAIN_AGENT_NAME, !showingSubagent, onMain, Modifier.weight(1f))
        SubagentTab(lastViewed.displayName, showingSubagent, onAgent, Modifier.weight(2f))
    }
}

@Composable
private fun SubagentTab(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Row(
        modifier.heightIn(min = 44.dp).selectable(selected, role = Role.Tab, onClick = onClick).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubagentPicker(
    navigation: SubagentNavigation,
    agents: List<Subagent>,
    mainRunning: Boolean,
    onSelect: (String) -> Unit,
) {
    val close = { navigation.showPicker = false }
    val selectedId = navigation.selectedId
    val error = navigation.listError
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.fillMaxWidth().heightIn(max = 540.dp).testTag("subagent-picker")) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Agents", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text("Close") }
            }
            SubagentPickerRow(MAIN_AGENT_NAME, if (mainRunning) "Running" else "Idle", selectedId == null) {
                close()
                navigation.showMain()
            }
            HorizontalDivider()
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(agents, key = { it.threadId }) { agent ->
                    SubagentPickerRow(agent.displayName, agent.statusLabel, agent.threadId == selectedId) { onSelect(agent.threadId) }
                }
                if (agents.isEmpty()) {
                    item {
                        when {
                            navigation.isListing -> CircularProgressIndicator(Modifier.padding(16.dp))
                            error != null -> Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                            else -> Text("No subagents found for this conversation.", Modifier.padding(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubagentPickerRow(name: String, status: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            Modifier.weight(1f),
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal val Subagent.statusLabel: String
    get() = when (status) {
        "active", "running", "inProgress" -> "Running"
        "pendingInit" -> "Starting"
        "waiting", "idle" -> "Idle"
        "completed" -> "Done"
        "errored", "systemError" -> "Failed"
        "interrupted" -> "Interrupted"
        "shutdown" -> "Closed"
        "notLoaded" -> "Inactive"
        "notFound" -> "Unavailable"
        else -> "Status unknown"
    }
