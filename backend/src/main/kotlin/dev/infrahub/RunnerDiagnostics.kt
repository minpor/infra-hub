package dev.infrahub

/** Read kernel counters after the command, separately from its bounded output stream. */
data class RunnerDiagnostics(private val values: Map<String, String>) {
    private fun event(file: String, name: String): Long = values["$file.$name"]?.toLongOrNull() ?: 0

    val limitMessage: String? get() = when {
        event("memory.events", "oom_kill") > 0 -> "Ядро завершило процесс из-за лимита памяти контейнера (OOM)."
        event("pids.events", "max") > 0 -> "Достигнут лимит процессов/потоков контейнера (${values["pids.max"] ?: "?"})."
        event("memory.events", "oom") > 0 -> "Достигнут лимит памяти контейнера (OOM)."
        else -> null
    }

    fun summary(): String {
        fun counter(file: String, name: String) = values["$file.$name"]?.toLongOrNull()?.toString() ?: "нет данных"
        val memory = values["memory.peak"]?.toLongOrNull()?.let { "${it / (1024 * 1024)} MiB" } ?: "нет данных"
        val pids = values["pids.peak"]?.toLongOrNull()?.toString() ?: "нет данных"
        return "Ресурсы сборки: пик RAM $memory; пик процессов/потоков $pids; " +
            "отказы по лимиту потоков ${counter("pids.events", "max")}; OOM ${counter("memory.events", "oom")}; " +
            "OOM kill ${counter("memory.events", "oom_kill")}.\n" + (limitMessage?.let { "$it\n" } ?: "")
    }

    companion object {
        const val PIDS_LIMIT = 1536
        // No repository files or filenames are read. Missing optional peak counters are reported as unknown.
        val command = """
            from pathlib import Path
            root = Path('/sys/fs/cgroup')
            for name in ('memory.peak', 'memory.events', 'pids.peak', 'pids.max', 'pids.events'):
                try:
                    value = (root / name).read_text().strip()
                except OSError:
                    continue
                if name.endswith('.events'):
                    for line in value.splitlines():
                        key, count = line.split()
                        print(name + '.' + key + '=' + count)
                else:
                    print(name + '=' + value)
        """.trimIndent()

        fun parse(output: String) = RunnerDiagnostics(output.lineSequence().mapNotNull { line ->
            val parts = line.split('=', limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap())
    }
}
