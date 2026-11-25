package dev.infrahub

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class HubRepositoriesTest {
    @TempDir lateinit var root: Path
    private fun command(vararg args: String): String {
        val process = ProcessBuilder(args.toList()).redirectErrorStream(true).start()
        val text = process.inputStream.readAllBytes().decodeToString()
        check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) { text }
        return text.trim()
    }
    private fun fixture(): Pair<HubRepositories, Path> {
        val work = root.resolve("work")
        Files.createDirectories(work.resolve("mobile"))
        command("git", "init", "-b", "dev", work.toString())
        command("git", "-C", work.toString(), "config", "user.name", "Test")
        command("git", "-C", work.toString(), "config", "user.email", "test@example.invalid")
        Files.writeString(work.resolve("build.sh"), "echo original\n")
        Files.writeString(work.resolve("mobile/version.properties"), "versionName=1.0\n")
        Files.createSymbolicLink(work.resolve("link.sh"), Path.of("build.sh"))
        command("git", "-C", work.toString(), "add", ".")
        command("git", "-C", work.toString(), "commit", "-m", "initial")
        val bare = root.resolve("repositories/owner/app.git")
        Files.createDirectories(bare.parent)
        command("git", "clone", "--bare", work.toString(), bare.toString())
        return HubRepositories(root.resolve("repositories").toString()) to bare
    }
    @Test fun `pinned archives survive branch replacement and garbage collection without upstream`() {
        val (repositories, bare) = fixture()
        val source = repositories.resolve("owner/app", "dev", "sh build.sh")
        assertEquals("INFRA_HUB", source.sourceProvider)
        val archive = repositories.archive(source)
        command("git", "--git-dir=$bare", "config", "user.name", "Test")
        command("git", "--git-dir=$bare", "config", "user.email", "test@example.invalid")
        val replacement = command("git", "--git-dir=$bare", "commit-tree", "${source.sha}^{tree}", "-m", "replacement")
        command("git", "--git-dir=$bare", "update-ref", "refs/heads/dev", replacement)
        command("git", "--git-dir=$bare", "reflog", "expire", "--expire=now", "--all")
        command("git", "--git-dir=$bare", "gc", "--prune=now")
        Files.move(root.resolve("work"), root.resolve("upstream-offline"))
        assertEquals(source.sha, command("git", "--git-dir=$bare", "rev-parse", "refs/hub/snapshots/${source.sha}"))
        assertArrayEquals(archive, repositories.archive(source))
        assertEquals("echo original\n", repositories.file(source, "build.sh").decodeToString())
        val archiveFile = root.resolve("source.tar.gz")
        Files.write(archiveFile, archive)
        assertTrue(command("tar", "-tzf", archiveFile.toString()).contains("source/build.sh"))
        assertEquals("echo original", command("tar", "-xOzf", archiveFile.toString(), "source/build.sh"))
    }
    @Test fun `branch tag tree and file reads use the local snapshot`() {
        val (repositories, bare) = fixture()
        command("git", "--git-dir=$bare", "branch", "feature/example", "dev")
        command("git", "--git-dir=$bare", "tag", "v1", "dev")
        val source = repositories.resolve("owner/app", "v1", ":")
        assertEquals(listOf("dev", "feature/example"), repositories.branches("owner/app", 1).branches.map { it.name })
        assertEquals(source.sha, repositories.resolve("owner/app", "feature/example", ":").sha)
        assertEquals(command("git", "--git-dir=$bare", "rev-parse", "dev:mobile"), repositories.directorySha(source, "mobile"))
        assertEquals(listOf("build.sh", "mobile/version.properties"), repositories.sourceFiles(source).first)
        assertThrows(IllegalArgumentException::class.java) { repositories.file(source, "link.sh") }
        assertThrows(IllegalArgumentException::class.java) { repositories.resolve("../app", "dev", ":") }
        assertThrows(RepositoryFailure::class.java) { repositories.resolve("owner/app", "--help", ":") }
        assertThrows(IllegalArgumentException::class.java) { repositories.archive(source.copy(sha = "HEAD")) }
        assertThrows(RepositoryFailure::class.java) { repositories.git(bare, listOf("show", "${source.sha}:build.sh"), limit = 3) }
        assertFalse(command("git", "--git-dir=$bare", "config", "--local", "--list").contains("authorization", ignoreCase = true))
    }
    @Test fun `local commits are isolated from upstream preserve modes and reject stale saves`() {
        val (repositories, bare) = fixture()
        command("git", "--git-dir=$bare", "config", "receive.denyNonFastForwards", "true")
        val http = org.mockito.Mockito.mock(GitHubHttp::class.java)
        val github = GitHub(http, com.fasterxml.jackson.module.kotlin.jacksonObjectMapper(), "", "", "", repositories)
        val source = github.resolve("https://github.com/owner/app", "HEAD", ":", "INFRA_HUB")
        assertEquals("dev", source.ref)
        val commit = github.saveFile(source, "build.sh", "echo local\n")
        val next = github.resolve("https://github.com/owner/app", "dev", ":", "INFRA_HUB")
        assertEquals(commit, next.sha)
        assertEquals("echo local\n", github.file(next, "build.sh").decodeToString())
        assertEquals("echo original\n", github.file(source, "build.sh").decodeToString())
        assertEquals(source.sha, command("git", "-C", root.resolve("work").toString(), "rev-parse", "dev"))
        assertThrows(Conflict::class.java) { github.saveFile(source, "build.sh", "stale") }
        assertThrows(IllegalArgumentException::class.java) { github.saveFile(next, "link.sh", "no symlinks") }
        val created = github.saveFile(next, "new.sh", "echo created", create = true)
        assertEquals("echo created", github.file(next.copy(sha = created), "new.sh").decodeToString())
        assertTrue(github.writeAccess("https://github.com/owner/app", "INFRA_HUB").contentsWrite)
        github.branches("https://github.com/owner/app", 1, "INFRA_HUB")
        github.archive(source)
        org.mockito.Mockito.verifyNoInteractions(http)
    }

}
