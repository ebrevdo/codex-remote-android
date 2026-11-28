package com.codex.remote

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.codex.remote.data.rpc.AppServerEvent
import com.codex.remote.data.rpc.CodexRpcClient
import com.codex.remote.data.ssh.SshAppServerTransportFactory
import com.codex.remote.data.ssh.UnknownHostKeyException
import com.codex.remote.data.store.ConnectionStore
import com.codex.remote.domain.ApprovalRequest
import com.codex.remote.domain.AppUiState
import com.codex.remote.domain.RemoteFileDownload
import com.codex.remote.domain.RemoteFileUpload
import com.codex.remote.domain.ApprovalKind
import com.codex.remote.domain.toDraft
import com.codex.remote.domain.ConnectionDraft
import com.codex.remote.domain.ConnectionStatus
import com.codex.remote.domain.ComposerMention
import com.codex.remote.domain.ComposerMentionKind
import com.codex.remote.domain.ComposerImageAttachment
import com.codex.remote.domain.PermissionMode
import com.codex.remote.domain.RemoteCollaborationMode
import com.codex.remote.domain.RemoteProject
import com.codex.remote.domain.RemoteModel
import com.codex.remote.domain.RemotePathEntry
import com.codex.remote.domain.RemoteThread
import com.codex.remote.domain.SubagentReader
import com.codex.remote.domain.ReviewTargetKind
import com.codex.remote.domain.SavedConnection
import com.codex.remote.domain.TimelineItem
import com.codex.remote.domain.TimelineKind
import com.codex.remote.domain.ThreadGoalStatus
import com.codex.remote.domain.groupThreadsByProject
import com.codex.remote.domain.mergeTimelineHistory
import com.codex.remote.domain.composerToken
import com.codex.remote.domain.containsComposerToken
import com.codex.remote.domain.withThreadArchived
import com.codex.remote.domain.withThreadRenamed
import com.codex.remote.domain.withNewTask
import com.codex.remote.domain.withThreadCatalog
import com.codex.remote.domain.withResumedThread
import com.codex.remote.domain.defaultCollaborationMode
import com.codex.remote.data.security.InputLimitExceededException
import com.codex.remote.data.ssh.HostKeyChangedException
import com.codex.remote.data.ssh.RemoteCodexUnavailableException
import com.codex.remote.data.ssh.RemoteProtocolException
import net.schmizz.sshj.userauth.UserAuthException
import org.java_websocket.exceptions.InvalidDataException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val store = ConnectionStore(application)
    private val transportFactory = SshAppServerTransportFactory(application)
    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    private var rpc: CodexRpcClient? = null
    private var eventJob: Job? = null
    private var failureJob: Job? = null
    private var connectJob: Job? = null
    private var threadCatalog: ThreadCatalogRefresh? = null
    private var composerCatalogJob: Job? = null
    private var connectionGeneration = 0L
    private var turnStateVersion = 0L
    private val recovery = ConnectionRecovery(
        scope = viewModelScope,
        checkConnection = ::checkConnection,
        reconnect = { _state.value.activeConnection?.let { connect(it, automatic = true) } },
        onWaiting = { wait ->
            _state.updateWithNotices {
                it.copy(
                    connectionStatus = ConnectionStatus.CONNECTING,
                    isReconnecting = true,
                    connectionMessage = when (wait) {
                        null -> "Disconnected. Waiting for the app to be active and a network to be available."
                        0L -> "Disconnected. Reconnecting…"
                        else -> "Disconnected. Reconnecting in ${wait / 1000} seconds…"
                    },
                )
            }
        },
        nowMillis = SystemClock::elapsedRealtime,
    )
    private var didRestoreLastConnection = false

    init {
        viewModelScope.launch {
            store.connections.collect { connections ->
                val sortedConnections = connections.sortedByDescending { it.lastUsedAt }
                val connectionToRestore = if (!didRestoreLastConnection) {
                    didRestoreLastConnection = true
                    sortedConnections.lastUsedConnectionOrNull()
                } else {
                    null
                }
                val restoreConnection = connectionToRestore?.takeIf { _state.value.activeConnection == null }
                _state.updateWithNotices { current ->
                    val refreshedActive = current.activeConnection?.let { active ->
                        connections.firstOrNull { it.id == active.id } ?: active
                    }
                    current.copy(
                        savedConnections = sortedConnections,
                        activeConnection = restoreConnection ?: refreshedActive,
                        connectionStatus = if (restoreConnection != null) ConnectionStatus.CONNECTING else current.connectionStatus,
                        connectionMessage = if (restoreConnection != null) {
                            "Connecting to ${restoreConnection.host}…"
                        } else {
                            current.connectionMessage
                        },
                        isRestoringLastConnection = false,
                    )
                }
                restoreConnection?.let(::connect)
            }
        }
    }

    fun showConnections(show: Boolean = true) = _state.updateWithNotices {
        it.copy(showConnections = show, showConnectionEditor = false, editingConnection = null, connectionDraft = null)
    }

    fun editConnection(connection: SavedConnection? = null) = _state.updateWithNotices {
        it.copy(
            showConnections = true,
            showConnectionEditor = true,
            editingConnection = connection,
            connectionDraft = connection.toDraft(),
            notice = null,
        )
    }

    fun updateConnectionDraft(draft: ConnectionDraft) = _state.updateWithNotices {
        if (it.showConnectionEditor && !it.isBusy) it.copy(connectionDraft = draft) else it
    }

    fun closeEditor() = _state.updateWithNotices {
        it.copy(showConnectionEditor = false, editingConnection = null, connectionDraft = null)
    }

    fun saveConnection(draft: ConnectionDraft, connectAfterSave: Boolean) {
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isBusy = true, notice = null) }
            runCatching {
                store.save(draft, _state.value.editingConnection)
            }.onSuccess { saved ->
                _state.updateWithNotices {
                    it.copy(
                        isBusy = false,
                        showConnectionEditor = false,
                        editingConnection = null,
                        connectionDraft = null,
                        showConnections = !connectAfterSave,
                    )
                }
                if (connectAfterSave) connect(saved)
            }.onFailure(::showError)
        }
    }

    fun deleteConnection(connection: SavedConnection) {
        viewModelScope.launch {
            if (_state.value.activeConnection?.id == connection.id) disconnect()
            store.delete(connection.id)
        }
    }

    fun connect(connection: SavedConnection) = connect(connection, automatic = false)

    private fun connect(connection: SavedConnection, automatic: Boolean) {
        val previous = _state.value
        val sameHost = previous.activeConnection?.id == connection.id
        val selectedThread = if (sameHost) {
            (previous.threads + previous.archivedThreads).firstOrNull { it.id == previous.selectedThreadId }
                ?: previous.selectedThreadId?.let { RemoteThread(it, "", previous.selectedProjectPath.orEmpty(), 0, "") }
        } else null
        val generation = ++connectionGeneration
        connectJob?.cancel()
        closeClient()
        recovery.connecting(resetBackoff = !automatic)
        if (sameHost) {
            _state.updateWithNotices {
                it.copy(
                    activeConnection = connection,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    connectionMessage = "Connecting to ${connection.host}…",
                    isThreadCatalogLoading = true,
                    threadCatalogError = null,
                    isReconnecting = automatic || previous.remoteServer != null,
                    isCheckingConnection = false,
                    showConnections = if (automatic) it.showConnections else false,
                    pendingApproval = null,
                    pendingHostKeyFingerprint = null,
                    isBusy = false,
                    isTurnRunning = false,
                    activeTurnId = null,
                    notice = null,
                )
            }
        } else {
            disconnectInternal(clearActive = false)
            _state.updateWithNotices {
                it.copy(
                    activeConnection = connection,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    connectionMessage = "Connecting to ${connection.host}…",
                    showConnections = false,
                    timeline = emptyList(),
                    olderHistoryCursor = null,
                    hasOlderHistory = false,
                    isOlderHistoryLoading = false,
                    olderHistoryError = null,
                    consumedHistoryCursors = emptySet(),
                    threads = emptyList(),
                    isThreadCatalogLoading = true,
                    threadCatalogError = null,
                    archivedThreads = emptyList(),
                    isArchivedThreadsLoading = false,
                    archivedThreadsError = null,
                    projects = emptyList(),
                    skills = emptyList(),
                    plugins = emptyList(),
                    isComposerCatalogLoading = true,
                    composerCatalogError = null,
                    selectedProjectPath = null,
                    selectedThreadId = null,
                    threadGoal = null,
                    isGoalLoading = false,
                    goalError = null,
                    models = emptyList(),
                    selectedModel = null,
                    selectedReasoningEffort = null,
                    selectedServiceTier = null,
                    collaborationModes = emptyList(),
                    selectedCollaborationMode = "default",
                    permissionProfiles = emptyList(),
                    selectedPermissionProfile = null,
                    approvalsReviewer = "user",
                    remoteServer = null,
                    remoteAccount = null,
                    remoteDeviceLogin = null,
                    isLoginStarting = false,
                    mcpServers = emptyList(),
                    isMcpStatusLoading = false,
                    mcpStatusError = null,
                    isMcpLoginStarting = false,
                    mcpAuthorizationUrl = null,
                    isFeedbackSubmitting = false,
                    feedbackError = null,
                    rateLimits = null,
                    threadTokenUsage = null,
                    isStatusLoading = false,
                    statusError = null,
                    pendingHostKeyFingerprint = null,
                    notice = null,
                    isReconnecting = false,
                    isCheckingConnection = false,
                )
            }
        }
        connectJob = viewModelScope.launch {
            var client: CodexRpcClient? = null
            try {
                val secrets = withContext(Dispatchers.IO) { store.decrypt(connection) }
                client = CodexRpcClient(transportFactory.open(connection, secrets))
                currentCoroutineContext().ensureActive()
                if (generation != connectionGeneration) return@launch
                rpc = client
                observeEvents(client)
                val server = withTimeout(20_000) { client.initialize() }
                startThreadCatalog(client, server.codexVersion)
                val accountRequest = async { runCatching { withTimeout(20_000) { client.readAccount() } } }
                val modelRequest = async { runCatching { withTimeout(30_000) { client.listModels() } } }
                val collaborationRequest = async {
                    runCatching { withTimeout(20_000) { client.listCollaborationModes() } }.getOrDefault(emptyList())
                }
                val permissionRequest = async {
                    runCatching { withTimeout(20_000) { client.listPermissionProfiles(null) } }.getOrDefault(emptyList())
                }
                val account = accountRequest.await().getOrThrow()
                val models = modelRequest.await().getOrThrow()
                val collaborationModes = collaborationRequest.await()
                val permissionProfiles = permissionRequest.await()
                currentCoroutineContext().ensureActive()
                client.failure.value?.let { throw it }
                store.recordUsed(connection.id)
                val threads = _state.value.threads
                val model = models.firstOrNull { sameHost && it.id == previous.selectedModel }
                    ?: models.firstOrNull { it.isDefault } ?: models.firstOrNull()
                _state.updateWithNotices {
                    it.copy(
                        models = models,
                        selectedModel = model?.id,
                        selectedReasoningEffort = model?.preferredReasoningEffort(),
                        selectedServiceTier = model?.defaultServiceTier,
                        collaborationModes = collaborationModes,
                        selectedCollaborationMode = collaborationModes.firstOrNull { it.mode == "default" }?.mode ?: "default",
                        permissionProfiles = permissionProfiles,
                        remoteServer = server,
                        remoteAccount = account,
                    )
                }
                // Resume subscribes and fetches history. Never replay a turn, command or approval response.
                val thread = threads.firstOrNull { it.id == previous.selectedThreadId }.takeIf { sameHost } ?: selectedThread
                if (thread != null && _state.value.conversationRevision == previous.conversationRevision) {
                    resumeSelectedThread(client, thread, restoring = true)
                }
                currentCoroutineContext().ensureActive()
                client.failure.value?.let { throw it }
                _state.updateWithNotices {
                    it.copy(
                        connectionStatus = ConnectionStatus.CONNECTED,
                        connectionMessage = connectionSummary(it.projects.size, it.threads.size, server.codexVersion),
                        statusError = null,
                        isStatusLoading = false,
                        isReconnecting = false,
                        isCheckingConnection = false,
                    )
                }
                recovery.connected()
                refreshComposerCatalog()
            } catch (error: Exception) {
                if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
                if (generation == connectionGeneration) connectionFailed(error)
            } finally {
                if (rpc !== client) client?.close()
            }
        }
    }

    private fun startThreadCatalog(client: CodexRpcClient, codexVersion: String) {
        threadCatalog = ThreadCatalogRefresh(
            scope = viewModelScope,
            initialThreads = _state.value.threads,
            loadPage = { cursor -> client.listThreadPage(cursor) },
            onThreads = { updatedThreads ->
                if (rpc === client) {
                    val previousPath = _state.value.selectedProjectPath
                    _state.updateWithNotices { state ->
                        val updated = state.withThreadCatalog(updatedThreads)
                        updated.copy(
                            connectionMessage = if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                                connectionSummary(updated.projects.size, updated.threads.size, codexVersion)
                            } else state.connectionMessage,
                        )
                    }
                    if (_state.value.connectionStatus == ConnectionStatus.CONNECTED &&
                        _state.value.selectedProjectPath != previousPath
                    ) refreshComposerCatalog()
                }
            },
            onError = { error ->
                if (rpc === client) _state.updateWithNotices {
                    it.copy(threadCatalogError = friendlyError(error))
                }
            },
            onLoading = { loading ->
                if (rpc === client) _state.updateWithNotices {
                    it.copy(
                        isThreadCatalogLoading = loading,
                        threadCatalogError = if (loading) null else it.threadCatalogError,
                    )
                }
            },
        )
        refreshThreads()
    }

    fun setAppForeground(foreground: Boolean) {
        if (!foreground) _state.updateWithNotices { it.copy(isCheckingConnection = false) }
        recovery.setForeground(foreground)
    }

    fun onNetworkChanged(available: Boolean, changed: Boolean = false) {
        recovery.networkChanged(available, changed)
        if (!available && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
            connectionFailed(IOException("Network unavailable"))
        }
    }

    private suspend fun checkConnection() {
        val client = rpc ?: return
        _state.updateWithNotices { it.copy(isCheckingConnection = true) }
        try {
            client.checkHealth()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (rpc === client) connectionFailed(error)
        } finally {
            if (rpc === client) _state.updateWithNotices { it.copy(isCheckingConnection = false) }
        }
    }

    private fun connectionFailed(error: Throwable) {
        ++connectionGeneration
        connectJob?.cancel()
        closeClient()
        val unknownHostKey = generateSequence(error) { it.cause }.filterIsInstance<UnknownHostKeyException>().firstOrNull()
        val retryable = isRetryableConnectionFailure(error)
        _state.updateWithNotices {
            it.copy(
                connectionStatus = ConnectionStatus.ERROR,
                connectionMessage = if (unknownHostKey != null) "Confirm the SSH host fingerprint to connect" else friendlyError(error),
                pendingHostKeyFingerprint = unknownHostKey?.fingerprint,
                pendingApproval = null,
                isCheckingConnection = false,
                isReconnecting = false,
                isBusy = false,
                isTurnRunning = false,
                activeTurnId = null,
                isStatusLoading = false,
                statusError = friendlyError(error),
                isOlderHistoryLoading = false,
                isThreadCatalogLoading = false,
                notice = if (retryable) null else friendlyError(error),
            )
        }
        recovery.failed(retryable)
    }

    private fun closeClient() {
        val client = rpc
        rpc = null
        threadCatalog?.close()
        threadCatalog = null
        composerCatalogJob?.cancel()
        composerCatalogJob = null
        eventJob?.cancel()
        eventJob = null
        failureJob?.cancel()
        failureJob = null
        client?.close()
    }

    fun trustPendingHostKey() {
        val connection = _state.value.activeConnection ?: return
        val fingerprint = _state.value.pendingHostKeyFingerprint ?: return
        viewModelScope.launch {
            store.recordFingerprint(connection.id, fingerprint)
            _state.updateWithNotices { it.copy(pendingHostKeyFingerprint = null) }
            connect(connection.copy(hostKeyFingerprint = fingerprint))
        }
    }

    fun rejectPendingHostKey() = _state.updateWithNotices {
        it.copy(
            pendingHostKeyFingerprint = null,
            connectionStatus = ConnectionStatus.ERROR,
            connectionMessage = "Connection to the unverified host canceled",
        )
    }

    fun disconnect() {
        ++connectionGeneration
        connectJob?.cancel()
        recovery.stop()
        disconnectInternal(clearActive = true)
    }

    private fun disconnectInternal(clearActive: Boolean) {
        closeClient()
        _state.updateWithNotices {
            it.copy(
                activeConnection = if (clearActive) null else it.activeConnection,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                connectionMessage = "",
                isThreadCatalogLoading = false,
                threadCatalogError = null,
                isReconnecting = false,
                isCheckingConnection = false,
                threads = if (clearActive) emptyList() else it.threads,
                archivedThreads = if (clearActive) emptyList() else it.archivedThreads,
                isArchivedThreadsLoading = false,
                archivedThreadsError = null,
                projects = if (clearActive) emptyList() else it.projects,
                selectedProjectPath = if (clearActive) null else it.selectedProjectPath,
                selectedThreadId = null,
                threadGoal = null,
                isGoalLoading = false,
                goalError = null,
                timeline = emptyList(),
                olderHistoryCursor = null,
                hasOlderHistory = false,
                isOlderHistoryLoading = false,
                olderHistoryError = null,
                consumedHistoryCursors = emptySet(),
                models = emptyList(),
                selectedModel = null,
                selectedReasoningEffort = null,
                selectedServiceTier = null,
                collaborationModes = emptyList(),
                selectedCollaborationMode = "default",
                permissionProfiles = emptyList(),
                selectedPermissionProfile = null,
                approvalsReviewer = "user",
                remoteServer = null,
                remoteAccount = null,
                remoteDeviceLogin = null,
                isLoginStarting = false,
                mcpServers = emptyList(),
                isMcpStatusLoading = false,
                mcpStatusError = null,
                isMcpLoginStarting = false,
                mcpAuthorizationUrl = null,
                isFeedbackSubmitting = false,
                feedbackError = null,
                rateLimits = null,
                threadTokenUsage = null,
                isStatusLoading = false,
                statusError = null,
                isTurnRunning = false,
                activeTurnId = null,
                pendingApproval = null,
                pendingHostKeyFingerprint = null,
            )
        }
    }

    fun newThread() {
        val previousPath = _state.value.selectedProjectPath
        _state.updateWithNotices { state ->
            val projectPath = state.selectedProjectPath ?: state.projects.firstOrNull()?.path
            if (state.remoteAccount?.canRunCodex != true) {
                state.copy(notice = "Sign in to remote Codex first")
            } else if (projectPath.isNullOrBlank()) {
                state.copy(notice = "No remote Codex project is available for a new task")
            } else {
                state.withNewTask(projectPath)
            }
        }
        if (_state.value.selectedProjectPath != previousPath) refreshComposerCatalog()
    }

    fun selectProject(project: RemoteProject) {
        _state.updateWithNotices { it.withNewTask(project.path) }
        refreshComposerCatalog()
    }

    fun selectThread(thread: RemoteThread) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val client = rpc ?: return
        viewModelScope.launch { resumeSelectedThread(client, thread) }
    }

    private suspend fun resumeSelectedThread(client: CodexRpcClient, thread: RemoteThread, restoring: Boolean = false) {
        val previousPath = _state.value.selectedProjectPath
        val projectPath = _state.value.projects
            .firstOrNull { project -> project.threads.any { it.id == thread.id } }
            ?.path
            ?: thread.cwd
        _state.updateWithNotices {
            it.withResumedThread(thread, projectPath, restoring).copy(
                isTurnRunning = thread.status.isRemoteThreadActive(),
            )
        }
        if (_state.value.selectedProjectPath != previousPath) refreshComposerCatalog()
        val request = ConversationRequest(_state) { rpc === client }
        val turnVersion = turnStateVersion
        val session = runCatching { client.resumeThread(thread.id, thread.cwd) }
            .getOrElse { error ->
                currentCoroutineContext().ensureActive()
                request.update { state ->
                    state.copy(
                        isBusy = false,
                        isGoalLoading = false,
                        isTurnRunning = if (turnVersion == turnStateVersion) false else state.isTurnRunning,
                        activeTurnId = if (turnVersion == turnStateVersion) null else state.activeTurnId,
                        notice = friendlyError(error),
                    )
                }
                return
            }
        currentCoroutineContext().ensureActive()
        if (!request.isCurrent()) return
        request.update { state ->
            val model = state.models.firstOrNull { it.id == session.model }
            state.copy(
                timeline = mergeTimelineHistory(session.timeline, state.timeline),
                isTurnRunning = if (turnVersion == turnStateVersion) session.isTurnRunning ?: state.isTurnRunning else state.isTurnRunning,
                activeTurnId = if (turnVersion == turnStateVersion) session.activeTurnId else state.activeTurnId,
                olderHistoryCursor = session.olderHistoryCursor,
                hasOlderHistory = session.olderHistoryCursor != null,
                isOlderHistoryLoading = false,
                olderHistoryError = null,
                consumedHistoryCursors = emptySet(),
                isBusy = false,
                selectedModel = model?.id ?: state.selectedModel,
                selectedReasoningEffort = session.reasoningEffort
                    ?.takeIf { effort -> model?.supports(effort) == true }
                    ?: model?.preferredReasoningEffort()
                    ?: state.selectedReasoningEffort,
                selectedServiceTier = session.serviceTier
                    ?.takeIf { tier -> model?.serviceTiers?.any { it.id == tier } == true }
                    ?: model?.defaultServiceTier,
                selectedCollaborationMode = session.collaborationMode
                    ?.takeIf { mode -> state.collaborationModes.any { it.mode == mode } }
                    ?: state.defaultCollaborationMode(),
                selectedPermissionProfile = session.permissionProfile,
                approvalPolicy = session.approvalPolicy ?: state.approvalPolicy,
                approvalsReviewer = session.approvalsReviewer ?: state.approvalsReviewer,
            )
        }
        runCatching { client.getThreadGoal(thread.id) }
            .onSuccess { goal ->
                request.update { state ->
                    if (state.selectedThreadId == thread.id) {
                        state.copy(
                            threadGoal = goal,
                            isGoalLoading = false,
                            goalError = null,
                        )
                    } else {
                        state
                    }
                }
            }
            .onFailure { error ->
                request.update { state ->
                    if (state.selectedThreadId == thread.id) {
                        if (error.isUnsupportedRpcMethod("thread/goal/get")) {
                            state.copy(
                                threadGoal = null,
                                isGoalLoading = false,
                                goalError = null,
                            )
                        } else {
                            state.copy(
                                threadGoal = null,
                                isGoalLoading = false,
                                goalError = friendlyGoalError(error),
                            )
                        }
                    } else {
                        state
                    }
                }
            }
    }

    fun loadOlderHistory() {
        val client = rpc ?: return
        requestOlderHistory(
            scope = viewModelScope,
            state = _state,
            isCurrentConnection = { rpc === client },
            errorMessage = ::friendlyError,
            loadPage = client::loadOlderThreadHistory,
        )
    }

    fun sendMessage(
        text: String,
        selectedMentions: List<ComposerMention> = emptyList(),
        attachments: List<ComposerImageAttachment> = emptyList(),
        asGoal: Boolean = false,
    ) {
        val prompt = text.trim()
        if (prompt.isEmpty() && attachments.isEmpty()) return
        if (_state.value.activeConnection == null) return
        val client = rpc ?: return
        val currentState = _state.value
        if (currentState.connectionStatus != ConnectionStatus.CONNECTED || currentState.isBusy) return
        val request = ConversationRequest(_state) { rpc === client }
        if (currentState.remoteAccount?.canRunCodex != true) {
            _state.updateWithNotices { it.copy(notice = "Remote Codex is not signed in") }
            return
        }
        if (asGoal && prompt.isEmpty()) {
            _state.updateWithNotices { it.copy(notice = "Enter a written objective for the goal") }
            return
        }
        if (asGoal && currentState.isTurnRunning) {
            _state.updateWithNotices { it.copy(notice = "Stop the running task before setting a goal") }
            return
        }
        val selectedModel = currentState.selectedModel
        if (selectedModel == null) {
            _state.updateWithNotices { it.copy(notice = "The remote host returned no available models") }
            return
        }
        val selectedReasoningEffort = currentState.selectedReasoningEffort
        val selectedServiceTier = currentState.selectedServiceTier
        val approvalPolicy = currentState.approvalPolicy
        val approvalsReviewer = currentState.approvalsReviewer
        val permissionProfile = currentState.selectedPermissionProfile
        val collaborationMode = currentState.collaborationModes
            .firstOrNull { it.mode == currentState.selectedCollaborationMode }
        val cwd = currentState.threads.firstOrNull { it.id == currentState.selectedThreadId }
            ?.cwd
            ?.takeIf { it.isNotBlank() }
            ?: currentState.selectedProjectPath?.takeIf { it.isNotBlank() }
        if (cwd == null) {
            _state.updateWithNotices { it.copy(notice = "Select a remote project first") }
            return
        }
        val mentions = resolveComposerMentions(prompt, cwd, selectedMentions, currentState)
        val steeringThreadId = currentState.selectedThreadId.takeIf { currentState.isTurnRunning }
        val steeringTurnId = currentState.activeTurnId.takeIf { currentState.isTurnRunning }
        if (currentState.isTurnRunning && (steeringThreadId == null || steeringTurnId == null)) {
            _state.updateWithNotices { it.copy(notice = "Restoring the running task. Wait for it to sync before adding a message.") }
            return
        }
        viewModelScope.launch {
            var steering = steeringThreadId != null
            val localItemId = "local-${UUID.randomUUID()}"
            val userItem = TimelineItem(
                id = localItemId,
                kind = TimelineKind.USER,
                body = buildString {
                    append(prompt)
                    attachments.forEach { attachment ->
                        if (isNotEmpty()) append('\n')
                        append("[Image: ${attachment.displayName}]")
                    }
                },
                isGoal = asGoal,
            )
            request.update {
                it.copy(
                    timeline = it.timeline + userItem,
                    isTurnRunning = if (asGoal) it.isTurnRunning else true,
                    isGoalLoading = if (asGoal) true else it.isGoalLoading,
                    goalError = if (asGoal) null else it.goalError,
                    notice = null,
                )
            }
            runCatching {
                val threadId = currentState.selectedThreadId ?: client.startThread(
                    cwd = cwd,
                    model = selectedModel,
                    serviceTier = selectedServiceTier,
                    approvalPolicy = approvalPolicy,
                    approvalsReviewer = approvalsReviewer,
                    permissionProfile = permissionProfile,
                ).let { started ->
                    if (rpc === client) threadCatalog?.addStarted(started.thread)
                    request.update {
                        it.copy(
                            selectedThreadId = started.id,
                            selectedModel = started.model ?: it.selectedModel,
                            selectedReasoningEffort = selectedReasoningEffort
                                ?: started.reasoningEffort
                                ?: it.selectedReasoningEffort,
                            selectedServiceTier = started.serviceTier ?: it.selectedServiceTier,
                        )
                    }
                    started.id
                }
                currentCoroutineContext().ensureActive()
                if (rpc !== client) return@runCatching
                if (asGoal) {
                    val goal = client.setThreadGoal(
                        threadId = threadId,
                        objective = prompt,
                        status = ThreadGoalStatus.ACTIVE,
                    )
                    request.update { state ->
                        if (state.selectedThreadId == threadId) {
                            state.copy(threadGoal = goal, isGoalLoading = false, goalError = null)
                        } else {
                            state
                        }
                    }
                    return@runCatching
                }
                client.withLoadedThread(threadId, cwd) { restored ->
                    if (!request.isCurrent()) return@withLoadedThread
                    val turnId = if (restored == null) steeringTurnId else restored.activeTurnId
                    if (restored != null) {
                        steering = restored.isTurnRunning == true
                        request.update { it.copy(activeTurnId = if (steering) turnId else null) }
                    }
                    if (restored?.isTurnRunning == true && turnId == null) {
                        error("The task is running but its turn ID is unavailable. Reconnect before sending a message.")
                    }
                    if (turnId != null && restored?.isTurnRunning != false) {
                        client.steerTurn(threadId, turnId, prompt, mentions, attachments)
                    } else {
                        client.startTurn(
                            threadId = threadId,
                            text = prompt,
                            cwd = cwd,
                            model = selectedModel,
                            reasoningEffort = selectedReasoningEffort,
                            serviceTier = selectedServiceTier,
                            approvalPolicy = approvalPolicy,
                            approvalsReviewer = approvalsReviewer,
                            permissionProfile = permissionProfile,
                            collaborationMode = collaborationMode,
                            mentions = mentions,
                            attachments = attachments,
                        )
                    }
                }
            }.onSuccess {
                if (steering) {
                    request.update { it.copy(notice = "Message added to the running task") }
                }
            }.onFailure { error ->
                if (!request.isCurrent()) return@onFailure
                request.update {
                    it.copy(
                        timeline = it.timeline.filterNot { item -> item.id == localItemId },
                        isTurnRunning = if (asGoal) it.isTurnRunning else steering,
                        activeTurnId = if (asGoal || steering) it.activeTurnId else null,
                        isGoalLoading = if (asGoal) false else it.isGoalLoading,
                        goalError = if (asGoal) friendlyGoalError(error) else it.goalError,
                    )
                }
                if (asGoal) {
                    request.update {
                        it.copy(notice = "Failed to set goal: ${friendlyGoalError(error)}")
                    }
                } else {
                    showError(error)
                }
            }
        }
    }

    fun renameThread(thread: RemoteThread, name: String) {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching { client.renameThread(thread.id, trimmedName) }
                .onSuccess {
                    if (rpc !== client) return@onSuccess
                    _state.updateWithNotices { it.withThreadRenamed(thread.id, trimmedName) }
                    _state.value.threads.firstOrNull { it.id == thread.id }?.let { threadCatalog?.upsert(it) }
                }
                .onFailure(::showError)
        }
    }

    fun archiveThread(thread: RemoteThread) {
        val client = rpc ?: return
        if (_state.value.isTurnRunning && _state.value.selectedThreadId == thread.id) {
            _state.updateWithNotices { it.copy(notice = "Stop the running task before archiving it") }
            return
        }
        viewModelScope.launch {
            runCatching { client.archiveThread(thread.id) }
                .onSuccess {
                    if (rpc !== client) return@onSuccess
                    val previousPath = _state.value.selectedProjectPath
                    threadCatalog?.refresh(thread.id, removed = true)
                    _state.updateWithNotices { state ->
                        state.withThreadArchived(thread.id).copy(
                            archivedThreads = (listOf(thread) + state.archivedThreads)
                                .distinctBy { it.id }
                                .sortedByDescending { it.updatedAt },
                        )
                    }
                    if (_state.value.selectedProjectPath != previousPath) refreshComposerCatalog()
                }
                .onFailure(::showError)
        }
    }

    fun loadArchivedThreads() {
        val client = rpc ?: return
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isArchivedThreadsLoading = true, archivedThreadsError = null) }
            runCatching { client.listArchivedThreads() }
                .onSuccess { archived ->
                    _state.updateWithNotices {
                        it.copy(
                            archivedThreads = archived,
                            isArchivedThreadsLoading = false,
                            archivedThreadsError = null,
                        )
                    }
                }
                .onFailure { error ->
                    _state.updateWithNotices {
                        it.copy(
                            isArchivedThreadsLoading = false,
                            archivedThreadsError = friendlyError(error),
                        )
                    }
                }
        }
    }

    fun unarchiveThread(thread: RemoteThread) {
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching { client.unarchiveThread(thread.id) }
                .onSuccess { restored ->
                    if (rpc !== client) return@onSuccess
                    threadCatalog?.upsert(restored)
                    _state.updateWithNotices { state ->
                        val threads = (listOf(restored) + state.threads).distinctBy { it.id }
                        state.copy(
                            threads = threads,
                            projects = groupThreadsByProject(threads),
                            archivedThreads = state.archivedThreads.filterNot { it.id == restored.id },
                            notice = "Task restored",
                        )
                    }
                }
                .onFailure(::showError)
        }
    }

    fun deleteArchivedThread(thread: RemoteThread) {
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching { client.deleteThread(thread.id) }
                .onSuccess {
                    if (rpc !== client) return@onSuccess
                    threadCatalog?.refresh(thread.id, removed = true)
                    _state.updateWithNotices { state ->
                        state.copy(
                            archivedThreads = state.archivedThreads.filterNot { it.id == thread.id },
                            notice = "Task permanently deleted",
                        )
                    }
                }
                .onFailure(::showError)
        }
    }

    fun setThreadPinned(thread: RemoteThread, isPinned: Boolean) {
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching { client.setThreadPinned(thread.id, isPinned) }
                .onSuccess { updated ->
                    if (rpc !== client) return@onSuccess
                    threadCatalog?.upsert(updated)
                    _state.updateWithNotices { state ->
                        val threads = state.threads.map { current ->
                            if (current.id == updated.id) updated else current
                        }
                        state.copy(threads = threads, projects = groupThreadsByProject(threads))
                    }
                }
                .onFailure(::showError)
        }
    }

    fun compactThread() {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId ?: run {
            _state.updateWithNotices { it.copy(notice = "This new task has no context to compact yet") }
            return
        }
        if (_state.value.isTurnRunning) {
            _state.updateWithNotices { it.copy(notice = "Stop the running task before compacting its context") }
            return
        }
        viewModelScope.launch {
            runCatching { client.compactThread(threadId) }
                .onSuccess { _state.updateWithNotices { it.copy(notice = "Compacting task context") } }
                .onFailure(::showError)
        }
    }

    fun forkThread() {
        val client = rpc ?: return
        val snapshot = _state.value
        val request = ConversationRequest(_state) { rpc === client }
        val threadId = snapshot.selectedThreadId ?: run {
            _state.updateWithNotices { it.copy(notice = "Open a remote task before continuing in a new task") }
            return
        }
        if (snapshot.isTurnRunning) {
            _state.updateWithNotices { it.copy(notice = "Stop the running task before continuing in a new task") }
            return
        }
        val cwd = snapshot.threads.firstOrNull { it.id == threadId }?.cwd
            ?.takeIf(String::isNotBlank) ?: snapshot.selectedProjectPath.orEmpty()
        viewModelScope.launch {
            request.update { it.copy(isBusy = true, notice = null) }
            runCatching {
                client.forkThread(
                    threadId = threadId,
                    cwd = cwd,
                    model = snapshot.selectedModel,
                    serviceTier = snapshot.selectedServiceTier,
                    approvalPolicy = snapshot.approvalPolicy,
                    approvalsReviewer = snapshot.approvalsReviewer,
                    permissionProfile = snapshot.selectedPermissionProfile,
                )
            }.onSuccess { forked ->
                if (!request.isCurrent()) return@onSuccess
                threadCatalog?.upsert(forked.thread)
                request.update { state ->
                    val threads = (listOf(forked.thread) + state.threads).distinctBy { it.id }
                    val model = state.models.firstOrNull { it.id == forked.session.model }
                    state.withNewTask(forked.thread.cwd.ifBlank { state.selectedProjectPath.orEmpty() }).copy(
                        threads = threads,
                        projects = groupThreadsByProject(threads),
                        selectedThreadId = forked.thread.id,
                        timeline = forked.session.timeline,
                        olderHistoryCursor = forked.session.olderHistoryCursor,
                        hasOlderHistory = forked.session.olderHistoryCursor != null,
                        selectedModel = model?.id ?: state.selectedModel,
                        selectedReasoningEffort = forked.session.reasoningEffort
                            ?.takeIf { effort -> model?.supports(effort) == true }
                            ?: model?.preferredReasoningEffort()
                            ?: state.selectedReasoningEffort,
                        selectedServiceTier = forked.session.serviceTier
                            ?.takeIf { tier -> model?.serviceTiers?.any { it.id == tier } == true }
                            ?: model?.defaultServiceTier,
                        selectedCollaborationMode = forked.session.collaborationMode
                            ?.takeIf { mode -> state.collaborationModes.any { it.mode == mode } }
                            ?: state.defaultCollaborationMode(),
                        selectedPermissionProfile = forked.session.permissionProfile,
                        approvalPolicy = forked.session.approvalPolicy ?: state.approvalPolicy,
                        approvalsReviewer = forked.session.approvalsReviewer ?: state.approvalsReviewer,
                        notice = "Continued in a new remote task",
                    )
                }
                if (_state.value.selectedProjectPath != snapshot.selectedProjectPath) refreshComposerCatalog()
            }.onFailure { if (request.isCurrent()) showError(it) }
        }
    }

    fun startReview(targetKind: ReviewTargetKind, targetValue: String = "") {
        val client = rpc ?: return
        val snapshot = _state.value
        val request = ConversationRequest(_state) { rpc === client }
        val threadId = snapshot.selectedThreadId ?: run {
            request.update { it.copy(notice = "Open a remote task before starting a code review") }
            return
        }
        if (snapshot.isTurnRunning) {
            request.update { it.copy(notice = "Stop the running task before starting a code review") }
            return
        }
        if (targetKind != ReviewTargetKind.UNCOMMITTED_CHANGES && targetValue.isBlank()) {
            request.update { it.copy(notice = "Enter a review target") }
            return
        }
        viewModelScope.launch {
            if (!request.isCurrent()) return@launch
            requestReview(
                state = _state,
                isCurrentConnection = { rpc === client },
                turnStateVersion = { turnStateVersion },
                startReview = { client.startReview(threadId, targetKind, targetValue) },
                errorMessage = ::friendlyError,
            )
        }
    }

    fun runInit() {
        val client = rpc ?: return
        val snapshot = _state.value
        if (snapshot.isTurnRunning) {
            _state.updateWithNotices { it.copy(notice = "Stop the running task before using /init") }
            return
        }
        val cwd = snapshot.threads.firstOrNull { it.id == snapshot.selectedThreadId }?.cwd
            ?.takeIf(String::isNotBlank)
            ?: snapshot.selectedProjectPath?.takeIf(String::isNotBlank)
            ?: run {
                _state.updateWithNotices { it.copy(notice = "Select a remote project first") }
                return
            }
        viewModelScope.launch {
            val agentsPath = remoteChildPath(cwd, "AGENTS.md")
            runCatching { client.remotePathExists(agentsPath) }
                .onSuccess { exists ->
                    if (exists) {
                        _state.updateWithNotices { it.copy(notice = "AGENTS.md already exists. /init was skipped to preserve it.") }
                    } else {
                        sendMessage(INIT_PROMPT)
                    }
                }
                .onFailure(::showError)
        }
    }

    fun loadMcpStatus() {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isMcpStatusLoading = true, mcpStatusError = null) }
            runCatching { client.listMcpServerStatuses(threadId) }
                .onSuccess { servers ->
                    _state.updateWithNotices {
                        it.copy(mcpServers = servers, isMcpStatusLoading = false, mcpStatusError = null)
                    }
                }
                .onFailure { error ->
                    _state.updateWithNotices {
                        it.copy(
                            mcpServers = emptyList(),
                            isMcpStatusLoading = false,
                            mcpStatusError = friendlyError(error),
                        )
                    }
                }
        }
    }

    fun reloadMcpServers() {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isMcpStatusLoading = true, mcpStatusError = null) }
            runCatching {
                client.reloadMcpServers()
                client.listMcpServerStatuses(threadId)
            }.onSuccess { servers ->
                _state.updateWithNotices {
                    it.copy(mcpServers = servers, isMcpStatusLoading = false, mcpStatusError = null)
                }
            }.onFailure { error ->
                _state.updateWithNotices {
                    it.copy(isMcpStatusLoading = false, mcpStatusError = friendlyError(error))
                }
            }
        }
    }

    fun startMcpLogin(serverName: String) {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isMcpLoginStarting = true, mcpStatusError = null) }
            runCatching { client.startMcpOauthLogin(serverName, threadId) }
                .onSuccess { authorizationUrl ->
                    _state.updateWithNotices {
                        it.copy(
                            isMcpLoginStarting = false,
                            mcpAuthorizationUrl = authorizationUrl,
                            notice = "Complete authorization for $serverName in your browser",
                        )
                    }
                }
                .onFailure { error ->
                    _state.updateWithNotices {
                        it.copy(isMcpLoginStarting = false, mcpStatusError = friendlyError(error))
                    }
                }
        }
    }

    fun clearMcpAuthorizationUrl() = _state.updateWithNotices { it.copy(mcpAuthorizationUrl = null) }

    fun submitFeedback(classification: String, reason: String) {
        val client = rpc ?: return
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isFeedbackSubmitting = true, feedbackError = null) }
            runCatching { client.submitFeedback(classification, reason) }
                .onSuccess { feedbackId ->
                    _state.updateWithNotices {
                        it.copy(
                            isFeedbackSubmitting = false,
                            feedbackError = null,
                            notice = if (feedbackId.isBlank()) {
                                "Feedback submitted"
                            } else {
                                "Feedback submitted: $feedbackId"
                            },
                        )
                    }
                }
                .onFailure { error ->
                    val message = friendlyError(error)
                    _state.updateWithNotices {
                        it.copy(isFeedbackSubmitting = false, feedbackError = message, notice = message)
                    }
                }
        }
    }

    fun showGoalRequirement() = _state.updateWithNotices {
        it.copy(notice = "Send your first message to create a remote task, then use /goal to set a goal")
    }

    fun setThreadGoal(objective: String) {
        val trimmedObjective = objective.trim()
        if (trimmedObjective.isEmpty()) {
            _state.updateWithNotices { it.copy(goalError = "Enter a goal") }
            return
        }
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId ?: run {
            showGoalRequirement()
            return
        }
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isGoalLoading = true, goalError = null) }
            runCatching {
                client.setThreadGoal(
                    threadId = threadId,
                    objective = trimmedObjective,
                    status = ThreadGoalStatus.ACTIVE,
                )
            }.onSuccess { goal ->
                _state.updateWithNotices { state ->
                    if (state.selectedThreadId == threadId) {
                        state.copy(threadGoal = goal, isGoalLoading = false, goalError = null)
                    } else {
                        state
                    }
                }
            }.onFailure { error ->
                updateGoalFailure(threadId, "Failed to set goal", error)
            }
        }
    }

    fun setThreadGoalStatus(status: ThreadGoalStatus) {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId ?: run {
            showGoalRequirement()
            return
        }
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isGoalLoading = true, goalError = null) }
            runCatching { client.setThreadGoal(threadId = threadId, status = status) }
                .onSuccess { goal ->
                    _state.updateWithNotices { state ->
                        if (state.selectedThreadId == threadId) {
                            state.copy(threadGoal = goal, isGoalLoading = false, goalError = null)
                        } else {
                            state
                        }
                    }
                }
                .onFailure { error ->
                    updateGoalFailure(threadId, "Failed to update goal", error)
                }
        }
    }

    fun clearThreadGoal() {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId ?: return
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isGoalLoading = true, goalError = null) }
            runCatching { client.clearThreadGoal(threadId) }
                .onSuccess {
                    _state.updateWithNotices { state ->
                        if (state.selectedThreadId == threadId) {
                            state.copy(threadGoal = null, isGoalLoading = false, goalError = null)
                        } else {
                            state
                        }
                    }
                }
                .onFailure { error ->
                    updateGoalFailure(threadId, "Failed to clear goal", error)
                }
        }
    }

    fun showConnectionStatus() {
        val client = rpc ?: return
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isStatusLoading = true, statusError = null) }
            runCatching { client.readRateLimits() }
                .onSuccess { limits ->
                    if (rpc !== client) return@onSuccess
                    _state.updateWithNotices {
                        it.copy(rateLimits = limits, isStatusLoading = false, statusError = null)
                    }
                }
                .onFailure { error ->
                    if (rpc !== client) return@onFailure
                    _state.updateWithNotices { state ->
                        if (error.isUnsupportedRpcMethod("account/rateLimits/read")) {
                            state.copy(rateLimits = null, isStatusLoading = false, statusError = null)
                        } else {
                            state.copy(isStatusLoading = false, statusError = friendlyError(error))
                        }
                    }
                }
        }
    }

    fun interruptTurn() {
        val client = rpc ?: return
        val threadId = _state.value.selectedThreadId ?: return
        val turnId = _state.value.activeTurnId ?: return
        viewModelScope.launch {
            runCatching { client.interruptTurn(threadId, turnId) }.onFailure(::showError)
        }
    }

    fun respondToApproval(
        request: ApprovalRequest,
        decision: String,
        answers: Map<String, List<String>> = emptyMap(),
    ) {
        val approval = _state.value.pendingApproval?.takeIf { it === request } ?: return
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching { client.respondToApproval(approval, decision, answers) }
                .onSuccess {
                    _state.updateWithNotices { state ->
                        if (state.pendingApproval === approval) {
                            state.copy(pendingApproval = null)
                        } else {
                            state
                        }
                    }
                }
                .onFailure(::showError)
        }
    }

    fun startRemoteLogin() {
        val client = rpc ?: return
        if (_state.value.isLoginStarting || _state.value.remoteDeviceLogin != null) return
        viewModelScope.launch {
            _state.updateWithNotices { it.copy(isLoginStarting = true, notice = null) }
            runCatching { client.startDeviceLogin() }
                .onSuccess { login ->
                    _state.updateWithNotices { it.copy(remoteDeviceLogin = login, isLoginStarting = false) }
                }
                .onFailure { error ->
                    _state.updateWithNotices { it.copy(isLoginStarting = false) }
                    showError(error)
                }
        }
    }

    fun cancelRemoteLogin() {
        val login = _state.value.remoteDeviceLogin ?: return
        val client = rpc ?: return
        _state.updateWithNotices { it.copy(remoteDeviceLogin = null, isLoginStarting = false) }
        viewModelScope.launch {
            runCatching { client.cancelLogin(login.loginId) }.onFailure(::showError)
        }
    }

    fun setModel(modelId: String) = _state.updateWithNotices { state ->
        val model = state.models.firstOrNull { it.id == modelId } ?: return@updateWithNotices state
        state.copy(
            selectedModel = model.id,
            selectedReasoningEffort = model.preferredReasoningEffort(),
            selectedServiceTier = model.defaultServiceTier,
        )
    }

    fun setReasoningEffort(effort: String) = _state.updateWithNotices { state ->
        val model = state.models.firstOrNull { it.id == state.selectedModel }
        if (model?.supports(effort) == true) state.copy(selectedReasoningEffort = effort) else state
    }

    fun setServiceTier(serviceTier: String?) = _state.updateWithNotices { state ->
        val model = state.models.firstOrNull { it.id == state.selectedModel } ?: return@updateWithNotices state
        if (serviceTier == null || model.serviceTiers.any { it.id == serviceTier }) {
            state.copy(selectedServiceTier = serviceTier)
        } else {
            state
        }
    }

    fun setCollaborationMode(mode: String) = _state.updateWithNotices { state ->
        if (state.collaborationModes.any { it.mode == mode }) {
            state.copy(
                selectedCollaborationMode = mode,
                notice = if (mode == "plan") "Switched to plan mode" else null,
            )
        } else {
            state.copy(notice = "Remote Codex does not offer $mode mode")
        }
    }

    fun setPermissionProfile(profileId: String?) = _state.updateWithNotices { state ->
        if (profileId == null || profileId in BUILT_IN_PERMISSION_PROFILES ||
            state.permissionProfiles.any { it.id == profileId && it.allowed }
        ) {
            state.copy(selectedPermissionProfile = profileId)
        } else {
            state
        }
    }

    fun setPermissionMode(mode: PermissionMode) = _state.updateWithNotices { state ->
        when (mode) {
            PermissionMode.ASK -> state.copy(
                selectedPermissionProfile = ":workspace",
                approvalPolicy = "on-request",
                approvalsReviewer = "user",
            )
            PermissionMode.AUTO_REVIEW -> state.copy(
                selectedPermissionProfile = ":workspace",
                approvalPolicy = "on-request",
                approvalsReviewer = "auto_review",
            )
            PermissionMode.FULL_ACCESS -> state.copy(
                selectedPermissionProfile = ":danger-full-access",
                approvalPolicy = "never",
                approvalsReviewer = "user",
            )
            PermissionMode.READ_ONLY -> state.copy(
                selectedPermissionProfile = ":read-only",
                approvalPolicy = "on-request",
                approvalsReviewer = "user",
            )
        }
    }

    suspend fun readRemoteFile(path: String): String {
        val client = rpc ?: error("Reconnect to preview files.")
        val content = client.readRemoteFile(path)
        check(rpc === client) { "Connection changed. Reopen the file to try again." }
        return content
    }

    val subagentReader = SubagentReader(
        list = { mainId -> readSubagentData { it.listSubagents(mainId) } },
        read = { threadId, includeDirectory ->
            readSubagentData { it.readSubagentTranscript(threadId, includeDirectory) }
        },
        readOlder = { threadId, cursor -> readSubagentData { it.loadOlderThreadHistory(threadId, cursor) } },
    )

    private suspend fun <T> readSubagentData(read: suspend (CodexRpcClient) -> T): T {
        val client = rpc ?: error("Reconnect to view subagents.")
        val result = read(client)
        check(rpc === client) { "Connection changed. Try again." }
        return result
    }

    fun prepareRemoteFileDownload(path: String): RemoteFileDownload {
        val client = rpc ?: error("Reconnect to download files.")
        return RemoteFileDownload { output, onProgress ->
            check(rpc === client) { "Connection changed. Reopen the file to try again." }
            client.downloadRemoteFile(path, output, onProgress)
            check(rpc === client) { "Connection changed. Reopen the file to try again." }
        }
    }

    fun prepareRemoteFileUpload(): RemoteFileUpload {
        val client = rpc ?: error("Reconnect to upload files.")
        return RemoteFileUpload { displayName, input, onProgress ->
            check(rpc === client) { "Connection changed. Select the file again to try uploading." }
            val path = client.uploadRemoteFile(displayName, input, onProgress)
            check(rpc === client) { "Connection changed. Select the file again to try uploading." }
            path
        }
    }

    fun loadRemoteDirectory(path: String) {
        val client = rpc ?: return
        if (path.isBlank()) return
        _state.updateWithNotices {
            it.copy(
                remoteDirectoryPath = path,
                remoteDirectoryEntries = emptyList(),
                isRemoteDirectoryLoading = true,
                remoteDirectoryError = null,
            )
        }
        viewModelScope.launch {
            runCatching { client.readRemoteDirectory(path) }
                .onSuccess { entries ->
                    _state.updateWithNotices { state ->
                        if (state.remoteDirectoryPath != path) return@updateWithNotices state
                        state.copy(
                            remoteDirectoryEntries = entries.sortedWith(
                                compareBy<RemotePathEntry> { !it.isDirectory }
                                    .thenBy { it.name.lowercase() },
                            ),
                            isRemoteDirectoryLoading = false,
                            remoteDirectoryError = null,
                        )
                    }
                }
                .onFailure { error ->
                    _state.updateWithNotices { state ->
                        if (state.remoteDirectoryPath != path) return@updateWithNotices state
                        state.copy(
                            remoteDirectoryEntries = emptyList(),
                            isRemoteDirectoryLoading = false,
                            remoteDirectoryError = friendlyError(error),
                        )
                    }
                }
        }
    }
    fun clearRemoteDirectory() = _state.updateWithNotices {
        it.copy(
            remoteDirectoryPath = null,
            remoteDirectoryEntries = emptyList(),
            isRemoteDirectoryLoading = false,
            remoteDirectoryError = null,
        )
    }
    fun clearNotice() = _state.updateWithNotices { it.copy(notice = null) }

    private fun observeEvents(client: CodexRpcClient) {
        failureJob?.cancel()
        failureJob = viewModelScope.launch {
            client.failure.filterNotNull().collect { error ->
                if (rpc === client) connectionFailed(error)
            }
        }
        eventJob?.cancel()
        eventJob = viewModelScope.launch {
            client.events.collect { event ->
                if (rpc !== client) return@collect
                when (event) {
                    is AppServerEvent.ItemUpsert -> upsertItem(event.threadId, event.item)
                    is AppServerEvent.AgentDelta -> appendDelta(event.threadId, event.itemId, event.delta, TimelineKind.AGENT)
                    is AppServerEvent.PlanDelta -> appendDelta(event.threadId, event.itemId, event.delta, TimelineKind.PLAN)
                    is AppServerEvent.ReasoningDelta -> appendDelta(event.threadId, event.itemId, event.delta, TimelineKind.REASONING)
                    is AppServerEvent.OutputDelta -> appendDelta(event.threadId, event.itemId, event.delta, TimelineKind.COMMAND)
                    is AppServerEvent.TurnRunning -> {
                        if (!_state.value.acceptsThreadEvent(event.threadId)) return@collect
                        turnStateVersion++
                        _state.updateWithNotices { state ->
                            state.copy(
                                isTurnRunning = event.running,
                                activeTurnId = if (event.running) event.turnId else null,
                                timeline = if (event.running) {
                                    state.timeline
                                } else {
                                    state.timeline.withRunningItemsCompleted()
                                },
                            )
                        }
                        if (!event.running) {
                            refreshThreads()
                        }
                    }
                    is AppServerEvent.Approval -> {
                        val state = _state.value
                        if (state.acceptsThreadEvent(event.threadId) && state.pendingApproval == null) {
                            _state.updateWithNotices { it.copy(pendingApproval = event.request) }
                        } else {
                            // Never overwrite a dialog the user is currently reviewing.
                            runCatching { client.respondToApproval(event.request, "decline") }.onFailure(::showError)
                        }
                    }
                    AppServerEvent.AccountChanged -> refreshRemoteAccount()
                    is AppServerEvent.ThreadsChanged -> {
                        event.startedThread?.takeIf { it.parentThreadId == null }?.let { threadCatalog?.addStarted(it) }
                        threadCatalog?.refresh(event.threadId, event.removed, event.restored)
                    }
                    AppServerEvent.SkillsChanged -> refreshComposerCatalog(forceReload = true)
                    is AppServerEvent.GoalUpdated -> _state.updateWithNotices { state ->
                        if (state.selectedThreadId == event.threadId) {
                            state.copy(threadGoal = event.goal, isGoalLoading = false, goalError = null)
                        } else {
                            state
                        }
                    }
                    is AppServerEvent.GoalCleared -> {
                        _state.updateWithNotices { state ->
                            if (state.selectedThreadId == event.threadId) {
                                state.copy(threadGoal = null, isGoalLoading = false, goalError = null)
                            } else {
                                state
                            }
                        }
                    }
                    is AppServerEvent.TokenUsageUpdated -> _state.updateWithNotices { state ->
                        if (state.selectedThreadId == event.threadId) {
                            state.copy(threadTokenUsage = event.usage)
                        } else {
                            state
                        }
                    }
                    is AppServerEvent.RateLimitsUpdated -> _state.updateWithNotices {
                        it.copy(rateLimits = event.rateLimits, isStatusLoading = false, statusError = null)
                    }
                    is AppServerEvent.ContextCompacted -> {
                        if (_state.value.selectedThreadId == event.threadId) {
                            _state.updateWithNotices { state ->
                                val marker = TimelineItem(
                                    id = "compaction-${UUID.randomUUID()}",
                                    kind = TimelineKind.COMPACTION,
                                    title = "Context compacted",
                                )
                                state.copy(timeline = state.timeline + marker)
                            }
                        }
                    }
                    is AppServerEvent.McpLoginCompleted -> {
                        _state.updateWithNotices {
                            it.copy(
                                isMcpLoginStarting = false,
                                notice = if (event.success) {
                                    "Authorization for ${event.name} completed"
                                } else {
                                    event.error ?: "Authorization for ${event.name} did not complete"
                                },
                            )
                        }
                        if (event.success) reloadMcpServers()
                    }
                    is AppServerEvent.ThreadSettingsUpdated -> _state.updateWithNotices { state ->
                        if (state.selectedThreadId != event.threadId) return@updateWithNotices state
                        val model = state.models.firstOrNull { it.id == event.settings.model }
                        state.copy(
                            selectedModel = model?.id ?: state.selectedModel,
                            selectedReasoningEffort = event.settings.reasoningEffort
                                ?.takeIf { effort -> model?.supports(effort) == true }
                                ?: state.selectedReasoningEffort,
                            selectedServiceTier = event.settings.serviceTier,
                            selectedCollaborationMode = event.settings.collaborationMode
                                ?.takeIf { mode -> state.collaborationModes.any { it.mode == mode } }
                                ?: state.selectedCollaborationMode,
                            selectedPermissionProfile = event.settings.permissionProfile,
                            approvalPolicy = event.settings.approvalPolicy ?: state.approvalPolicy,
                            approvalsReviewer = event.settings.approvalsReviewer ?: state.approvalsReviewer,
                        )
                    }
                    is AppServerEvent.LoginCompleted -> {
                        if (event.success) {
                            _state.updateWithNotices { it.copy(remoteDeviceLogin = null, isLoginStarting = false) }
                            refreshRemoteAccount()
                        } else {
                            _state.updateWithNotices {
                                it.copy(
                                    remoteDeviceLogin = null,
                                    isLoginStarting = false,
                                    notice = event.error ?: "Remote Codex sign-in failed",
                                )
                            }
                        }
                    }
                    is AppServerEvent.Failure -> _state.updateWithNotices { state ->
                        if (state.acceptsThreadEvent(event.threadId)) {
                            state.copy(
                                notice = event.message,
                                isTurnRunning = false,
                                activeTurnId = null,
                                timeline = state.timeline.withRunningItemsCompleted(),
                            )
                        } else {
                            state
                        }
                    }
                    is AppServerEvent.Warning -> _state.updateWithNotices { it.copy(notice = event.message) }
                    is AppServerEvent.Diagnostic -> {
                        if (event.message.contains("not found", ignoreCase = true) ||
                            event.message.contains("not recognized", ignoreCase = true)
                        ) {
                            _state.updateWithNotices { it.copy(notice = "The remote login shell could not find the codex command: ${event.message}") }
                        }
                    }
                }
            }
        }
    }

    private fun refreshRemoteAccount() {
        val client = rpc ?: return
        viewModelScope.launch {
            runCatching {
                val account = client.readAccount()
                val models = client.listModels()
                account to models
            }.onSuccess { (account, models) ->
                if (rpc !== client) return@onSuccess
                _state.updateWithNotices { state ->
                    val selected = models.firstOrNull { it.id == state.selectedModel }
                        ?: models.firstOrNull { it.isDefault }
                        ?: models.firstOrNull()
                    val effort = state.selectedReasoningEffort
                        ?.takeIf { selected?.supports(it) == true }
                        ?: selected?.preferredReasoningEffort()
                    val serviceTier = state.selectedServiceTier
                        ?.takeIf { tier -> selected?.serviceTiers?.any { it.id == tier } == true }
                        ?: selected?.defaultServiceTier
                    state.copy(
                        remoteAccount = account,
                        models = models,
                        selectedModel = selected?.id,
                        selectedReasoningEffort = effort,
                        selectedServiceTier = serviceTier,
                    )
                }
            }.onFailure { if (rpc === client) showError(it) }
        }
    }

    private fun updateGoalFailure(
        threadId: String,
        action: String,
        error: Throwable,
        loading: Boolean = false,
    ) {
        val message = friendlyGoalError(error)
        _state.updateWithNotices { state ->
            if (state.selectedThreadId == threadId) {
                state.copy(
                    isGoalLoading = loading,
                    goalError = message,
                    notice = "$action: $message",
                )
            } else {
                state
            }
        }
    }

    private fun friendlyGoalError(error: Throwable): String {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .firstOrNull { it.isNotBlank() }
            ?: error::class.java.simpleName
        return when {
            message.contains("goals feature is disabled", ignoreCase = true) ->
                "Goals are disabled in remote Codex. Set goals = true under [features] in the remote config.toml, then reconnect."
            message.contains("ephemeral thread does not support goals", ignoreCase = true) ->
                "This task has not been saved yet. Send your first message before setting a goal."
            error.isUnsupportedRpcMethod("thread/goal/get") ||
                error.isUnsupportedRpcMethod("thread/goal/set") ||
                error.isUnsupportedRpcMethod("thread/goal/clear") ->
                "This version of remote Codex does not support goals. Update remote Codex first."
            message.contains("method not found", ignoreCase = true) ||
                message.contains("unknown method", ignoreCase = true) ->
                "This version of remote Codex does not support goals. Update remote Codex first."
            else -> friendlyError(error)
        }
    }

    private fun upsertItem(threadId: String?, item: TimelineItem) = _state.updateWithNotices { state ->
        if (!state.acceptsThreadEvent(threadId)) return@updateWithNotices state
        val index = state.timeline.indexOfFirst { it.id == item.id }
        val localUserIndex = if (item.kind == TimelineKind.USER) {
            state.timeline.indexOfLast { it.id.startsWith("local-") && it.kind == TimelineKind.USER && it.body == item.body }
        } else -1
        if (index < 0 && localUserIndex >= 0) {
            state.copy(timeline = state.timeline.toMutableList().also { it[localUserIndex] = item })
        } else if (index < 0) state.copy(timeline = state.timeline + item)
        else state.copy(timeline = state.timeline.toMutableList().also { it[index] = item })
    }

    private fun appendDelta(threadId: String?, id: String, delta: String, kind: TimelineKind) = _state.updateWithNotices { state ->
        if (!state.acceptsThreadEvent(threadId)) return@updateWithNotices state
        val index = state.timeline.indexOfFirst { it.id == id }
        if (index < 0) {
            state.copy(timeline = state.timeline + TimelineItem(id, kind, body = delta, status = "inProgress"))
        } else {
            state.copy(timeline = state.timeline.toMutableList().also { items ->
                val current = items[index]
                items[index] = current.copy(body = current.body + delta)
            })
        }
    }

    fun refreshThreadCatalog() {
        refreshThreads()
    }

    private fun refreshThreads() {
        threadCatalog?.refresh()
    }

    private suspend fun loadComposerCatalog(
        client: CodexRpcClient,
        cwds: List<String>,
        forceReload: Boolean = false,
    ): ComposerCatalog {
        val distinctCwds = cwds.distinct()
        val skills = runCatching {
            withTimeout(45_000) { client.listSkills(distinctCwds, forceReload) }
        }
        val plugins = runCatching {
            withTimeout(45_000) { client.listInstalledPlugins(distinctCwds) }
        }
        val errors = listOfNotNull(
            skills.exceptionOrNull()?.message?.let { "Skills: $it" },
            plugins.exceptionOrNull()?.message?.let { "Plugins: $it" },
        )
        return ComposerCatalog(
            skills = skills.getOrDefault(emptyList()),
            plugins = plugins.getOrDefault(emptyList()),
            error = errors.takeIf { it.isNotEmpty() }?.joinToString(" · "),
        )
    }

    private fun refreshComposerCatalog(forceReload: Boolean = false) {
        val client = rpc ?: return
        val cwd = _state.value.selectedProjectPath?.takeIf(String::isNotBlank)
        composerCatalogJob?.cancel()
        _state.updateWithNotices {
            it.copy(skills = emptyList(), plugins = emptyList(), isComposerCatalogLoading = cwd != null, composerCatalogError = null)
        }
        if (cwd == null) return
        composerCatalogJob = viewModelScope.launch {
            val catalog = loadComposerCatalog(client, listOf(cwd), forceReload)
            currentCoroutineContext().ensureActive()
            if (rpc !== client || _state.value.selectedProjectPath != cwd) return@launch
            _state.updateWithNotices {
                it.copy(
                    skills = catalog.skills,
                    plugins = catalog.plugins,
                    isComposerCatalogLoading = false,
                    composerCatalogError = catalog.error,
                )
            }
        }
    }

    private fun showError(error: Throwable) {
        if (error is CancellationException) return
        _state.updateWithNotices { it.copy(isBusy = false, notice = friendlyError(error)) }
    }

    private fun friendlyError(error: Throwable): String {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .firstOrNull { it.isNotBlank() }
            ?: error::class.java.simpleName
        return when {
            message.contains("not logged in", ignoreCase = true) ||
                message.contains("OpenAI authentication", ignoreCase = true) ->
                "Remote Codex is not signed in. Sign in through this app or run codex login on the remote host."
            message.contains("auth", ignoreCase = true) -> "SSH authentication failed. Check your username and credentials. $message"
            message.contains("timed out", ignoreCase = true) -> "Connection timed out. Check the host, port, VPN, and firewall."
            message.contains("refused", ignoreCase = true) -> "SSH connection refused. Check that the SSH server is running and listening on the configured port."
            else -> message
        }
    }

    override fun onCleared() {
        recovery.stop()
        connectJob?.cancel()
        closeClient()
        super.onCleared()
    }
}



