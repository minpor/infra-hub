package dev.infrahub

import org.junit.jupiter.api.Test
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.mock.web.MockHttpSession
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.net.URI
import java.util.UUID

@ActiveProfiles("production")
@AutoConfigureMockMvc
@SpringBootTest(properties = [
    "hub.scheduling-enabled=false",
    "spring.datasource.url=\${HUB_TEST_DATABASE_URL}",
    "spring.security.oauth2.client.registration.github.client-id=test-id",
    "spring.security.oauth2.client.registration.github.client-secret=test-secret",
    "HUB_PUBLIC_URL=https://infra-hub.minpor.ru",
    "hub.owner-github-id=7196546"
])
class ProductionSecurityTest @Autowired constructor(private val mvc: MockMvc, private val json: ObjectMapper, private val webAccess: GitHubWebAccess) {
    @MockitoBean lateinit var github: GitHubHttp

    private fun MockHttpServletRequestDsl.browserCsrf() {
        val response = mvc.get("/api/csrf") { with(ownerLogin()) }.andExpect { status { isOk() } }.andReturn().response
        cookie(requireNotNull(response.getCookie("XSRF-TOKEN")))
        header("X-XSRF-TOKEN", json.readTree(response.contentAsString)["token"].asText())
    }

    @Test fun `health is public while projects and session require login`() {
        mvc.get("/api/health").andExpect { status { isOk() } }
        mvc.get("/api/projects").andExpect { status { isUnauthorized() } }
        mvc.get("/api/applications").andExpect { status { isUnauthorized() } }
        mvc.get("/api/deployments").andExpect { status { isUnauthorized() } }
        mvc.get("/api/projects") { header("Accept", "*/*") }.andExpect { status { isUnauthorized() } }
        mvc.get("/api/servers").andExpect { status { isUnauthorized() } }
        mvc.get("/api/session").andExpect { status { isUnauthorized() } }
        mvc.get("/api/runner/metrics").andExpect { status { isUnauthorized() } }
    }

    @Test fun `owner can read bounded live runner history without caching`() {
        mvc.get("/api/runner/metrics?minutes=5") { with(ownerLogin()) }.andExpect {
            status { isOk() }
            header { string("Cache-Control", "no-store") }
            jsonPath("$.intervalSeconds") { value(3) }
            jsonPath("$.samples") { isArray() }
        }
        mvc.get("/api/runner/metrics?minutes=600") { with(ownerLogin()) }.andExpect { status { isBadRequest() } }
    }

    @Test fun `owner session cannot substitute for worker credentials`() {
        mvc.get("/internal/builds/${UUID.randomUUID()}/source") {
            with(ownerLogin())
            header("X-Worker-Id", UUID.randomUUID())
        }.andExpect { status { isUnauthorized() } }
    }

    @Test fun `server changes require CSRF even for a logged in user`() {
        listOf("/api/projects/${UUID.randomUUID()}/source-provider", "/api/applications", "/api/applications/${UUID.randomUUID()}/deployments", "/api/applications/${UUID.randomUUID()}/rollback", "/api/deployments/${UUID.randomUUID()}/retry", "/api/servers", "/api/servers/${UUID.randomUUID()}/trust", "/api/servers/${UUID.randomUUID()}/check").forEach { path ->
            mvc.post(path) { with(ownerLogin()); contentType = org.springframework.http.MediaType.APPLICATION_JSON; content = "{}" }
                .andExpect { status { isForbidden() } }
        }
    }

    @Test fun `unauthenticated mutation cannot create a project`() {
        mvc.post("/api/projects") {
            contentType = org.springframework.http.MediaType.APPLICATION_JSON
            content = """{"name":"forbidden"}"""
        }.andExpect { status { isForbidden() } }
    }

    @Test fun `token from csrf endpoint authorizes authenticated mutation`() {
        mvc.post("/api/projects") {
            with(ownerLogin())
            browserCsrf()
            contentType = org.springframework.http.MediaType.APPLICATION_JSON
            content = """{"name":"CSRF ${UUID.randomUUID()}"}"""
        }.andExpect { status { isCreated() } }
    }

