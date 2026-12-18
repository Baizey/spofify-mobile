package dev.spofify.mobile.feature.settings

import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.personal.ApiToken
import dev.spofify.mobile.core.personal.IssuedToken
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class McpSetupTest {
    @Test fun onlyTheOneTimeConfigurationContainsTheIssuedSecret() {
        val setup = McpSetup(ServerOrigin.parse("https://Music.Example:8443/"))
        val issued = IssuedToken(ApiToken("fixture", "Assistant", listOf("read"), 1, null, null), "mock-only-\"\\")
        assertEquals("https://music.example:8443/mcp", setup.endpoint)
        val configuration = setup.configuration(issued)
        assertTrue(configuration.contains("\n    \"mcpServers\""))
        assertTrue(Json.parseToJsonElement(configuration) == Json.parseToJsonElement(
            """{"mcpServers":{"spofify":{"url":"https://music.example:8443/mcp","headers":{"Authorization":"Bearer mock-only-\"\\"}}}}"""))
        val template = setup.template()
        assertFalse(template.contains("mock-only"))
        assertTrue(Json.parseToJsonElement(template) == Json.parseToJsonElement(
            """{"mcpServers":{"spofify":{"url":"https://music.example:8443/mcp","headers":{"Authorization":"Bearer <token>"}}}}"""))
    }
}
