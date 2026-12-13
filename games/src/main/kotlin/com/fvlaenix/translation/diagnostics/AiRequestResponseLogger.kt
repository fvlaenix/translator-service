package com.fvlaenix.translation.diagnostics

import com.aallam.openai.api.chat.ChatMessage
import com.fvlaenix.text.TextModelService
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.name

/**
 * Wrap a model with metadata-only logging to a dedicated private directory.
 * To include text, opt in and supply any credentials that could appear as bare values.
 * Install [RawWireCapture.configure] on the model's Ktor client for correlated HTTP diagnostics.
 */
internal class AiRequestResponseLogger(
  private val delegate: TextModelService,
  directory: Path,
  private val includePayloads: Boolean = false,
  credentials: Collection<String> = emptyList()
) : TextModelService by delegate {
  private val files = DiagnosticFiles(directory)
  private val secrets = credentials.filter(String::isNotBlank)

  override suspend fun sendRequest(prompt: String?, userMessage: String): String =
    log("prompt-user", {
      appendLine("=== SYSTEM ===")
      appendLine(prompt.orEmpty())
      appendLine("=== USER ===")
      append(userMessage)
    }) { delegate.sendRequest(prompt, userMessage) }

  override suspend fun sendRequest(messages: List<ChatMessage>): String =
    log("messages", {
      messages.forEachIndexed { index, message ->
        appendLine("=== MESSAGE $index ${message.role.role} ===")
        appendLine("content=${message.content}")
        message.name?.let { appendLine("name=$it") }
        message.functionCall?.let {
          appendLine("functionCall.name=${it.nameOrNull}")
          appendLine("functionCall.arguments=${it.argumentsOrNull}")
        }
      }
    }) { delegate.sendRequest(messages) }

  private suspend fun log(
    transport: String,
    payload: StringBuilder.() -> Unit,
    request: suspend () -> String
  ): String {
    val policy = PayloadPolicy(includePayloads, secrets)
    val prefix = files.publishRequest(buildString {
      appendLine("timestamp=${Instant.now()}")
      appendLine("transport=$transport")
      if (includePayloads) append(policy.sanitize(buildString(payload)))
    })
    try {
      val response = RawWireCapture.within(files, prefix, policy, request)
      files.publish("$prefix-response.txt", policy.sanitize(response).toByteArray())
      return response
    } catch (error: Throwable) {
      try {
        val metadata = "timestamp=${Instant.now()}\nexception=${error.javaClass.simpleName}\n"
        files.publish("$prefix-error.txt", metadata.toByteArray())
      } catch (failure: Exception) {
        error.addSuppressed(failure)
      }
      throw error
    }
  }
}

/** Omit the entire payload on a match, including malformed JSON or multiline headers. */
internal class PayloadPolicy(val enabled: Boolean, credentials: Collection<String>) {
  private val secrets = ConcurrentHashMap.newKeySet<String>().apply { addAll(credentials) }

  fun rememberHeader(name: String, value: String) {
    if (!enabled || !sensitive.containsMatchIn(name)) return
    if (name.contains("cookie", ignoreCase = true)) {
      value.split(';').map { it.substringAfter('=', "").trim().trim('"') }
        .filterTo(secrets, String::isNotBlank)
    } else {
      if (value.isNotBlank()) secrets.add(value)
      value.split(delimiters).filterTo(secrets, String::isNotBlank)
    }
  }

  fun canPublish(value: String): Boolean =
    enabled && !sensitive.containsMatchIn(value) && secrets.none { it in value }

  fun sanitize(value: String): String = when {
    !enabled -> "[omitted]"
    canPublish(value) -> value
    else -> "[redacted]"
  }

  private companion object {
    val delimiters = Regex("""[\s,;=]+""")
    val sensitive = Regex(
      """authorization|x-auth|bearer\b|cookie|api[-_ ]?key|token\b|passw(?:or)?d|secret|credential|private[-_ ]?key|""" +
        """\bbasic\s+\S+|://[^/\s]+@|\bsk-[a-z0-9_-]{12,}""",
      RegexOption.IGNORE_CASE
    )
  }
}

internal class DiagnosticFiles(private val directory: Path) {
  init {
    if (Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null) {
      val permissions = PosixFilePermissions.fromString("rwx------")
      Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(permissions))
      require(!Files.isSymbolicLink(directory) && Files.getPosixFilePermissions(directory) == permissions) {
        "Use a private diagnostics directory with owner-only access."
      }
    } else {
      Files.createDirectories(directory)
    }
  }

  // Publication of the request itself reserves the sequence, even between processes.
  fun publishRequest(request: String): String {
    var next = Files.list(directory).use { paths ->
      paths.mapToLong { it.name.substringBefore('-').toLongOrNull() ?: 0L }.max().orElse(0L)
    }
    while (true) {
      next = Math.incrementExact(next)
      val prefix = next.toString().padStart(6, '0')
      try {
        publish("$prefix-request.txt", request.toByteArray())
        return prefix
      } catch (_: FileAlreadyExistsException) {
        // Another writer claimed this sequence after the directory listing.
      }
    }
  }

  fun publish(name: String, bytes: ByteArray) {
    val temporary = Files.createTempFile(directory, ".diagnostic-", ".tmp")
    try {
      Files.write(temporary, bytes)
      Files.createLink(directory.resolve(name), temporary)
    } finally {
      Files.deleteIfExists(temporary)
    }
  }
}
