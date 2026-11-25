package dev.infrahub

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Persistent, credential-free bare repositories. The API and a restricted Git SSH account share this volume. */
@Component
@Profile("!worker")
class HubRepositories(@param:Value("\${hub.repository-directory:.local/repositories}") directory: String) {
    private val root = Path.of(directory).toAbsolutePath().normalize()
    private val locks = ConcurrentHashMap<String, Any>()
    private fun path(repository: String): Path {
        require(GitHub.repositoryName(repository) == repository)
        return root.resolve("$repository.git")
    }
    private fun <T> locked(repository: String, action: (Path) -> T): T =
        synchronized(locks.computeIfAbsent(repository) { Any() }) { action(path(repository)) }

    internal fun git(path: Path, args: List<String>, token: String? = null, limit: Int = 2 * 1024 * 1024, input: ByteArray? = null, environment: Map<String, String> = emptyMap()): ByteArray {
        val builder = ProcessBuilder(listOf("git", "--git-dir=$path", "-c", "core.hooksPath=/dev/null") + args)
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            clear()
            put("PATH", "/usr/bin:/bin")
            put("LANG", "C.UTF-8")
            putAll(environment)
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            if (token != null) {
                put("GIT_CONFIG_COUNT", "1")
                put("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader")
                put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray()))
            }
        }
        val process = builder.start()
        val writer = Thread.ofVirtual().start { process.outputStream.use { if (input != null) it.write(input) } }
        val output = ByteArrayOutputStream()
        var failure: Throwable? = null
        val reader = Thread.ofVirtual().start {
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > limit) throw RepositoryFailure("Ответ репозитория Infra Hub превышает допустимый размер.")
                        output.write(buffer, 0, count)
                    }
                }
            } catch (error: Throwable) { failure = error; process.destroyForcibly() }
        }
        try {
            if (!process.waitFor(180, TimeUnit.SECONDS)) throw RepositoryFailure("Превышено время обновления репозитория Infra Hub.")
            reader.join()
            writer.join()
            failure?.let { throw it }
            if (process.exitValue() != 0) throw RepositoryFailure("Не удалось прочитать или обновить репозиторий Infra Hub. Проверьте выбранную ветку и состояние хранилища.")
            return output.toByteArray()
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
    fun exists(repository: String) = Files.exists(path(repository).resolve("HEAD"))
    fun import(repository: String, token: String?, defaultBranch: String) = locked(repository) { path ->
        if (Files.exists(path.resolve("HEAD"))) return@locked
        Files.createDirectories(path.parent)
        val staging = path.resolveSibling(".${path.fileName}-${UUID.randomUUID()}")
        try {
            git(staging, listOf("init", "--bare", staging.toString()))
            git(staging, listOf("fetch", "--quiet", "--no-auto-gc", "https://github.com/$repository.git",
                "+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*"), token)
            git(staging, listOf("symbolic-ref", "HEAD", "refs/heads/$defaultBranch"))
            git(staging, listOf("rev-parse", "--verify", "HEAD^{commit}"))
            git(staging, listOf("config", "receive.denyNonFastForwards", "true"))
            git(staging, listOf("config", "transfer.hideRefs", "refs/hub/"))
            Files.move(staging, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (Files.exists(staging)) Files.walk(staging).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
    fun defaultBranch(repository: String): String =
        git(path(repository), listOf("symbolic-ref", "--short", "HEAD")).decodeToString().trim()
    fun resolve(repository: String, ref: String, command: String): SourceSnapshot = locked(repository) { path ->
        require(ref.isNotBlank() && ref.length <= 200 && !ref.any { it.isISOControl() }) { "Укажите ветку, тег или SHA" }
        val selected = if (ref == "HEAD") defaultBranch(repository) else ref
        val sha = git(path, listOf("rev-parse", "--verify", "--end-of-options", "$selected^{commit}")).decodeToString().trim()
        require(sha.matches(Regex("[a-f0-9]{40}")))
        git(path, listOf("update-ref", "refs/hub/snapshots/$sha", sha))
        SourceSnapshot(repository, selected, sha, command, sourceProvider = "INFRA_HUB")
    }
    fun branches(repository: String, page: Int): RepositoryBranches = locked(repository) { path ->
        require(page in 1..1000)
        val all = git(path, listOf("for-each-ref", "--format=%(refname:short) %(objectname)", "refs/heads/")).decodeToString().lineSequence()
            .filter { it.isNotBlank() }.map { RepositoryBranch(it.substringBefore(' '), it.substringAfter(' ')) }.toList()
        RepositoryBranches(defaultBranch(repository), all.drop((page - 1) * 100).take(100), all.size > page * 100)
    }
    private fun validate(source: SourceSnapshot) {
        require(source.sha.matches(Regex("[a-f0-9]{40}")))
    }
    fun archive(source: SourceSnapshot): ByteArray = path(source.repository).let { path ->
        validate(source)
        git(path, listOf("archive", "--format=tar.gz", "--prefix=source/", source.sha), limit = 32 * 1024 * 1024)
    }
    fun file(source: SourceSnapshot, name: String): ByteArray = path(source.repository).let { path ->
        validate(source)
        require(name.matches(Regex("[A-Za-z0-9_./-]+")) && ".." !in name)
        val kind = git(path, listOf("ls-tree", source.sha, "--", name)).decodeToString()
        require(kind.startsWith("100644 blob ") || kind.startsWith("100755 blob ")) { "Only regular source files can be read" }
        git(path, listOf("show", "${source.sha}:$name"), limit = 2 * 1024 * 1024)
    }
    fun directorySha(source: SourceSnapshot, name: String): String = path(source.repository).let { path ->
        validate(source)
        require(name.matches(Regex("[A-Za-z0-9_-]+")))
        val entry = git(path, listOf("ls-tree", source.sha, "--", name)).decodeToString()
        require(entry.startsWith("040000 tree "))
        entry.substringAfter("tree ").substringBefore('\t')
    }
    fun saveFile(source: SourceSnapshot, name: String, content: String, create: Boolean): String = locked(source.repository) { path ->
        validate(source)
        RepositorySourcePaths.validate(name)
        require(content.toByteArray().size <= 128 * 1024 && '\u0000' !in content)
        require(source.ref != "HEAD" && !source.ref.matches(Regex("[a-fA-F0-9]{40}"))) { "Choose a branch name to save files" }
        git(path, listOf("check-ref-format", "refs/heads/${source.ref}"))
        val current = git(path, listOf("rev-parse", "--verify", "refs/heads/${source.ref}")).decodeToString().trim()
        if (current != source.sha) throw Conflict("Ветка изменилась. Обновите файл перед сохранением; ваш черновик остаётся в редакторе.")
        val entry = git(path, listOf("ls-tree", source.sha, "--", name)).decodeToString().trim()
        if (create && entry.isNotEmpty()) throw Conflict("Файл уже существует. Откройте его для редактирования.")
        if (!create && entry.isEmpty()) throw Conflict("Файл удалён. Обновите список файлов; ваши правки остаются в редакторе.")
        require(entry.isEmpty() || entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ")) { "Only regular source files can be edited" }
        val mode = if (entry.startsWith("100755")) "100755" else "100644"
        val index = Files.createTempDirectory("hub-index-")
        val env = mapOf("GIT_INDEX_FILE" to index.resolve("index").toString(), "GIT_AUTHOR_NAME" to "Infra Hub", "GIT_AUTHOR_EMAIL" to "infra-hub@localhost",
            "GIT_COMMITTER_NAME" to "Infra Hub", "GIT_COMMITTER_EMAIL" to "infra-hub@localhost")
        fun run(vararg args: String, input: ByteArray? = null) = git(path, args.toList(), input = input, environment = env).decodeToString().trim()
        try {
            run("read-tree", source.sha)
            val blob = run("hash-object", "-w", "--stdin", input = content.toByteArray())
            run("update-index", "--add", "--cacheinfo", mode, blob, name)
            val tree = run("write-tree")
            val sha = run("commit-tree", tree, "-p", source.sha, input = "${if (create) "Create" else "Update"} $name via Infra Hub\n".toByteArray())
            try { run("update-ref", "refs/heads/${source.ref}", sha, source.sha) }
            catch (_: RepositoryFailure) { throw Conflict("Ветка изменилась. Обновите файл перед сохранением; ваш черновик остаётся в редакторе.") }
            run("update-ref", "refs/hub/snapshots/$sha", sha)
            sha
        } finally { Files.walk(index).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } } }
    }
    fun sourceFiles(source: SourceSnapshot): Pair<List<String>, Boolean> = path(source.repository).let { path ->
        validate(source)
        val paths = git(path, listOf("ls-tree", "-r", source.sha)).decodeToString().lineSequence()
            .filter { it.startsWith("100644 blob ") || it.startsWith("100755 blob ") }.map { it.substringAfter('\t') }
            .filter { runCatching { RepositorySourcePaths.validate(it) }.isSuccess }.sorted().toList()
        paths.take(1000) to (paths.size > 1000)
    }
}
