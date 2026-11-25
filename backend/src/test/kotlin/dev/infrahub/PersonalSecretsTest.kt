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
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login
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
    private val jdbc: JdbcTemplate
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
            with(oauth2Login())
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
            mvc.post("$base/$first/reveal") { with(oauth2Login()) }.andExpect { status { isForbidden() } }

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

            val grant = mapOf("name" to "Secret fixture", "permissions" to listOf("SECRET_READ"), "secretIds" to listOf(created["id"].asText()))
            ownerPost(tokenPath, grant + ("permissions" to listOf("SECRET_READ", "READ")), expected = 400)
            ownerPost(tokenPath, grant + ("expiresInDays" to 0), expected = 400)
            ownerPost(tokenPath, grant + ("secretIds" to listOf(created["id"].asText(), UUID.randomUUID().toString())), expected = 409)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mcp_tokens WHERE name='Secret fixture'", Int::class.java)).isZero()

            val key = ownerPost(tokenPath, grant)
            val tokenId = UUID.fromString(key["id"].asText()).also(tokens::add)
            val token = key["token"].asText()
            assertThat(rpc(token, "tools/list")["result"]["tools"].map { it["name"].asText() }).containsExactly("hub_get_secret")
            assertThat(rpc(token, "resources/list")["result"]["resources"].size()).isZero()
            assertThat(rpc(token, "resources/read", mapOf("uri" to "infra-hub://release-guide")).has("error")).isTrue()
            assertThat(mcpRead(token, second)["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpRead(token, "MISSING_FIXTURE")["error"]["code"].asText()).isEqualTo("FORBIDDEN")
            assertThat(mcpRead(token, first)["value"].asText()).isEqualTo(value)
            mvc.get(base) { header("Authorization", "Bearer $token") }.andExpect { status { isUnauthorized() } }
            assertThat(jdbc.queryForList("SELECT secret_name FROM mcp_secret_reads WHERE token_id=?", String::class.java, tokenId)).containsExactly(first)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM mcp_requests WHERE token_id=?", Int::class.java, tokenId)).isZero()
            val audit = mvc.get("/api/mcp-settings") { with(oauth2Login()) }.andReturn().response.contentAsString
            assertThat(audit).contains(first, "hub_get_secret").doesNotContain("fixture only", "кириллица")

            val replaced = ownerPost("$base/$first", mapOf("version" to created["version"].asText(), "value" to updated))
                .get("items").single { it["name"].asText() == first }
            assertThat(mcpRead(token, first)["value"].asText()).isEqualTo(updated)
            ownerPost("$base/$first", mapOf("version" to created["version"].asText(), "remove" to true), expected = 409)
            ownerPost("$base/$first", mapOf("version" to replaced["version"].asText(), "remove" to true))
            ownerPost("$base/$first", mapOf("value" to value))
            assertThat(mcpRead(token, first)["error"]["code"].asText()).isEqualTo("FORBIDDEN")

            ownerPost("$tokenPath/$tokenId/revoke", emptyMap())
            rpc(token, "tools/list", expected = 401)
        } finally {
            for (id in tokens) jdbc.update("DELETE FROM mcp_tokens WHERE id=?", id)
            jdbc.update("DELETE FROM personal_secrets WHERE name IN (?,?)", first, second)
        }
    }
}
