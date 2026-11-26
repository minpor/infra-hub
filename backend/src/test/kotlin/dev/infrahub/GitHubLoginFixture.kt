package dev.infrahub

import org.springframework.security.config.oauth2.client.CommonOAuth2Provider
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login

internal const val TEST_OWNER_GITHUB_ID = 7196546L

private val testGitHubRegistration = CommonOAuth2Provider.GITHUB.getBuilder("github")
    .clientId("fixture-id").clientSecret("fixture-secret").build()

internal fun githubLogin(id: Long, login: String) = oauth2Login().clientRegistration(testGitHubRegistration).attributes {
    it["id"] = id
    it["login"] = login
}

internal fun ownerLogin() = githubLogin(TEST_OWNER_GITHUB_ID, "fixture-owner")
