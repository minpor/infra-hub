package dev.infrahub

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID

@ActiveProfiles("production")
@AutoConfigureMockMvc
@SpringBootTest(properties = [
    "hub.scheduling-enabled=false",
    "spring.datasource.url=\${HUB_TEST_DATABASE_URL}",
    "spring.security.oauth2.client.registration.github.client-id=test",
    "spring.security.oauth2.client.registration.github.client-secret=test",
    "hub.owner-github-id=7196546"
])
class PersonalSecretsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val mapper: ObjectMapper,
    private val jdbc: JdbcTemplate,
    private val queue: QueueStore
) {
    companion object {
        private val key = Files.createTempFile("personal-secret-test", ".key").also {
            Files.write(it, ByteArray(32).also(SecureRandom()::nextBytes))
        }

        @DynamicPropertySource @JvmStatic
        fun configure(registry: DynamicPropertyRegistry) {
            registry.add("hub.personal-secrets-key-file", key::toString)
        }

        @AfterAll @JvmStatic
        fun cleanup() { Files.deleteIfExists(key) }
    }

    private fun ownerPost(path: String, body: Map<String, Any>, expected: Int = 200): JsonNode {
        val response = mvc.post(path) {
            with(ownerLogin())
            with(csrf().asHeader())
            contentType = APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andReturn().response
        assertThat(response.status).isEqualTo(expected)
        assertThat(response.getHeader("Cache-Control")).contains("no-store")
        return mapper.readTree(response.contentAsByteArray)
    }

    private fun rpc(token: String, method: String, params: Map<String, Any> = emptyMap(), expected: Int = 200): JsonNode {
        val response = mvc.post("/mcp") {
            header("Authorization", "Bearer $token")
            header("Accept", "application/json, text/event-stream")
            contentType = APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params))
        }.andReturn().response
        assertThat(response.status).isEqualTo(expected)
        assertThat(response.getHeader("Cache-Control")).contains("no-store")
        return if (response.contentAsByteArray.isEmpty()) mapper.createObjectNode() else mapper.readTree(response.contentAsByteArray)
    }

    private fun mcpRead(token: String, name: String): JsonNode =
        rpc(token, "tools/call", mapOf("name" to "hub_get_secret", "arguments" to mapOf("name" to name)))["result"]["structuredContent"]

    private fun mcpList(token: String, expected: Int = 200): JsonNode =
        rpc(token, "tools/call", mapOf("name" to "hub_list_secrets", "arguments" to emptyMap<String, Any>()), expected)

    @Test
    fun `owner stores encrypted values and dedicated MCP keys grant only selected entries`() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        val base = "/api/personal-secrets"
        val first = "MCP_FIXTURE_TOKEN"
        val second = "MCP_FIXTURE_OTHER"
        val value = "fixture only\nкириллица"
        val updated = "next fixture"
        val tokens = mutableListOf<UUID>()
        try {
            mvc.get(base).andExpect { status { isUnauthorized() } }
            mvc.post("$base/$first/reveal") { with(ownerLogin()) }.andExpect { status { isForbidden() } }

            val created = ownerPost("$base/$first", mapOf("value" to value))["items"].single { it["name"].asText() == first }
            ownerPost("$base/$second", mapOf("value" to "other fixture"))
            assertThat(created.has("value")).isFalse()
            assertThat(ownerPost("$base/$first/reveal", emptyMap())["value"].asText()).isEqualTo(value)
            assertThat(jdbc.queryForObject("SELECT encrypted_value FROM personal_secrets WHERE name=?", String::class.java, first))
                .doesNotContain("fixture", "кириллица")

            val tokenPath = "/api/mcp-settings/tokens"
            val release = ownerPost(tokenPath, mapOf("name" to "Release fixture", "permissions" to listOf("READ")))
            tokens += UUID.fromString(release["id"].asText())
            assertThat(mcpRead(release["token"].asText(), first)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(rpc(release["token"].asText(), "tools/list")["result"]["tools"].map { it["name"].asText() }).doesNotContain("hub_list_secrets")
            assertThat(mcpList(release["token"].asText()).at("/result/structuredContent/error/code").asText()).isEqualTo("FORBIDDEN")

            val grant = mapOf("name" to "Secret fixture", "permissions" to listOf("SECRET_READ"), "secretIds" to listOf(created["id"].asText()))
            ownerPost(tokenPath, grant + ("permissions" to listOf("SECRET_READ", "RELEASE")), expected = 400)
            ownerPost(tokenPath, grant + ("secretIds" to emptyList<String>()), expected = 400)
            ownerPost(tokenPath, grant + ("expiresInDays" to 366), expected = 400)
            ownerPost(tokenPath, grant + ("secretIds" to listOf(created["id"].asText(), UUID.randomUUID().toString())), expected = 409)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mcp_tokens WHERE name='Secret fixture'", Int::class.java)).isZero()

            val key = ownerPost(tokenPath, grant)
            val tokenId = UUID.fromString(key["id"].asText()).also(tokens::add)
            val token = key["token"].asText()
            assertThat(rpc(token, "tools/list")["result"]["tools"].map { it["name"].asText() }).containsExactly("hub_list_secrets", "hub_get_secret")
            val listing = mcpList(token)["result"]
            val expectedNames = mapper.valueToTree<JsonNode>(mapOf("names" to listOf(first)))
            assertThat(listing["structuredContent"]).isEqualTo(expectedNames)
            assertThat(mapper.readTree(listing["content"][0]["text"].asText())).isEqualTo(expectedNames)
            assertThat(rpc(token, "resources/list")["result"]["resources"].size()).isZero()
            assertThat(rpc(token, "resources/read", mapOf("uri" to "infra-hub://release-guide")).has("error")).isTrue()
            assertThat(mcpRead(token, second)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpRead(token, "MISSING_FIXTURE")["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpRead(token, first)["value"].asText()).isEqualTo(value)
            mvc.get(base) { header("Authorization", "Bearer $token") }.andExpect { status { isUnauthorized() } }
            assertThat(jdbc.queryForList("SELECT secret_name FROM mcp_secret_reads WHERE token_id=?", String::class.java, tokenId)).containsExactly(first)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mcp_requests WHERE token_id=?", Int::class.java, tokenId)).isZero()
            val audit = mvc.get("/api/mcp-settings") { with(ownerLogin()) }.andReturn().response.contentAsString
            assertThat(audit).contains(first, "hub_get_secret").doesNotContain("fixture only", "кириллица")

            val replaced = ownerPost("$base/$first", mapOf("version" to created["version"].asText(), "value" to updated))
                .get("items").single { it["name"].asText() == first }
            assertThat(mcpRead(token, first)["value"].asText()).isEqualTo(updated)
            ownerPost("$base/$first", mapOf("version" to created["version"].asText(), "remove" to true), expected = 409)
            ownerPost("$base/$first", mapOf("version" to replaced["version"].asText(), "remove" to true))
            ownerPost("$base/$first", mapOf("value" to value))
            assertThat(mcpRead(token, first)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpList(token).at("/result/structuredContent/names").isEmpty).isTrue()

            ownerPost("$tokenPath/$tokenId/revoke", emptyMap())
            mcpList(token, expected = 401)
        } finally {
            for (id in tokens) jdbc.update("DELETE FROM mcp_tokens WHERE id=?", id)
            jdbc.update("DELETE FROM personal_secrets WHERE name IN (?,?)", first, second)
        }
    }

    @Test
    fun `permanent combined key reads future renamed secrets and retains project restrictions`() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        val base = "/api/personal-secrets"
        val first = "MCP_COMBINED_FIRST"
        val future = "MCP_COMBINED_FUTURE"
        val renamed = "MCP_COMBINED_RENAMED"
        val tokenPath = "/api/mcp-settings/tokens"
        val tokens = mutableListOf<UUID>()
        val project = queue.createProject(NewProject("Combined key project"))
        val other = queue.createProject(NewProject("Hidden from combined key"))
        try {
            val original = ownerPost("$base/$first", mapOf("value" to "existing fixture"))["items"].single { it["name"].asText() == first }
            val key = ownerPost(tokenPath, mapOf("name" to "Combined fixture", "permissions" to listOf("READ", "RELEASE", "SECRET_READ"), "projectIds" to listOf(project.id)))
            val id = UUID.fromString(key["id"].asText()).also(tokens::add)
            val token = key["token"].asText()
            val scoped = ownerPost(tokenPath, mapOf("name" to "Scoped fixture", "permissions" to listOf("SECRET_READ"), "secretIds" to listOf(original["id"].asText())))
            tokens += UUID.fromString(scoped["id"].asText())
            val scopedToken = scoped["token"].asText()
            val available = rpc(token, "tools/list")["result"]["tools"].map { it["name"].asText() }
            assertThat(available).contains("hub_list_secrets", "hub_get_secret", "hub_ensure_release", "hub_catalog").doesNotContain("hub_configure_runner")
            assertThat(rpc(token, "initialize")["result"]["instructions"].asText()).contains("hub_catalog", "hub_list_secrets", "hub_get_secret")
            val catalog = rpc(token, "tools/call", mapOf("name" to "hub_catalog", "arguments" to emptyMap<String, Any>()))["result"]["structuredContent"]
            assertThat(catalog["projects"].map { it["id"].asText() }).containsExactly(project.id.toString())
            assertThat(mcpRead(token, first)["value"].asText()).isEqualTo("existing fixture")

            ownerPost("$base/$future", mapOf("value" to "future fixture"))
            assertThat(mcpRead(token, future)["value"].asText()).isEqualTo("future fixture")
            val rename = mapOf("name" to renamed, "version" to original["version"].asText())
            ownerPost("$base/$first/rename", rename + ("name" to future), expected = 409)
            val renamedEntry = ownerPost("$base/$first/rename", rename)["items"].single { it["name"].asText() == renamed }
            assertThat(renamedEntry["id"]).isEqualTo(original["id"])
            assertThat(renamedEntry["version"]).isNotEqualTo(original["version"])
            assertThat(mcpRead(token, first)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpRead(token, renamed)["value"].asText()).isEqualTo("existing fixture")
            assertThat(mcpRead(scopedToken, renamed)["value"].asText()).isEqualTo("existing fixture")
            assertThat(mcpRead(scopedToken, future)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            val names = mcpList(token).at("/result/structuredContent/names").map(JsonNode::asText)
            assertThat(names).contains(future, renamed).doesNotContain(first).isSorted()
            assertThat(mcpList(scopedToken).at("/result/structuredContent/names").map(JsonNode::asText)).containsExactly(renamed)
            ownerPost("$base/$renamed/rename", rename, expected = 409)

            ownerPost("$tokenPath/$id/rename", mapOf("name" to "Other MCP client"))
            val settings = mapper.readTree(mvc.get("/api/mcp-settings") { with(ownerLogin()) }.andReturn().response.contentAsByteArray)
            val renamedToken = settings["tokens"].single { it["id"].asText() == id.toString() }
            assertThat(renamedToken["name"].asText()).isEqualTo("Other MCP client")
            assertThat(renamedToken["expiresAt"].isNull).isTrue()
            assertThat(renamedToken["allPersonalSecrets"].asBoolean()).isTrue()
            assertThat(mcpRead(token, future)["value"].asText()).isEqualTo("future fixture")
            val rotated = ownerPost("$tokenPath/$id/rotate", emptyMap())["token"].asText()
            rpc(token, "tools/list", expected = 401)
            assertThat(mcpRead(rotated, future)["value"].asText()).isEqualTo("future fixture")
            val rotatedScoped = ownerPost("$tokenPath/${scoped["id"].asText()}/rotate", emptyMap())["token"].asText()
            rpc(scopedToken, "tools/list", expected = 401)
            assertThat(mcpRead(rotatedScoped, renamed)["value"].asText()).isEqualTo("existing fixture")
            assertThat(mcpRead(rotatedScoped, future)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            ownerPost("$tokenPath/$id/revoke", emptyMap())
            rpc(rotated, "tools/list", expected = 401)
        } finally {
            for (id in tokens) jdbc.update("DELETE FROM mcp_tokens WHERE id=?", id)
            jdbc.update("DELETE FROM personal_secrets WHERE name IN (?,?,?)", first, future, renamed)
            jdbc.update("DELETE FROM projects WHERE id IN (?,?)", project.id, other.id)
        }
    }
}
