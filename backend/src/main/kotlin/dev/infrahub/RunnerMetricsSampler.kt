package dev.infrahub

import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class RunnerKernelReading(
    val cpuMicros: Long, val cpuLimit: Int, val memoryBytes: Long, val memoryLimitBytes: Long,
    val pids: Long, val pidsLimit: Long, val oomKills: Long, val pidLimitEvents: Long
) {
    companion object {
        val command = """
            from pathlib import Path
            root = Path('/sys/fs/cgroup')
            for name in ('cpu.stat', 'cpu.max', 'memory.current', 'memory.max', 'pids.current', 'pids.max', 'memory.events', 'pids.events'):
                value = (root / name).read_text().strip()
                if name.endswith(('.stat', '.events')):
                    for line in value.splitlines():
                        key, count = line.split()
                        print(name + '.' + key + '=' + count)
                else:
                    print(name + '=' + value)
        """.trimIndent()

        fun parse(output: String): RunnerKernelReading {
            val values = output.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            fun count(name: String) = requireNotNull(values[name]?.toLongOrNull()).also { require(it >= 0) }
            val quota = requireNotNull(values["cpu.max"]).split(' ').filter { it.isNotBlank() }.map(String::toLong)
            require(quota.size == 2 && quota[0] > 0 && quota[1] > 0 && quota[0] % quota[1] == 0L)
            val cpus = (quota[0] / quota[1]).also { require(it in 1..65536) }.toInt()
            return RunnerKernelReading(count("cpu.stat.usage_usec"), cpus, count("memory.current"), count("memory.max").also { require(it > 0) },
                count("pids.current"), count("pids.max").also { require(it > 0) }, count("memory.events.oom_kill"), count("pids.events.max"))
        }
    }
}

/** CPU is consumed cores, measured over the interval; never carry a counter across builds. */
class RunnerCpuRate {
    private var previous: Triple<UUID, Long, Long>? = null
    fun clear() { previous = null }
    fun sample(build: UUID, micros: Long, nanos: Long): Double? {
        val last = previous
        previous = Triple(build, micros, nanos)
        if (last == null || last.first != build || micros < last.second || nanos <= last.third) return null
        return (micros - last.second) * 1000.0 / (nanos - last.third)
    }
}

@Component
@Profile("worker")
@ConditionalOnProperty(name = ["hub.scheduling-enabled"], havingValue = "true", matchIfMissing = true)
class RunnerMetricsSampler(
    private val metrics: RunnerMetrics,
    @param:Value("\${hub.runner-enabled:false}") private val enabled: Boolean,
    @param:Value("\${hub.docker-host:unix:///run/user/1001/docker.sock}") private val dockerHost: String,
    @param:Value("\${hub.runner-job-label:dev.infrahub.job}") private val jobLabel: String
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    // Worker.tick occupies the normal scheduler for the entire build. Sampling has its own single lane.
    private val scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("runner-metrics").factory())
    private val cpu = RunnerCpuRate()
    @Volatile private var child: Process? = null

    @PostConstruct fun start() {
        if (enabled) scheduler.scheduleWithFixedDelay(::collect, 0, 3, TimeUnit.SECONDS)
    }

    @PreDestroy fun stop() {
        scheduler.shutdownNow()
        child?.destroyForcibly()
    }

    private fun docker(vararg args: String): String {
        val process = ProcessBuilder(listOf("/usr/bin/docker", "--host", dockerHost) + args).redirectErrorStream(true).start()
        child = process
        val output = java.io.ByteArrayOutputStream()
        val reader = Thread.ofVirtual().start {
            process.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count <= 16384) output.write(buffer, 0, count)
                }
            }
        }
        try {
            check(process.waitFor(4, TimeUnit.SECONDS))
            reader.join(1000)
            check(process.exitValue() == 0)
            return output.toString(Charsets.UTF_8).trim()
        } finally {
            if (process.isAlive) process.destroyForcibly()
            child = null
        }
    }

    fun collect() {
        try {
            val workload = metrics.workload()
            val reading = try {
                // Checking the daemon even while idle distinguishes downtime from a zero-load runner.
                val container = docker("ps", "-q", "--filter", "label=$jobLabel", "--filter", "status=running")
                when {
                    workload == null && container.isBlank() -> {
                        cpu.clear()
                        RunnerMetricReading(RunnerMetricState.IDLE, cpuCores = 0.0, memoryBytes = 0, pids = 0)
                    }
                    workload == null || workload.cpus == null || container.isBlank() -> {
                        cpu.clear()
                        RunnerMetricReading(RunnerMetricState.PREPARING)
                    }
                    else -> {
                        // Address the known active build, never source-controlled container IDs or paths.
                        val value = RunnerKernelReading.parse(docker("exec", "infra-hub-job-${workload.id}", "python3", "-I", "-c", RunnerKernelReading.command))
                        RunnerMetricReading(RunnerMetricState.RUNNING, cpu.sample(workload.id, value.cpuMicros, System.nanoTime()), value.cpuLimit,
                            value.memoryBytes, value.memoryLimitBytes, value.pids, value.pidsLimit, value.oomKills, value.pidLimitEvents)
                    }
                }
            } catch (_: Exception) {
                if (scheduler.isShutdown) return
                cpu.clear()
                RunnerMetricReading(RunnerMetricState.UNAVAILABLE)
            }
            if (!scheduler.isShutdown) metrics.record(workload?.id, reading)
        } catch (_: Exception) {
            // A telemetry or database outage must never affect a build or disable future samples.
            if (!scheduler.isShutdown) logger.debug("Runner telemetry sample unavailable")
        }
    }
}
