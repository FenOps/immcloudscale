package app.immcloudscale.ui.mail

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.immcloudscale.ImmApp
import app.immcloudscale.data.AppSettings
import app.immcloudscale.data.mail.MailDeleteFail
import app.immcloudscale.data.mail.MailItem
import app.immcloudscale.ui.gui.FakeHomeServer
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Deleting on the mail server takes a while: the list must not look as if nothing happened meanwhile. */
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@Config(sdk = [34])
class MailDeleteTest {
    @get:Rule val compose = createComposeRule()
    private val home = FakeHomeServer()
    private val graph get() = ApplicationProvider.getApplicationContext<ImmApp>().graph
    private val ids = Regex("\"id\":\"([^\"]+)\"")

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            ApplicationProvider.getApplicationContext<Context>(), Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        runBlocking { graph.settings.update { AppSettings(pairedServer = home.base, pairedDeviceId = "d1", deviceToken = "t1") } }
        waitFor { graph.settingsState.value.pairedServer == home.base }
        MailDeletion.hidden.value = emptySet()
        MailDeletion.finished.value = null
    }

    @After fun tearDown() {
        waitFor { MailDeletion.job?.isActive != true }
        runBlocking { graph.settings.update { AppSettings() } }
        home.shutdown()
    }

    @Test fun emailsBeingDeletedStayHiddenWhenTheListIsLoadedAgain() {
        val vm = loaded()
        val busy = CountDownLatch(1)
        home.onMailDelete = { busy.await(10, TimeUnit.SECONDS); home.json("""{"deleted":2,"failed":[]}""") }
        vm.toggle(vm.item("m1"))
        vm.toggle(vm.item("m3"))
        vm.deleteSelected()
        waitFor { home.mailDeletes.size == 1 && vm.state.value.deleting == 0 to 2 }
        assertEquals(listOf("m2", "m4", "m5", "m6"), vm.shown())
        assertTrue(vm.state.value.selected.isEmpty())

        // The server still lists them: pulling to refresh, or opening the tab anew, must not bring them back.
        vm.refresh(full = true)
        val again = loaded()
        waitFor { !vm.state.value.loading }
        assertEquals(6, again.state.value.items.size)
        assertEquals(listOf("m2", "m4", "m5", "m6"), vm.shown())
        assertEquals(listOf("m2", "m4", "m5", "m6"), again.shown())
        assertEquals(0 to 2, again.state.value.deleting)

        busy.countDown()
        waitFor { vm.state.value.deleting == null && "2 emails deleted" in listOf(vm.state.value.message, again.state.value.message) }
        assertEquals(listOf("m2", "m4", "m5", "m6"), again.shown())
    }

    @Test fun anEmailThatCantBeDeletedComesBackSelected() {
        val vm = loaded()
        home.onMailDelete = { home.json("""{"deleted":1,"failed":[{"account":"101","id":"m3","error":"moving it to Trash: NO"}]}""") }
        vm.toggle(vm.item("m1"))
        vm.toggle(vm.item("m3"))
        vm.deleteSelected()
        waitFor { vm.state.value.message != null }
        assertEquals("1 deleted, 1 couldn't be: moving it to Trash: NO", vm.state.value.message)
        assertEquals(listOf("m2", "m3", "m4", "m5", "m6"), vm.shown())
        assertEquals(setOf("101/m3"), vm.state.value.selected)
    }

    @Test fun manyEmailsGoInSmallPartsAndAFailureKeepsTheRest() {
        val vm = loaded()
        home.onMailDelete = { body ->
            val n = ids.findAll(body).count()
            if (home.mailDeletes.size == 3) MockResponse().setResponseCode(502).setBody("""{"error":"can't reach Bichon"}""")
            else home.json("""{"deleted":$n,"failed":[]}""")
        }
        repeat(31) { vm.toggle(MailItem("x$it", "101")) }
        vm.deleteSelected()
        waitFor { vm.state.value.message != null }
        assertEquals(listOf(10, 10, 10), home.mailDeletes.map { ids.findAll(it).count() })
        assertEquals("20 emails deleted. can't reach Bichon", vm.state.value.message)
        assertEquals(11, vm.state.value.selected.size)
        assertEquals(20, MailDeletion.hidden.value.size)
    }

    @Test fun aMissingPasswordIsAskedForAndNothingIsHidden() {
        val vm = loaded()
        home.onMailDelete = { MockResponse().setResponseCode(409).setBody("""{"error":"enter this mailbox's password"}""") }
        vm.toggle(vm.item("m2"))
        vm.deleteSelected()
        waitFor { vm.state.value.needPassword != null }
        assertEquals("102", vm.state.value.needPassword)
        assertNull(vm.state.value.message)
        assertEquals(6, vm.shown().size)
        assertEquals(setOf("102/m2"), vm.state.value.selected)
    }

    @Test fun theProgressIsShown() {
        compose.setContent { DeletingBar(12, 31) }
        compose.onNodeWithText("Deleting 12 of 31… (you can leave this screen)").assertExists()
    }

    @Test fun theResultIsToldInWords() {
        val no = listOf(MailDeleteFail("1", "a", "NO"))
        assertEquals("Email deleted", deleteSummary(1, emptyList(), null, false))
        assertEquals("Couldn't delete: NO", deleteSummary(0, no, null, false))
        assertEquals("No connection", deleteSummary(0, emptyList(), "No connection", false))
        assertNull(deleteSummary(0, emptyList(), null, true))
        assertEquals("10 emails deleted", deleteSummary(10, emptyList(), null, true))
    }

    private fun MailViewModel.item(id: String) = state.value.items.first { it.id == id }
    private fun MailViewModel.shown() = state.value.shown.map { it.id }

    private fun loaded(): MailViewModel {
        val vm = MailViewModel(graph)
        vm.refresh()
        waitFor { vm.state.value.items.isNotEmpty() }
        assertFalse(vm.state.value.loading)
        return vm
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("timed out waiting", System.currentTimeMillis() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }
}
