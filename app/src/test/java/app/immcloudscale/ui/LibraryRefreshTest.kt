package app.immcloudscale.ui

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.immcloudscale.ImmApp
import app.immcloudscale.data.AppSettings
import app.immcloudscale.data.immich.AssetQuery
import app.immcloudscale.ui.files.FilesViewModel
import app.immcloudscale.ui.gui.FakeHomeServer
import app.immcloudscale.ui.photos.AssetListViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Lists opened before pairing (or before anything was backed up) must fill in once there is something to show. */
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@Config(sdk = [34])
class LibraryRefreshTest {
    private val home = FakeHomeServer()
    private val graph get() = ApplicationProvider.getApplicationContext<ImmApp>().graph

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext<Context>(), Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        runBlocking { graph.settings.update { AppSettings() } }
    }

    @After fun tearDown() {
        runBlocking { graph.settings.update { AppSettings() } }
        home.shutdown()
    }

    @Test fun listsOpenedBeforePairingLoadAfterIt() {
        val photos = AssetListViewModel(graph, AssetQuery.Timeline)
        val files = FilesViewModel(graph)
        idle()
        assertTrue(photos.state.value.assets.isEmpty())
        assertTrue(files.state.value.items.isEmpty())

        // What pairing stores.
        runBlocking {
            graph.settings.update {
                it.copy(
                    immichUrl = home.base, immichToken = "demo", immichTokenIsApiKey = true,
                    ncUrl = home.base + "/nc", ncUser = "camille", ncAppPassword = "demo", ncUserId = "camille",
                )
            }
        }
        waitFor { photos.state.value.assets.isNotEmpty() && files.state.value.items.isNotEmpty() }
    }

    @Test fun photosOnlyOnThePhoneNeverReachTheServer() {
        runBlocking { graph.settings.update { it.copy(immichUrl = home.base, immichToken = "demo", immichTokenIsApiKey = true) } }
        val photos = AssetListViewModel(graph, AssetQuery.Timeline)
        waitFor { photos.state.value.assets.isNotEmpty() }
        val first = photos.state.value.assets.first()
        photos.toggle("local:1")
        photos.toggle(first.id)
        photos.trashSelectedWithPhone()
        waitFor { photos.state.value.phoneCleanup != null }
        assertEquals(1, home.deletes.size)
        assertTrue(first.id in home.deletes[0])
        assertFalse("local:" in home.deletes[0])
        assertEquals(listOf(first.id), photos.state.value.phoneCleanup!!.map { it.id })
        assertTrue(photos.state.value.selected.isEmpty())

        // Only photos on the phone selected: nothing to ask the server.
        photos.toggle("local:2")
        photos.trashSelected()
        idle()
        assertEquals(1, home.deletes.size)
    }

    @Test fun namingAPersonSavesItOnTheServer() {
        runBlocking { graph.settings.update { it.copy(immichUrl = home.base, immichToken = "demo", immichTokenIsApiKey = true) } }
        val p = runBlocking { graph.immich.renamePerson("p4", "Nina") }
        assertEquals("Nina", p.name)
        assertEquals(1, home.renames.size)
        assertTrue("\"name\":\"Nina\"" in home.renames[0])
    }

    @Test fun mergingAndHidingPeople() {
        runBlocking { graph.settings.update { it.copy(immichUrl = home.base, immichToken = "demo", immichTokenIsApiKey = true) } }
        assertTrue(runBlocking { graph.immich.mergePeople("p0", listOf("p4", "p5")) }.all { it.success })
        assertEquals(1, home.merges.size)
        assertTrue(home.merges[0].startsWith("p0 "))
        assertTrue("\"p4\"" in home.merges[0] && "\"p5\"" in home.merges[0])
        // One of them couldn't be merged: the other still was, and each answer says which.
        val mixed = runBlocking { graph.immich.mergePeople("p0", listOf("p3", "p9")) }
        assertEquals(listOf("p3" to true, "p9" to false), mixed.map { it.id to it.success })
        assertEquals("not_found", mixed[1].error)

        runBlocking { graph.immich.setPersonHidden("p3", true) }
        assertTrue("\"isHidden\":true" in home.renames.last())
        assertEquals(listOf("p7"), runBlocking { graph.immich.hiddenPeople() }.map { it.id })
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("timed out waiting for the lists to load", System.currentTimeMillis() < until)
            idle()
            Thread.sleep(20)
        }
    }
}
