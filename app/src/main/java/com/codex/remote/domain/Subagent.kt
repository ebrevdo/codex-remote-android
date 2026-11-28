package com.codex.remote.domain

data class Subagent(
    val threadId: String,
    val name: String? = null,
    val status: String? = null,
    val cwd: String? = null,
) {
    val displayName: String get() = name ?: "Agent ${threadId.takeLast(8)}"

    internal fun withDetails(update: Subagent) = copy(
        name = update.name ?: name,
        status = update.status ?: status,
        cwd = update.cwd ?: cwd,
    )
}

data class SubagentTranscript(
    val history: RemoteThreadHistoryPage,
    val isRunning: Boolean,
    val cwd: String? = null,
)

class SubagentReader(
    val list: suspend (mainId: String) -> List<Subagent>,
    val read: suspend (threadId: String, includeDirectory: Boolean) -> SubagentTranscript,
    val readOlder: suspend (threadId: String, cursor: String) -> RemoteThreadHistoryPage,
)

/** Protocol events are ordered oldest first and can update only some fields. */
internal fun List<TimelineItem>.observedSubagents(mainId: String): List<Subagent> {
    val agents = linkedMapOf<String, Subagent>()
    for (item in this) {
        for (agent in item.subagents) {
            if (agent.threadId == mainId) continue
            agents[agent.threadId] = agents[agent.threadId]?.withDetails(agent) ?: agent
        }
    }
    return agents.values.toList()
}

/** Listed names take precedence. Conversation events can supply newer status. */
internal fun mergeSubagentList(listed: List<Subagent>, observed: List<Subagent>): Map<String, Subagent> {
    val agents = listed.associateByTo(linkedMapOf(), Subagent::threadId)
    for (update in observed) {
        val previous = agents[update.threadId]
        agents[update.threadId] = if (previous == null) update else previous.withDetails(
            update.copy(name = previous.name ?: update.name),
        )
    }
    return agents
}

/** Keep only verified descendants if a remote server ignores the ancestry filter. */
internal fun List<RemoteThread>.descendantsOf(rootId: String): List<RemoteThread> {
    val children = groupBy(RemoteThread::parentThreadId)
    val queue = ArrayDeque<String>()
    val seen = mutableSetOf(rootId)
    queue.add(rootId)
    return buildList {
        while (queue.isNotEmpty()) {
            for (child in children[queue.removeFirst()].orEmpty()) {
                if (seen.add(child.id)) {
                    add(child)
                    queue.add(child.id)
                }
            }
        }
    }
}

/** The newest page has the authoritative item order within its turns. */
internal fun mergeSubagentSnapshot(cached: List<TimelineItem>, latest: List<TimelineItem>): List<TimelineItem> {
    if (latest.isEmpty()) return cached
    val latestIds = latest.mapTo(mutableSetOf(), TimelineItem::id)
    val prefix = cached.takeWhile { it.id !in latestIds }
    return prefix + latest
}
