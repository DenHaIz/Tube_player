package com.tube.player

import com.tube.player.ui.CommentsModel
import com.tube.player.youtube.Comment
import com.tube.player.youtube.CommentsPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.Page
import java.io.IOException

/** Комментарии: страницы, повторы, ошибки и ответы. */
class CommentsTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private fun page(id: String) = Page("https://x/$id", id)
    private fun c(id: String, replies: Page? = null) = Comment(id, "автор", text = id, repliesPage = replies)

    @Test
    fun failedPageCanBeRetried() {
        var fail = true
        val m = CommentsModel(scope) { p ->
            when {
                p == null -> CommentsPage(listOf(c("a")), page("2"), 5, false)
                fail -> throw IOException("нет сети")
                else -> CommentsPage(listOf(c("b")), null, -1, false)
            }
        }
        m.ensure()
        m.more()
        assertNotNull(m.error)
        assertEquals(1, m.items.size)
        fail = false
        m.revive()
        assertNull(m.error)
        assertEquals(listOf("a", "b"), m.items.map { it.id })
        assertTrue(m.end)
    }

    @Test
    fun emptyPageWithNextIsNotTheEnd() {
        val m = CommentsModel(scope) { p ->
            when (p?.id) {
                null -> CommentsPage(listOf(c("a")), page("2"), 5, false)
                "2" -> CommentsPage(emptyList(), page("3"), -1, false)
                else -> CommentsPage(listOf(c("a"), c("b")), page("3"), -1, false)
            }
        }
        m.ensure()
        m.more()
        assertFalse(m.end)
        m.more()
        assertEquals(listOf("a", "b"), m.items.map { it.id })
    }

    @Test
    fun repliesLoadPageByPage() {
        var calls = 0
        var fail = false
        val m = CommentsModel(scope) { p ->
            when (p?.id) {
                null -> CommentsPage(listOf(c("a", page("r1"))), null, 1, false)
                "r1" -> CommentsPage(listOf(c("x")), page("r2"), -1, false).also { calls++ }
                else -> if (fail) throw IOException() else CommentsPage(listOf(c("x"), c("y")), null, -1, false)
            }
        }
        m.ensure()
        val a = m.items.single()
        m.toggleReplies(a)
        assertEquals(1, m.replies[a.id]!!.items.size)
        fail = true
        m.moreReplies(a)
        assertTrue(m.replies[a.id]!!.failed)
        assertEquals("загруженное остаётся", 1, m.replies[a.id]!!.items.size)
        fail = false
        m.moreReplies(a)
        assertEquals(listOf("x", "y"), m.replies[a.id]!!.items.map { it.id })
        assertNull(m.replies[a.id]!!.next)
        // Свернули и развернули — без сети и со всеми страницами.
        m.toggleReplies(a)
        assertNull(m.replies[a.id])
        m.toggleReplies(a)
        assertEquals(2, m.replies[a.id]!!.items.size)
        assertEquals(1, calls)
    }

    @Test
    fun collapsedWhileLoadingStaysCollapsed() {
        val gate = CompletableDeferred<Unit>()
        val m = CommentsModel(scope) { p ->
            if (p == null) CommentsPage(listOf(c("a", page("r"))), null, 1, false)
            else {
                gate.await()
                CommentsPage(listOf(c("x")), null, -1, false)
            }
        }
        m.ensure()
        val a = m.items.single()
        m.toggleReplies(a)
        assertTrue(m.replies[a.id]!!.loading)
        m.toggleReplies(a)
        gate.complete(Unit)
        assertNull(m.replies[a.id])
    }
}