internal fun AppUiState.acceptsThreadEvent(threadId: String?): Boolean =
    selectedThreadId != null && selectedThreadId == threadId

internal fun List<SavedConnection>.lastUsedConnectionOrNull(): SavedConnection? =
    maxByOrNull(SavedConnection::lastUsedAt)?.takeIf { it.lastUsedAt > 0 }

internal fun Throwable.isUnsupportedRpcMethod(method: String): Boolean =
    generateSequence(this) { it.cause }.any { error ->
        val message = error.message.orEmpty()
        (error as? com.codex.remote.data.rpc.RpcException)?.code == -32601 ||
            (message.contains(method, ignoreCase = true) &&
                listOf("unsupported method", "method not found", "unknown method", "not implemented")
                    .any { marker -> message.contains(marker, ignoreCase = true) })
    }

private data class ComposerCatalog(
    val skills: List<com.codex.remote.domain.RemoteSkill>,
    val plugins: List<com.codex.remote.domain.RemotePlugin>,
    val error: String?,
)

internal fun resolveComposerMentions(
    prompt: String,
    cwd: String,
    selectedMentions: List<ComposerMention>,
    state: AppUiState,
): List<ComposerMention> {
    val selected = selectedMentions.filter { prompt.containsComposerToken(it.token) }
    val skills = state.skills
        .filter { skill -> skill.enabled && (skill.cwds.isEmpty() || cwd in skill.cwds) }
        .filter { prompt.containsComposerToken(it.composerToken()) }
        .map { skill ->
            ComposerMention(ComposerMentionKind.SKILL, skill.name, skill.path, skill.composerToken())
        }
    val plugins = state.plugins
        .filter { it.enabled && prompt.containsComposerToken(it.composerToken()) }
        .map { plugin ->
            ComposerMention(ComposerMentionKind.PLUGIN, plugin.displayName, plugin.mentionPath, plugin.composerToken())
        }
    return (selected + skills + plugins).distinctBy { "${it.kind}:${it.path}" }
}

