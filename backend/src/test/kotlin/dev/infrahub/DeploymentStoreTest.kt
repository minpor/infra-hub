package dev.infrahub

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.AfterEach
import org.springframework.transaction.support.TransactionTemplate
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["hub.scheduling-enabled=false", "spring.datasource.url=\${HUB_TEST_DATABASE_URL}"])
class DeploymentStoreTest @Autowired constructor(private val store: DeploymentStore, private val queue: QueueStore, private val jdbc: JdbcTemplate, private val cleanup: ImageCleanup, private val tx: TransactionTemplate) {
    private lateinit var project: Project
    private lateinit var app: HubApplication
    @BeforeEach fun setup() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        jdbc.execute("TRUNCATE projects, servers CASCADE")
        project = queue.createProject(NewProject("Deploy test"))
        val server = UUID.randomUUID()
        jdbc.update("INSERT INTO servers(id,name,host,port,username,public_key,host_key,status) VALUES (?,?,'server.test',22,'deploy','ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPOof2RsedZ12zSQpIzZR+U1botYTngaMld5L0NRQ6Rr','ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPOof2RsedZ12zSQpIzZR+U1botYTngaMld5L0NRQ6Rr','READY')", server, "Test")
        app = store.create(NewApplication(UUID.randomUUID(), project.id, server, "Application", 18090, 8080, "/health", mapOf("SECRET" to "kept-private")))
    }
    private fun build(): Build {
        val b = queue.enqueue(project.id, UUID.randomUUID(), SourceSnapshot("owner/repo", "main", "a".repeat(40), "build"))
        jdbc.update("UPDATE builds SET status='SUCCEEDED',artifact_sha256=repeat('a',64),artifact_size=10,image_reference=? WHERE id=?", "localhost:5000/infra-hub/project@sha256:" + "b".repeat(64), b.id)
        return queue.get(b.id)
    }
    @Test fun `snapshot retry port ownership and environment privacy`() {
        assertThat(app.environmentKeys).containsExactly("SECRET")
        assertThat(app.toString()).doesNotContain("kept-private")
        val b = build()
        val id = UUID.randomUUID()
        val first = store.enqueue(app.id, NewDeployment(id, b.id))
        jdbc.update("UPDATE builds SET image_reference='changed' WHERE id=?", b.id)
        assertThat(store.enqueue(app.id, NewDeployment(id, b.id))).isEqualTo(first)
        assertThatThrownBy { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), b.id)) }.isInstanceOf(Conflict::class.java)
        assertThatThrownBy { store.create(NewApplication(UUID.randomUUID(), project.id, app.serverId, "Other", 18090, 8080)) }.isInstanceOf(Conflict::class.java)
    }
    @Test fun `lost lease blocks another release until explicit same release reconciliation`() {
        val d = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id))
        val owner = UUID.randomUUID()
        assertThat(store.claim(owner)?.id).isEqualTo(d.id)
        jdbc.update("UPDATE deployments SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?", d.id)
        assertThat(store.claim(UUID.randomUUID())).isNull()
        assertThat(store.get(d.id).status).isEqualTo("INTERRUPTED")
        store.finish(d.id, owner, "SUCCEEDED", "late")
        assertThat(store.application(app.id).currentDeployment).isNull()
        assertThatThrownBy { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id)) }.isInstanceOf(Conflict::class.java)
        store.retry(d.id)
        val next = UUID.randomUUID()
        assertThat(store.claim(next)?.id).isEqualTo(d.id)
        store.finish(d.id, next, "SUCCEEDED", "Confirmed")
        assertThat(store.application(app.id).currentDeployment).isEqualTo(d.id)
    }
    @Test fun `rollback is another immutable release and failure preserves current version`() {
        val first = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id))
        val owner = UUID.randomUUID()
        store.claim(owner); store.finish(first.id, owner, "SUCCEEDED", "OK")
        val second = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id))
        store.claim(owner); store.finish(second.id, owner, "SUCCEEDED", "OK")
        val rollback = store.rollback(app.id, UUID.randomUUID())
        assertThat(rollback.buildId).isEqualTo(first.buildId)
        store.claim(owner); store.finish(rollback.id, owner, "FAILED", "Old restored")
        assertThat(store.application(app.id).currentDeployment).isEqualTo(second.id)
    }
    @Test fun `unpublished build and foreign project cannot deploy`() {
        val noImage = queue.enqueue(project.id, UUID.randomUUID())
        assertThatThrownBy { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), noImage.id)) }.isInstanceOf(Conflict::class.java)
        val other = queue.createProject(NewProject("Other"))
        val b = queue.enqueue(other.id, UUID.randomUUID())
        jdbc.update("UPDATE builds SET status='SUCCEEDED',image_reference='fake' WHERE id=?", b.id)
        assertThatThrownBy { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), b.id)) }.isInstanceOf(Conflict::class.java)
    }
    @Test fun `execution time excludes queue and reconciliation pauses but accumulates attempts`() {
        val d = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id))
        jdbc.update("UPDATE deployments SET created_at=clock_timestamp()-interval '1 hour' WHERE id=?", d.id)
        val owner = UUID.randomUUID()
        val running = store.claim(owner)!!
        assertThat(running.startedAt).isNotNull()
        assertThat(running.executionMillis).isLessThan(5000)
        jdbc.update("UPDATE deployments SET attempt_started_at=clock_timestamp()-interval '2 minutes',lease_until=clock_timestamp()+interval '1 minute' WHERE id=?", d.id)
        store.finish(d.id, owner, "INTERRUPTED", "Reconcile")
        assertThat(store.get(d.id).executionMillis).isBetween(119000L, 125000L)
        store.retry(d.id)
        assertThat(store.get(d.id).executionMillis).isBetween(119000L, 125000L)
        store.claim(owner)
        jdbc.update("UPDATE deployments SET attempt_started_at=clock_timestamp()-interval '1 minute',lease_until=clock_timestamp()+interval '1 minute' WHERE id=?", d.id)
        store.finish(d.id, owner, "SUCCEEDED", "OK")
        assertThat(store.get(d.id).executionMillis).isBetween(179000L, 185000L)
        assertThat(queue.overview()["deploymentMillis"]).isBetween(179000L, 185000L)
        jdbc.update("UPDATE deployments SET execution_millis=NULL,started_at=NULL WHERE id=?", d.id)
        assertThat(store.get(d.id).executionMillis).isNull()
        assertThat(queue.overview()["unknownDeploymentTimes"]).isEqualTo(1)
    }

    @Test fun `lost lease duration stops at lease expiry and queued cancellation takes no execution time`() {
        val d = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), build().id))
        store.claim(UUID.randomUUID())
        jdbc.update("UPDATE deployments SET attempt_started_at=clock_timestamp()-interval '10 minutes',lease_until=clock_timestamp()-interval '9 minutes' WHERE id=?", d.id)
        store.claim(UUID.randomUUID())
        assertThat(store.get(d.id).executionMillis).isBetween(59000L, 61000L)
        val elapsed = store.get(d.id).executionMillis
        assertThat(store.get(d.id).executionMillis).isEqualTo(elapsed)
    }

    @AfterEach fun resetRetention() {
        jdbc.execute("TRUNCATE image_cleanup")
        jdbc.execute("INSERT INTO image_cleanup DEFAULT VALUES")
    }

    private fun published(days: Int, ref: String = "main", path: String = "app.jar"): UUID {
        val id = build().id
        val digest = id.toString().replace("-", "").repeat(2)
        jdbc.update("""
            UPDATE builds SET finished_at=now() - make_interval(days => ?), source_ref=?, artifact_path=?, image_reference=?
            WHERE id=?
        """.trimIndent(), days, ref, path, "localhost:5000/infra-hub/${project.id}@sha256:$digest", id)
        return id
    }

    private val policy = ImagePolicy(false, 14, 2, 0)
    private fun candidates() = cleanup.plan().filter { it.remove }.map { it.id }

    @Test fun `protects distinct releases and current, source branches, pending release, shared digest and active pipeline`() {
        cleanup.save(policy)
        val old = published(95)
        val previous = published(94)
        val current = published(93)
        val owner = UUID.randomUUID()
        for (id in listOf(old, previous, current, current)) {
            val deployment = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), id))
            store.claim(owner)
            store.finish(deployment.id, owner, "SUCCEEDED", "OK")
        }
        published(92, ref = "dev")
        published(91, path = "another.jar")
        val queued = published(90)
        val deployment = store.enqueue(app.id, NewDeployment(UUID.randomUUID(), queued))
        val pipeline = published(89)
        jdbc.update("INSERT INTO pipelines(id,application_id,ref,command,artifact_path,build_id) VALUES (?,?,'main','test','app.jar',?)",
            UUID.randomUUID(), app.id, pipeline)
        val shared = published(88)
        jdbc.update("UPDATE builds SET image_reference=(SELECT image_reference FROM builds WHERE id=?) WHERE id=?", current, shared)
        val expired = published(17)
        published(12)
        published(10)
        published(1)
        assertThat(candidates()).containsExactlyInAnyOrder(old, expired)
        store.claim(owner)
        store.finish(deployment.id, owner, "INTERRUPTED", "verify")
        assertThat(candidates()).containsExactlyInAnyOrder(old, expired)
        assertThatThrownBy { cleanup.save(policy.copy(days = 0)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { cleanup.save(policy.copy(keepVersions = 1)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { cleanup.request(policy.copy(cacheGiB = 15)) }.isInstanceOf(Conflict::class.java)
    }

    @Test fun `cleanup waits for idle queues, closes claims and retries unfinished deletion without losing build history`() {
        cleanup.save(policy)
        val old = published(90)
        val recent = published(88)
        published(80)
        assertThat(candidates()).containsExactly(old)
        val storage = object : ImageStorage {
            var checks = 0
            override fun checkInventory(images: List<RegistryImage>, recovering: Boolean): Long {
                checks++
                if (checks == 1) error("preflight failed")
                return 100
            }
            override fun clean(images: List<RegistryImage>, transfers: List<UUID>, cacheGiB: Int): Long {
                check(images.single { it.remove }.id == old)
                if (checks == 2) error("simulated failure after tag removal")
                check(images.single { it.remove }.pending)
                check(cacheGiB == 0)
                queue.enqueue(project.id, UUID.randomUUID())
                store.enqueue(app.id, NewDeployment(UUID.randomUUID(), recent))
                check(queue.claim(UUID.randomUUID()) == null && store.claim(UUID.randomUUID()) == null)
                return 310
            }
        }
        val worker = ImageCleanupWorker(jdbc, cleanup, storage, tx)
        worker.tick()
        cleanup.request(policy)
        val waiting = queue.enqueue(project.id, UUID.randomUUID())
        worker.tick()
        assertThat(storage.checks).isZero()
        queue.cancel(waiting.id)
        worker.tick()
        assertThat(cleanup.view().lastError).isNotNull()
        assertThat(queue.get(old).image!!.retiredAt).isNull()
        cleanup.request(policy)
        worker.tick()
        assertThat(queue.get(old).image!!.retiredAt).isNotNull()
        assertThatThrownBy { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), old)) }.isInstanceOf(Conflict::class.java)
        cleanup.request(policy)
        worker.tick()
        assertThat(cleanup.view().lastError).isNull()
        assertThat(cleanup.view().lastCount).isEqualTo(1)
        assertThat(cleanup.view().freedBytes).isEqualTo(210L)
        assertThat(candidates()).isEmpty()
        assertThat(queue.claim(UUID.randomUUID())).isNotNull()
        assertThat(store.claim(UUID.randomUUID())).isNotNull()
    }

    @Test fun `scheduled cleanup protects newly enqueued deploy during preflight and runs once per day`() {
        cleanup.save(policy.copy(enabled = true))
        val old = published(90)
        published(88)
        published(80)
        val storage = object : ImageStorage {
            var runs = 0
            override fun checkInventory(images: List<RegistryImage>, recovering: Boolean): Long {
                check(images.single { it.remove }.id == old)
                TransactionTemplate(tx.transactionManager!!).apply {
                    propagationBehavior = TransactionTemplate.PROPAGATION_REQUIRES_NEW
                }.executeWithoutResult { store.enqueue(app.id, NewDeployment(UUID.randomUUID(), old)) }
                return 1
            }
            override fun clean(images: List<RegistryImage>, transfers: List<UUID>, cacheGiB: Int): Long {
                check(images.none { it.remove })
                runs++
                return 1
            }
        }
        val worker = ImageCleanupWorker(jdbc, cleanup, storage, tx)
        worker.tick()
        store.cancel(store.list().first().id)
        worker.tick()
        assertThat(storage.runs).isEqualTo(1)
        assertThat(cleanup.view().lastError).isNull()
        assertThat(candidates()).containsExactly(old)
    }
}
