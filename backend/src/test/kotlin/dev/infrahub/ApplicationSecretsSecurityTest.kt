package dev.infrahub

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

@ActiveProfiles("production")
@AutoConfigureMockMvc
@SpringBootTest(properties = ["hub.scheduling-enabled=false", "spring.datasource.url=\${HUB_TEST_DATABASE_URL}", "spring.security.oauth2.client.registration.github.client-id=test-id", "spring.security.oauth2.client.registration.github.client-secret=test-secret", "HUB_PUBLIC_URL=https://infra-hub.minpor.ru", "hub.owner-github-id=7196546"])
class ApplicationSecretsSecurityTest @Autowired constructor(private val mvc: MockMvc) {
    @Test fun `secrets require owner session and mutation requires csrf`() {
        val path = "/api/applications/${UUID.randomUUID()}/secrets"
        mvc.get(path).andExpect { status { isUnauthorized() } }
        mvc.post("$path/TOKEN") { contentType = org.springframework.http.MediaType.APPLICATION_JSON; content = "{\"value\":\"fixture\"}" }.andExpect { status { isForbidden() } }
        mvc.post("$path/TOKEN") {
            with(oauth2Login())
            contentType = org.springframework.http.MediaType.APPLICATION_JSON
            content = "{\"value\":\"fixture\"}"
        }.andExpect { status { isForbidden() } }
    }
}
