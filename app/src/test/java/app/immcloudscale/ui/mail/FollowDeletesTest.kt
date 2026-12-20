package app.immcloudscale.ui.mail

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.immcloudscale.data.mail.Mailbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FollowDeletesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun offByDefaultAndSaysTheNasKeepsEverything() {
        var asked: Boolean? = null
        compose.setContent { FollowDeletesRow(Mailbox("1", "camille@gmail.com")) { asked = it } }
        compose.onNodeWithText("Remove emails I delete in Gmail").assertIsOff().performClick()
        compose.onNodeWithText("Off: the NAS keeps a copy of every email, even ones you delete in Gmail").assertExists()
        assertEquals(true, asked)
    }

    @Test fun showsHowTheLastCheckWent() {
        val checked = Instant.now().minusSeconds(2 * 3600).toString()
        compose.setContent {
            FollowDeletesRow(Mailbox("1", "me@family.example", followDeletes = true, followChecked = checked, followRemoved = 1204)) {}
        }
        compose.onNodeWithText("Remove emails I delete in family.example").assertIsOn()
        compose.onNodeWithText("Last compared", substring = true).assertExists()
        compose.onNodeWithText("removed 1,204 from NAS", substring = true).assertExists()
    }

    @Test fun aFailedCheckSaysItWillTryAgain() {
        compose.setContent {
            FollowDeletesRow(Mailbox("1", "camille@gmail.com", followDeletes = true, followChecked = Instant.now().toString(), followError = "the mailbox looked empty")) {}
        }
        compose.onNodeWithText("Couldn't check just now. It will try again in a few hours.").assertExists()
    }

    @Test fun anUnusuallyBigRemovalWaitsForReview() {
        var review = false
        compose.setContent {
            FollowDeletesRow(
                Mailbox("1", "camille@gmail.com", followDeletes = true, followChecked = Instant.now().toString(), followError = "held", followPending = 4200),
                onRemoveHeld = { review = true },
            ) {}
        }
        compose.onNodeWithText("4,200 emails no longer in Gmail. That's more than usual, so the NAS kept them.").assertExists()
        compose.onNodeWithText("Review 4,200 emails").performClick()
        assertTrue(review)
    }

    @Test fun whileComparingItSaysItCanTakeAWhile() {
        compose.setContent { FollowDeletesRow(Mailbox("1", "camille@gmail.com", followDeletes = true)) {} }
        compose.onNodeWithText("Comparing with Gmail", substring = true).assertExists()
    }

    @Test fun turningOnWarnsThatAlreadyDeletedMailGoesToo() {
        var on = false
        compose.setContent { ConfirmFollowDeletes(Mailbox("1", "camille@gmail.com"), onDismiss = {}) { on = true } }
        compose.onNodeWithText("The first check also removes emails you deleted earlier", substring = true).assertExists()
        compose.onNodeWithText("The NAS will no longer be a backup of Gmail", substring = true).assertExists()
        compose.onNodeWithText("Turn on and remove").performClick()
        assertTrue(on)
    }
}
