package dev.spofify.mobile.feature.settings

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.test.platform.app.InstrumentationRegistry
import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.http.OkHttpAuthApiFactory
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.personal.ApiToken
import dev.spofify.mobile.core.personal.IssuedToken
import dev.spofify.mobile.designsystem.SpofifyTheme
import dev.spofify.mobile.feature.personal.captureSettledWindow
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ApiTokensScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun expirationUpdatesTheSummaryWithoutReloadingTheTokenList() {
        val expirations = listOf(null, 102L, 90L)
        compose.mainClock.autoAdvance = false
        val start = compose.mainClock.currentTime
        var active = -1
        compose.setContent {
            val now = tokenClock(expirations) {
                java.time.Instant.ofEpochMilli(100_000L + compose.mainClock.currentTime - start)
            }
            SideEffect { active = expirations.count { it == null || it > now } }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(2, active) }
        compose.mainClock.advanceTimeBy(1_600)
        compose.runOnIdle { assertEquals(1, active) }
    }

    @Test fun previewWithPlaceholderOnly() {
        // Render the panel separately. Never capture the secure window or a server response.
        val setup = McpSetup(ServerOrigin.parse("https://music.example"))
        val placeholder = IssuedToken(ApiToken("fixture", "Assistant", listOf("read"), 1, null, null),
            "example-only-not-a-credential-0000000000000000000000")
        compose.setContent {
            SpofifyTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Dialog(onDismissRequest = {}) {
                        TokenCreatedPanel(setup, placeholder, current = { false }, done = {})
                    }
                }
            }
        }
        save("api-token-setup-preview")
    }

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
            }, OkHttpAuthApiFactory(), scope, manualOfflineStore = object : ManualOfflineStore {
                override fun read() = false
                override fun write(enabled: Boolean) = Unit
            })
            try {
                val summary = """{"accountId":"fixture","username":"Listener","role":"user","csrfToken":"synthetic"}"""
                server.enqueue(json(summary))
                sessions.start()
                val grant = runBlocking { withTimeout(5_000) { sessions.onlineGrant.first { it != null }!! } }
                val existing = """{"id":"living-00000001","name":"Living room","permissions":["read"],"createdAt":1791000000,"expiresAt":2000000000,"lastUsedAt":1792000000}"""
                val duplicate = existing.replace("living-00000001", "living-00000002")
                val created = """{"id":"b","name":"Music assistant","permissions":["write"],"createdAt":1793000000,"expiresAt":null,"lastUsedAt":null}"""
                server.enqueue(json("""{"tokens":[$existing]}"""))
                server.enqueue(json("""{"token":$created,"secret":"synthetic-only"}""", 201).setBodyDelay(1, TimeUnit.SECONDS))
                server.enqueue(json(summary)) // HTTP probe after player socket failures during creation
                server.enqueue(json(summary)) // and while the dialog is open
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(json("{}", 409))
                server.enqueue(json("""{"tokens":[$existing,$duplicate]}"""))
                compose.setContent {
                    SpofifyTheme {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                                SettingsFixture(identity = grant.identity, tokens = {
                                    ApiTokensScreen(grant.identity, sessions, mode = {}, onExpirations = {})
                                })
                            }
                        }
                    }
                }
                compose.onNodeWithText("MCP tokens").assertHasClickAction().performClick()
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
                compose.waitUntil(5_000) { server.requestCount >= 3 }
                runBlocking { sessions.confirmServiceAfterSocketFailures(grant) }
                waitFor("Token created")
                runBlocking { sessions.confirmServiceAfterSocketFailures(grant) }
                fun dialogAction(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))
                    .assertHasClickAction().assertIsDisplayed()
                val credential = compose.onNodeWithContentDescription("MCP token").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val config = dialogAction("Copy configuration")
                val endpoint = dialogAction("Copy endpoint")
                val copy = dialogAction("Copy token")
                val done = dialogAction("Done")
                val primary = config.fetchSemanticsNode().boundsInRoot
                val left = endpoint.fetchSemanticsNode().boundsInRoot
                val right = copy.fetchSemanticsNode().boundsInRoot
                assertTrue(credential.bottom <= primary.top && primary.bottom <= left.top)
                assertEquals(left.center.y, right.center.y, 1f)
                assertTrue(left.right <= right.left && right.bottom <= done.fetchSemanticsNode().boundsInRoot.top)

                // Keep clipboard access on the disposable hosted emulator only.
                val hosted = InstrumentationRegistry.getArguments().getString("hostedTokenCopy") == "true"
                fun copied(action: SemanticsNodeInteraction, sensitive: Boolean = false): String {
                    action.performClick()
                    compose.onNodeWithText("Copied").assertIsNotEnabled()
                    val clip = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java)?.primaryClip)
                    assertEquals(sensitive, clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                    return clip.getItemAt(0).text.toString()
                }
                fun expected(token: String) = Json.parseToJsonElement(
                    """{"mcpServers":{"spofify":{"url":"$origin/mcp","headers":{"Authorization":"Bearer $token"}}}}""")
                if (hosted) {
                    assertTrue(Json.parseToJsonElement(copied(config, true)) == expected("synthetic-only"))
                    assertTrue(copied(endpoint) == "$origin/mcp")
                    assertTrue(copied(copy, true) == "synthetic-only")
                }
                done.performClick()
                compose.onNodeWithText("Copy token").assertDoesNotExist()
                compose.onNodeWithText("Copy configuration").assertDoesNotExist()
                compose.onNodeWithContentDescription("MCP token").assertDoesNotExist()
                compose.onNodeWithText("Never expires").assertIsDisplayed()
                compose.onNodeWithText("Never used").assertIsDisplayed()
                val listEndpoint = compose.onNodeWithText("Copy endpoint").assertHasClickAction()
                val template = compose.onNodeWithText("Copy template").assertHasClickAction()
                save("api-token-list")
                if (hosted) {
                    assertTrue(copied(listEndpoint) == "$origin/mcp")
                    assertTrue(Json.parseToJsonElement(copied(template)) == expected("<token>"))
                }
                compose.onNodeWithContentDescription("Revoke Music assistant").performClick()
                save("api-token-revoke")
                compose.onNodeWithText("Cancel").performClick()
                assertEquals(5, server.requestCount)
                compose.onNodeWithContentDescription("Revoke Music assistant").performClick()
                compose.onNode(hasText("Revoke") and hasAnyAncestor(hasAnyDescendant(hasText("Cancel")))).performClick()
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Music assistant").fetchSemanticsNodes().isEmpty() }
                assertEquals(6, server.requestCount)
                compose.onNodeWithText("Create token").performClick()
                compose.onNodeWithText("Lifetime").performClick()
                compose.onNodeWithText("Custom date").performClick()
                compose.onNodeWithText("Set date").assertIsNotEnabled()
                save("api-token-date")
                compose.onNode(hasText("Cancel") and hasAnyAncestor(hasAnyDescendant(hasText("Set date")))).performClick()
                compose.onNode(hasSetTextAction()).performTextInput("At capacity")
                compose.onNodeWithText("Create").performScrollTo().performClick()
                waitFor("Token limit reached. Revoke an unused or expired token.")
                waitFor("Living room")
                save("api-token-limit")
                compose.onNodeWithContentDescription("ID …00000002", substring = true).performClick()
                compose.onNodeWithText("ID …00000002\n\nApps using", substring = true).assertIsDisplayed()
                save("api-token-duplicate")
                runBlocking { sessions.setManualOffline(true) }
                compose.onNodeWithText("Cancel").assertDoesNotExist()
                compose.onNodeWithText("Living room").assertDoesNotExist()
                compose.onNodeWithText("Create token").assertDoesNotExist()
                compose.onNodeWithText("Connect to manage MCP tokens.").assertIsDisplayed()
                compose.onNodeWithText("Copy endpoint").assertDoesNotExist()
                compose.onNodeWithText("Copy template").assertDoesNotExist()
                assertEquals(8, server.requestCount)
                save("api-token-offline")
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
