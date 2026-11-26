package dev.infrahub

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI

data class GitHubWebAccessEntry(val githubId: String, val login: String)
data class NewGitHubWebAccess(val login: String)

@Service
@Profile("production")
class GitHubWebAccess(
    private val jdbc: JdbcTemplate,
    private val http: GitHubHttp,
    private val json: ObjectMapper,
    @param:Value("\${hub.owner-github-id}") private val ownerId: Long
) {
    private val loginPattern = Regex("[a-zA-Z0-9]+(?:-[a-zA-Z0-9]+)*")

    fun isOwner(id: Long?) = id == ownerId

    fun allowed(id: Long?): Boolean = id != null && (isOwner(id) || jdbc.queryForObject(
        "SELECT EXISTS(SELECT 1 FROM github_web_access WHERE github_id=?)", Boolean::class.java, id
    ) == true)

    fun signIn(id: Long, login: String): Boolean {
        if (isOwner(id)) return true
        return validLogin(login) && jdbc.update("UPDATE github_web_access SET login=? WHERE github_id=?", login, id) == 1
    }

    fun list(): List<GitHubWebAccessEntry> = jdbc.query(
        "SELECT github_id,login FROM github_web_access ORDER BY lower(login),github_id"
    ) { row, _ -> GitHubWebAccessEntry(row.getString("github_id"), row.getString("login")) }

    fun grant(input: NewGitHubWebAccess) {
        val login = input.login.trim().removePrefix("@")
        require(validLogin(login)) { "Введите логин GitHub" }
        val (status, body) = http.get(URI.create("https://api.github.com/users/$login"), limit = 65536)
        require(status != 404) { "Аккаунт GitHub не найден" }
        if (status != 200) throw RepositoryFailure("Не удалось проверить аккаунт в GitHub. Повторите запрос позже.")
        val profile = json.readTree(body)
        val id = profile.path("id").asLong()
        val canonicalLogin = profile.path("login").asText()
        require(profile.path("type").asText() == "User") { "Укажите логин пользователя GitHub" }
        require(id > 0 && canonicalLogin.equals(login, ignoreCase = true)) { "Аккаунт GitHub не найден" }
        require(!isOwner(id)) { "У владельца уже есть доступ" }
        jdbc.update(
            "INSERT INTO github_web_access(github_id,login) VALUES (?,?) ON CONFLICT (github_id) DO UPDATE SET login=excluded.login",
            id, canonicalLogin
        )
    }

    fun revoke(id: Long) {
        require(!isOwner(id)) { "Доступ владельца задаётся настройками сервера" }
        jdbc.update("DELETE FROM github_web_access WHERE github_id=?", id)
    }

    private fun validLogin(login: String) = login.length in 1..39 && loginPattern.matches(login)
}

@RestController
@Profile("production")
@RequestMapping("/api/web-access")
class GitHubWebAccessApi(private val access: GitHubWebAccess) {
    @GetMapping fun list() = access.list()

    @PostMapping fun grant(@RequestBody input: NewGitHubWebAccess): List<GitHubWebAccessEntry> {
        access.grant(input)
        return access.list()
    }

    @PostMapping("/{id}/revoke") fun revoke(@PathVariable id: Long): List<GitHubWebAccessEntry> {
        access.revoke(id)
        return access.list()
    }
}
