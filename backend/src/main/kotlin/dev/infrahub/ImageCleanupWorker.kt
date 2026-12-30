package dev.infrahub

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

interface ImageStorage {
    fun checkInventory(images: List<RegistryImage>, recovering: Boolean): Long
    fun clean(images: List<RegistryImage>, transfers: List<UUID>, cacheGiB: Int): Long
}

@Component
@Profile("worker")
class ImageCleanupWorker(
    private val jdbc: JdbcTemplate,
    private val cleanup: ImageCleanup,
    private val storage: ImageStorage,
    private val tx: TransactionTemplate
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val changes = TransactionTemplate(requireNotNull(tx.transactionManager)).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    private fun locked(key: Int) = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean::class.java, key) == true

    // A worker can die while the registry is offline. The durable gate prevents both
    // executors from starting until a worker holding the maintenance lock resumes it.
    private fun begin(): Boolean? = changes.execute {
        if (!locked(4821901) || !locked(4821902)) return@execute null
        val recovering = jdbc.queryForList("""
            SELECT running FROM image_cleanup WHERE running OR requested
                OR (enabled AND (last_finished_at IS NULL OR last_finished_at < now() - interval '24 hours'))
            FOR UPDATE
        """.trimIndent(), Boolean::class.java).singleOrNull() ?: return@execute null
        if (!recovering && jdbc.queryForObject("""
            SELECT EXISTS (SELECT FROM builds WHERE status IN ('QUEUED','RUNNING','CANCEL_REQUESTED'))
                OR EXISTS (SELECT FROM deployments WHERE status IN ('QUEUED','RUNNING','CANCEL_REQUESTED'))
        """.trimIndent(), Boolean::class.java) == true) return@execute null
        jdbc.update("UPDATE image_cleanup SET running=true, requested=false")
        recovering
    }

    @Scheduled(fixedDelay = 30000)
    fun tick() {
        tx.executeWithoutResult {
            if (!locked(4821904)) return@executeWithoutResult
            val recovering = begin() ?: return@executeWithoutResult
            var error = "Не удалось сверить образы. Проверьте локальный реестр и настройки раннера."
            try {
                val inventory = cleanup.plan()
                val before = storage.checkInventory(inventory, recovering)
                // Enqueue and pipeline changes take this same lock. Commit the retirement
                // before changing Docker, so a failed second phase can safely be retried.
                val images = changes.execute {
                    jdbc.execute("SELECT pg_advisory_xact_lock(4821902)")
                    val eligible = cleanup.plan().filter { it.remove }.map { it.id }.toSet()
                    val plan = inventory.map { it.copy(remove = it.remove && it.id in eligible) }
                    val ids = plan.filter { it.remove && !it.pending }.map { it.id }
                    if (ids.isNotEmpty()) jdbc.batchUpdate("""
                        UPDATE builds SET image_retired_at=clock_timestamp(), image_cleanup_pending=true WHERE id=?
                    """.trimIndent(), ids.map { arrayOf<Any>(it) })
                    plan
                }!!
                error = "Очистка не завершена. Проверьте журнал раннера и повторите запуск."
                val transfers = jdbc.queryForList("""
                    SELECT id FROM deployments WHERE status IN ('SUCCEEDED','FAILED','CANCELLED')
                        AND finished_at < now() - interval '24 hours'
                """.trimIndent(), UUID::class.java)
                val cache = jdbc.queryForObject("SELECT cache_gib FROM image_cleanup", Int::class.java)!!
                val after = storage.clean(images, transfers, cache)
                jdbc.update("UPDATE builds SET image_cleanup_pending=false WHERE image_cleanup_pending")
                jdbc.update("""
                    UPDATE image_cleanup SET running=false, last_finished_at=clock_timestamp(),
                        last_error=NULL, last_count=?, freed_bytes=?
                """.trimIndent(), images.count { it.remove }, (after - before).coerceAtLeast(0))
            } catch (failure: Exception) {
                logger.warn("Image cleanup failed", failure)
                jdbc.update("""
                    UPDATE image_cleanup SET running=false, last_finished_at=clock_timestamp(),
                        last_error=?, last_count=NULL, freed_bytes=NULL
                """.trimIndent(), error)
            }
        }
    }
}