    @Test fun `owner grants GitHub ID and revokes already authenticated requests`() {
        val accessPath = "/api/web-access"
        val memberId = 90210555L
        val account = "$accessPath/$memberId/revoke"
        val initial = githubLogin(memberId, "Fixture-operator")
        `when`(github.get(URI.create("https://api.github.com/users/fixture-operator"), limit = 65536))
            .thenReturn(200 to """{"id":$memberId,"login":"Fixture-operator","type":"User"}""".toByteArray())

        mvc.get(accessPath).andExpect { status { isUnauthorized() } }
        mvc.get("/api/session") { with(ownerLogin()) }.andExpect {
            status { isOk() }
            jsonPath("$.login") { value("fixture-owner") }
            jsonPath("$.owner") { value(true) }
        }
        mvc.get("/api/projects") { with(initial) }.andExpect { status { isForbidden() } }
        assertThat(webAccess.signIn(memberId, "Fixture-operator")).isFalse()
        mvc.post(accessPath) {
            with(ownerLogin())
            contentType = APPLICATION_JSON
            content = """{"login":"fixture-operator"}"""
        }.andExpect { status { isForbidden() } }

        try {
            repeat(2) {
                mvc.post(accessPath) {
                    with(ownerLogin())
                    browserCsrf()
                    contentType = APPLICATION_JSON
                    content = """{"login":" @fixture-operator "}"""
                }.andExpect {
                    status { isOk() }
                    jsonPath("$[0].githubId") { value(memberId.toString()) }
                    jsonPath("$[0].login") { value("Fixture-operator") }
                    jsonPath("$.length()") { value(1) }
                }
            }
            assertThat(webAccess.signIn(memberId, "renamed-operator")).isTrue()
            val renamed = githubLogin(memberId, "renamed-operator")
            val session = mvc.get("/api/session") { with(renamed) }.andExpect {
                status { isOk() }
                jsonPath("$.owner") { value(false) }
            }.andReturn().request.getSession(false) as MockHttpSession
            mvc.get("/api/projects") { this.session = session }.andExpect { status { isOk() } }
            mvc.get("/api/projects") { with(githubLogin(memberId + 1, "Fixture-operator")) }.andExpect { status { isForbidden() } }
            for (path in listOf(accessPath, "/api/mcp-settings", "/api/personal-secrets", "/api/applications/${UUID.randomUUID()}/secrets")) {
                mvc.get(path) { this.session = session }.andExpect { status { isForbidden() } }
            }
            mvc.post(account) { this.session = session; browserCsrf() }.andExpect { status { isForbidden() } }
            mvc.post("$accessPath/$TEST_OWNER_GITHUB_ID/revoke") { with(ownerLogin()); browserCsrf() }.andExpect { status { isBadRequest() } }
            mvc.get(accessPath) { with(ownerLogin()) }.andExpect { jsonPath("$[0].login") { value("renamed-operator") } }
            mvc.post(account) { with(ownerLogin()); browserCsrf() }.andExpect { status { isOk() } }
            mvc.get("/api/projects") { this.session = session }.andExpect { status { isForbidden() } }
            assertThat(webAccess.signIn(memberId, "renamed-operator")).isFalse()
        } finally {
            webAccess.revoke(memberId)
        }
    }

    @Test fun `invalid GitHub login never grants access`() {
        `when`(github.get(URI.create("https://api.github.com/users/missing-account"), limit = 65536)).thenReturn(404 to ByteArray(0))
        for (login in listOf("missing-account", "github.com/owner")) {
            mvc.post("/api/web-access") {
                with(ownerLogin())
                browserCsrf()
                contentType = APPLICATION_JSON
                content = json.writeValueAsString(mapOf("login" to login))
            }.andExpect { status { isBadRequest() } }
        }
    }
}
