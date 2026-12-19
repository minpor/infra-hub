package dev.infrahub

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.auth.oauth2.ServiceAccountCredentials
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration

@Service
@Profile("!worker")
class GooglePlayReleases(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    @param:Value("\${hub.google-play-enabled:false}") private val enabled: Boolean,
    @param:Value("\${hub.google-play-application-id:}") private val applicationId: String,
    @param:Value("\${hub.google-play-credentials-file:/run/google-play/service-account.json}") private val credentialsFile: String,
    @Value("\${hub.google-play-track:alpha}") track: String
) {
    private val releaseTrack = GooglePlayTrack.entries.firstOrNull { it.id == track }
        ?: throw IllegalArgumentException("Google Play: допустимые каналы — alpha и production")
    val trackLabel: String get() = releaseTrack.label

    private val credentials by lazy {
        val file = Path.of(credentialsFile)
        require(Files.size(file) in 1..65536) { "Google Play: неверный файл учётных данных" }
        val bytes = Files.readAllBytes(file)
        val json = mapper.readTree(bytes)
        require(json.path("type").asText() == "service_account" && json.path("token_uri").asText() == "https://oauth2.googleapis.com/token")
        ServiceAccountCredentials.fromStream(bytes.inputStream()).createScoped("https://www.googleapis.com/auth/androidpublisher")
    }

    internal fun applies(app: HubApplication): Boolean {
        if (!enabled || app.id.toString() != applicationId) return false
        require(app.kind == "ANDROID" && app.configuration["target"] == "prod" && app.configuration["package"] == "ru.aukni.app") {
            "Google Play: подключение допускается только для Android PROD Аукни"
        }
        return true
    }

    private fun client() = GooglePlayClient(mapper) {
        credentials.refreshIfExpired()
        credentials.accessToken.tokenValue
    }

    // Google allows only one open edit per principal. Serialize API inspections with deployer uploads.
    private fun <T : Any> locked(block: () -> T): T = tx.execute {
        jdbc.execute("SELECT pg_advisory_xact_lock(4821903)")
        block()
    }!!

    fun check(app: HubApplication): Map<String, Any> {
        require(applies(app)) { "Google Play: подключение выключено для этого приложения" }
        return mapOf("packageName" to "ru.aukni.app", "track" to releaseTrack.id, "highestVersionCode" to locked { client().highestCode() })
    }

    fun nextCode(app: HubApplication, published: Int): Int {
        val highest = if (applies(app)) locked { maxOf(published, client().highestCode()) } else published
        return Math.addExact(highest, 1).also { require(it in 1..2100000000) }
    }

    fun publish(app: HubApplication, bundle: Path, mapping: Path, version: String, code: Int, receipt: Path): String? {
        if (!applies(app)) return null
        val result = locked { client().publish(bundle, mapping, version, code, releaseTrack) }
        Files.writeString(receipt, mapper.writeValueAsString(result))
        return "Google Play $trackLabel: версия $version ($code) передана; доступность зависит от проверки Google."
    }
}

internal enum class GooglePlayTrack(val id: String, val label: String) {
    ALPHA("alpha", "Alpha"),
    PRODUCTION("production", "Production")
}

data class GooglePlayReceipt(val packageName: String, val track: String, val versionCode: Int, val sha256: String, val state: String, val reused: Boolean)

