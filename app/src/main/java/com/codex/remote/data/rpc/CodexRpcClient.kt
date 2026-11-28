package com.codex.remote.data.rpc

import com.codex.remote.BuildConfig
import com.codex.remote.data.ssh.AppServerTransport
import com.codex.remote.data.security.InputRateLimit
import com.codex.remote.domain.ApprovalKind
import com.codex.remote.domain.ApprovalQuestion
import com.codex.remote.data.security.MAX_APPROVAL_CHARS
import com.codex.remote.data.security.approvalResult
import com.codex.remote.data.security.checkJsonDepth
import com.codex.remote.data.security.readLineBounded
import com.codex.remote.domain.ApprovalRequest
import com.codex.remote.domain.ComposerMention
import com.codex.remote.domain.ComposerMentionKind
import com.codex.remote.domain.ComposerImageAttachment
import com.codex.remote.domain.FileChangeSummary
import com.codex.remote.domain.ForkedRemoteThread
import com.codex.remote.domain.RateLimitWindowSnapshot
import com.codex.remote.domain.ReasoningEffortOption
import com.codex.remote.domain.RemoteAccount
import com.codex.remote.domain.RemoteCollaborationMode
import com.codex.remote.domain.RemoteDeviceLogin
import com.codex.remote.domain.RemoteModel
import com.codex.remote.domain.RemoteMcpServerStatus
import com.codex.remote.domain.RemotePlugin
import com.codex.remote.domain.RemotePermissionProfile
import com.codex.remote.domain.RemotePathEntry
import com.codex.remote.domain.RemoteRateLimits
import com.codex.remote.domain.RemoteServerInfo
import com.codex.remote.domain.RemoteSkill
import com.codex.remote.domain.RemoteThread
import com.codex.remote.domain.RemoteThreadHistoryPage
import com.codex.remote.domain.RemoteThreadSession
import com.codex.remote.domain.RemoteThreadSettingsSnapshot
import com.codex.remote.domain.RemoteThreadTokenUsage
import com.codex.remote.domain.ReviewTargetKind
import com.codex.remote.domain.StartedRemoteReview
import com.codex.remote.domain.StartedRemoteThread
import com.codex.remote.domain.Subagent
import com.codex.remote.domain.SubagentAddress
import com.codex.remote.domain.SubagentMessage
import com.codex.remote.domain.SubagentTranscript
import com.codex.remote.domain.descendantsOf
import com.codex.remote.domain.TimelineItem
import com.codex.remote.domain.TimelineKind
import com.codex.remote.domain.ThreadGoal
import com.codex.remote.domain.ThreadGoalStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

sealed interface AppServerEvent {
    data class ItemUpsert(val threadId: String?, val item: TimelineItem) : AppServerEvent
    data class AgentDelta(val threadId: String?, val itemId: String, val delta: String) : AppServerEvent
    data class PlanDelta(val threadId: String?, val itemId: String, val delta: String) : AppServerEvent
    data class ReasoningDelta(val threadId: String?, val itemId: String, val delta: String) : AppServerEvent
    data class OutputDelta(val threadId: String?, val itemId: String, val delta: String) : AppServerEvent
    data class TurnRunning(
        val threadId: String?,
        val running: Boolean,
        val turnId: String? = null,
    ) : AppServerEvent
    data class Approval(val threadId: String?, val request: ApprovalRequest) : AppServerEvent
    data object AccountChanged : AppServerEvent
    data class ThreadsChanged(
        val threadId: String?, val removed: Boolean = false, val restored: Boolean = false,
        val startedThread: RemoteThread? = null,
    ) : AppServerEvent
    data object SkillsChanged : AppServerEvent
    data class GoalUpdated(val threadId: String, val goal: ThreadGoal) : AppServerEvent
    data class GoalCleared(val threadId: String) : AppServerEvent
    data class TokenUsageUpdated(val threadId: String, val usage: RemoteThreadTokenUsage) : AppServerEvent
    data class RateLimitsUpdated(val rateLimits: RemoteRateLimits) : AppServerEvent
    data class ContextCompacted(val threadId: String) : AppServerEvent
    data class McpLoginCompleted(val name: String, val success: Boolean, val error: String?) : AppServerEvent
    data class ThreadSettingsUpdated(
        val threadId: String,
        val settings: RemoteThreadSettingsSnapshot,
    ) : AppServerEvent
    data class LoginCompleted(val success: Boolean, val error: String?) : AppServerEvent
    data class Failure(val message: String, val threadId: String? = null) : AppServerEvent
    data class Warning(val message: String) : AppServerEvent
    data class Diagnostic(val message: String) : AppServerEvent
}

class RpcException(message: String, val code: Int? = null) : Exception(message)

internal class HistoryPaginationException(message: String) : Exception(message)

