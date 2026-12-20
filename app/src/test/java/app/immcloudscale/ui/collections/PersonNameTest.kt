package app.immcloudscale.ui.collections

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import app.immcloudscale.data.immich.PersonDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonNameTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savesTheTypedName() {
        var saved: String? = null
        compose.setContent { PersonNameDialog("", onDismiss = {}) { saved = it } }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Name").performTextInput("  Nina ")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals("Nina", saved)
    }

    @Test fun aWrongNameCanBeTakenAway() {
        var saved: String? = null
        compose.setContent { PersonNameDialog("Tom", onDismiss = {}) { saved = it } }
        compose.onNodeWithText("Tom").performTextClearance()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals("", saved)
    }

    @Test fun staysOpenWithTheReasonWhenTheServerSaysNo() {
        var dismissed = false
        compose.setContent { PersonNameDialog("Tom", onDismiss = { dismissed = true }) { error("Not allowed") } }
        compose.onNodeWithText("Change name").assertExists()
        compose.onNodeWithText("Tom").performTextInput("my")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't save the name. Not allowed").assertExists()
        assertEquals(false, dismissed)
    }

    @Test fun mergingAsksWhoThenConfirms() {
        var merged: List<String>? = null
        val people = listOf(PersonDto("p1", "Léa"), PersonDto("p2", ""))
        compose.setContent { MergePeopleDialog("p0", "Tom", people, onDismiss = {}) { merged = it } }
        compose.onNodeWithText("Who else is Tom?").assertExists()
        compose.onNodeWithText("Merge").assertIsNotEnabled()
        compose.onNodeWithText("Unnamed").performClick()
        compose.onNodeWithText("Merge (1)").performClick()
        compose.onNodeWithText("Merge 1 person into Tom?").assertExists()
        assertNull(merged)
        compose.onNodeWithText("Merge").performClick()
        assertEquals(listOf("p2"), merged)
    }

    @Test fun aPeopleListThatDidntLoadSaysSo() {
        compose.setContent { MergePeopleDialog("p0", "Tom", null, onDismiss = {}, error = "Couldn't load people. Check your connection and try again.") {} }
        compose.onNodeWithText("Couldn't load people. Check your connection and try again.").assertExists()
        compose.onNodeWithText("There's nobody else in People.").assertDoesNotExist()
    }

    @Test fun hidingSaysThePhotosStay() {
        var hidden = false
        compose.setContent { HidePersonDialog("Tom", onDismiss = {}) { hidden = true } }
        compose.onNodeWithText("Hide Tom?").assertExists()
        compose.onNodeWithText("They won't appear in People. Their photos stay in your library. To show them again, go to Collections → People → Show hidden.").assertExists()
        compose.onNodeWithText("Hide").performClick()
        assertTrue(hidden)
    }
}