private fun RemoteModel.supports(effort: String): Boolean =
    supportedReasoningEfforts.any { it.value == effort }

private fun RemoteModel.preferredReasoningEffort(): String? =
    defaultReasoningEffort?.takeIf(::supports)
        ?: supportedReasoningEfforts.firstOrNull()?.value

private fun String.isActiveTimelineStatus(): Boolean =
    equals("inProgress", ignoreCase = true) ||
        equals("in_progress", ignoreCase = true) ||
        equals("running", ignoreCase = true) ||
    equals("started", ignoreCase = true)

internal fun List<TimelineItem>.withRunningItemsCompleted(): List<TimelineItem> = map { item ->
    if (item.status.isActiveTimelineStatus()) item.copy(status = "completed") else item
}

private fun String.isRemoteThreadActive(): Boolean =
    equals("active", ignoreCase = true) || equals("inProgress", ignoreCase = true)

private fun connectionSummary(projects: Int, threads: Int, codexVersion: String): String = buildString {
    append("Imported projects: $projects · Tasks: $threads")
    if (codexVersion.isNotBlank()) append(" · Codex $codexVersion")
}

internal fun remoteChildPath(root: String, child: String): String {
    val separator = if ('\\' in root && '/' !in root) '\\' else '/'
    val normalizedRoot = root.trimEnd('/', '\\')
    return if (normalizedRoot.isEmpty() && separator == '/') "/$child" else "$normalizedRoot$separator$child"
}

