package dev.infrahub

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.annotation.Profile
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

enum class RunnerMetricState { IDLE, RUNNING, PREPARING, UNAVAILABLE }

data class RunnerMetricReading(
    val state: RunnerMetricState,
    val cpuCores: Double? = null,
    val cpuLimit: Int? = null,
    val memoryBytes: Long? = null,
    val memoryLimitBytes: Long? = null,
    val pids: Long? = null,
    val pidsLimit: Long? = null,
    val oomKills: Long? = null,
    val pidLimitEvents: Long? = null
)

data class RunnerMetricPoint(
    val id: Long, val observedAt: Instant, val buildId: UUID?,
    val projectName: String?, val ref: String?, val reading: RunnerMetricReading
)

data class RunnerMetricHistory(
    val serverTime: Instant, val intervalSeconds: Int, val staleAfterSeconds: Int,
    val latest: RunnerMetricPoint?, val samples: List<RunnerMetricPoint>
)

data class RunnerMetricWorkload(val id: UUID, val cpus: Int?)

@Service
class RunnerMetrics(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) {
    fun workload(): RunnerMetricWorkload? = jdbc.query("""
        SELECT id,(runner_execution->>'cpus')::integer AS cpus FROM builds
        WHERE status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>clock_timestamp()
        ORDER BY started_at LIMIT 1
    """.trimIndent(), { rs, _ -> RunnerMetricWorkload(rs.getObject("id", UUID::class.java), rs.getObject("cpus", Int::class.javaObjectType)) }).firstOrNull()

    fun record(buildId: UUID?, reading: RunnerMetricReading) {
        jdbc.update("INSERT INTO runner_metrics(build_id,reading) VALUES (?,?::jsonb)", buildId, mapper.writeValueAsString(reading))
        // A small bounded history, independent of whether a browser is open.
        jdbc.update("DELETE FROM runner_metrics WHERE observed_at<clock_timestamp()-interval '1 hour'")
    }

    fun history(minutes: Int): RunnerMetricHistory {
        require(minutes in 1..60) { "Допустима история от 1 до 60 минут" }
        val select = """
            SELECT m.*,p.name AS project_name,b.source_ref FROM runner_metrics m
            LEFT JOIN builds b ON b.id=m.build_id LEFT JOIN projects p ON p.id=b.project_id
        """.trimIndent()
        val row = org.springframework.jdbc.core.RowMapper { rs, _: Int ->
            RunnerMetricPoint(rs.getLong("id"), rs.getTimestamp("observed_at").toInstant(), rs.getObject("build_id", UUID::class.java),
                rs.getString("project_name"), rs.getString("source_ref"), mapper.readValue(rs.getString("reading"), RunnerMetricReading::class.java))
        }
        val latest = jdbc.query("$select ORDER BY m.id DESC LIMIT 1", row).firstOrNull()
        val samples = jdbc.query("$select WHERE m.observed_at>=clock_timestamp()-(? * interval '1 minute') ORDER BY m.id DESC LIMIT 1201", row, minutes).asReversed()
        return RunnerMetricHistory(Instant.now(), 3, 15, latest, samples)
    }
}

@RestController
@Profile("!worker & !deployer")
class RunnerMetricsApi(private val metrics: RunnerMetrics) {
    @GetMapping("/api/runner/metrics")
    fun get(@RequestParam(defaultValue = "5") minutes: Int): ResponseEntity<RunnerMetricHistory> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(metrics.history(minutes))
}
