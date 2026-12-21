package dev.spofify.mobile

import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.espresso.Espresso

/** Only for fixture setup before setContent: runOnIdle would wait for a Compose root that cannot exist yet. */
internal fun <T> ComposeTestRule.runBeforeContent(action: () -> T): T {
    Espresso.onIdle()
    return runOnUiThread(action)
}
