package com.fvlaenix.translation.diagnostics

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.observer.ResponseObserver
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.util.AttributeKey
import io.ktor.util.InternalAPI
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Observes only tagged chat responses. Neither headers nor URLs are written to disk. */
internal object RawWireCapture {
  private const val MAX_BYTES = 16 * 1024 * 1024
  private val sessionKey = AttributeKey<Session>("translation-diagnostics-session")
  private val attemptKey = AttributeKey<Attempt>("translation-diagnostics-attempt")

  private class Session(
    val files: DiagnosticFiles,
    val prefix: String,
    val policy: PayloadPolicy
  ) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<Session>

    val counter = AtomicInteger()
    val completions = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
  }

  private class Attempt(val session: Session) {
    val prefix = "${session.prefix}-${session.counter.incrementAndGet().toString().padStart(3, '0')}-wire"
    val completed = CompletableDeferred<Unit>().also { session.completions.add(it) }
  }

  fun configure(config: HttpClientConfig<*>) {
    config.install("translation-diagnostics") {
      requestPipeline.intercept(HttpRequestPipeline.State) {
        coroutineContext[Session]?.let { context.attributes.put(sessionKey, it) }
        proceed()
      }
    }
    config.install(ResponseObserver) {
      filter { call ->
        val session = call.request.attributes.getOrNull(sessionKey)
        if (session == null || !call.request.url.encodedPath.endsWith("/chat/completions")) {
          false
        } else {
          call.request.attributes.put(attemptKey, Attempt(session))
          true
        }
      }
      onResponse { response ->
        val attempt = response.call.request.attributes[attemptKey]
        try {
          capture(response, attempt)
        } catch (error: Exception) {
          // Never propagate observer errors or their potentially sensitive messages to the client.
          val failure = "captureFailureClass=${error.javaClass.simpleName}\n"
          try {
            attempt.session.files.publish("${attempt.prefix}-meta.txt", failure.toByteArray())
          } catch (_: Exception) {
            // The diagnostics directory may itself be unavailable.
          }
        } finally {
          attempt.completed.complete(Unit)
        }
      }
    }
  }

  internal suspend fun <T> within(
    files: DiagnosticFiles,
    prefix: String,
    policy: PayloadPolicy,
    block: suspend () -> T
  ): T {
    val session = Session(files, prefix, policy)
    val result = withContext(session) { runCatching { block() } }
    // ResponseObserver registers synchronously but consumes the copied response asynchronously.
    try {
      withTimeout(30_000) { session.completions.toList().awaitAll() }
    } catch (failure: Exception) {
      val original = result.exceptionOrNull() ?: throw failure
      original.addSuppressed(failure)
    }
    return result.getOrThrow()
  }

  @OptIn(InternalAPI::class)
  private suspend fun capture(response: HttpResponse, attempt: Attempt) {
    val session = attempt.session
    val policy = session.policy
    for (headers in listOf(response.call.request.headers, response.headers)) {
      headers.forEach { key, values -> values.forEach { policy.rememberHeader(key, it) } }
    }

    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    var body = if (policy.enabled && response.headers[HttpHeaders.ContentEncoding] == null) {
      ByteArrayOutputStream()
    } else null
    while (true) {
      val count = response.content.readAvailable(buffer, 0, buffer.size)
      if (count < 0) break
      total += count
      digest.update(buffer, 0, count)
      // A truncated credential could bypass redaction. Keep only complete, inspectable bodies.
      if (total > MAX_BYTES) body = null
      body?.write(buffer, 0, count)
    }
    val bytes = body?.toByteArray()
    var stored = 0
    if (bytes != null) {
      val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
      } catch (_: CharacterCodingException) {
        null
      }
      if (text != null && policy.canPublish(text)) {
        session.files.publish("${attempt.prefix}-body.bin", bytes)
        stored = bytes.size
      }
    }
    val metadata = buildString {
      appendLine("timestamp=${Instant.now()}")
      appendLine("status=${response.status.value}")
      appendLine("totalBytes=$total")
      appendLine("storedBytes=$stored")
      appendLine("sha256=${digest.digest().joinToString("") { "%02x".format(it) }}")
    }
    session.files.publish("${attempt.prefix}-meta.txt", metadata.toByteArray())
  }
}
