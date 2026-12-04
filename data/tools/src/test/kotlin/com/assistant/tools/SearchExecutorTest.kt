package com.assistant.tools

import android.app.SearchManager
import android.content.Intent
import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/**
 * The search tool hands the query to the user's search app instead of
 * answering from memory. These tests pin the handoff: the right action,
 * the exact query text, and no silent success when there is nothing to
 * search for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchExecutorTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private fun executor() = IntentToolExecutor(
        context = RuntimeEnvironment.getApplication(),
        clock = clock,
    )

    private fun searchCall(query: Arg?): ToolCall {
        val args = if (query == null) emptyMap() else mapOf("query" to query)
        return ToolCall(toolId = ToolId("query.search"), args = args)
    }

    @Test
    fun `a search delegates to the system search with the exact query`() = runTest {
        val outcome = executor().execute(searchCall(Arg.Text("the nearest pharmacy")))

        assertThat(outcome).isInstanceOf(ToolOutcome.Delegate::class.java)
        val delegate = outcome as ToolOutcome.Delegate
        assertThat(delegate.intent.action).isEqualTo(Intent.ACTION_WEB_SEARCH)
        assertThat(delegate.intent.getStringExtra(SearchManager.QUERY))
            .isEqualTo("the nearest pharmacy")
    }

    @Test
    fun `a search with no query fails instead of opening an empty search`() = runTest {
        val outcome = executor().execute(searchCall(null))

        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
    }
}
