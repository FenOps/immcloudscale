package app.immcloudscale.ui.mail

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.immcloudscale.ImmApp
import app.immcloudscale.data.AppSettings
import app.immcloudscale.data.mail.MailDeleteFail
import app.immcloudscale.data.mail.MailItem
import app.immcloudscale.ui.gui.FakeHomeServer
import kotlinx.coroutines.cancel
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
    private val opened = mutableListOf<MailViewModel>()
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
        opened.forEach { it.viewModelScope.cancel() } // or it would take the next test's result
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

    @Test fun afterDeletingThePagesAreGoneThroughAgain() {
        val vm = loaded()
        assertFalse(vm.state.value.more)
        vm.toggle(vm.item("m1"))
        vm.deleteSelected()
        waitFor { vm.state.value.message != null }
        assertTrue(vm.state.value.more)
        assertEquals(0, vm.state.value.page)
        vm.loadMore()
        waitFor { vm.state.value.page == 1 }
        assertEquals(listOf("m2", "m3", "m4", "m5", "m6"), vm.shown())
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
        assertEquals("20 deleted, 11 couldn't be: can't reach Bichon", vm.state.value.message)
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

    @Test fun onlyConfirmedEmailsAreDeletedAfterThePassword() {
        val vm = loaded()
        val busy = CountDownLatch(1)
        home.onMailDelete = { busy.await(10, TimeUnit.SECONDS); MockResponse().setResponseCode(409).setBody("""{"error":"enter this mailbox's password"}""") }
        vm.toggle(vm.item("m2"))
        vm.deleteSelected()
        waitFor { home.mailDeletes.size == 1 && vm.state.value.selected.isEmpty() }
        vm.toggle(vm.item("m5")) // picked while the first is being deleted
        busy.countDown()
        waitFor { vm.state.value.needPassword != null && MailDeletion.job?.isActive != true }
        assertEquals(setOf("102/m5"), vm.state.value.selected)

        home.onMailDelete = { home.json("""{"deleted":1,"failed":[]}""") }
        vm.savePasswordAndDelete("102", "app pass")
        waitFor { vm.state.value.message != null }
        assertEquals("Email deleted", vm.state.value.message)
        assertEquals(listOf("m2"), ids.findAll(home.mailDeletes.last()).map { it.groupValues[1] }.toList())
        assertEquals(listOf("m1", "m3", "m4", "m5", "m6"), vm.shown())
    }

    @Test fun theProgressIsShown() {
        var done by mutableStateOf(0)
        compose.setContent { DeletingBar(done, 31) }
        compose.onNodeWithText("Deleting 31 emails… (you can leave this screen)").assertExists()
        done = 10
        compose.onNodeWithText("Deleting 10 of 31… (you can leave this screen)").assertExists()
    }

    @Test fun theResultIsToldInWords() {
        val no = listOf(MailDeleteFail("1", "a", "NO"))
        assertEquals("Email deleted", deleteSummary(1, 0, emptyList(), null, false))
        assertEquals("Couldn't delete: NO", deleteSummary(0, 1, no, null, false))
        assertEquals("Couldn't delete: No connection", deleteSummary(0, 3, emptyList(), "No connection", false))
        assertNull(deleteSummary(0, 1, emptyList(), null, true))
        assertEquals("10 emails deleted", deleteSummary(10, 2, emptyList(), null, true))
    }

    private fun MailViewModel.item(id: String) = state.value.items.first { it.id == id }
    private fun MailViewModel.shown() = state.value.shown.map { it.id }

    private fun loaded(): MailViewModel {
        val vm = MailViewModel(graph).also { opened += it }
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
