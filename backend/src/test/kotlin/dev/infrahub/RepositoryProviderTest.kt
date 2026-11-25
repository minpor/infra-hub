package dev.infrahub

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["hub.scheduling-enabled=false", "spring.datasource.url=\${HUB_TEST_DATABASE_URL}"])
class RepositoryProviderTest @Autowired constructor(private val queue: QueueStore, private val jdbc: JdbcTemplate) {
    @MockitoBean lateinit var github: GitHub
    @BeforeEach fun clear() {
        check(jdbc.queryForObject("SELECT current_database()", String::class.java) == "infra_hub_test")
        jdbc.execute("TRUNCATE projects CASCADE")
    }
    @Test fun `switch imports before saving and existing jobs retain their provider on retries`() {
        val project = queue.createProject(NewProject("Provider test", "https://github.com/owner/app"))
        val api = Api(queue, MockEnvironment(), github)
        val request = UUID.randomUUID()
        val old = queue.enqueue(project.id, request, SourceSnapshot("owner/app", "dev", "a".repeat(40), ":"))
        doThrow(RepositoryFailure("offline")).`when`(github).prepare(project.repositoryUrl!!)
        assertThatThrownBy { api.sourceProvider(project.id, SourceProviderChange("INFRA_HUB", "GITHUB")) }.isInstanceOf(RepositoryFailure::class.java)
        assertThat(queue.project(project.id).sourceProvider).isEqualTo("GITHUB")
        doNothing().`when`(github).prepare(project.repositoryUrl)
        assertThat(api.sourceProvider(project.id, SourceProviderChange("INFRA_HUB", "GITHUB")).sourceProvider).isEqualTo("INFRA_HUB")
        val source = SourceSnapshot("owner/app", "dev", "b".repeat(40), ":", sourceProvider = "INFRA_HUB")
        `when`(github.resolve(project.repositoryUrl, "dev", ":", "INFRA_HUB")).thenReturn(source)
        val build = api.enqueue(project.id, NewBuild(UUID.randomUUID(), "dev", ":"))
        assertThat(build.source).isEqualTo(source)
        assertThat(queue.steps(build.id).first().name).isEqualTo("Исходники Infra Hub")
        assertThat(api.enqueue(project.id, NewBuild(request, "dev", ":")).source).isEqualTo(old.source)
        assertThatThrownBy { api.sourceProvider(project.id, SourceProviderChange("GITHUB", "GITHUB")) }.isInstanceOf(Conflict::class.java)
        api.sourceProvider(project.id, SourceProviderChange("GITHUB", "INFRA_HUB"))
        assertThat(queue.get(build.id).source).isEqualTo(source)
        assertThat(queue.get(old.id).source?.sourceProvider).isEqualTo("GITHUB")
    }
}
