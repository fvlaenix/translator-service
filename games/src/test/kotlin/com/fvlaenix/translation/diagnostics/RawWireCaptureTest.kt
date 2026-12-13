package com.fvlaenix.translation.diagnostics

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.InternalAPI
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RawWireCaptureTest {
  @TempDir
  lateinit var temp: Path
  private val directory get() = temp.resolve("logs")
  private val endpoint = "https://example.invalid/chat/completions"
  private val metadata get() = directory.resolve("000001-001-wire-meta.txt").readText()

  @Test
  fun defaultCaptureStoresOnlyMetadata() = runBlocking {
    client("opaque-body") { http ->
      val logger = AiRequestResponseLogger(StubModel { http.get(endpoint).bodyAsText() }, directory)
      assertEquals("opaque-body", logger.sendRequest(null, "opaque-request"))
    }
    assertContains(metadata, "status=200")
    assertContains(metadata, "totalBytes=11")
    assertContains(metadata, "storedBytes=0")
    assertPrivate()
  }

  @Test
  fun capturesMalformedResponseBeforeDecodeFailure() = runBlocking {
    val body = "{invalid]"
    client(body) { http ->
      val logger = AiRequestResponseLogger(StubModel {
        ObjectMapper().readTree(http.get(endpoint).bodyAsText()).asText()
      }, directory, true)
      assertFailsWith<JsonProcessingException> { logger.sendRequest(null, "input") }
    }
    assertEquals(body, directory.resolve("000001-001-wire-body.bin").readText())
    assertPrivate()
  }

  @Test
  fun neverPersistsEchoedHeadersOrCredentials() = runBlocking {
    for (body in listOf("opaque-req", "opaque-cookie", "opaque-configured", "Authorization: Bearer opaque-body")) {
      client(body) { http ->
        val model = StubModel {
          http.get(endpoint) { header(HttpHeaders.Authorization, "Bearer opaque-req") }.bodyAsText()
        }
        val logger = AiRequestResponseLogger(model, directory, true, listOf("opaque-configured"))
        assertEquals(body, logger.sendRequest(null, "x"))
      }
    }
    assertPrivate()
  }

  @Test
  fun skipsUnrelatedCallsAndAwaitsEveryRetry() = runBlocking {
    client("retry") { http ->
      http.get(endpoint)
      val model = StubModel {
        http.get("https://example.invalid/other")
        repeat(2) { http.get(endpoint) }
        "done"
      }
      AiRequestResponseLogger(model, directory, true).sendRequest(null, "x")
    }
    assertEquals(6L, Files.list(directory).use { it.count() })
    for (number in 1..2) {
      assertEquals("retry", directory.resolve("000001-00$number-wire-body.bin").readText())
    }
  }

  @Test
  fun undecodableBytesStayOutOfPayloadFiles() = runBlocking {
    client(byteArrayOf(0xFF.toByte(), 0)) { http ->
      val model = StubModel {
        http.get(endpoint)
        "done"
      }
      AiRequestResponseLogger(model, directory, true).sendRequest(null, "x")
    }
    assertContains(metadata, "totalBytes=2")
    assertContains(metadata, "storedBytes=0")
    assertFalse(Files.exists(directory.resolve("000001-001-wire-body.bin")))
  }

  @Test
  fun oversizedBodyIsHashedInFullAndNeverPartiallyPublished() = runBlocking {
    val body = "x".repeat(16 * 1024 * 1024 + 17)
    client(body) { http ->
      val model = StubModel {
        http.get(endpoint)
        "done"
      }
      AiRequestResponseLogger(model, directory, true).sendRequest(null, "x")
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
    assertContains(metadata, "sha256=$digest")
    assertContains(metadata, "totalBytes=${body.length}")
    assertContains(metadata, "storedBytes=0")
    assertPrivate()
  }

  private fun assertPrivate() {
    Files.list(directory).use { files ->
      files.forEach {
        assertFalse("opaque" in it.readText())
        assertFalse("Authorization" in it.readText())
        assertFalse(it.name.endsWith(".tmp"))
      }
    }
  }

  private suspend fun client(body: String, block: suspend (HttpClient) -> Unit) =
    client(body.toByteArray(), block)

  @OptIn(InternalAPI::class)
  private suspend fun client(body: ByteArray, block: suspend (HttpClient) -> Unit) {
    val engine = object : HttpClientEngineBase("fixture") {
      override val dispatcher = Dispatchers.Default
      override val config = HttpClientEngineConfig()
      override suspend fun execute(data: HttpRequestData) = HttpResponseData(
        HttpStatusCode.OK,
        GMTDate(),
        headersOf(
          HttpHeaders.Authorization to listOf("Bearer opaque-response"),
          HttpHeaders.SetCookie to listOf("id=opaque-cookie"),
          HttpHeaders.RetryAfter to listOf("opaque-header")
        ),
        HttpProtocolVersion.HTTP_1_1,
        ByteReadChannel(body),
        callContext()
      )
    }
    engine.use {
      HttpClient(engine) { RawWireCapture.configure(this) }.use { block(it) }
    }
  }
}