class CodexRpcClient(
    private val transport: AppServerTransport,
    private val requestTimeoutMillis: Long = 60_000,
    private val healthTimeoutMillis: Long = 10_000,
) : Closeable {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val requestId = AtomicLong(1)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val writeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<AppServerEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<AppServerEvent> = _events
    private val closed = AtomicBoolean(false)
    private val _failure = MutableStateFlow<Throwable?>(null)
    // State, not an event: a failure remains visible even if a collector starts late.
    val failure = _failure.asStateFlow()
    private val approvals = ConcurrentHashMap<String, ApprovalRequest>()
    private val approvalChanges = linkedMapOf<Triple<String?, String?, String>, String>()
    private data class SubagentCall(val threadId: String, val turnId: String, val callId: String)

    private val pendingAgentMessages = linkedMapOf<SubagentCall, String>()
    private var nextAgentMessageId = 0L
    private var useThreadStateDb = true
    private val threadCollectionsNeedingScan = mutableSetOf<Boolean>()

    suspend fun initialize(): RemoteServerInfo {
        scope.launch { readLoop() }
        scope.launch { stderrLoop() }
        val result = request(
            "initialize",
            initializeParams(),
        )
        notify("initialized", buildJsonObject {})
        return RemoteServerInfo(
            userAgent = result.string("userAgent").orEmpty(),
            codexHome = result.string("codexHome").orEmpty(),
            platformFamily = result.string("platformFamily") ?: transport.remotePlatform.name.lowercase(),
            platformOs = result.string("platformOs") ?: transport.remotePlatform.name.lowercase(),
            codexVersion = transport.codexVersion,
        )
    }

    suspend fun listThreads(): List<RemoteThread> = listThreads(archived = false)

    suspend fun listArchivedThreads(): List<RemoteThread> = listThreads(archived = true)

    suspend fun listSubagents(mainId: String): List<Subagent> {
        val threads = try {
            collectAllThreadPages { cursor ->
                val result = request("thread/list", buildJsonObject {
                    put("ancestorThreadId", mainId)
                    put("useStateDbOnly", true)
                    put("limit", THREAD_PAGE_SIZE)
                    put("modelProviders", buildJsonArray {})
                    put("sourceKinds", buildJsonArray { add(JsonPrimitive("subAgent")) })
                    if (cursor != null) put("cursor", cursor)
                })
                ThreadPage(result.array("data").mapNotNull(::parseThread), result.string("nextCursor"))
            }
        } catch (error: RpcException) {
            if (error.code == -32601 || error.code == -32602 ||
                error.message.orEmpty().contains("ancestorThreadId", ignoreCase = true)
            ) return emptyList() // Main's collaboration events still identify agents on older hosts.
            throw error
        }
        return threads.descendantsOf(mainId).map { thread ->
            Subagent(
                threadId = thread.id,
                name = thread.agentName,
                status = thread.status.takeIf(String::isNotBlank),
                cwd = thread.cwd.takeIf(String::isNotBlank),
                path = thread.agentPath,
            )
        }
    }

    private suspend fun listThreads(archived: Boolean): List<RemoteThread> = collectAllThreadPages { cursor ->
        listThreadPage(cursor, archived)
    }

    internal suspend fun listThreadPage(cursor: String?, archived: Boolean = false): ThreadPage {
        val databaseOnly = useThreadStateDb && archived !in threadCollectionsNeedingScan
        val result = try {
            request("thread/list", threadListParams(cursor, archived, databaseOnly))
        } catch (error: RpcException) {
            if (!databaseOnly || !error.isStateDbListingUnavailable()) throw error
            useThreadStateDb = false
            return listThreadPage(cursor, archived)
        }
        // Follow the upstream client's DB-first lookup: an empty index may need repair.
        if (databaseOnly && cursor == null && result.array("data").isEmpty() && result.string("nextCursor").isNullOrBlank()) {
            threadCollectionsNeedingScan.add(archived)
            return listThreadPage(cursor, archived)
        }
        return ThreadPage(
            threads = result.array("data").mapNotNull(::parseThread),
            nextCursor = result.string("nextCursor"),
        )
    }

    suspend fun listModels(): List<RemoteModel> = collectAllModelPages { cursor ->
        val result = request("model/list", buildJsonObject {
            put("limit", MODEL_PAGE_SIZE)
            if (!cursor.isNullOrBlank()) put("cursor", cursor)
        })
        ModelPage(
            models = result.array("data").mapNotNull(::parseModel),
            nextCursor = result.string("nextCursor"),
        )
    }

    suspend fun readRemoteFile(path: String): String = transport.readRemoteFile(path)

    suspend fun downloadRemoteFile(path: String, output: OutputStream, onProgress: (Long) -> Unit) =
        transport.downloadRemoteFile(path, output, onProgress)

    suspend fun uploadRemoteFile(displayName: String, input: InputStream, onProgress: (Long) -> Unit): String =
        transport.uploadRemoteFile(displayName, input, onProgress)

    suspend fun readRemoteDirectory(path: String): List<RemotePathEntry> {
        val result = request("fs/readDirectory", buildJsonObject { put("path", path) })
        return result.array("entries").mapNotNull { element ->
            val entry = element.asObject() ?: return@mapNotNull null
            val name = entry.string("fileName") ?: return@mapNotNull null
            RemotePathEntry(
                name = name,
                isDirectory = entry.boolean("isDirectory"),
                isFile = entry.boolean("isFile"),
            )
        }
    }

    suspend fun listCollaborationModes(): List<RemoteCollaborationMode> {
        val result = request("collaborationMode/list")
        return result.array("data").mapNotNull(::parseCollaborationMode)
    }

    suspend fun listPermissionProfiles(cwd: String?): List<RemotePermissionProfile> {
        val profiles = mutableListOf<RemotePermissionProfile>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val result = request("permissionProfile/list", buildJsonObject {
                put("limit", PERMISSION_PROFILE_PAGE_SIZE)
                cwd?.takeIf(String::isNotBlank)?.let { put("cwd", it) }
                cursor?.let { put("cursor", it) }
            })
            profiles += result.array("data").mapNotNull(::parsePermissionProfile)
            cursor = result.string("nextCursor")?.takeIf(String::isNotBlank)
            if (cursor != null && (!seenCursors.add(cursor) || seenCursors.size >= 100)) {
                throw RpcException("permissionProfile/list returned a repeated cursor or exceeded the 100-page limit")
            }
        } while (cursor != null)
        return profiles.distinctBy { it.id }
    }

    suspend fun listSkills(cwds: List<String>, forceReload: Boolean = false): List<RemoteSkill> {
        val result = request("skills/list", skillsListParams(cwds, forceReload))
        return result.array("data")
            .flatMap { entryElement ->
                val entry = entryElement.asObject() ?: return@flatMap emptyList()
                val cwd = entry.string("cwd").orEmpty()
                entry.array("skills").mapNotNull { parseSkill(it, cwd) }
            }
            .groupBy { "${it.name}\u0000${it.path}" }
            .values
            .map { matches -> matches.first().copy(cwds = matches.flatMapTo(linkedSetOf()) { it.cwds }) }
            .sortedWith(compareBy<RemoteSkill> { it.displayName.lowercase() }.thenBy { it.name })
    }

    suspend fun listInstalledPlugins(cwds: List<String>): List<RemotePlugin> {
        val result = request("plugin/installed", pluginInstalledParams(cwds))
        return result.array("marketplaces")
            .flatMap { marketplaceElement ->
                val marketplace = marketplaceElement.asObject() ?: return@flatMap emptyList()
                val marketplaceName = marketplace.string("name").orEmpty()
                marketplace.array("plugins").mapNotNull { parsePlugin(it, marketplaceName) }
            }
            .filter { it.enabled }
            .distinctBy { it.id }
            .sortedWith(compareBy<RemotePlugin> { it.displayName.lowercase() }.thenBy { it.id })
    }

    suspend fun readAccount(): RemoteAccount {
        val result = request("account/read", buildJsonObject { put("refreshToken", false) })
        return parseAccount(result)
    }

    suspend fun startDeviceLogin(): RemoteDeviceLogin {
        val result = request("account/login/start", buildJsonObject { put("type", "chatgptDeviceCode") })
        return RemoteDeviceLogin(
            loginId = result.string("loginId") ?: throw RpcException("The remote host returned no sign-in ID"),
            verificationUrl = result.string("verificationUrl")
                ?: throw RpcException("The remote host returned no device sign-in URL"),
            userCode = result.string("userCode") ?: throw RpcException("The remote host returned no device code"),
        )
    }

    suspend fun cancelLogin(loginId: String) {
        request("account/login/cancel", buildJsonObject { put("loginId", loginId) })
    }

    suspend fun renameThread(threadId: String, name: String) {
        request("thread/name/set", threadSetNameParams(threadId, name))
    }

    suspend fun archiveThread(threadId: String) {
        request("thread/archive", threadArchiveParams(threadId))
    }

    suspend fun unarchiveThread(threadId: String): RemoteThread {
        val result = request("thread/unarchive", threadMutationParams(threadId))
        return result["thread"]?.let(::parseThread)
            ?: throw RpcException("thread/unarchive did not return thread")
    }

    suspend fun deleteThread(threadId: String) {
        request("thread/delete", threadMutationParams(threadId))
    }

    suspend fun setThreadPinned(threadId: String, isPinned: Boolean): RemoteThread {
        val result = request("thread/metadata/update", buildJsonObject {
            put("threadId", threadId)
            put("isPinned", isPinned)
        })
        return result["thread"]?.let(::parseThread)
            ?: throw RpcException("thread/metadata/update did not return thread")
    }

    suspend fun compactThread(threadId: String) {
        request("thread/compact/start", buildJsonObject { put("threadId", threadId) })
    }

    suspend fun getThreadGoal(threadId: String): ThreadGoal? {
        val result = request("thread/goal/get", threadGoalGetParams(threadId))
        return parseThreadGoal(result["goal"] ?: JsonNull)
    }

    suspend fun setThreadGoal(
        threadId: String,
        objective: String? = null,
        status: ThreadGoalStatus? = null,
        tokenBudget: Long? = null,
    ): ThreadGoal {
        val result = request(
            "thread/goal/set",
            threadGoalSetParams(threadId, objective, status, tokenBudget),
        )
        return parseThreadGoal(result["goal"] ?: JsonNull)
            ?: throw RpcException("thread/goal/set returned no goal")
    }

    suspend fun clearThreadGoal(threadId: String): Boolean {
        val result = request("thread/goal/clear", threadGoalClearParams(threadId))
        return result.boolean("cleared")
    }

    suspend fun forkThread(
        threadId: String,
        cwd: String,
        model: String?,
        serviceTier: String?,
        approvalPolicy: String,
        approvalsReviewer: String,
        permissionProfile: String?,
    ): ForkedRemoteThread {
        val result = request(
            "thread/fork",
            threadForkParams(
                threadId,
                cwd,
                model,
                serviceTier,
                approvalPolicy,
                approvalsReviewer,
                permissionProfile,
            ),
        )
        val threadElement = result["thread"] ?: throw RpcException("thread/fork returned no thread")
        val thread = parseThread(threadElement) ?: throw RpcException("thread/fork returned an invalid thread")
        val threadObject = threadElement.asObject()
        return ForkedRemoteThread(
            thread = thread,
            session = RemoteThreadSession(
                timeline = threadObject?.array("turns").orEmpty()
                    .flatMap { it.asObject()?.array("items").orEmpty() }
                    .mapNotNull(::parseTimelineItem),
                model = result.string("model") ?: model,
                reasoningEffort = result.string("reasoningEffort"),
                serviceTier = result.string("serviceTier") ?: serviceTier,
                cwd = result.string("cwd") ?: thread.cwd,
                collaborationMode = result.obj("collaborationMode")?.string("mode"),
                approvalPolicy = result.string("approvalPolicy") ?: approvalPolicy,
                approvalsReviewer = result.string("approvalsReviewer") ?: approvalsReviewer,
                permissionProfile = result.obj("activePermissionProfile")?.string("id") ?: permissionProfile,
            ),
        )
    }

    suspend fun startReview(
        threadId: String,
        targetKind: ReviewTargetKind,
        targetValue: String = "",
    ): StartedRemoteReview {
        val result = request("review/start", reviewStartParams(threadId, targetKind, targetValue))
        return StartedRemoteReview(
            turnId = result.obj("turn")?.string("id") ?: throw RpcException("review/start returned no turn.id"),
            threadId = result.string("reviewThreadId") ?: threadId,
        )
    }

    suspend fun listMcpServerStatuses(threadId: String?): List<RemoteMcpServerStatus> {
        val servers = mutableListOf<RemoteMcpServerStatus>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val result = request("mcpServerStatus/list", buildJsonObject {
                put("limit", MCP_STATUS_PAGE_SIZE)
                put("detail", "toolsAndAuthOnly")
                threadId?.let { put("threadId", it) }
                cursor?.let { put("cursor", it) }
            })
            servers += result.array("data").mapNotNull(::parseMcpServerStatus)
            cursor = result.string("nextCursor")?.takeIf(String::isNotBlank)
            if (cursor != null && (!seenCursors.add(cursor) || seenCursors.size >= 100)) {
                throw RpcException("mcpServerStatus/list returned a repeated cursor or exceeded the 100-page limit")
            }
        } while (cursor != null)
        return servers.distinctBy { it.name }.sortedBy { it.name.lowercase() }
    }

    suspend fun startMcpOauthLogin(name: String, threadId: String?): String {
        val result = request("mcpServer/oauth/login", buildJsonObject {
            put("name", name)
            threadId?.let { put("threadId", it) }
        })
        return result.string("authorizationUrl")
            ?: throw RpcException("mcpServer/oauth/login did not return authorizationUrl")
    }

    suspend fun reloadMcpServers() {
        request("config/mcpServer/reload")
    }

    suspend fun submitFeedback(classification: String, reason: String): String {
        val result = request("feedback/upload", feedbackUploadParams(classification, reason))
        return result.string("threadId").orEmpty()
    }

    suspend fun readRateLimits(): RemoteRateLimits {
        val result = request("account/rateLimits/read")
        return parseRateLimits(result["rateLimits"] ?: JsonNull)
            ?: throw RpcException("account/rateLimits/read returned no rateLimits")
    }

    suspend fun remotePathExists(path: String): Boolean = try {
        request("fs/getMetadata", buildJsonObject { put("path", path) })
        true
    } catch (error: RpcException) {
        val message = error.message.orEmpty()
        if (message.contains("ENOENT", true) || message.contains("No such file", true) ||
            message.contains("cannot find", true) || message.contains("not found", true)
        ) {
            false
        } else {
            throw error
        }
    }

    suspend fun startThread(
        cwd: String,
        model: String?,
        serviceTier: String?,
        approvalPolicy: String,
        approvalsReviewer: String,
        permissionProfile: String?,
    ): StartedRemoteThread {
        val result = request(
            "thread/start",
            threadStartParams(cwd, model, serviceTier, approvalPolicy, approvalsReviewer, permissionProfile),
        )
        val thread = result["thread"]?.let(::parseThread)
            ?: throw RpcException("thread/start returned no thread.id")
        val resolvedCwd = result.string("cwd")?.takeIf(String::isNotBlank) ?: thread.cwd.ifBlank { cwd }
        return StartedRemoteThread(
            thread = thread.copy(cwd = resolvedCwd),
            model = result.string("model") ?: model,
            reasoningEffort = result.string("reasoningEffort"),
            serviceTier = result.string("serviceTier") ?: serviceTier,
        )
    }

    suspend fun resumeThread(threadId: String, cwd: String): RemoteThreadSession = try {
        resumeThreadPaginated(threadId, cwd)
    } catch (error: RpcException) {
        if (!error.isHistoryPaginationUnavailable()) throw error
        resumeThreadLegacy(threadId, cwd)
    }

    /** Retry only an explicit rejection for an unloaded thread, never an uncertain delivery. */
    internal suspend fun <T> withLoadedThread(
        threadId: String,
        cwd: String,
        action: suspend (RemoteThreadSession?) -> T,
    ): T = try {
        action(null)
    } catch (error: RpcException) {
        if (!error.isThreadNotLoaded(threadId)) throw error
        val session = resumeThread(threadId, cwd)
        action(session)
    }

    private suspend fun resumeThreadPaginated(threadId: String, cwd: String): RemoteThreadSession {
        val result = request("thread/resume", threadResumeParams(threadId, cwd, paginated = true))
        val thread = result.obj("thread")
        val initialPage = result.obj("initialTurnsPage")
        if (initialPage != null) {
            return sessionFromResume(
                result = result,
                thread = thread,
                fallbackCwd = cwd,
                timeline = parseTurnsTimeline(initialPage.array("data")),
                // A null nextCursor means this page exhausted history. The resume cursor
                // points at the newest turn and would load this same history again.
                olderHistoryCursor = initialPage.string("nextCursor")?.takeIf(String::isNotBlank),
            )
        }

        // Older servers may ignore the experimental fields. Read their legacy history
        // without issuing a second resume against an already-loaded thread.
        val inlineTurns = thread?.array("turns").orEmpty()
        val legacyThread = if (inlineTurns.isNotEmpty()) {
            thread
        } else {
            request("thread/read", buildJsonObject {
                put("threadId", threadId)
                put("includeTurns", true)
            }).obj("thread") ?: thread
        }
        return sessionFromResume(
            result = result,
            thread = legacyThread,
            fallbackCwd = cwd,
            timeline = parseTurnsTimeline(legacyThread?.array("turns").orEmpty(), descending = false),
        )
    }

    private suspend fun resumeThreadLegacy(threadId: String, cwd: String): RemoteThreadSession {
        val result = request("thread/resume", threadResumeParams(threadId, cwd, paginated = false))
        val thread = result.obj("thread")
        return sessionFromResume(
            result = result,
            thread = thread,
            fallbackCwd = cwd,
            timeline = parseTurnsTimeline(thread?.array("turns").orEmpty(), descending = false),
        )
    }

    private fun sessionFromResume(
        result: JsonObject,
        thread: JsonObject?,
        fallbackCwd: String,
        timeline: List<TimelineItem>,
        olderHistoryCursor: String? = null,
    ) = RemoteThreadSession(
        timeline = timeline,
        model = result.string("model"),
        reasoningEffort = result.string("reasoningEffort"),
        serviceTier = result.string("serviceTier"),
        cwd = result.string("cwd") ?: thread?.string("cwd") ?: fallbackCwd,
        olderHistoryCursor = olderHistoryCursor,
        collaborationMode = result.obj("collaborationMode")?.string("mode"),
        approvalPolicy = result.string("approvalPolicy"),
        approvalsReviewer = result.string("approvalsReviewer"),
        permissionProfile = result.obj("activePermissionProfile")?.string("id"),
        isTurnRunning = when (val status = thread?.get("status")) {
            is JsonObject -> status.string("type")?.let { it == "active" || it == "inProgress" }
            is JsonPrimitive -> status.contentOrNull?.let { it == "active" || it == "inProgress" }
            else -> null
        },
        activeTurnId = (result.obj("initialTurnsPage")?.array("data") ?: thread?.array("turns"))
            ?.mapNotNull { it.asObject() }?.lastOrNull { it.string("status") == "inProgress" }?.string("id"),
    )

    suspend fun loadOlderThreadHistory(threadId: String, cursor: String): RemoteThreadHistoryPage {
        val result = request("thread/turns/list", threadTurnsListParams(threadId, cursor))
        return RemoteThreadHistoryPage(
            timeline = parseTurnsTimeline(result.array("data")),
            nextCursor = checkedNextHistoryCursor(
                returnedCursor = result.string("nextCursor"),
                consumedCursors = setOf(cursor),
            ),
        )
    }

    /** Inspect a child without resuming it or subscribing this client to its approvals. */
    suspend fun readSubagentTranscript(threadId: String, includeDirectory: Boolean): SubagentTranscript {
        val result = try {
            request("thread/turns/list", threadTurnsListParams(threadId, cursor = null))
        } catch (error: RpcException) {
            if (!error.isHistoryPaginationUnavailable() &&
                !error.message.orEmpty().contains("ephemeral threads do not support thread/turns/list")
            ) throw error
            val thread = request("thread/read", buildJsonObject {
                put("threadId", threadId)
                put("includeTurns", true)
            }).obj("thread") ?: throw RpcException("The remote host did not return a transcript.")
            return parseSubagentTranscript(
                turns = thread.array("turns"),
                cwd = thread.string("cwd"),
                descending = false,
            )
        }
        val cwd = if (includeDirectory) {
            try {
                request("thread/read", buildJsonObject { put("threadId", threadId) }).obj("thread")?.string("cwd")
            } catch (_: RpcException) {
                null // Some hosts can return history before directory metadata is available.
            }
        } else null
        return parseSubagentTranscript(
            turns = result.array("data"),
            cwd = cwd,
            nextCursor = result.string("nextCursor")?.takeIf(String::isNotBlank),
        )
    }

    suspend fun startTurn(
        threadId: String,
        text: String,
        cwd: String,
        model: String?,
        reasoningEffort: String?,
        serviceTier: String?,
        approvalPolicy: String,
        approvalsReviewer: String,
        permissionProfile: String?,
        collaborationMode: RemoteCollaborationMode?,
        mentions: List<ComposerMention> = emptyList(),
        attachments: List<ComposerImageAttachment> = emptyList(),
    ) {
        request(
            "turn/start",
            turnStartParams(
                threadId,
                text,
                cwd,
                model,
                reasoningEffort,
                serviceTier,
                approvalPolicy,
                approvalsReviewer,
                permissionProfile,
                collaborationMode,
                mentions,
                attachments,
            ),
        )
    }

    suspend fun steerTurn(
        threadId: String,
        expectedTurnId: String,
        text: String,
        mentions: List<ComposerMention> = emptyList(),
        attachments: List<ComposerImageAttachment> = emptyList(),
    ) {
        request(
            "turn/steer",
            turnSteerParams(threadId, expectedTurnId, text, mentions, attachments),
        )
    }

    suspend fun interruptTurn(threadId: String, turnId: String) {
        request("turn/interrupt", buildJsonObject {
            put("threadId", threadId)
            put("turnId", turnId)
        })
    }

    suspend fun respondToApproval(
        request: ApprovalRequest,
        decision: String,
        answers: Map<String, List<String>> = emptyMap(),
    ) {
        val result = approvalResult(request, decision, answers)
        check(approvals.remove(request.requestId, request)) { "The approval is no longer pending" }
        if (request.kind == ApprovalKind.UNKNOWN) {
            send(buildJsonObject {
                request.requestId.toLongOrNull()?.let { put("id", it) } ?: put("id", request.requestId)
                put("error", buildJsonObject {
                    put("code", -32601)
                    put("message", "Unsupported remote request")
                })
            })
        } else {
            respond(request.requestId, result)
        }
    }

    suspend fun request(method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        if (closed.get()) throw IOException("The remote connection is closed", failure.value)
        val id = requestId.getAndIncrement().toString()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        try {
            // Register before checking again so a concurrent close cannot strand this request.
            if (closed.get()) throw IOException("The remote connection is closed", failure.value)
            return withTimeout(requestTimeoutMillis) {
                send(buildJsonObject {
                    put("method", method)
                    put("id", id.toLong())
                    put("params", params)
                })
                deferred.await()
            }
        } catch (error: TimeoutCancellationException) {
            val failure = IOException("Remote request timed out; connection lost", error)
            fail(failure)
            throw failure
        } finally {
            pending.remove(id)
        }
    }

    /** Proves the app-server is responding, including when TCP has silently gone stale. */
    suspend fun checkHealth() {
        try {
            withTimeout(healthTimeoutMillis) { readAccount() }
        } catch (error: TimeoutCancellationException) {
            val failure = IOException("Remote app-server did not respond to the connection check", error)
            fail(failure)
            throw failure
        } catch (_: RpcException) {
            // A JSON-RPC error is also proof the remote reader is alive.
        }
    }

    private suspend fun notify(method: String, params: JsonObject) = send(buildJsonObject {
        put("method", method)
        put("params", params)
    })

    private suspend fun respond(id: String, result: JsonObject) = send(buildJsonObject {
        id.toLongOrNull()?.let { put("id", it) } ?: put("id", id)
        put("result", result)
    })

    private suspend fun send(message: JsonObject) = writeMutex.withLock {
        try {
            withContext(Dispatchers.IO) {
                transport.writeMessage(json.encodeToString(JsonObject.serializer(), message))
            }
        } catch (error: IOException) {
            fail(error)
            throw error
        }
    }

    private suspend fun readLoop() {
        try {
            val characterRate = InputRateLimit(64L * 1024 * 1024, "RPC traffic")
            val messageRate = InputRateLimit(100_000, "RPC messages")
            while (true) {
                val line = transport.readMessage() ?: break
                characterRate.consume(line.length.toLong())
                messageRate.consume()
                checkJsonDepth(line)
                if (line.isBlank()) continue
                val message = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                if (message == null) {
                    _events.emit(AppServerEvent.Diagnostic("Could not parse app-server output"))
                    continue
                }
                val id = message["id"]?.jsonPrimitive?.contentOrNull
                if (id != null && (message.containsKey("result") || message.containsKey("error"))) {
                    val deferred = pending.remove(id)
                    val error = message.obj("error")
                    if (error != null) {
                        deferred?.completeExceptionally(
                            RpcException(
                                error.string("message") ?: "RPC request failed",
                                error["code"]?.jsonPrimitive?.longOrNull?.toInt(),
                            ),
                        )
                    } else {
                        deferred?.complete(message.obj("result") ?: buildJsonObject {})
                    }
                    continue
                }
                val method = message.string("method") ?: continue
                val params = message.obj("params") ?: buildJsonObject {}
                if (id != null) handleServerRequest(id, method, params) else handleNotification(method, params)
            }
            fail(IOException("Remote app-server disconnected"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error)
        }
    }

    private suspend fun stderrLoop() {
        try {
            val characterRate = InputRateLimit(2L * 1024 * 1024, "Remote diagnostics")
            val lineRate = InputRateLimit(10_000, "Remote diagnostic lines")
            while (true) {
                val line = transport.errorReader.readLineBounded(16 * 1024) ?: break
                characterRate.consume(line.length.toLong() + 1)
                lineRate.consume()
                if (line.isNotBlank()) _events.emit(AppServerEvent.Diagnostic(line))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error)
        }
    }

    private suspend fun handleNotification(method: String, params: JsonObject) {
        when (method) {
            "rawResponseItem/completed" -> handleRawAgentMessage(params)
            "item/started", "item/completed" -> handleTimelineItem(params, completed = method == "item/completed")
            "item/agentMessage/delta" -> _events.emit(
                AppServerEvent.AgentDelta(
                    params.string("threadId"),
                    params.string("itemId").orEmpty(),
                    params.string("delta").orEmpty(),
                ),
            )
            "item/plan/delta" -> _events.emit(
                AppServerEvent.PlanDelta(
                    params.string("threadId"),
                    params.string("itemId").orEmpty(),
                    params.string("delta").orEmpty(),
                ),
            )
            "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> _events.emit(
                AppServerEvent.ReasoningDelta(
                    params.string("threadId"),
                    params.string("itemId").orEmpty(),
                    params.string("delta").orEmpty(),
                ),
            )
            "item/commandExecution/outputDelta" -> _events.emit(
                AppServerEvent.OutputDelta(
                    params.string("threadId"),
                    params.string("itemId").orEmpty(),
                    params.string("delta").orEmpty(),
                ),
            )
            "turn/diff/updated" -> Unit
            "turn/started" -> _events.emit(
                AppServerEvent.TurnRunning(
                    threadId = params.string("threadId"),
                    running = true,
                    turnId = params.obj("turn")?.string("id"),
                ),
            )
            "turn/completed" -> {
                val turn = params.obj("turn")
                val turnError = turn?.obj("error")?.string("message")
                val threadId = params.string("threadId")
                if (!turnError.isNullOrBlank()) _events.emit(AppServerEvent.Failure(turnError, threadId))
                _events.emit(AppServerEvent.TurnRunning(threadId, false, turn?.string("id")))
            }
            "account/updated" -> _events.emit(AppServerEvent.AccountChanged)
            "thread/started", "thread/status/changed", "thread/archived", "thread/deleted", "thread/closed",
            "thread/name/updated", "thread/unarchived" -> _events.emit(
                AppServerEvent.ThreadsChanged(
                    threadId = params.string("threadId") ?: params.obj("thread")?.string("id"),
                    removed = method == "thread/archived" || method == "thread/deleted",
                    restored = method == "thread/unarchived",
                    startedThread = if (method == "thread/started") {
                        params["thread"]?.let(::parseThread)?.takeIf { it.cwd.isNotBlank() }
                    } else null,
                ),
            )
            "skills/changed" -> _events.emit(AppServerEvent.SkillsChanged)
            "thread/goal/updated" -> {
                val goal = params["goal"]?.let(::parseThreadGoal) ?: return
                val threadId = params.string("threadId") ?: goal.threadId
                _events.emit(AppServerEvent.GoalUpdated(threadId, goal))
            }
            "thread/goal/cleared" -> params.string("threadId")?.let { threadId ->
                _events.emit(AppServerEvent.GoalCleared(threadId))
            }
            "thread/tokenUsage/updated" -> {
                val usage = params["tokenUsage"]?.let(::parseThreadTokenUsage) ?: return
                params.string("threadId")?.let { threadId ->
                    _events.emit(AppServerEvent.TokenUsageUpdated(threadId, usage))
                }
            }
            "account/rateLimits/updated" -> {
                params["rateLimits"]?.let(::parseRateLimits)?.let { rateLimits ->
                    _events.emit(AppServerEvent.RateLimitsUpdated(rateLimits))
                }
            }
            "thread/compacted" -> params.string("threadId")?.let { threadId ->
                _events.emit(AppServerEvent.ContextCompacted(threadId))
            }
            "mcpServer/oauthLogin/completed" -> _events.emit(
                AppServerEvent.McpLoginCompleted(
                    name = params.string("name").orEmpty(),
                    success = params.boolean("success"),
                    error = params.string("error"),
                ),
            )
            "thread/settings/updated" -> {
                val threadId = params.string("threadId") ?: return
                val settings = params.obj("threadSettings") ?: return
                _events.emit(
                    AppServerEvent.ThreadSettingsUpdated(
                        threadId = threadId,
                        settings = RemoteThreadSettingsSnapshot(
                            model = settings.string("model"),
                            reasoningEffort = settings.string("effort"),
                            serviceTier = settings.string("serviceTier"),
                            collaborationMode = settings.obj("collaborationMode")?.string("mode"),
                            permissionProfile = settings.obj("activePermissionProfile")?.string("id"),
                            approvalPolicy = settings.string("approvalPolicy"),
                            approvalsReviewer = settings.string("approvalsReviewer"),
                        ),
                    ),
                )
            }
            "account/login/completed" -> _events.emit(
                AppServerEvent.LoginCompleted(
                    success = params.boolean("success"),
                    error = params.string("error"),
                ),
            )
            "error" -> {
                val error = params.obj("error")
                _events.emit(
                    AppServerEvent.Failure(
                        error?.string("message") ?: "Codex turn failed",
                        params.string("threadId"),
                    ),
                )
            }
            "warning", "guardianWarning", "deprecationNotice", "configWarning" -> {
                val message = params.string("message") ?: params.obj("warning")?.string("message")
                if (!message.isNullOrBlank()) _events.emit(AppServerEvent.Warning(message))
            }
        }
    }

    private suspend fun handleTimelineItem(params: JsonObject, completed: Boolean) {
        val wireItem = params.obj("item") ?: return
        val item = parseTimelineItem(wireItem) ?: return
        val threadId = params.string("threadId")
        val turnId = params.string("turnId")
        if (item.kind == TimelineKind.FILE_CHANGE) {
            val key = Triple(threadId, turnId, item.id)
            approvalChanges.remove(key)
            val changes = (wireItem["changes"] as? JsonArray)?.toString()
            if (changes != null && changes.length <= MAX_APPROVAL_CHARS) approvalChanges[key] = changes
            while (approvalChanges.size > 32) approvalChanges.remove(approvalChanges.keys.first())
        }

        val status = item.status.ifBlank { if (completed) "completed" else "inProgress" }
        var messages = item.subagentMessages
        if (wireItem.string("type") == "subAgentActivity" && threadId != null && turnId != null) {
            val call = SubagentCall(threadId, turnId, item.id)
            val text = if (completed) pendingAgentMessages.remove(call) else pendingAgentMessages[call]
            val recipient = item.subagents.singleOrNull()?.address
            if (text != null && recipient != null) {
                messages = listOf(SubagentMessage(SubagentAddress(threadId), recipient, text))
            }
        }
        _events.emit(AppServerEvent.ItemUpsert(threadId, item.copy(status = status, subagentMessages = messages)))
    }

    private suspend fun handleRawAgentMessage(params: JsonObject) {
        val item = params.obj("item") ?: return
        val threadId = params.string("threadId") ?: return
        val turnId = params.string("turnId") ?: return
        val outgoing = parseOutgoingAgentMessage(item)
        if (outgoing != null) {
            val (callId, text) = outgoing
            pendingAgentMessages[SubagentCall(threadId, turnId, callId)] = text
            while (pendingAgentMessages.size > MAX_PENDING_AGENT_MESSAGES) {
                pendingAgentMessages.remove(pendingAgentMessages.keys.first())
            }
            return
        }
        val incoming = parseIncomingAgentMessage(item) ?: return
        val rawId = item.string("id") ?: "local-${nextAgentMessageId++}"
        val entry = TimelineItem(
            "agent-message:$turnId:$rawId", TimelineKind.TOOL, title = "Agent message", subagentMessages = listOf(incoming),
        )
        _events.emit(AppServerEvent.ItemUpsert(threadId, entry))
    }

    private suspend fun handleServerRequest(id: String, method: String, params: JsonObject) {
        val rawParams = params.toString()
        check(rawParams.length <= MAX_APPROVAL_CHARS) { "Remote approval exceeds the review size limit" }
        val request = when (method) {
            "item/commandExecution/requestApproval", "execCommandApproval" -> ApprovalRequest(
                requestId = id,
                kind = ApprovalKind.COMMAND,
                title = "Allow command execution?",
                detail = params.string("command") ?: params.string("reason") ?: "Remote Codex is requesting permission to run a command",
                rawMethod = method,
                rawParams = rawParams,
            )
            "item/fileChange/requestApproval", "applyPatchApproval" -> ApprovalRequest(
                requestId = id,
                kind = ApprovalKind.FILE_CHANGE,
                title = "Allow file changes?",
                detail = params.string("reason") ?: params.string("grantRoot") ?: "Remote Codex is requesting permission to write to the project",
                rawMethod = method,
                rawParams = rawParams,
                rawFileChanges = approvalChanges.remove(
                    Triple(params.string("threadId"), params.string("turnId"), params.string("itemId").orEmpty()),
                ),
            )
            "item/permissions/requestApproval" -> ApprovalRequest(
                requestId = id,
                kind = ApprovalKind.PERMISSION,
                title = "Allow additional permissions?",
                detail = params.string("reason") ?: "Remote Codex is requesting additional file or network permissions",
                rawMethod = method,
                rawParams = rawParams,
            )
            "item/tool/requestUserInput" -> {
                val questions = params.array("questions").mapNotNull { element ->
                    val question = element.asObject() ?: return@mapNotNull null
                    val questionId = question.string("id") ?: return@mapNotNull null
                    ApprovalQuestion(
                        id = questionId,
                        header = question.string("header").orEmpty(),
                        question = question.string("question") ?: "Enter a response",
                        options = question.array("options").mapNotNull { it.asObject()?.string("label") },
                    )
                }
                ApprovalRequest(
                    requestId = id,
                    kind = ApprovalKind.USER_INPUT,
                    title = questions.firstOrNull()?.header?.ifBlank { null } ?: "Codex needs your input",
                    detail = questions.firstOrNull()?.question ?: "Enter a response",
                    rawMethod = method,
                    rawParams = rawParams,
                    questions = questions,
                )
            }
            else -> ApprovalRequest(id, ApprovalKind.UNKNOWN, "Remote request", method, method, rawParams)
        }
        check(approvals.size < 32 && approvals.putIfAbsent(id, request) == null) {
            "Too many pending or duplicate remote approval requests"
        }
        _events.emit(AppServerEvent.Approval(params.string("threadId"), request))
    }

    companion object {
        internal fun initializeParams(): JsonObject = buildJsonObject {
            put("clientInfo", buildJsonObject {
                put("name", "codex_remote_android")
                put("title", "Codex Remote for Android")
                put("version", BuildConfig.VERSION_NAME)
            })
            put("capabilities", buildJsonObject {
                put("experimentalApi", true)
                put("requestAttestation", false)
            })
        }

        internal fun threadResumeParams(
            threadId: String,
            cwd: String,
            paginated: Boolean,
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            if (cwd.isNotBlank()) put("cwd", cwd)
            if (paginated) {
                put("excludeTurns", true)
                put("initialTurnsPage", buildJsonObject {
                    put("limit", THREAD_HISTORY_PAGE_SIZE)
                    put("sortDirection", "desc")
                    put("itemsView", "full")
                })
            }
        }

        internal fun threadTurnsListParams(threadId: String, cursor: String?): JsonObject = buildJsonObject {
            put("threadId", threadId)
            if (cursor != null) put("cursor", cursor)
            put("limit", THREAD_HISTORY_PAGE_SIZE)
            put("sortDirection", "desc")
            put("itemsView", "full")
        }

        internal fun parseTurnsTimeline(
            turns: List<JsonElement>,
            descending: Boolean = true,
        ): List<TimelineItem> = (if (descending) turns.asReversed() else turns)
            .flatMap { it.asObject()?.array("items").orEmpty() }
            .mapNotNull(::parseTimelineItem)

        private fun parseSubagentTranscript(
            turns: List<JsonElement>,
            cwd: String?,
            nextCursor: String? = null,
            descending: Boolean = true,
        ) = SubagentTranscript(
            history = RemoteThreadHistoryPage(parseTurnsTimeline(turns, descending), nextCursor),
            isRunning = turns.any { it.asObject()?.string("status") == "inProgress" },
            cwd = cwd,
        )

        internal fun checkedNextHistoryCursor(
            returnedCursor: String?,
            consumedCursors: Set<String>,
        ): String? {
            val cursor = returnedCursor?.takeIf(String::isNotBlank) ?: return null
            if (cursor in consumedCursors) {
                throw HistoryPaginationException("The remote host returned a repeated history cursor. Loading has stopped.")
            }
            if (consumedCursors.size >= 100) {
                throw HistoryPaginationException("The 100-page history limit has been reached.")
            }
            return cursor
        }

        internal fun threadListParams(
            cursor: String?,
            archived: Boolean = false,
            useStateDbOnly: Boolean = true,
        ): JsonObject = buildJsonObject {
            put("limit", if (cursor == null) THREAD_INITIAL_PAGE_SIZE else THREAD_PAGE_SIZE)
            if (useStateDbOnly) put("useStateDbOnly", true)
            put("sortKey", "updated_at")
            put("sortDirection", "desc")
            put("archived", archived)
            // Desktop passes an empty filter so app-server includes every interactive source.
            put("sourceKinds", buildJsonArray {})
            if (!cursor.isNullOrBlank()) put("cursor", cursor)
        }

        internal fun threadStartParams(
            cwd: String,
            model: String?,
            serviceTier: String? = null,
            approvalPolicy: String,
            approvalsReviewer: String = "user",
            permissionProfile: String? = null,
        ): JsonObject = buildJsonObject {
            put("cwd", cwd)
            put("approvalPolicy", approvalPolicy)
            put("approvalsReviewer", approvalsReviewer)
            if (permissionProfile.isNullOrBlank()) {
                put("sandbox", if (approvalPolicy == "never") "danger-full-access" else "workspace-write")
            }
            else put("permissions", permissionProfile)
            if (!model.isNullOrBlank()) put("model", model)
            if (!serviceTier.isNullOrBlank()) put("serviceTier", serviceTier)
        }

        internal fun threadSetNameParams(threadId: String, name: String): JsonObject = buildJsonObject {
            put("threadId", threadId)
            put("name", name)
        }

        internal fun threadArchiveParams(threadId: String): JsonObject = buildJsonObject {
            put("threadId", threadId)
        }

        internal fun threadMutationParams(threadId: String): JsonObject = buildJsonObject {
            put("threadId", threadId)
        }

        internal fun feedbackUploadParams(
            classification: String,
            reason: String,
        ): JsonObject = buildJsonObject {
            put("classification", classification)
            reason.trim().takeIf(String::isNotEmpty)?.let { put("reason", it) }
            put("includeLogs", false)
            put("tags", buildJsonObject { put("client", "codex_remote_android") })
        }

        internal fun threadGoalGetParams(threadId: String): JsonObject = buildJsonObject {
            put("threadId", threadId)
        }

        internal fun threadGoalSetParams(
            threadId: String,
            objective: String? = null,
            status: ThreadGoalStatus? = null,
            tokenBudget: Long? = null,
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            objective?.let { put("objective", it) }
            status?.let { put("status", it.wireValue()) }
            tokenBudget?.let { put("tokenBudget", it) }
        }

        internal fun threadGoalClearParams(threadId: String): JsonObject = buildJsonObject {
            put("threadId", threadId)
        }

        internal fun threadForkParams(
            threadId: String,
            cwd: String,
            model: String?,
            serviceTier: String? = null,
            approvalPolicy: String,
            approvalsReviewer: String = "user",
            permissionProfile: String? = null,
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            if (cwd.isNotBlank()) put("cwd", cwd)
            if (!model.isNullOrBlank()) put("model", model)
            if (!serviceTier.isNullOrBlank()) put("serviceTier", serviceTier)
            put("approvalPolicy", approvalPolicy)
            put("approvalsReviewer", approvalsReviewer)
            if (permissionProfile.isNullOrBlank()) {
                put("sandbox", if (approvalPolicy == "never") "danger-full-access" else "workspace-write")
            }
            else put("permissions", permissionProfile)
            put("ephemeral", false)
        }

        internal fun reviewStartParams(
            threadId: String,
            targetKind: ReviewTargetKind,
            targetValue: String,
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            put("delivery", "inline")
            put("target", buildJsonObject {
                when (targetKind) {
                    ReviewTargetKind.UNCOMMITTED_CHANGES -> put("type", "uncommittedChanges")
                    ReviewTargetKind.BASE_BRANCH -> {
                        put("type", "baseBranch")
                        put("branch", targetValue.trim())
                    }
                    ReviewTargetKind.CUSTOM -> {
                        put("type", "custom")
                        put("instructions", targetValue.trim())
                    }
                }
            })
        }

        internal fun skillsListParams(cwds: List<String>, forceReload: Boolean): JsonObject = buildJsonObject {
            if (cwds.isNotEmpty()) {
                put("cwds", buildJsonArray { cwds.distinct().forEach { add(JsonPrimitive(it)) } })
            }
            if (forceReload) put("forceReload", true)
        }

        internal fun pluginInstalledParams(cwds: List<String>): JsonObject = buildJsonObject {
            if (cwds.isNotEmpty()) {
                put("cwds", buildJsonArray { cwds.distinct().forEach { add(JsonPrimitive(it)) } })
            }
        }

        internal fun turnStartParams(
            threadId: String,
            text: String,
            cwd: String,
            model: String?,
            reasoningEffort: String?,
            serviceTier: String? = null,
            approvalPolicy: String,
            approvalsReviewer: String = "user",
            permissionProfile: String? = null,
            collaborationMode: RemoteCollaborationMode? = null,
            mentions: List<ComposerMention>,
            attachments: List<ComposerImageAttachment> = emptyList(),
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            if (cwd.isNotBlank()) put("cwd", cwd)
            put("approvalPolicy", approvalPolicy)
            put("approvalsReviewer", approvalsReviewer)
            if (!permissionProfile.isNullOrBlank()) {
                put("permissions", permissionProfile)
            } else if (approvalPolicy == "never") {
                put("sandboxPolicy", buildJsonObject { put("type", "dangerFullAccess") })
            }
            if (!model.isNullOrBlank()) put("model", model)
            if (!reasoningEffort.isNullOrBlank()) put("effort", reasoningEffort)
            if (!serviceTier.isNullOrBlank()) put("serviceTier", serviceTier)
            if (collaborationMode != null && !model.isNullOrBlank()) {
                put("collaborationMode", collaborationModeParam(collaborationMode, model, reasoningEffort))
            }
            put("input", userInputs(text, mentions, attachments))
        }

        internal fun turnSteerParams(
            threadId: String,
            expectedTurnId: String,
            text: String,
            mentions: List<ComposerMention>,
            attachments: List<ComposerImageAttachment>,
        ): JsonObject = buildJsonObject {
            put("threadId", threadId)
            put("expectedTurnId", expectedTurnId)
            put("input", userInputs(text, mentions, attachments))
        }

        private fun userInputs(
            text: String,
            mentions: List<ComposerMention>,
            attachments: List<ComposerImageAttachment>,
        ): JsonArray = buildJsonArray {
            if (text.isNotBlank()) {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                    put("text_elements", buildJsonArray {})
                })
            }
            attachments.distinctBy { it.id }.forEach { attachment ->
                add(buildJsonObject {
                    put("type", "image")
                    put("url", attachment.dataUrl)
                })
            }
            mentions.distinctBy { "${it.kind}:${it.path}" }.forEach { mention ->
                add(buildJsonObject {
                    put("type", if (mention.kind == ComposerMentionKind.SKILL) "skill" else "mention")
                    put("name", mention.name)
                    put("path", mention.path)
                })
            }
        }

        private fun collaborationModeParam(
            collaborationMode: RemoteCollaborationMode,
            model: String,
            reasoningEffort: String?,
        ): JsonObject = buildJsonObject {
            put("mode", collaborationMode.mode)
            put("settings", buildJsonObject {
                put("model", collaborationMode.model ?: model)
                val effort = collaborationMode.reasoningEffort ?: reasoningEffort
                if (effort == null) put("reasoning_effort", JsonNull) else put("reasoning_effort", effort)
                put("developer_instructions", JsonNull)
            })
        }

        internal fun parseModel(element: JsonElement): RemoteModel? {
            val model = element.asObject() ?: return null
            val id = model.string("model") ?: model.string("id") ?: return null
            val serviceTiers = model.array("serviceTiers").mapNotNull { tierElement ->
                val tier = tierElement.asObject() ?: return@mapNotNull null
                val tierId = tier.string("id") ?: return@mapNotNull null
                com.codex.remote.domain.RemoteServiceTier(
                    id = tierId,
                    name = tier.string("name") ?: tierId,
                    description = tier.string("description").orEmpty(),
                )
            }.ifEmpty {
                model.array("additionalSpeedTiers").mapNotNull { tier ->
                    tier.jsonPrimitive.contentOrNull?.let {
                        com.codex.remote.domain.RemoteServiceTier(it, it, "")
                    }
                }
            }
            return RemoteModel(
                id = id,
                displayName = model.string("displayName") ?: id,
                description = model.string("description").orEmpty(),
                isDefault = model.boolean("isDefault"),
                hidden = model.boolean("hidden"),
                supportedReasoningEfforts = model.array("supportedReasoningEfforts").mapNotNull { option ->
                    val item = option.asObject() ?: return@mapNotNull null
                    val value = item.string("reasoningEffort") ?: return@mapNotNull null
                    ReasoningEffortOption(value = value, description = item.string("description").orEmpty())
                },
                defaultReasoningEffort = model.string("defaultReasoningEffort"),
                inputModalities = model.array("inputModalities")
                    .mapNotNullTo(linkedSetOf()) { it.jsonPrimitive.contentOrNull },
                serviceTiers = serviceTiers,
                defaultServiceTier = model.string("defaultServiceTier"),
            )
        }

        internal fun parseCollaborationMode(element: JsonElement): RemoteCollaborationMode? {
            val mode = element.asObject() ?: return null
            val wireMode = mode.string("mode") ?: return null
            return RemoteCollaborationMode(
                name = mode.string("name") ?: wireMode,
                mode = wireMode,
                model = mode.string("model"),
                reasoningEffort = mode.string("reasoning_effort") ?: mode.string("reasoningEffort"),
            )
        }

        internal fun parsePermissionProfile(element: JsonElement): RemotePermissionProfile? {
            val profile = element.asObject() ?: return null
            val id = profile.string("id") ?: return null
            return RemotePermissionProfile(
                id = id,
                description = profile.string("description").orEmpty(),
                allowed = profile.booleanOrDefault("allowed", true),
            )
        }

        internal fun parseAccount(result: JsonObject): RemoteAccount {
            val account = result.obj("account")
            return RemoteAccount(
                type = account?.string("type"),
                email = account?.string("email"),
                planType = account?.string("planType"),
                requiresOpenaiAuth = result.boolean("requiresOpenaiAuth"),
            )
        }

        internal fun parseThreadGoal(element: JsonElement): ThreadGoal? {
            val goal = element.asObject() ?: return null
            val threadId = goal.string("threadId") ?: return null
            val objective = goal.string("objective") ?: return null
            val status = goal.string("status")?.toThreadGoalStatus() ?: return null
            return ThreadGoal(
                threadId = threadId,
                objective = objective,
                status = status,
                tokenBudget = goal["tokenBudget"]?.jsonPrimitive?.longOrNull,
                tokensUsed = goal["tokensUsed"]?.jsonPrimitive?.longOrNull ?: 0,
                timeUsedSeconds = goal["timeUsedSeconds"]?.jsonPrimitive?.longOrNull ?: 0,
                createdAt = goal["createdAt"]?.jsonPrimitive?.longOrNull ?: 0,
                updatedAt = goal["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }

        internal fun parseMcpServerStatus(element: JsonElement): RemoteMcpServerStatus? {
            val status = element.asObject() ?: return null
            val name = status.string("name") ?: return null
            return RemoteMcpServerStatus(
                name = name,
                authStatus = status.string("authStatus").orEmpty(),
                toolCount = status.obj("tools")?.size ?: 0,
                resourceCount = status.array("resources").size + status.array("resourceTemplates").size,
            )
        }

        internal fun parseRateLimits(element: JsonElement): RemoteRateLimits? {
            val limits = element.asObject() ?: return null
            val credits = limits.obj("credits")
            return RemoteRateLimits(
                limitName = limits.string("limitName"),
                planType = limits.string("planType"),
                primary = limits["primary"]?.let(::parseRateLimitWindow),
                secondary = limits["secondary"]?.let(::parseRateLimitWindow),
                creditsBalance = credits?.string("balance"),
                creditsUnlimited = credits?.boolean("unlimited") ?: false,
            )
        }

        internal fun parseThreadTokenUsage(element: JsonElement): RemoteThreadTokenUsage? {
            val usage = element.asObject() ?: return null
            val total = usage.obj("total") ?: return null
            return RemoteThreadTokenUsage(
                totalTokens = total["totalTokens"]?.jsonPrimitive?.longOrNull ?: 0,
                inputTokens = total["inputTokens"]?.jsonPrimitive?.longOrNull ?: 0,
                outputTokens = total["outputTokens"]?.jsonPrimitive?.longOrNull ?: 0,
                modelContextWindow = usage["modelContextWindow"]?.jsonPrimitive?.longOrNull,
            )
        }

        private fun parseRateLimitWindow(element: JsonElement): RateLimitWindowSnapshot? {
            val window = element.asObject() ?: return null
            return RateLimitWindowSnapshot(
                usedPercent = window["usedPercent"]?.jsonPrimitive?.doubleOrNull ?: return null,
                windowDurationMinutes = window["windowDurationMins"]?.jsonPrimitive?.longOrNull,
                resetsAt = window["resetsAt"]?.jsonPrimitive?.longOrNull,
            )
        }

        internal fun parseSkill(element: JsonElement, cwd: String): RemoteSkill? {
            val skill = element.asObject() ?: return null
            val name = skill.string("name") ?: return null
            val path = skill.string("path") ?: return null
            val interfaceData = skill.obj("interface")
            return RemoteSkill(
                name = name,
                displayName = interfaceData?.string("displayName") ?: name,
                description = interfaceData?.string("shortDescription")
                    ?: skill.string("shortDescription")
                    ?: skill.string("description").orEmpty(),
                path = path,
                enabled = skill.booleanOrDefault("enabled", true),
                cwds = setOf(cwd),
            )
        }

        internal fun parsePlugin(element: JsonElement, marketplace: String): RemotePlugin? {
            val plugin = element.asObject() ?: return null
            val id = plugin.string("id") ?: return null
            val name = plugin.string("name") ?: id.substringBefore('@')
            val interfaceData = plugin.obj("interface")
            val available = plugin.string("availability")?.equals("DISABLED_BY_ADMIN", ignoreCase = true) != true
            return RemotePlugin(
                id = id,
                name = name,
                displayName = interfaceData?.string("displayName") ?: name,
                description = interfaceData?.string("shortDescription").orEmpty(),
                marketplace = marketplace,
                mentionPath = "plugin://$id",
                enabled = plugin.booleanOrDefault("installed", true) &&
                    plugin.booleanOrDefault("enabled", true) && available,
            )
        }

        internal fun parseTimelineItem(element: JsonElement): TimelineItem? {
            val item = element.asObject() ?: return null
            val type = item.string("type") ?: return null
            val id = item.string("id") ?: "$type-${item.hashCode()}"
            return when (type) {
                "userMessage" -> TimelineItem(
                    id,
                    TimelineKind.USER,
                    body = item.array("content").mapNotNull { contentElement ->
                        val content = contentElement.asObject() ?: return@mapNotNull null
                        when (content.string("type")) {
                            "text" -> content.string("text")
                            "image", "localImage" -> "[Image]"
                            "audio", "localAudio" -> "[Audio]"
                            "skill", "mention" -> content.string("name")?.let { "\$$it" }
                            else -> null
                        }
                    }.joinToString("\n"),
                    isGoal = item.boolean("goal"),
                )
                "agentMessage" -> TimelineItem(id, TimelineKind.AGENT, body = item.string("text").orEmpty())
                "reasoning" -> TimelineItem(
                    id,
                    TimelineKind.REASONING,
                    title = "Thinking",
                    body = (item.array("summary").ifEmpty { item.array("content") })
                        .joinToString("\n") { it.jsonPrimitive.contentOrNull.orEmpty() },
                )
                "plan" -> TimelineItem(id, TimelineKind.PLAN, title = "Plan", body = item.string("text").orEmpty())
                "commandExecution" -> TimelineItem(
                    id,
                    TimelineKind.COMMAND,
                    title = item.string("command").orEmpty(),
                    body = item.string("aggregatedOutput").orEmpty(),
                    status = item.string("status").orEmpty(),
                )
                "fileChange" -> {
                    val changes = item.array("changes").mapNotNull { changeElement ->
                        val change = changeElement.asObject() ?: return@mapNotNull null
                        val path = change.string("path")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        val kind = change.obj("kind")?.string("type")
                            ?: change.string("kind")
                            ?: "update"
                        FileChangeSummary(
                            path = path,
                            kind = kind,
                            diff = change.string("diff").orEmpty(),
                        )
                    }
                    TimelineItem(
                        id,
                        TimelineKind.FILE_CHANGE,
                        title = changes.joinToString(", ") { it.path },
                        status = item.string("status").orEmpty(),
                        fileChanges = changes,
                    )
                }
                "mcpToolCall", "dynamicToolCall" -> TimelineItem(
                    id,
                    TimelineKind.TOOL,
                    title = item.string("tool") ?: type,
                    body = item["arguments"]?.toString()
                        ?: item.string("prompt")
                        ?: item["result"]?.toString().orEmpty(),
                    status = item.string("status").orEmpty(),
                )
                "collabAgentToolCall" -> parseCollaborationItem(id, item)
                "subAgentActivity" -> {
                    val activity = item.string("kind").orEmpty()
                    val path = item.string("agentPath").orEmpty()
                    val agentId = item.string("agentThreadId").orEmpty()
                    val status = when (activity) {
                        "started" -> "running"
                        "interacted" -> "interacted"
                        "interrupted" -> "interrupted"
                        "completed" -> "completed"
                        else -> null
                    }
                    val agents = if (agentId.isBlank()) emptyList() else listOf(
                        Subagent(agentId, status = status, path = path.takeIf(String::isNotBlank)),
                    )
                    TimelineItem(id, TimelineKind.TOOL, title = "Sub-agent $activity", subagents = agents)
                }
                "webSearch" -> TimelineItem(
                    id,
                    TimelineKind.TOOL,
                    title = "Web search",
                    body = item.string("query").orEmpty(),
                )
                "imageView" -> TimelineItem(
                    id,
                    TimelineKind.TOOL,
                    title = "Viewed image",
                    body = item.string("path").orEmpty(),
                )
                "imageGeneration" -> TimelineItem(
                    id,
                    TimelineKind.TOOL,
                    title = "Image generation",
                    body = item.string("savedPath") ?: item.string("revisedPrompt").orEmpty(),
                    status = item.string("status").orEmpty(),
                )
                "enteredReviewMode", "exitedReviewMode" -> TimelineItem(
                    id,
                    TimelineKind.REVIEW,
                    title = if (type == "enteredReviewMode") "Code review started" else "Code review completed",
                    body = item.string("review").orEmpty(),
                )
                "contextCompaction" -> TimelineItem(
                    id,
                    TimelineKind.COMPACTION,
                    title = "Context compacted",
                )
                "hookPrompt" -> TimelineItem(id, TimelineKind.TOOL, title = "Hook", body = "Prompt context added")
                "sleep" -> TimelineItem(id, TimelineKind.TOOL, title = "Wait", body = "Codex waited before continuing")
                else -> null
            }
        }

        private fun parseCollaborationItem(id: String, item: JsonObject): TimelineItem {
            val states = item.obj("agentsStates")
            val receivers = item.array("receiverThreadIds").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val senderId = item.string("senderThreadId")
            val sender = senderId?.let { SubagentAddress(threadId = it) }
            val agents = (receivers + states?.keys.orEmpty()).distinct()
                .filter { it.isNotBlank() && it != senderId }
                .map { agentId -> Subagent(agentId, status = states?.obj(agentId)?.string("status")) }
            val prompt = item.string("prompt")
            val messages = buildList {
                if (!prompt.isNullOrBlank() && sender != null) {
                    add(SubagentMessage(sender, agents.singleOrNull()?.address, prompt))
                }
                for (agent in agents) {
                    val reply = states?.obj(agent.threadId)?.string("message")?.takeIf(String::isNotBlank) ?: continue
                    add(SubagentMessage(agent.address, sender, reply))
                }
            }
            val title = when (val tool = item.string("tool")) {
                "spawnAgent" -> "Sub-agent started"
                "sendInput" -> "Sub-agent interacted"
                "wait" -> "Waited for sub-agents"
                "closeAgent" -> "Sub-agent closed"
                "resumeAgent" -> "Sub-agent resumed"
                else -> tool ?: "Sub-agent tool"
            }
            val body = if (messages.isEmpty()) prompt ?: item["result"]?.toString().orEmpty() else ""
            return TimelineItem(
                id, TimelineKind.TOOL, title = title, body = body,
                status = item.string("status").orEmpty(),
                subagents = agents,
                subagentMessages = messages,
            )
        }

        internal fun parseOutgoingAgentMessage(item: JsonObject): Pair<String, String>? {
            if (item.string("type") != "function_call" || item.string("namespace") != "collaboration") return null
            when (item.string("name")) {
                "spawn_agent", "send_message", "followup_task" -> Unit
                else -> return null
            }
            // Codex marks a direct plaintext call with an explicit, empty array.
            val encryptedArguments = item["encrypted_function_args"] as? JsonArray ?: return null
            if (encryptedArguments.isNotEmpty()) return null
            val callId = item.string("call_id") ?: return null
            val arguments = item.string("arguments") ?: return null
            if (arguments.length > MAX_AGENT_ARGUMENT_CHARS) return null
            val text = runCatching {
                checkJsonDepth(arguments)
                Json.parseToJsonElement(arguments).jsonObject.string("message")?.takeIf(String::isNotBlank)
            }.getOrNull() ?: return null
            return callId to text
        }

        internal fun parseIncomingAgentMessage(item: JsonObject): SubagentMessage? {
            if (item.string("type") != "agent_message") return null
            val author = item.string("author") ?: return null
            val recipient = item.string("recipient") ?: return null
            val parts = item.array("content").map { part ->
                val content = part.asObject() ?: return null
                // Encrypted messages can include a plaintext envelope alongside the ciphertext.
                if (content.string("type") != "input_text") return null
                content.string("text") ?: return null
            }
            val text = parts.joinToString("\n")
            val type = text.substringBefore('\n').removePrefix("Message Type: ")
            val payload = when (type) {
                "MESSAGE", "NEW_TASK", "FINAL_ANSWER" ->
                    text.removePrefix("Message Type: $type\nTask name: $recipient\nSender: $author\nPayload:\n")
                else -> text
            }
            if (payload.isBlank()) return null
            return SubagentMessage(SubagentAddress(path = author), SubagentAddress(path = recipient), payload)
        }

        internal fun parseThread(element: JsonElement): RemoteThread? {
            val item = element.asObject() ?: return null
            val id = item.string("id") ?: return null
            val source = item.obj("source")
            val spawn = (source?.obj("subAgent") ?: source?.obj("subagent"))
                ?.let { it.obj("thread_spawn") ?: it.obj("threadSpawn") }
            return RemoteThread(
                id = id,
                title = item.string("name") ?: item.string("preview")?.take(80).orEmpty().ifBlank { "New task" },
                cwd = item.string("cwd").orEmpty(),
                updatedAt = item["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0,
                isPinned = item.boolean("isPinned"),
                parentThreadId = item.string("parentThreadId") ?: spawn?.string("parent_thread_id") ?: spawn?.string("parentThreadId"),
                agentName = (item.string("agentNickname") ?: spawn?.string("agent_nickname"))?.takeIf(String::isNotBlank),
                agentPath = (spawn?.string("agent_path") ?: spawn?.string("agentPath"))?.takeIf(String::isNotBlank),
                status = when (val status = item["status"]) {
                    is JsonPrimitive -> status.contentOrNull.orEmpty()
                    is JsonObject -> status.string("type") ?: status.keys.firstOrNull().orEmpty()
                    else -> ""
                },
            )
        }
    }

    private fun fail(error: Throwable) = terminate(error)

    override fun close() = terminate(null)

    private fun terminate(error: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        _failure.value = error
        val reason = IOException("Remote connection closed", error)
        pending.values.forEach { it.completeExceptionally(reason) }
        pending.clear()
        approvals.clear()
        scope.cancel()
        transport.close()
    }
}

internal data class ThreadPage(
    val threads: List<RemoteThread>,
    val nextCursor: String?,
)

internal data class ModelPage(
    val models: List<RemoteModel>,
    val nextCursor: String?,
)

internal suspend fun collectAllThreadPages(
    onPage: (List<RemoteThread>) -> Unit = {},
    loadPage: suspend (cursor: String?) -> ThreadPage,
): List<RemoteThread> {
    val threadsById = linkedMapOf<String, RemoteThread>()
    val usedCursors = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = loadPage(cursor)
        onPage(page.threads)
        page.threads.forEach { thread ->
            val current = threadsById[thread.id]
            if (current == null || thread.updatedAt >= current.updatedAt) threadsById[thread.id] = thread
        }
        cursor = page.nextCursor?.takeIf(String::isNotBlank)
        if (cursor != null && (!usedCursors.add(cursor) || usedCursors.size >= 100)) {
            throw RpcException("thread/list returned a repeated cursor or exceeded the 100-page limit")
        }
    } while (cursor != null)
    return threadsById.values.sortedWith(compareByDescending<RemoteThread> { it.updatedAt }.thenBy { it.id })
}

internal suspend fun collectAllModelPages(
    loadPage: suspend (cursor: String?) -> ModelPage,
): List<RemoteModel> {
    val modelsById = linkedMapOf<String, RemoteModel>()
    val usedCursors = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = loadPage(cursor)
        page.models.forEach { model -> modelsById[model.id] = model }
        cursor = page.nextCursor?.takeIf(String::isNotBlank)
        if (cursor != null && (!usedCursors.add(cursor) || usedCursors.size >= 100)) {
            throw RpcException("model/list returned a repeated cursor or exceeded the 100-page limit")
        }
    } while (cursor != null)
    return modelsById.values.toList()
}

