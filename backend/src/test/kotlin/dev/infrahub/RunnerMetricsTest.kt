package dev.infrahub

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

class RunnerCpuRateTest {
    @Test fun `CPU measures consumed cores and resets on job switches missing data and counter resets`() {
        val cpu = RunnerCpuRate()
        val build = UUID.randomUUID()
        assertThat(cpu.sample(build, 1000000, 1000000000)).isNull()
        assertThat(cpu.sample(build, 7000000, 4000000000)).isEqualTo(2.0)
        assertThat(cpu.sample(UUID.randomUUID(), 9000000, 5000000000)).isNull()
        cpu.clear()
        assertThat(cpu.sample(build, 10000000, 6000000000)).isNull()
        assertThat(cpu.sample(build, 5, 7000000000)).isNull()
        assertThat(cpu.sample(build, 100, 7000000000)).isNull()
    }

    @Test fun `kernel probe preserves memory charged to the limit and rejects missing or unlimited counters`() {
        val sample = """
            cpu.stat.usage_usec=4000000
            cpu.max=800000 100000
            memory.current=4294967296
            memory.max=12884901888
            pids.current=605
            pids.max=1536
            memory.events.oom_kill=1
            pids.events.max=28
        """.trimIndent()
        val value = RunnerKernelReading.parse(sample)
        assertThat(value.cpuLimit).isEqualTo(8)
        assertThat(value.memoryBytes).isEqualTo(4294967296L)
        assertThat(value.pids).isEqualTo(605L)
        assertThat(value.pidLimitEvents).isEqualTo(28L)
        assertThatThrownBy { RunnerKernelReading.parse(sample.replace("cpu.max=800000 100000", "cpu.max=max 100000")) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { RunnerKernelReading.parse(sample.replace("pids.current=605", "pids.current=-1")) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { RunnerKernelReading.parse("") }.isInstanceOf(IllegalArgumentException::class.java)
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["hub.scheduling-enabled=false", "spring.datasource.url=\${HUB_TEST_DATABASE_URL}"])
class RunnerMetricsTest @Autowired constructor(private val metrics: RunnerMetrics, private val queue: QueueStore, private val jdbc: JdbcTemplate) {
    @BeforeEach fun clear() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        jdbc.execute("TRUNCATE runner_metrics")
    }

    @Test fun `history retains real running measurements through probe failures and distinguishes known idle zero`() {
        val project = queue.createProject(NewProject("Metrics ${UUID.randomUUID()}"))
        val build = queue.enqueue(project.id, UUID.randomUUID(), SourceSnapshot("owner/project", "dev", "a".repeat(40), "true"))
        val reading = RunnerMetricReading(RunnerMetricState.RUNNING, 2.0, 8, 4294967296, 12884901888, 605, 1536, 0, 0)
        metrics.record(build.id, reading)
        metrics.record(build.id, RunnerMetricReading(RunnerMetricState.UNAVAILABLE))
        val history = metrics.history(5)
        assertThat(history.latest!!.reading.state).isEqualTo(RunnerMetricState.UNAVAILABLE)
        assertThat(history.latest.reading.cpuCores).isNull()
        assertThat(history.samples.first().reading).isEqualTo(reading)
        assertThat(history.samples.first().projectName).isEqualTo(project.name)
        assertThat(history.samples.first().ref).isEqualTo("dev")
        assertThat(history.samples.map { it.id }).isSorted()
        metrics.record(null, RunnerMetricReading(RunnerMetricState.IDLE, cpuCores = 0.0, memoryBytes = 0, pids = 0))
        assertThat(metrics.history(5).latest!!.reading.cpuCores).isZero()
        assertThat(metrics.history(5).latest!!.buildId).isNull()
    }

    @Test fun `history is bounded and first startup does not invent measurements`() {
        assertThat(metrics.history(5).latest).isNull()
        assertThat(metrics.history(5).samples).isEmpty()
        metrics.record(null, RunnerMetricReading(RunnerMetricState.IDLE))
        jdbc.update("UPDATE runner_metrics SET observed_at=clock_timestamp()-interval '2 hours'")
        assertThat(metrics.history(5).samples).isEmpty()
        assertThat(metrics.history(5).latest).isNotNull()
        metrics.record(null, RunnerMetricReading(RunnerMetricState.IDLE))
        assertThat(jdbc.queryForObject("SELECT count(*) FROM runner_metrics", Int::class.java)!!).isEqualTo(1)
        assertThatThrownBy { metrics.history(61) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { metrics.history(0) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
