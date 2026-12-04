package com.assistant.intent

import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Test

class Tier0ExpansionRoutingTest {

    private val resolver = IntentResolver(Clock.fixed(LocalDateTime.of(2026, 12, 5, 10, 0)))

    @Test
    fun `percentages and scientific math route to calculate`() {
        val queries = listOf(
            "what's 15% of 200?",
            "15 percent of 200",
            "20% off 150",
            "what is the square root of 144",
            "5 squared plus 3 cubed",
            "solve 2x + 5 = 15",
            "solve x^2 - 5x + 6 = 0",
            "6!",
        )
        for (q in queries) {
            val res = resolver.resolve(q)
            assertThat(res).isInstanceOf(ResolvedIntent.Action::class.java)
            assertThat((res as ResolvedIntent.Action).call.toolId.value)
                .isIn(listOf("query.calculate", "query.convert"))
        }
    }

    @Test
    fun `new Tier 0 capabilities route deterministically`() {
        val def = resolver.resolve("define serendipity") as ResolvedIntent.Action
        assertThat(def.call.toolId.value).isEqualTo("query.define")
        assertThat((def.call.args["word"] as Arg.Text).value).isEqualTo("serendipity")

        val dateMath = resolver.resolve("how many days until Christmas") as ResolvedIntent.Action
        assertThat(dateMath.call.toolId.value).isEqualTo("query.datemath")

        val yt = resolver.resolve("search youtube for lo-fi beats") as ResolvedIntent.Action
        assertThat(yt.call.toolId.value).isEqualTo("media.youtube")

        val nearby = resolver.resolve("find coffee shops near me") as ResolvedIntent.Action
        assertThat(nearby.call.toolId.value).isEqualTo("navigation.nearby")

        val web = resolver.resolve("open github.com") as ResolvedIntent.Action
        assertThat(web.call.toolId.value).isEqualTo("web.open")
    }
}