private const val THREAD_PAGE_SIZE = 100
private const val THREAD_INITIAL_PAGE_SIZE = 20
private const val MODEL_PAGE_SIZE = 100
private const val MCP_STATUS_PAGE_SIZE = 100
private const val PERMISSION_PROFILE_PAGE_SIZE = 100
private const val MAX_PENDING_AGENT_MESSAGES = 32
private const val MAX_AGENT_ARGUMENT_CHARS = 256 * 1024
internal const val THREAD_HISTORY_PAGE_SIZE = 5

private fun RpcException.isStateDbListingUnavailable(): Boolean =
    code == -32602 || message.orEmpty().let {
        it.contains("useStateDbOnly", ignoreCase = true) ||
            Regex("state[ _-]?db (?:is )?(?:unavailable|disabled|not available)", RegexOption.IGNORE_CASE).containsMatchIn(it)
    }

private fun RpcException.isThreadNotLoaded(threadId: String): Boolean {
    val id = Regex.escape(threadId)
    val message = message.orEmpty().trim()
    return listOf(
        "(?:thread|conversation)(?: id)? not found: ?['\"]?$id['\"]?",
        "(?:thread|conversation)(?: with)?(?: id)? ['\"]?$id['\"]? (?:was )?not found",
        "no (?:thread|conversation) found with id:? ?['\"]?$id['\"]?",
    ).any { Regex(it, RegexOption.IGNORE_CASE).matches(message) }
}

