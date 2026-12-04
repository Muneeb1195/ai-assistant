package com.assistant.data

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationHistoryStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `persists, orders newest first, updates, and deletes threads`() {
        val store = ConversationHistoryStore(File(tmp.root, "conversations.json"))

        store.upsert(
            SavedConversation(
                id = "t1",
                title = "Old chat",
                updatedAtMs = 1000L,
                exchanges = listOf(SavedExchange("hi", "hello", isChat = true)),
            )
        )
        store.upsert(
            SavedConversation(
                id = "t2",
                title = "New chat",
                updatedAtMs = 2000L,
                exchanges = listOf(SavedExchange("weather", "Sunny 22°C")),
            )
        )

        val listed = store.list()
        assertThat(listed.map { it.id }).containsExactly("t2", "t1").inOrder()

        store.delete("t2")
        assertThat(store.list().map { it.id }).containsExactly("t1")
    }
}
