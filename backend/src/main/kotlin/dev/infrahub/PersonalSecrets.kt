package dev.infrahub

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class PersonalSecretInfo(val id: UUID, val name: String, val version: UUID, val updatedAt: Instant)
class PersonalSecretValue(val name: String, val value: String)
data class RenamePersonalSecret(val name: String, val version: UUID)

@Service
class PersonalSecrets(
    private val jdbc: JdbcTemplate,
    @Value("\${hub.personal-secrets-key-file:}") keyFile: String
) {
    private val cipher = SecretCipher(keyFile)
    private val validName = Regex("[A-Z_][A-Z0-9_]{0,127}")
    private val mcpScope = """
        FROM mcp_tokens t CROSS JOIN personal_secrets s
        WHERE t.id=? AND t.revoked_at IS NULL
            AND jsonb_exists(t.permissions, 'SECRET_READ')
            AND (t.expires_at IS NULL OR t.expires_at>clock_timestamp())
            AND (t.all_personal_secrets OR EXISTS (
                SELECT 1 FROM mcp_secret_grants g WHERE g.token_id=t.id AND g.secret_id=s.id
            ))
    """.trimIndent()

    fun list(): Map<String, Any> {
        val items = jdbc.query("SELECT id,name,version,updated_at FROM personal_secrets ORDER BY name") { rs, _ ->
            PersonalSecretInfo(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3, UUID::class.java), rs.getTimestamp(4).toInstant())
        }
        return mapOf("configured" to cipher.ready(), "items" to items)
    }

    @Transactional
    fun change(name: String, input: SecretChange): Map<String, Any> {
        require(validName.matches(name)) { "Имя переменной: A–Z, цифры и подчёркивание" }
        val affected = if (input.remove) {
            require(input.value == null && input.version != null) { "Выберите секрет для удаления" }
            jdbc.update("DELETE FROM personal_secrets WHERE name=? AND version=?", name, input.version)
        } else {
            val value = requireNotNull(input.value) { "Введите значение секрета" }
            require(value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 65536 && '\u0000' !in value) {
                "Значение должно содержать от 1 до 65536 байт и не содержать нулевой символ"
            }
            ensureConfigured()
            val encrypted = cipher.encrypt(scope(name), value)
            val version = UUID.randomUUID()
            if (input.version == null) {
                jdbc.update(
                    "INSERT INTO personal_secrets(id,name,encrypted_value,version) VALUES (?,?,?,?) ON CONFLICT(name) DO NOTHING",
                    UUID.randomUUID(), name, encrypted, version
                )
            } else {
                jdbc.update(
                    "UPDATE personal_secrets SET encrypted_value=?,version=?,updated_at=clock_timestamp() WHERE name=? AND version=?",
                    encrypted, version, name, input.version
                )
            }
        }
        if (affected != 1) throw Conflict("Секрет уже существует или был изменён. Обновите список")
        return list()
    }

    fun reveal(name: String): PersonalSecretValue {
        val encrypted = jdbc.query("SELECT encrypted_value FROM personal_secrets WHERE name=?", { rs, _ -> rs.getString(1) }, name)
            .singleOrNull() ?: throw MissingResource()
        return decrypt(name, encrypted)
    }

    @Transactional
    fun rename(current: String, input: RenamePersonalSecret): Map<String, Any> {
        require(validName.matches(input.name)) { "Имя переменной: A–Z, цифры и подчёркивание" }
        val encrypted = jdbc.query(
            "SELECT encrypted_value FROM personal_secrets WHERE name=? AND version=?",
            { rs, _ -> rs.getString(1) }, current, input.version
        ).singleOrNull() ?: throw Conflict("Секрет уже существует или был изменён. Обновите список")
        if (current == input.name) return list()

        val reencrypted = cipher.encrypt(scope(input.name), decrypt(current, encrypted).value)
        val affected = try {
            jdbc.update(
                "UPDATE personal_secrets SET name=?,encrypted_value=?,version=?,updated_at=clock_timestamp() WHERE name=? AND version=?",
                input.name, reencrypted, UUID.randomUUID(), current, input.version
            )
        } catch (_: DuplicateKeyException) {
            throw Conflict("Секрет уже существует или был изменён. Обновите список")
        }
        if (affected != 1) throw Conflict("Секрет уже существует или был изменён. Обновите список")
        return list()
    }

    fun listNamesForMcp(tokenId: UUID): List<String> =
        jdbc.queryForList("SELECT s.name $mcpScope ORDER BY s.name", String::class.java, tokenId)

    @Transactional
    fun revealForMcp(tokenId: UUID, name: String): PersonalSecretValue {
        val encrypted = jdbc.query(
            "SELECT s.encrypted_value $mcpScope AND s.name=?",
            { rs, _ -> rs.getString(1) }, tokenId, name
        ).singleOrNull() ?: throw McpDenied()
        val result = decrypt(name, encrypted)
        jdbc.update("INSERT INTO mcp_secret_reads(id,token_id,secret_name) VALUES (?,?,?)", UUID.randomUUID(), tokenId, name)
        return result
    }

    private fun scope(name: String) = "personal-secret:$name"

    private fun ensureConfigured() {
        if (!cipher.ready()) throw Conflict("Настройте ключ шифрования личных секретов")
    }

    private fun decrypt(name: String, encrypted: String): PersonalSecretValue {
        ensureConfigured()
        val value = try {
            cipher.decrypt(scope(name), encrypted)
        } catch (_: IllegalStateException) {
            throw Conflict("Не удалось расшифровать личный секрет")
        }
        return PersonalSecretValue(name, value)
    }
}

@RestController
@Profile("production")
@RequestMapping("/api/personal-secrets")
class PersonalSecretsApi(private val secrets: PersonalSecrets) {
    @GetMapping
    fun list() = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(secrets.list())

    @PostMapping("/{name}")
    fun change(@PathVariable name: String, @RequestBody input: SecretChange) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(secrets.change(name, input))

    @PostMapping("/{name}/reveal")
    fun reveal(@PathVariable name: String) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(secrets.reveal(name))

    @PostMapping("/{name}/rename")
    fun rename(@PathVariable name: String, @RequestBody input: RenamePersonalSecret) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(secrets.rename(name, input))
}
