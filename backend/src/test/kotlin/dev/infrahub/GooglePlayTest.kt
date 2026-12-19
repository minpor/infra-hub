package dev.infrahub

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

class GooglePlayTest {
    @TempDir lateinit var directory: Path
    private val mapper = jacksonObjectMapper()
    private val root = "/androidpublisher/v3/applications/ru.aukni.app/edits"
    private val calls = mutableListOf<Pair<String, String>>()
    private val bodies = mutableMapOf<String, String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private var tracks = """{"tracks":[{"track":"alpha","releases":[{"status":"completed","versionCodes":["168"]}]}]}"""
    private var bundles = """{"bundles":[]}"""
    private var apks = """{"apks":[]}"""
    private var commitStatus = 200
    private var commitBody = "{}"
    private val bundle by lazy { Files.writeString(directory.resolve("aukni.aab"), "signed test AAB") }
    private val sha by lazy { MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(bundle)).joinToString("") { "%02x".format(it) } }

    init {
        server.createContext("/") { exchange ->
            synchronized(calls) { calls.add(exchange.requestMethod to exchange.requestURI.toString()) }
            assertThat(exchange.requestHeaders.getFirst("Authorization")).isEqualTo("Bearer secret-test-token")
            val path = exchange.requestURI.path
            bodies[path] = exchange.requestBody.readAllBytes().decodeToString()
            val response = when {
                exchange.requestMethod == "DELETE" -> 200 to "{}"
                path == root -> 200 to """{"id":"edit-1"}"""
                path == "$root/edit-1/tracks" -> 200 to tracks
                path == "$root/edit-1/bundles" -> 200 to bundles
                path == "$root/edit-1/apks" -> 200 to apks
                path == "/upload$root/edit-1/bundles" -> 200 to """{"versionCode":169,"sha256":"$sha"}"""
                path == "$root/edit-1:commit" -> commitStatus to commitBody
                else -> 200 to "{}"
            }
            exchange.sendResponseHeaders(response.first, response.second.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(response.second.toByteArray()) }
        }
        server.start()
    }
    private fun client() = GooglePlayClient(mapper, "http://127.0.0.1:${server.address.port}") { "secret-test-token" }
    private fun publish(track: GooglePlayTrack = GooglePlayTrack.ALPHA) = client().publish(bundle, directory.resolve("mapping.txt"), "0.9.11", 169, track)
    @AfterEach fun stop() { server.stop(0) }

    @Test fun `version floor includes unused uploaded bundles apks and every track`() {
        bundles = """{"bundles":[{"versionCode":172}]}"""
        apks = """{"apks":[{"versionCode":170}]}"""
        assertThat(client().highestCode()).isEqualTo(172)
        assertThat(calls.last()).isEqualTo("DELETE" to "$root/edit-1")
    }

    @Test fun `upload sets only alpha and never cancels pending review`() {
        Files.writeString(directory.resolve("mapping.txt"), "proguard mapping")
        val receipt = publish()
        assertThat(receipt.track).isEqualTo("alpha")
        assertThat(receipt.sha256).isEqualTo(sha)
        assertThat(receipt.reused).isFalse()
        val track = mapper.readTree(bodies["$root/edit-1/tracks/alpha"])
        assertThat(track.path("releases")[0].path("versionCodes")[0].asText()).isEqualTo("169")
        assertThat(track.path("releases")[0].path("status").asText()).isEqualTo("completed")
        assertThat(calls).contains("POST" to "$root/edit-1:validate", "POST" to "$root/edit-1:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW", "POST" to "/upload$root/edit-1/apks/169/deobfuscationFiles/proguard?uploadType=media")
        assertThat(calls.none { it.second.contains("production") }).isTrue()
    }

    @Test fun `repeating same signed bundle already on alpha is read only`() {
        tracks = """{"tracks":[{"track":"alpha","releases":[{"status":"completed","versionCodes":["169"]}]}]}"""
        bundles = """{"bundles":[{"versionCode":169,"sha256":"$sha"}]}"""
        assertThat(publish().reused).isTrue()
        assertThat(calls.none { it.first == "PUT" || it.second.startsWith("/upload") || it.second.contains(":commit") }).isTrue()
    }

    @Test fun `production release updates production only and preserves ongoing reviews`() {
        tracks = """{"tracks":[{"track":"alpha","releases":[{"status":"completed","versionCodes":["168"]}]},{"track":"production","releases":[{"status":"completed","versionCodes":["167"]}]}]}"""
        val receipt = publish(GooglePlayTrack.PRODUCTION)
        assertThat(receipt.track).isEqualTo("production")
        assertThat(receipt.state).isEqualTo("SUBMITTED")
        assertThat(calls.filter { it.first == "PUT" }).containsExactly("PUT" to "$root/edit-1/tracks/production")
        val track = mapper.readTree(bodies["$root/edit-1/tracks/production"])
        assertThat(track.path("track").asText()).isEqualTo("production")
        assertThat(track.path("releases")[0].path("versionCodes")[0].asText()).isEqualTo("169")
        assertThat(track.path("releases")[0].path("status").asText()).isEqualTo("completed")
        assertThat(calls).contains("POST" to "$root/edit-1:validate", "POST" to "$root/edit-1:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
    }

    @Test fun `repeating the production release uses existing signed bundle`() {
        tracks = """{"tracks":[{"track":"production","releases":[{"status":"completed","versionCodes":["169"]}]}]}"""
        bundles = """{"bundles":[{"versionCode":169,"sha256":"$sha"}]}"""
        val receipt = publish(GooglePlayTrack.PRODUCTION)
        assertThat(receipt.track).isEqualTo("production")
        assertThat(receipt.reused).isTrue()
        assertThat(calls.none { it.first == "PUT" || it.second.startsWith("/upload") || it.second.contains(":commit") }).isTrue()
    }

    @Test fun `unfinished production release blocks replacement`() {
        tracks = """{"tracks":[{"track":"production","releases":[{"status":"inProgress","versionCodes":["168"]}]}]}"""
        assertThatThrownBy { publish(GooglePlayTrack.PRODUCTION) }.hasMessageContaining("Production").hasMessageContaining("незавершённый")
        assertThat(calls.none { it.first == "PUT" || it.second.startsWith("/upload") }).isTrue()
    }

    @Test fun `different bytes at same code cannot overwrite release`() {
        bundles = """{"bundles":[{"versionCode":169,"sha256":"different"}]}"""
        assertThatThrownBy { publish() }.hasMessageContaining("checksum")
        assertThat(calls.none { it.first == "PUT" || it.second.startsWith("/upload") }).isTrue()
    }

    @Test fun `unfinished alpha release and stale versions block upload`() {
        tracks = """{"tracks":[{"track":"alpha","releases":[{"status":"draft","versionCodes":["168"]}]}]}"""
        assertThatThrownBy { publish() }.hasMessageContaining("незавершённый")
        tracks = """{"tracks":[{"track":"production","releases":[{"status":"completed","versionCodes":["170"]}]}]}"""
        assertThatThrownBy { publish() }.hasMessageContaining("более новая")
        assertThat(calls.none { it.first == "PUT" || it.second.startsWith("/upload") }).isTrue()
    }

    @Test fun `Google errors never disclose response body or credentials`() {
        commitStatus = 400
        commitBody = """{"error":{"message":"secret-test-token PRIVATE KEY","details":[{"reason":"CHANGES_ALREADY_IN_REVIEW"}]}}"""
        assertThatThrownBy { publish() }.isInstanceOf(RunnerFailure::class.java).hasMessageContaining("идёт проверка").hasMessageNotContaining("secret-test-token").hasMessageNotContaining("PRIVATE KEY")
        assertThat(calls.last()).isEqualTo("DELETE" to "$root/edit-1")
    }

    @Test fun `malformed code fails closed`() {
        bundles = """{"bundles":[{"versionCode":"2147483648"}]}"""
        assertThatThrownBy { client().highestCode() }.hasMessageContaining("versionCode")
    }

    @Test fun `connection is opt in for one prod application only`() {
        val id = UUID.randomUUID()
        fun service(enabled: Boolean, track: String = "alpha") = GooglePlayReleases(mock(JdbcTemplate::class.java), mock(TransactionTemplate::class.java), mapper, enabled, id.toString(), "/nonexistent", track)
        fun app(target: String, appId: UUID = id) = HubApplication(appId, UUID.randomUUID(), UUID.randomUUID(), "Android", null, 8080, "/", emptyList(), null, "ANDROID", mapOf("target" to target, "package" to "ru.aukni.app"))
        assertThat(service(false).nextCode(app("prod"), 168)).isEqualTo(169)
        assertThat(service(true).applies(app("prod"))).isTrue()
        assertThat(service(true).applies(app("prod", UUID.randomUUID()))).isFalse()
        assertThatThrownBy { service(true).applies(app("dev")) }.hasMessageContaining("PROD")
        assertThat(service(true, "production").trackLabel).isEqualTo("Production")
        assertThatThrownBy { service(true, "unknown") }.hasMessageContaining("alpha и production")
    }
}
