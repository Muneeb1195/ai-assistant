package com.assistant.intent.registry

import org.junit.Test
import java.io.File

/**
 * Dumps the real [Catalog] to `data/intent/build/catalog.json` for the offline
 * QAT corpus generator (`tools/tensor-npu-build/qat/`).
 *
 * ## Why this exists instead of a hand-written tool list
 *
 * The training corpus has to carry our **exact** tool ids, parameter names and
 * parameter descriptions, because those are what FunctionGemma is scored on.
 * The float reference already fails exactly there: it invents names like
 * `set_alarm_set`, `turn_battery` and `show_maps` for tools that are declared
 * as `time.alarm.set`, `query.battery` and `app.open`. A transcribed copy of
 * the catalog would drift the moment anyone adds or renames a tool, and the
 * drift would be invisible — the corpus would simply get quietly worse.
 *
 * So the single source of truth stays [Catalog], and this test exports it.
 *
 * Not a real test: it asserts nothing beyond "every tool has an id and a
 * description", and writes a file. Run with
 * `./gradlew :data:intent:test --tests '*CatalogDumpTest*'`.
 */
class CatalogDumpTest {

    @Test
    fun `dump the catalog for the QAT corpus generator`() {
        val tools = Catalog.all()
        check(tools.isNotEmpty()) { "catalog is empty; the corpus generator would produce nothing" }

        val sb = StringBuilder()
        sb.append("{\n  \"tools\": [\n")
        tools.forEachIndexed { index, tool ->
            check(tool.description.isNotBlank()) { "tool ${tool.id} has no description" }
            sb.append("    {")
            sb.append("\"id\": \"").append(json(tool.id.value)).append("\", ")
            sb.append("\"title\": \"").append(json(tool.title)).append("\", ")
            sb.append("\"domain\": \"").append(json(tool.domain.name)).append("\", ")
            sb.append("\"description\": \"").append(json(tool.description)).append("\", ")
            sb.append("\"params\": [")
            tool.params.forEachIndexed { i, p ->
                sb.append("{")
                sb.append("\"name\": \"").append(json(p.name)).append("\", ")
                sb.append("\"description\": \"").append(json(p.description)).append("\", ")
                sb.append("\"type\": \"").append(p.type.name).append("\", ")
                sb.append("\"required\": ").append(p.required)
                sb.append("}")
                if (i != tool.params.lastIndex) sb.append(", ")
            }
            sb.append("]")
            sb.append("}")
            if (index != tools.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n}\n")

        val out = File("build/catalog.json")
        out.parentFile.mkdirs()
        out.writeText(sb.toString())

        println("CatalogDumpTest: wrote ${tools.size} tools to ${out.absolutePath}")
    }

    private fun json(raw: String): String = buildString {
        raw.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}