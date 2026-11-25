package dev.infrahub

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RunnerDiagnosticsTest {
    @Test fun `native thread exhaustion is distinct from container OOM`() {
        val usage = RunnerDiagnostics.parse("""
            memory.peak=4867756032
            memory.events.oom=0
            memory.events.oom_kill=0
            pids.peak=1536
            pids.max=1536
            pids.events.max=28
        """.trimIndent())
        assertThat(usage.limitMessage).contains("процессов/потоков", "1536")
        assertThat(usage.summary()).contains("4642 MiB", "1536", "28", "OOM kill 0")
    }

    @Test fun `OOM kill takes priority when both limits were reached`() {
        val usage = RunnerDiagnostics.parse("memory.events.oom_kill=1\nmemory.events.oom=2\npids.events.max=5")
        assertThat(usage.limitMessage).contains("Ядро завершило процесс", "OOM")
    }

    @Test fun `ordinary test failure is not attributed to resource limits or missing counters`() {
        val usage = RunnerDiagnostics.parse("memory.events.oom=0\npids.events.max=0")
        assertThat(usage.limitMessage).isNull()
        assertThat(usage.summary()).contains("пик RAM нет данных", "пик процессов/потоков нет данных")
        assertThat(RunnerDiagnostics.parse("").limitMessage).isNull()
    }
}
