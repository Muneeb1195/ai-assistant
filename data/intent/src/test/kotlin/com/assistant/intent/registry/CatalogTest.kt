package com.assistant.intent.registry

import com.assistant.model.ToolDomain
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Registry invariants. These are cheap and catch the class of bug that would
 * otherwise only show up as a runtime failure on device: a tool that no rule
 * can ever reach, or a parameter spec that contradicts itself.
 */
class CatalogTest {

    @Test
    fun `has the full launch tool set`() {
        assertThat(Catalog.size).isEqualTo(38)
    }

    @Test
    fun `ids are unique`() {
        val ids = Catalog.all().map { it.id.value }
        assertThat(ids).containsNoDuplicates()
    }

    @Test
    fun `ids use the domain verb shape`() {
        // domain.action, optionally with a modifier: "time.alarm.set".
        for (tool in Catalog.all()) {
            assertThat(tool.id.value).matches("^[a-z]+\\.[a-z]+(\\.[a-z]+)?$")
        }
    }

    @Test
    fun `every tool declares a description for the model prompt`() {
        for (tool in Catalog.all()) {
            assertThat(tool.description).isNotEmpty()
            assertThat(tool.title).isNotEmpty()
        }
    }

    @Test
    fun `parameter names are unique within a tool`() {
        for (tool in Catalog.all()) {
            val names = tool.params.map { it.name }
            assertThat(names).containsNoDuplicates()
        }
    }

    @Test
    fun `lookup by id and by domain agree`() {
        val timeTools = Catalog.byDomain(ToolDomain.TIME)
        assertThat(timeTools).isNotEmpty()
        for (tool in timeTools) {
            assertThat(Catalog.byId[tool.id]).isEqualTo(tool)
        }
    }

    @Test
    fun `require throws a useful error for an unknown id`() {
        val error = runCatching { Catalog.require(ToolId("nope.nope.nope")) }.exceptionOrNull()
        assertThat(error).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `subsetting an empty domain set yields nothing to send to the model`() {
        assertThat(Catalog.domainsFor(emptySet())).isEmpty()
    }

    @Test
    fun `subsetting returns only the requested domains`() {
        val subset = Catalog.domainsFor(setOf(ToolDomain.CONNECTIVITY))
        assertThat(subset).isNotEmpty()
        assertThat(subset.all { it.domain == ToolDomain.CONNECTIVITY }).isTrue()
    }

    @Test
    fun `subsetting several domains unions them`() {
        val subset = Catalog.domainsFor(setOf(ToolDomain.TIME, ToolDomain.MEDIA))
        assertThat(subset.map { it.domain }.toSet())
            .isEqualTo(setOf(ToolDomain.TIME, ToolDomain.MEDIA))
    }

    @Test
    fun `the alarm tool marks time required and the rest optional`() {
        val alarm = Catalog.require(com.assistant.model.ToolId("time.alarm.set"))
        val time = alarm.param("time")
        assertThat(time!!.required).isTrue()
        assertThat(alarm.param("label")!!.required).isFalse()
    }

}
