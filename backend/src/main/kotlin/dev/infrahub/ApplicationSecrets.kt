package dev.infrahub

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Service
class SecretCipher(@param:Value("\${hub.secrets-key-file:}") private val keyFile: String) {
    fun ready() = keyFile.isNotBlank() && Files.isRegularFile(Path.of(keyFile)) && Files.size(Path.of(keyFile)) == 32L
    private fun cipher(mode: Int, nonce: ByteArray, scope: String): Cipher {
        check(ready()) { "Настройте ключ шифрования секретов Infra Hub" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(Files.readAllBytes(Path.of(keyFile)), "AES"), GCMParameterSpec(128, nonce))
            updateAAD(scope.toByteArray(Charsets.UTF_8))
        }
    }
    fun encrypt(scope: String, value: String): String {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        return Base64.getEncoder().encodeToString(nonce + cipher(Cipher.ENCRYPT_MODE, nonce, scope).doFinal(value.toByteArray(Charsets.UTF_8)))
    }
    fun decrypt(scope: String, value: String): String {
        try {
            val bytes = Base64.getDecoder().decode(value)
            return String(cipher(Cipher.DECRYPT_MODE, bytes.copyOfRange(0, 12), scope).doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        } catch (_: Exception) {
            throw IllegalStateException("Не удалось расшифровать секреты приложения")
        }
    }
}

data class SecretInfo(val name: String, val version: UUID, val updatedAt: Instant)
data class SecretChange(val value: String? = null, val version: UUID? = null, val remove: Boolean = false)

@Service
class ApplicationSecrets(private val jdbc: JdbcTemplate, private val tx: TransactionTemplate, private val cipher: SecretCipher, private val mapper: ObjectMapper) {
    private fun supported(app: UUID): String {
        val kind = jdbc.query("SELECT kind FROM applications WHERE id=?", { rs, _ -> rs.getString(1) }, app).firstOrNull() ?: throw MissingResource()
        require(kind in setOf("COMPOSE", "STANDALONE", "ANDROID")) { "Секреты доступны для Compose, Java и Android-приложений" }
        require(jdbc.queryForObject("SELECT count(*) FROM pipelines WHERE application_id=? AND config_path IS NOT NULL", Long::class.java, app) == 0L) { "Секреты YAML-сценариев пока не поддерживаются" }
        return kind
    }
    fun list(app: UUID): Map<String, Any> {
        supported(app)
        val items = jdbc.query("SELECT name,version,updated_at FROM application_secrets WHERE application_id=? ORDER BY name", { rs, _ ->
            SecretInfo(rs.getString(1), rs.getObject(2, UUID::class.java), rs.getTimestamp(3).toInstant())
        }, app)
        return mapOf("configured" to cipher.ready(), "items" to items)
    }
    fun snapshot(app: UUID): Map<String, String> = jdbc.query("SELECT name,encrypted_value FROM application_secrets WHERE application_id=? ORDER BY name", { rs, _ -> rs.getString(1) to rs.getString(2) }, app).toMap()
    fun decrypt(app: UUID, snapshot: String): Map<String, String> = mapper.readTree(snapshot).fields().asSequence().associate { it.key to cipher.decrypt("$app:${it.key}", it.value.asText()) }
    fun change(app: UUID, name: String, input: SecretChange) = tx.execute {
        jdbc.execute("SELECT pg_advisory_xact_lock(4821902)")
        val kind = supported(app)
        require(Regex("[A-Z_][A-Z0-9_]{0,127}").matches(name)) { "Имя переменной: A–Z, цифры и подчёркивание" }
        if (jdbc.queryForObject("SELECT count(*) FROM deployments WHERE application_id=? AND status IN ('QUEUED','RUNNING','CANCEL_REQUESTED','INTERRUPTED')", Long::class.java, app) != 0L) throw Conflict("Дождитесь завершения выпуска перед изменением секретов")
        if (kind == "ANDROID" && jdbc.queryForObject("SELECT count(*) FROM builds WHERE android_application_id=? AND status IN ('QUEUED','RUNNING','CANCEL_REQUESTED')", Long::class.java, app) != 0L) throw Conflict("Дождитесь завершения сборки перед изменением секретов")
        val previous = jdbc.query("SELECT version FROM application_secrets WHERE application_id=? AND name=?", { rs, _ -> rs.getObject(1, UUID::class.java) }, app, name).firstOrNull()
        if (previous != input.version) throw Conflict("Секрет изменён в другой вкладке. Обновите список")
        if (input.remove) {
            require(input.value == null) { "Для удаления значение не требуется" }
            jdbc.update("DELETE FROM application_secrets WHERE application_id=? AND name=?", app, name)
        } else {
            val value = requireNotNull(input.value) { "Введите значение секрета" }
            require(value.toByteArray(Charsets.UTF_8).size <= 8192 && '\u0000' !in value) { "Значение слишком длинное или содержит нулевой символ" }
            if (kind == "STANDALONE") require(name.length <= 80 && value.length <= 4096 && value.none { it == '\n' || it == '\r' }) { "Java-приложение принимает однострочное значение до 4096 символов и имя до 80 символов" }
            if (kind == "ANDROID") require(value.isNotEmpty() && value.none { it.isISOControl() }) { "Android-сборка принимает непустое однострочное значение" }
            val entries = snapshot(app).toMutableMap().apply { put(name, cipher.encrypt("$app:$name", value)) }
            if (kind == "STANDALONE") {
                val legacy = mapper.readTree(jdbc.queryForObject("SELECT environment::text FROM applications WHERE id=?", String::class.java, app)!!).fieldNames().asSequence().toSet()
                require((legacy + entries.keys).size <= 50) { "Java-приложение принимает до 50 переменных" }
            }
            require(entries.size <= 64 && entries.values.sumOf(String::length) <= 32000) { "Превышен размер секретов приложения" }
            jdbc.update("INSERT INTO application_secrets(application_id,name,encrypted_value,version) VALUES (?,?,?,?) ON CONFLICT(application_id,name) DO UPDATE SET encrypted_value=excluded.encrypted_value,version=excluded.version,updated_at=clock_timestamp()", app, name, entries.getValue(name), UUID.randomUUID())
        }
        list(app)
    }!!
}

@RestController
@RequestMapping("/api/applications/{app}/secrets")
class ApplicationSecretsApi(private val secrets: ApplicationSecrets) {
    @GetMapping fun list(@PathVariable app: UUID) = ResponseEntity.ok().header("Cache-Control", "no-store").body(secrets.list(app))
    @PostMapping("/{name}") fun change(@PathVariable app: UUID, @PathVariable name: String, @RequestBody input: SecretChange) = secrets.change(app, name, input)
}
