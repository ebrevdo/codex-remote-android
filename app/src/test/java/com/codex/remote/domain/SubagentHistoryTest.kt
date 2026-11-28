package com.codex.remote.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubagentHistoryTest {
    @Test
    fun interactionAddressesUsePickerNamesAndMatchFullPaths() {
        val listed = listOf(
            Subagent("worker", name = "Galileo"),
            Subagent("sibling", name = "Noether", path = "/root/nested/check"),
        )
        val agents = mergeSubagentList(listed, listOf(Subagent("worker", path = "/root/check")))

        assertEquals("Main", SubagentAddress(path = "/root").label("main", agents))
        assertEquals("Galileo", SubagentAddress(threadId = "worker", path = "/root/check").label("main", agents))
        assertEquals("worker", SubagentAddress(path = "/root/check").resolve("main", agents)?.threadId)
        assertEquals("Noether", SubagentAddress(path = "/root/nested/check").label("main", agents))
    }

    @Test
    fun currentRuntimeStatusWinsOverCompletionOfAnEarlierTurn() {
        val finished = Subagent("worker", status = "completed")
        for (liveStatus in listOf("active", "running", "inProgress", "systemError")) {
            val listed = listOf(Subagent("worker", name = "Scout", status = liveStatus, cwd = "/work"))
            val observed = listOf(finished.copy(name = "old-name"))
            assertEquals(listed.single(), mergeSubagentList(listed, observed).getValue("worker"))
        }
        for (liveStatus in listOf("idle", "notLoaded", null)) {
            val listed = listOf(Subagent("worker", status = liveStatus))
            assertEquals("completed", mergeSubagentList(listed, listOf(finished)).getValue("worker").status)
        }
        val idle = listOf(Subagent("worker", status = "idle"))
        assertEquals("idle", mergeSubagentList(idle, listOf(finished.copy(status = "running"))).getValue("worker").status)
    }

    @Test
    fun aNewInteractionClearsAnOldCompletionWithoutAssumingTheAgentWoke() {
        fun activity(status: String) = TimelineItem(
            status, TimelineKind.TOOL, subagents = listOf(Subagent("worker", name = "Scout", status = status)),
        )
        val interacted = listOf(activity("completed"), activity("interacted"))
        assertNull(interacted.observedSubagents("main").single().status)
        assertEquals("completed", (interacted + activity("completed")).observedSubagents("main").single().status)
        assertEquals("running", listOf(activity("running"), activity("interacted")).observedSubagents("main").single().status)
    }

    @Test
    fun refreshedTranscriptKeepsOlderHistoryAndUsesTheLatestOrderAndOutput() {
        fun message(id: String, body: String = id) = TimelineItem(id, TimelineKind.AGENT, body = body)
        val older = message("older")
        val first = message("first")
        val progress = message("progress", "Partial")
        val inserted = message("tool")
        val updated = message("progress", "Complete")
        val cached = listOf(older, first, progress)
        assertEquals(
            listOf(older, first, inserted, updated),
            mergeSubagentSnapshot(cached, listOf(first, inserted, updated)),
        )
        assertEquals(cached, mergeSubagentSnapshot(cached, emptyList()))
    }
}