private val INIT_PROMPT = """
    Generate a file named AGENTS.md that serves as a contributor guide for this repository.
    Produce a clear, concise, and well-structured document with descriptive headings and actionable explanations.

    Requirements:
    - Title the document "Repository Guidelines".
    - Use Markdown headings for structure and keep the document around 200-400 words.
    - Describe project structure, build/test commands, coding style, testing guidelines, and commit/PR conventions.
    - Keep guidance specific to this repository and include concise examples where useful.
    - Add other relevant sections such as security, configuration, architecture, or agent instructions when appropriate.
""".trimIndent()

private val BUILT_IN_PERMISSION_PROFILES = setOf(":workspace", ":danger-full-access", ":read-only")

/** Trust, credential and input-policy failures require user action, never an automatic retry loop. */
internal fun isRetryableConnectionFailure(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.toList()
    if (causes.any {
        it is UnknownHostKeyException || it is HostKeyChangedException || it is UserAuthException ||
            it is InputLimitExceededException || it is InvalidDataException || it is RemoteCodexUnavailableException ||
            it is RemoteProtocolException || it is IllegalArgumentException || it is IllegalStateException || it is SecurityException
    }) return false
    return causes.any { it is IOException || it is kotlinx.coroutines.TimeoutCancellationException }
}
