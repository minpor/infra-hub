package dev.infrahub

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Only the dedicated rootless daemon and pinned Distribution stack in deploy/runner. */
@Component
@Profile("worker")
class LocalImageStorage(
    private val mapper: ObjectMapper,
    @param:Value("\${hub.runner-enabled:false}") private val enabled: Boolean,
    @param:Value("\${hub.docker-host:unix:///run/user/1001/docker.sock}") private val host: String,
    @param:Value("\${hub.builder-image:infra-hub-builder:java21}") private val builder: String,
    @param:Value("\${hub.image-namespace:}") private val namespace: String,
    @param:Value("\${hub.work-directory}") private val root: String
) : ImageStorage {
    private val registry = "infra-hub-registry-registry-1"
    private val image = "registry@sha256:38907510915c3f1604c7e83d6ab602ab3020d092f73bdaed8696773693ff768c"
    private val collector = "infra-hub-registry-gc"

    private fun docker(vararg args: String, input: ByteArray? = null, timeout: Long = 30): String {
        val directory = Files.createTempDirectory(Files.createDirectories(Path.of(root).toAbsolutePath()), "cleanup-")
        try {
            val file = input?.let { Files.write(directory.resolve("input"), it) }
            val output = directory.resolve("output")
            val result = ProcessExecutor().runInput(
                listOf("/usr/bin/docker", "--host", host) + args, directory, timeout, file, { BuildStatus.RUNNING },
                {}, output, 8L * 1024 * 1024
            )
            check(result == 0) { "Docker ${args.first()} failed ($result)" }
            return Files.readString(output).trim()
        } finally {
            Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun tags(images: List<RegistryImage>, mode: String) {
        docker(
            "run", "--rm", "--pull=never", "-i", "--read-only", "--cap-drop=ALL",
            "--network", "container:$registry", "--entrypoint", "python3", builder,
            "-I", "-c", javaClass.getResource("/registry-tags.py")!!.readText(), mode,
            input = mapper.writeValueAsBytes(images), timeout = 180
        )
    }

    private fun freeBytes() = docker("exec", registry, "df", "-Pk", "/var/lib/registry")
        .lines().last().split(Regex("\\s+"))[3].toLong() * 1024

    override fun checkInventory(images: List<RegistryImage>, recovering: Boolean): Long {
        check(enabled && namespace == "localhost:5000/infra-hub" && host.startsWith("unix://"))
        check(docker("info", "--format", "{{json .SecurityOptions}}").contains("\"name=rootless\""))
        val identity = docker("inspect", "--format", "{{.Config.Image}} {{range .Mounts}}{{.Name}}:{{.Destination}}{{end}}", registry)
        check(identity == "$image infra-hub-registry_registry_data:/var/lib/registry")
        if (recovering && docker("inspect", "--format", "{{.State.Running}}", registry) != "true") restart()
        tags(images, "check")
        return freeBytes()
    }

    private fun restart() {
        // Never allow pushes while a collector from an interrupted run is still sweeping.
        if (docker("ps", "-q", "--filter", "name=^/$collector$").isNotEmpty()) {
            docker("wait", collector, timeout = 330)
        }
        docker("start", registry)
        docker("exec", registry, "sh", "-ec",
            "for i in 1 2 3 4 5; do wget -qO- http://127.0.0.1:5000/v2/ && exit 0; sleep 1; done; exit 1")
    }

    override fun clean(images: List<RegistryImage>, transfers: List<UUID>, cacheGiB: Int): Long {
        if (images.any { it.remove }) {
            tags(images, "remove")
            try {
                docker("stop", registry)
                docker(
                    "run", "--rm", "--name", collector, "--pull=never", "--network", "none",
                    "--volumes-from", registry, "--entrypoint", "/usr/bin/timeout", image,
                    "300", "/bin/registry", "garbage-collect", "-m", "-q", "/etc/distribution/config.yml",
                    timeout = 320
                )
            } finally {
                restart()
            }
            tags(images, "verify")
        }
        // Local transfer tags and pulled digests are just copies. Delete only exact
        // Hub references, without force, and never touch deployment hosts or volumes.
        val local = docker("image", "ls", "--no-trunc", "--format", "{{.Repository}}:{{.Tag}} {{.ID}}")
            .lines().map { it.replace(":<none> sha256:", "@sha256:").substringBefore(' ') }.toSet()
        val copies = transfers.map { "infra-hub-transfer:$it" } + images.filter { it.localExpired }.map { it.reference }
        copies.distinct().filter { it in local }.chunked(50).forEach {
            docker("image", "rm", "--no-prune", *it.toTypedArray(), timeout = 90)
        }
        if (cacheGiB > 0) {
            docker("buildx", "prune", "--force", "--filter", "until=24h", "--max-used-space", "${cacheGiB}GiB", timeout = 300)
        }
        return freeBytes()
    }
}
