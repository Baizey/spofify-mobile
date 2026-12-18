package dev.spofify.mobile.feature.settings

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.captureSettledWindow
import dev.spofify.mobile.playback.MusicStorageStatus
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ApiTokensScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsCreateOnceAndConfirmRevokeOnAnIsolatedSession() {
        fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/json").setBody(body)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val origin = "http://127.0.0.1:${server.port}"
            val sessions = SessionRepository(object : SessionStore {
                override fun read() = StoredSession(origin, "spofify_session=synthetic; Path=/; HttpOnly",
                    SessionSummary("fixture", "Listener", "user", "synthetic"))
                override fun write(value: StoredSession?) = Unit
            }, object : LoginStore {
                override fun read(): RememberedLogin? = null
                override fun write(value: RememberedLogin) = Unit
            }, OkHttpAuthApiFactory(), scope)
            try {
                server.enqueue(json("""{"accountId":"fixture","username":"Listener","role":"user","csrfToken":"synthetic"}"""))
                sessions.start()
                val grant = runBlocking { withTimeout(5_000) { sessions.onlineGrant.first { it != null }!! } }
                val storage = MutableStateFlow<MusicStorageStatus>(MusicStorageStatus.Estimating(null))
                var detail by mutableStateOf(false)
                var offline by mutableStateOf(false)
                val existing = """{"id":"a","name":"Living room","permissions":["read"],"createdAt":1791000000,"expiresAt":2000000000,"lastUsedAt":1792000000}"""
                val created = """{"id":"b","name":"Music assistant","permissions":["write"],"createdAt":1793000000,"expiresAt":null,"lastUsedAt":null}"""
                server.enqueue(json("""{"tokens":[$existing]}"""))
                server.enqueue(json("""{"token":$created,"secret":"synthetic-only"}""", 201))
                server.enqueue(MockResponse().setResponseCode(204))
                compose.setContent {
                    SpofifyTheme {
                        Surface(Modifier.fillMaxSize()) {
                            if (detail) ApiTokensScreen(grant.identity, sessions, offline)
                            else SettingsScreen(grant.identity, storage, modeSetting = {}, onCache = {}, onAccount = {},
                                onCredits = {}, onTokens = { detail = true })
                        }
                    }
                }
                compose.onNodeWithText("API tokens").assertHasClickAction().performClick()
                waitFor("Living room")
                compose.onNodeWithText("Create token").performClick()
                val read = compose.onNode(hasText("Read") and isToggleable())
                read.assertIsOn()
                compose.onNodeWithText("Write").assertIsOff()
                compose.onNodeWithText("30 days").assertIsDisplayed()
                save("api-token-create")
                read.performClick()
                compose.onNodeWithText("Create").assertIsNotEnabled()
                compose.onNodeWithText("Write").performClick()
                compose.onNodeWithText("Lifetime").performClick()
                compose.onNodeWithText("90 days").assertExists()
                compose.onNodeWithText("1 year").assertExists()
                compose.onNodeWithText("Custom date").assertExists()
                save("api-token-lifetime")
                compose.onNodeWithText("Never").performClick()
                compose.onNode(hasSetTextAction()).performTextInput("Music assistant")
                compose.onNodeWithText("Create").performScrollTo().assertIsEnabled().performClick()
                waitFor("Token created")
                // No screenshots of the protected dialog, and no clipboard side effects on a developer device.
                compose.onNodeWithContentDescription("API token").assertIsDisplayed()
                compose.onNodeWithText("Copy token").assertHasClickAction()
                val clip = sensitiveTokenClip("synthetic-only")
                assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
                assertTrue(clip.getItemAt(0).text == "synthetic-only")
                compose.onNodeWithText("Done").performClick()
                compose.onNodeWithText("Copy token").assertDoesNotExist()
                compose.onNodeWithText("Never expires").assertIsDisplayed()
                compose.onNodeWithText("Never used").assertIsDisplayed()
                save("api-token-list")
                compose.onNodeWithContentDescription("Revoke Music assistant").performClick()
                save("api-token-revoke")
                compose.onNodeWithText("Cancel").performClick()
                assertEquals(3, server.requestCount)
                compose.onNodeWithContentDescription("Revoke Music assistant").performClick()
                compose.onNode(hasText("Revoke") and hasAnyAncestor(hasAnyDescendant(hasText("Cancel")))).performClick()
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Music assistant").fetchSemanticsNodes().isEmpty() }
                compose.runOnIdle { offline = true }
                compose.onNodeWithText("Living room").assertDoesNotExist()
                compose.onNodeWithText("Create token").assertDoesNotExist()
                compose.onNodeWithText("Connect to manage API tokens.").assertIsDisplayed()
                assertEquals(4, server.requestCount)
            } finally { scope.cancel() }
        }
    }

    private fun waitFor(label: String) = compose.waitUntil(5_000) {
        compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val image = captureSettledWindow()
        File(compose.activity.cacheDir, "$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
