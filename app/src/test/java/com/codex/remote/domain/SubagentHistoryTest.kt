package com.codex.remote.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SubagentHistoryTest {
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
