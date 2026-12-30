package dev.infrahub

import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

data class ImagePolicy(val enabled: Boolean, val days: Int, val keepVersions: Int, val cacheGiB: Int)
data class CleanupView(
    val policy: ImagePolicy, val requested: Boolean, val running: Boolean, val candidates: Int,
    val lastFinishedAt: Instant?, val lastError: String?, val lastCount: Int?, val freedBytes: Long?
)

data class RegistryImage(val id: UUID, val reference: String, val remove: Boolean, val pending: Boolean, val localExpired: Boolean)

@Service
class ImageCleanup(private val jdbc: JdbcTemplate) {
    // Rank successful builds separately per output. A busy development branch must never
    // displace production or a different artifact. Rollback uses distinct successful builds.
    fun plan(): List<RegistryImage> = jdbc.query("""
        WITH releases AS (
            SELECT application_id, build_id, row_number() OVER (
                PARTITION BY application_id ORDER BY max(created_at) DESC, build_id
            ) AS position
            FROM deployments WHERE status='SUCCEEDED' GROUP BY application_id, build_id
        ), protected AS (
            SELECT build_id FROM deployments WHERE status IN ('QUEUED','RUNNING','CANCEL_REQUESTED','INTERRUPTED')
            UNION SELECT d.build_id FROM applications a JOIN deployments d ON d.id=a.current_deployment
            UNION SELECT build_id FROM releases WHERE position <= (SELECT keep_versions FROM image_cleanup)
            UNION SELECT build_id FROM pipelines WHERE build_id IS NOT NULL
        ), images AS (
            SELECT b.*, row_number() OVER (
                PARTITION BY project_id, source_ref, artifact_path, status ORDER BY finished_at DESC NULLS LAST, id
            ) AS position
            FROM builds b WHERE image_reference IS NOT NULL AND (image_retired_at IS NULL OR image_cleanup_pending)
        )
        SELECT id, image_reference, image_cleanup_pending, finished_at < now() - interval '24 hours' AS local_expired,
            bool_and(status IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED')
                AND finished_at IS NOT NULL AND finished_at < now() - make_interval(days => (SELECT days FROM image_cleanup))
                AND (status <> 'SUCCEEDED' OR position > (SELECT keep_versions FROM image_cleanup))
                AND id NOT IN (SELECT build_id FROM protected)
            ) OVER (PARTITION BY image_reference) AS eligible
        FROM images
        WHERE image_reference ~ '^localhost:5000/infra-hub/[0-9a-f-]{36}@sha256:[0-9a-f]{64}$'
            AND split_part(image_reference,'@',1) = 'localhost:5000/infra-hub/' || project_id::text
        ORDER BY id
    """.trimIndent()) { rs, _ ->
        val pending = rs.getBoolean("image_cleanup_pending")
        RegistryImage(rs.getObject("id", UUID::class.java), rs.getString("image_reference"), pending || rs.getBoolean("eligible"), pending, rs.getBoolean("local_expired"))
    }

    fun view(): CleanupView {
        val count = plan().count { it.remove }
        return jdbc.queryForObject("SELECT * FROM image_cleanup") { rs, _ ->
            CleanupView(
                ImagePolicy(rs.getBoolean("enabled"), rs.getInt("days"), rs.getInt("keep_versions"), rs.getInt("cache_gib")),
                rs.getBoolean("requested"), rs.getBoolean("running"), count, rs.getTimestamp("last_finished_at")?.toInstant(),
                rs.getString("last_error"), rs.getObject("last_count") as Int?, rs.getObject("freed_bytes") as Long?
            )
        }!!
    }

    fun save(policy: ImagePolicy): CleanupView {
        require(policy.days in 1..365 && policy.keepVersions in 2..100 && policy.cacheGiB in 0..1024) {
            "Укажите 1–365 дней, 2–100 версий и 0–1024 GiB кэша."
        }
        if (jdbc.update("""
            UPDATE image_cleanup SET enabled=?, days=?, keep_versions=?, cache_gib=?, requested=false
            WHERE NOT running
        """.trimIndent(), policy.enabled, policy.days, policy.keepVersions, policy.cacheGiB) != 1) {
            throw Conflict("Очистка уже выполняется.")
        }
        return view()
    }

    fun request(policy: ImagePolicy): CleanupView {
        if (jdbc.update("""
            UPDATE image_cleanup SET requested=true
            WHERE NOT running AND enabled=? AND days=? AND keep_versions=? AND cache_gib=?
        """.trimIndent(), policy.enabled, policy.days, policy.keepVersions, policy.cacheGiB) != 1) {
            throw Conflict("Настройки изменились или очистка уже началась. Обновите страницу.")
        }
        return view()
    }
}

@RestController
@Profile("!worker & !deployer")
@RequestMapping("/api/image-cleanup")
class ImageCleanupApi(private val cleanup: ImageCleanup) {
    @GetMapping fun get() = cleanup.view()
    @PostMapping fun save(@RequestBody policy: ImagePolicy) = cleanup.save(policy)
    @PostMapping("/run") fun run(@RequestBody policy: ImagePolicy) = cleanup.request(policy)
}