private fun RpcException.isHistoryPaginationUnavailable(): Boolean {
    if (code == -32601 || code == -32602) return true
    return message.orEmpty().let { message ->
        message.contains("unknown field", ignoreCase = true) ||
            message.contains("invalid params", ignoreCase = true) ||
            message.contains("initialTurnsPage", ignoreCase = true) ||
            message.contains("excludeTurns", ignoreCase = true) ||
            message.contains("experimental", ignoreCase = true) &&
            message.contains("not supported", ignoreCase = true)
    }
}

private fun JsonElement.asObject(): JsonObject? = this as? JsonObject
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.boolean(key: String): Boolean = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
private fun JsonObject.booleanOrDefault(key: String, default: Boolean): Boolean =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: default

private fun ThreadGoalStatus.wireValue(): String = when (this) {
    ThreadGoalStatus.ACTIVE -> "active"
    ThreadGoalStatus.PAUSED -> "paused"
    ThreadGoalStatus.BLOCKED -> "blocked"
    ThreadGoalStatus.USAGE_LIMITED -> "usageLimited"
    ThreadGoalStatus.BUDGET_LIMITED -> "budgetLimited"
    ThreadGoalStatus.COMPLETE -> "complete"
}

private fun String.toThreadGoalStatus(): ThreadGoalStatus? = when (lowercase().replace("_", "").replace("-", "")) {
    "active" -> ThreadGoalStatus.ACTIVE
    "paused" -> ThreadGoalStatus.PAUSED
    "blocked" -> ThreadGoalStatus.BLOCKED
    "usagelimited" -> ThreadGoalStatus.USAGE_LIMITED
    "budgetlimited" -> ThreadGoalStatus.BUDGET_LIMITED
    "complete" -> ThreadGoalStatus.COMPLETE
    else -> null
}
