package com.assistant.tools

import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpgradedToolsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 10, 0))

    @Test
    fun `reminder store persists, lists, completes and deletes items`() {
        val store = ReminderStore(File(tmp.root, "reminders.json"))
        val item = store.add("Buy milk", triggerAtEpochMs = 1234L, timeLabel = "6pm", nowMs = 1000L)
        assertThat(store.listActive()).hasSize(1)
        assertThat(store.listActive().first().text).isEqualTo("Buy milk")

        assertThat(store.markCompleted(item.id)).isTrue()
        assertThat(store.listActive()).isEmpty()
        assertThat(store.listAll()).hasSize(1)

        assertThat(store.delete(item.id)).isTrue()
        assertThat(store.listAll()).isEmpty()
    }

    @Test
    fun `executor runs unit conversion, random, reminders, volume and camera`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val executor = IntentToolExecutor(app, clock)

        val conv = executor.execute(ToolCall(ToolId("query.convert"), mapOf("expression" to Arg.Text("10 km to miles"))))
        assertThat(conv).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((conv as ToolOutcome.Done).message).contains("6.21 miles")

        val coin = executor.execute(ToolCall(ToolId("query.random"), mapOf("kind" to Arg.Text("coin"))))
        assertThat(coin).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((coin as ToolOutcome.Done).message).matches("It's (Heads|Tails)")

        val remAdd = executor.execute(
            ToolCall(
                ToolId("time.reminder.add"),
                mapOf("text" to Arg.Text("Call Ali"), "time" to Arg.Time(TimePoint(18, 0))),
            )
        )
        assertThat(remAdd).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((remAdd as ToolOutcome.Done).message).contains("Call Ali")

        val remList = executor.execute(ToolCall(ToolId("time.reminder.list")))
        assertThat(remList).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((remList as ToolOutcome.Done).message).contains("Call Ali")

        val vol = executor.execute(ToolCall(ToolId("device.volume"), mapOf("percent" to Arg.Num(50.0))))
        assertThat(vol).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((vol as ToolOutcome.Done).message).contains("50%")

        val cam = executor.execute(ToolCall(ToolId("camera.open"), mapOf("mode" to Arg.Text("selfie"))))
        assertThat(cam).isInstanceOf(ToolOutcome.Delegate::class.java)
        assertThat((cam as ToolOutcome.Delegate).message).contains("selfie")
    }
}
