package dev.spofify.mobile.feature.settings

import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.personal.IssuedToken
import kotlinx.serialization.json.*

private val prettyJson = Json { prettyPrint = true }

/** Only the endpoint is retained. Build the clipboard text on demand. */
internal class McpSetup(origin: ServerOrigin) {
    val endpoint = "${origin.value}/mcp"

    fun template() = json("<token>")
    fun configuration(issued: IssuedToken) = json(issued.secret)

    private fun json(token: String) = prettyJson.encodeToString(buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("spofify") {
                put("url", endpoint)
                putJsonObject("headers") { put("Authorization", "Bearer $token") }
            }
        }
    })
}
