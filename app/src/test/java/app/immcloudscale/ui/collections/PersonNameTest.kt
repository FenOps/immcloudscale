package app.immcloudscale.ui.collections

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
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
}
