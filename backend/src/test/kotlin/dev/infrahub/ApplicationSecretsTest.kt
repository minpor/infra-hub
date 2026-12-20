package dev.infrahub

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["hub.scheduling-enabled=false", "spring.datasource.url=\${HUB_TEST_DATABASE_URL}"])
class ApplicationSecretsTest @Autowired constructor(private val secrets: ApplicationSecrets, private val store: DeploymentStore, private val queue: QueueStore, private val jdbc: JdbcTemplate) {
    companion object {
        private val key = Files.createTempFile("hub-secret-test-", ".key").also { Files.write(it, ByteArray(32).also(SecureRandom()::nextBytes)); it.toFile().deleteOnExit() }
        @JvmStatic @DynamicPropertySource fun properties(registry: DynamicPropertyRegistry) { registry.add("hub.secrets-key-file") { key.toString() } }
    }
    private lateinit var app: HubApplication
    private lateinit var project: Project
    @BeforeEach fun setup() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        jdbc.execute("TRUNCATE projects, servers CASCADE")
        project = queue.createProject(NewProject("Secrets"))
        val server = UUID.randomUUID()
        jdbc.update("INSERT INTO servers(id,name,host,port,username,public_key,host_key,status) VALUES (?,?,'server.test',22,'deploy','fixture','fixture','READY')", server, "Test")
        app = store.create(NewApplication(UUID.randomUUID(), project.id, server, "DEV", 18090, 8080))
    }
    private fun version() = jdbc.queryForObject("SELECT version FROM application_secrets WHERE application_id=? AND name='TOKEN'", UUID::class.java, app.id)!!
    @Test fun `cipher binds ciphertext to application and key with fresh nonces`() {
        val cipher = SecretCipher(key.toString())
        val a = cipher.encrypt("dev:TOKEN", "private-value")
        val b = cipher.encrypt("dev:TOKEN", "private-value")
        assertThat(a).isNotEqualTo(b).doesNotContain("private-value")
        assertThat(cipher.decrypt("dev:TOKEN", a)).isEqualTo("private-value")
        assertThatThrownBy { cipher.decrypt("prod:TOKEN", a) }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { cipher.decrypt("dev:OTHER", a) }.isInstanceOf(IllegalStateException::class.java)
    }
    @Test fun `write only values encrypted at rest and stale updates rejected`() {
        secrets.change(app.id, "TOKEN", SecretChange("private-value"))
        assertThat(secrets.list(app.id).toString()).contains("TOKEN").doesNotContain("private-value")
        assertThat(jdbc.queryForObject("SELECT encrypted_value FROM application_secrets WHERE application_id=?", String::class.java, app.id)).doesNotContain("private-value")
        assertThatThrownBy { secrets.change(app.id, "TOKEN", SecretChange("lost-update")) }.isInstanceOf(Conflict::class.java)
        assertThatThrownBy { secrets.change(app.id, "bad-name", SecretChange("x")) }.isInstanceOf(IllegalArgumentException::class.java)
        secrets.change(app.id, "TOKEN", SecretChange("replaced", version()))
        assertThat(secrets.decrypt(app.id, "{\"TOKEN\":\"${secrets.snapshot(app.id).getValue("TOKEN")}\"}")["TOKEN"]).isEqualTo("replaced")
    }
    @Test fun `deployment freezes encrypted secrets and blocks edits until terminal`() {
        secrets.change(app.id, "TOKEN", SecretChange("first-value"))
        val b = queue.enqueue(project.id, UUID.randomUUID(), SourceSnapshot("owner/repo", "dev", "a".repeat(40), "build"))
        jdbc.update("UPDATE builds SET status='SUCCEEDED',artifact_sha256=repeat('a',64),artifact_size=10,image_reference=? WHERE id=?", "localhost:5000/infra-hub/project@sha256:" + "b".repeat(64), b.id)
        val d = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), b.id))
        assertThat(jdbc.queryForObject("SELECT secret_snapshot::text FROM deployments WHERE id=?", String::class.java, d.id)).doesNotContain("first-value")
        assertThatThrownBy { secrets.change(app.id, "TOKEN", SecretChange("second-value", version())) }.isInstanceOf(Conflict::class.java)
        jdbc.update("UPDATE deployments SET status='FAILED' WHERE id=?", d.id)
        secrets.change(app.id, "TOKEN", SecretChange("second-value", version()))
        assertThat(store.releaseEnvironment(d.id)["TOKEN"]).isEqualTo("first-value")
        secrets.change(app.id, "TOKEN", SecretChange(version = version(), remove = true))
        assertThat(secrets.snapshot(app.id)).isEmpty()
        assertThat(store.releaseEnvironment(d.id)["TOKEN"]).isEqualTo("first-value")
    }

    @Test fun `android pipeline snapshots separately scoped encrypted build secrets`() {
        val android = store.create(NewApplication(UUID.randomUUID(), project.id, app.serverId, "Android DEV", 18091, 8080,
            kind = "ANDROID", configuration = mapOf("target" to "dev", "ref" to "dev", "directory" to "/opt/aukni-dev-download",
                "url" to "https://aukni.minpor-dev.ru", "certificate" to "a".repeat(64), "package" to "ru.aukni.app.dev")))
        secrets.change(android.id, "SDK_KEY", SecretChange("private-sdk-value"))
        val source = SourceSnapshot("owner/repo", "dev", "a".repeat(40), "build", "android-release.jar")
        val ordinary = queue.enqueue(project.id, UUID.randomUUID(), source)
        val build = queue.enqueue(project.id, UUID.randomUUID(), source, android.id)
        assertThat(jdbc.queryForObject("SELECT android_secret_snapshot::text FROM builds WHERE id=?", String::class.java, build.id))
            .doesNotContain("private-sdk-value")
        assertThat(build.toString()).doesNotContain("private-sdk-value")
        val worker = UUID.randomUUID()
        jdbc.update("UPDATE builds SET status='RUNNING',worker_id=?,lease_until=clock_timestamp()+interval '60 seconds' WHERE id=?", worker, ordinary.id)
        assertThat(queue.androidBuildSecrets(ordinary.id, worker)).isEmpty()
        jdbc.update("UPDATE builds SET status='SUCCEEDED' WHERE id=?", ordinary.id)
        jdbc.update("UPDATE builds SET status='RUNNING',worker_id=?,lease_until=clock_timestamp()+interval '60 seconds' WHERE id=?", worker, build.id)
        assertThatThrownBy { queue.androidBuildSecrets(build.id, UUID.randomUUID()) }.isInstanceOf(org.springframework.web.server.ResponseStatusException::class.java)
        assertThat(queue.androidBuildSecrets(build.id, worker)).containsEntry("SDK_KEY", "private-sdk-value")
        val version = jdbc.queryForObject("SELECT version FROM application_secrets WHERE application_id=? AND name='SDK_KEY'", UUID::class.java, android.id)
        assertThatThrownBy { secrets.change(android.id, "SDK_KEY", SecretChange("replacement", version)) }.isInstanceOf(Conflict::class.java)
    }
}
