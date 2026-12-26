package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LineagePageTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private lateinit var root: ChatSession
    private val at = "2026-01-01T00:00:00Z"
    private fun candidate(id: String) = MessageCandidate(id, ChatRole.assistant, id, createdAt = at)

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("actor", createdAt = at, updatedAt = at))
            root = core.createChat("actor", "原会话", useOpeningMessage = false)
        }
    }

    @Test fun fullCopiesForksSiblingsAndGrandchildrenAreDistinct() = runBlocking(Dispatchers.IO) {
        val first = core.appendMessage(root.id, candidate("a"))
        val second = core.appendMessage(root.id, candidate("b"))
        val earlier = core.forkChat(root.id, first.id)
        val fork = core.forkChat(root.id, second.id)
        val full = core.branchChat(root.id)
        val grandchild = core.branchChat(full.id)
        val list = Lineage.read(core, root.id, second.id)
        assertNull(list.source)
        assertEquals(setOf(earlier.id, fork.id, full.id), list.children.map { it.id }.toSet())
        assertEquals(setOf(fork.id, full.id), list.related.map { it.id }.toSet())
        assertEquals(full.id to null, list.destination(core, full))
        val nested = Lineage.read(core, full.id)
        assertEquals(listOf(fork.id), nested.siblings.map { it.id })
        assertEquals(listOf(grandchild.id), nested.children.map { it.id })
        assertEquals(root.id to second.id, nested.destination(core, requireNotNull(nested.source)))
        assertEquals(2, nested.upstream.originMessageIndex)
    }

    @Test fun changedVersionUsesTheOriginalNodeWithoutChangingSelection() = runBlocking(Dispatchers.IO) {
        val node = core.appendMessage(root.id, candidate("original"))
        val one = core.forkChat(root.id, node.id)
        val before = Lineage.read(core, one.id)
        core.addCandidate(node.id, candidate("alternate"), select = true)
        val two = core.forkChat(root.id, node.id)
        val stale = runCatching { before.destination(core, root) }.exceptionOrNull()
        assertTrue(stale is StError.Conflict)
        val current = Lineage.read(core, one.id)
        assertEquals(1, current.originalVersion)
        assertTrue(current.siblings.isEmpty())
        assertEquals(root.id to node.id, current.destination(core, root))
        assertEquals("alternate", core.getMessageNode(node.id).selected?.id)
        val related = Lineage.read(core, root.id, node.id)
        assertEquals(1, related.versionOf(one))
        assertEquals(2, related.versionOf(two))
        assertEquals(2, related.related.size)
    }

    @Test fun deletedAnchorCannotSilentlyLinkToTheNewOccupantOfThatPosition() = runBlocking(Dispatchers.IO) {
        val node = core.appendMessage(root.id, candidate("removed"))
        val fork = core.forkChat(root.id, node.id)
        core.deleteMessageNode(node.id)
        val replacement = core.appendMessage(root.id, candidate("replacement"))
        val branch = Lineage.read(core, fork.id)
        assertNull(branch.origin)
        assertEquals(root.id to null, branch.destination(core, root))
        assertTrue(Lineage.read(core, root.id, replacement.id).related.isEmpty())
        core.deleteChat(root.id)
        assertTrue(runCatching { branch.destination(core, root) }.exceptionOrNull() is StError.NotFound)
        val orphan = Lineage.read(core, fork.id)
        assertEquals(root.id, orphan.upstream.originChatId)
        assertNull(orphan.source)
    }

    @Test fun emptyCopyAndForeignAnchorNeverAcquireAnUnrelatedTarget() = runBlocking(Dispatchers.IO) {
        val copy = core.branchChat(root.id)
        val empty = Lineage.read(core, copy.id)
        assertEquals(0, empty.upstream.originMessageIndex)
        assertEquals(root.id to null, empty.destination(core, root))
        val foreign = core.appendMessage(copy.id, candidate("other"))
        val list = Lineage.read(core, root.id, foreign.id)
        assertNull(list.focus)
        assertTrue(list.related.isEmpty())
        core.deleteChat(copy.id)
        assertTrue(runCatching { list.destination(core, copy) }.exceptionOrNull() is StError.NotFound)
    }
}