internal class GooglePlayClient(
    private val mapper: ObjectMapper,
    private val base: String = "https://androidpublisher.googleapis.com",
    private val token: () -> String
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val root = "/androidpublisher/v3/applications/ru.aukni.app/edits"

    private fun request(method: String, path: String, body: JsonNode? = null, file: Path? = null, type: String = "application/json"): JsonNode {
        try {
            val payload = when {
                file != null -> HttpRequest.BodyPublishers.ofFile(file)
                body != null -> HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))
                else -> HttpRequest.BodyPublishers.noBody()
            }
            val request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(if (file == null) 30 else 180))
                .header("Authorization", "Bearer ${token()}").header("Content-Type", type).method(method, payload).build()
            val response = http.send(request, limitedBody(1024 * 1024))
            if (response.statusCode() !in 200..299) {
                val inReview = runCatching { mapper.readTree(response.body()).path("error").path("details").any { it.path("reason").asText() == "CHANGES_ALREADY_IN_REVIEW" } }.getOrDefault(false)
                throw RunnerFailure(if (inReview) "Google Play: уже идёт проверка; дождитесь её окончания и повторите публикацию." else "Google Play: HTTP ${response.statusCode()} при $method ${path.substringBefore('?')}")
            }
            return if (response.body().isEmpty()) mapper.createObjectNode() else mapper.readTree(response.body())
        } catch (failure: RunnerFailure) {
            throw failure
        } catch (_: Exception) {
            // Tokens, private keys and Google error bodies must never reach release logs.
            throw RunnerFailure("Google Play: запрос не выполнен; проверьте доступ сервисного аккаунта и повторите операцию.")
        }
    }

    private fun <T> edit(block: (String) -> T): T {
        val id = request("POST", root, mapper.createObjectNode()).path("id").asText()
        require(id.matches(Regex("[A-Za-z0-9_-]{1,200}"))) { "Google Play: неверный edit id" }
        val path = "$root/$id"
        try { return block(path) } finally { runCatching { request("DELETE", path) } }
    }

    private fun list(edit: String, resource: String): List<JsonNode> {
        val nodes = request("GET", "$edit/$resource").path(resource)
        if (nodes.isMissingNode) return emptyList()
        require(nodes.isArray) { "Google Play: неверный список $resource" }
        return nodes.toList()
    }

    private fun code(node: JsonNode): Int {
        val value = node.asText().toLongOrNull()
        require(value != null && value in 1..2100000000) { "Google Play: неверный versionCode" }
        return value.toInt()
    }

    private fun assigned(tracks: List<JsonNode>) = tracks.flatMap { it.path("releases").toList() }.flatMap { it.path("versionCodes").toList() }.map(::code)

    fun highestCode(): Int = edit { edit ->
        (assigned(list(edit, "tracks")) + list(edit, "bundles").map { code(it.path("versionCode")) } + list(edit, "apks").map { code(it.path("versionCode")) }).maxOrNull() ?: 0
    }

    fun publish(bundle: Path, mapping: Path, version: String, versionCode: Int, releaseTrack: GooglePlayTrack): GooglePlayReceipt = edit { edit ->
        require(versionCode in 1..2100000000)
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(bundle).use { input -> val buffer = ByteArray(8192); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        val tracks = list(edit, "tracks")
        val releases = tracks.firstOrNull { it.path("track").asText() == releaseTrack.id }?.path("releases")?.toList().orEmpty()
        val existing = list(edit, "bundles").firstOrNull { code(it.path("versionCode")) == versionCode }
        fun verify(bundle: JsonNode) {
            require(code(bundle.path("versionCode")) == versionCode && bundle.path("sha256").asText().equals(sha, ignoreCase = true)) { "Google Play: versionCode занят другим AAB или checksum не совпадает" }
        }
        if (existing != null) verify(existing)
        if (existing != null && releases.any { it.path("status").asText() == "completed" && it.path("versionCodes").any { value -> code(value) == versionCode } }) {
            return@edit GooglePlayReceipt("ru.aukni.app", releaseTrack.id, versionCode, sha, "SUBMITTED", true)
        }
        require(releases.none { it.path("status").asText() in setOf("draft", "inProgress", "halted") }) { "Google Play ${releaseTrack.label}: есть незавершённый выпуск; завершите его в консоли" }
        require(versionCode > (assigned(tracks).maxOrNull() ?: 0)) { "Google Play: уже назначена более новая версия; запустите новую сборку" }
        if (existing == null) verify(request("POST", "/upload$edit/bundles?uploadType=media", file = bundle, type = "application/octet-stream"))
        if (Files.isRegularFile(mapping)) request("POST", "/upload$edit/apks/$versionCode/deobfuscationFiles/proguard?uploadType=media", file = mapping, type = "application/octet-stream")
        val release = mapper.createObjectNode().put("name", "$version ($versionCode)").put("status", "completed")
        release.putArray("versionCodes").add(versionCode.toString())
        val track = mapper.createObjectNode().put("track", releaseTrack.id)
        track.putArray("releases").add(release)
        request("PUT", "$edit/tracks/${releaseTrack.id}", track)
        request("POST", "$edit:validate")
        request("POST", "$edit:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
        GooglePlayReceipt("ru.aukni.app", releaseTrack.id, versionCode, sha, "SUBMITTED", false)
    }
}
