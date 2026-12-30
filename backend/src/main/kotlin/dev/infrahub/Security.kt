package dev.infrahub

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.util.matcher.AntPathRequestMatcher
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

private fun OAuth2User.githubId() = (attributes["id"] as? Number)?.toLong()

private fun Authentication.githubId() = (this as? OAuth2AuthenticationToken)
    ?.takeIf { it.isAuthenticated && it.authorizedClientRegistrationId == "github" }?.principal?.githubId()

@Configuration
@Profile("!worker & !production")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class LocalSecurity {
    @Bean fun localChain(http: HttpSecurity): SecurityFilterChain = http
        .csrf { it.disable() }
        .authorizeHttpRequests { it.anyRequest().permitAll() }
        .build()
}

@Configuration
@Profile("production")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class ProductionSecurity(private val webAccess: GitHubWebAccess) {
    @Bean fun githubUserService(): OAuth2UserService<OAuth2UserRequest, OAuth2User> {
        val delegate = DefaultOAuth2UserService()
        return OAuth2UserService { request ->
            val user = delegate.loadUser(request)
            val id = user.githubId()
            if (id == null || !webAccess.signIn(id, user.getAttribute<String>("login").orEmpty())) {
                throw OAuth2AuthenticationException(OAuth2Error("access_denied"), "GitHub account cannot sign in to Infra Hub")
            }
            user
        }
    }

    @Bean fun productionChain(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests {
            it.requestMatchers("/api/health").permitAll()
                .requestMatchers("/internal/builds/*/source", "/internal/builds/*/environment").permitAll() // Separate worker credential and lease checks in WorkerSources.
                .requestMatchers("/oauth2/**", "/login/oauth2/**").permitAll()
                .requestMatchers(
                    "/api/web-access", "/api/web-access/**",
                    "/api/image-cleanup", "/api/image-cleanup/**",
                    "/api/mcp-settings", "/api/mcp-settings/**",
                    "/api/personal-secrets", "/api/personal-secrets/**",
                    "/api/applications/*/secrets", "/api/applications/*/secrets/**"
                ).access { authentication, _ -> AuthorizationDecision(webAccess.isOwner(authentication.get().githubId())) }
                .anyRequest().access { authentication, _ -> AuthorizationDecision(webAccess.allowed(authentication.get().githubId())) }
        }
        .oauth2Login { login ->
            login.userInfoEndpoint { it.userService(githubUserService()) }
                .defaultSuccessUrl("/", true)
                .failureUrl("/?login=denied")
        }
        .csrf { csrf -> csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse()) }
        .exceptionHandling { it.defaultAuthenticationEntryPointFor(
            HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), AntPathRequestMatcher("/api/**")
        ) }
        .logout { it.logoutUrl("/logout").logoutSuccessUrl("/").invalidateHttpSession(true).deleteCookies("JSESSIONID", "XSRF-TOKEN") }
        .build()
}

@RestController
@Profile("production")
class ProductionSession(private val webAccess: GitHubWebAccess) {
    @GetMapping("/api/session") fun session(authentication: OAuth2AuthenticationToken) = mapOf(
        "login" to authentication.principal.getAttribute<String>("login"),
        "owner" to webAccess.isOwner(authentication.githubId())
    )
    @GetMapping("/api/csrf") fun csrf(token: CsrfToken): Map<String, String> = mapOf("token" to token.token)
}
