package com.github.mihanizzm.ultistats.offline.cli

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.offline.key.MAX_OFFLINE_KEY_GENERATION
import com.github.mihanizzm.ultistats.offline.key.OfflineEs256
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.offline.key.invalidKey
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

sealed interface OfflinePermitKeyCommand {
    val installationId: UUID

    data class Status(override val installationId: UUID) : OfflinePermitKeyCommand
    data class InstallOrRotate(
        override val installationId: UUID,
        val expectedGeneration: Long,
        val keyId: UUID,
        val publicSpkiFile: Path,
        val notBefore: Instant,
        val notAfter: Instant,
    ) : OfflinePermitKeyCommand
    data class Revoke(override val installationId: UUID, val expectedGeneration: Long, val keyId: UUID) : OfflinePermitKeyCommand
}

/** Explicit native operator seam. The caller owns the native operation lock. */
@Component
class OfflinePermitKeyCli(private val keys: OfflinePermitKeyService, private val mapper: ObjectMapper) {
    fun execute(command: OfflinePermitKeyCommand): String {
        val metadata = when (command) {
            is OfflinePermitKeyCommand.Status -> keys.metadata(command.installationId)
            is OfflinePermitKeyCommand.Revoke -> keys.revoke(command.installationId, command.expectedGeneration, command.keyId)
            is OfflinePermitKeyCommand.InstallOrRotate -> {
                val spki = readPublicSpki(command.publicSpkiFile)
                try {
                    keys.installOrRotate(command.installationId, command.expectedGeneration, command.keyId,
                        spki, command.notBefore, command.notAfter)
                } finally {
                    spki.fill(0)
                }
            }
        }
        // Exactly one compact public metadata JSON document, including null active key.
        return mapper.writer()
            .without(SerializationFeature.INDENT_OUTPUT, SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .writeValueAsString(metadata)
    }

    private fun readPublicSpki(path: Path): ByteArray = try {
        require(Files.isRegularFile(path))
        val bytes = Files.newInputStream(path).use { it.readNBytes(OfflineEs256.PUBLIC_LIMIT + 1) }
        if (bytes.size !in 1..OfflineEs256.PUBLIC_LIMIT) {
            bytes.fill(0)
            invalidKey()
        }
        bytes
    } catch (_: Exception) {
        invalidKey()
    }

    companion object {
        private val statusFields = setOf("--installation-id")
        private val mutationFields = statusFields + setOf("--expected-generation", "--key-id")
        private val installFields = mutationFields + setOf("--public-spki-file", "--not-before", "--not-after")

        /** Parse the entire command before any Spring context or database access. */
        fun parse(args: List<String>): OfflinePermitKeyCommand = try {
            require(args.size >= 2 && args[0] == "offline-permit-key")
            val operation = args[1]
            val allowed = when (operation) {
                "status" -> statusFields
                "install-or-rotate" -> installFields
                "revoke" -> mutationFields
                else -> invalidKey()
            }
            val options = mutableMapOf<String, String>()
            for (arg in args.drop(2)) {
                require('=' in arg)
                val name = arg.substringBefore('=')
                val value = arg.substringAfter('=')
                require(name in allowed && value.isNotBlank() && options.put(name, value) == null)
            }
            require(options.keys == allowed)
            val installation = canonicalUuid(options.getValue("--installation-id"))
            when (operation) {
                "status" -> OfflinePermitKeyCommand.Status(installation)
                "install-or-rotate" -> OfflinePermitKeyCommand.InstallOrRotate(
                    installation, generation(options.getValue("--expected-generation")), canonicalUuid(options.getValue("--key-id")),
                    Path.of(options.getValue("--public-spki-file")), Instant.parse(options.getValue("--not-before")),
                    Instant.parse(options.getValue("--not-after")),
                )
                else -> OfflinePermitKeyCommand.Revoke(
                    installation, generation(options.getValue("--expected-generation")), canonicalUuid(options.getValue("--key-id")),
                )
            }
        } catch (_: Exception) {
            invalidKey()
        }

        private fun canonicalUuid(text: String): UUID = UUID.fromString(text).also { require(it.toString() == text) }

        private fun generation(text: String): Long {
            require(text.matches(Regex("0|[1-9][0-9]*")))
            return text.toLong().also { require(it in 0..MAX_OFFLINE_KEY_GENERATION) }
        }
    }
}
