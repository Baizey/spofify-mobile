package dev.spofify.mobile.playback

import android.view.KeyEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry

/** Window focus, IME teardown and Back dispatch run outside the Compose test clock. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.backFrom(destination: SemanticsMatcher) {
    val root = onNode(destination).fetchSemanticsNode().root as ViewRootForTest
    waitUntil("Destination owns Back", 5_000) {
        runOnUiThread {
            root.view.hasWindowFocus() &&
                ViewCompat.getRootWindowInsets(root.view)?.isVisible(WindowInsetsCompat.Type.ime()) != true
        }
    }
    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    waitUntilDoesNotExist(destination, 5_000)
}
