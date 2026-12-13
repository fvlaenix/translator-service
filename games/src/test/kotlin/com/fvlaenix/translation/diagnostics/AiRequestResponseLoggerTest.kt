package com.fvlaenix.translation.diagnostics

import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.FunctionCall
import com.fvlaenix.text.TextModelService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class StubModel(private val reply: suspend () -> String = { "sample-response" }) : TextModelService {
  override suspend fun fractionOfTokenLimit(text: String) = 0.5f
  override suspend fun sendRequest(prompt: String?, userMessage: String) = reply()
  override suspend fun sendRequest(messages: List<ChatMessage>) = reply()
}

class AiRequestResponseLoggerTest {
  @TempDir
  lateinit var temp: Path
  private val directory get() = temp.resolve("logs")
  private val messages = listOf(
    ChatMessage(ChatRole.System, "sample-first"),
    ChatMessage(ChatRole.User, "sample-next", name = "sample-id", functionCall = FunctionCall("sample-fn", "{}"))
  )

  @Test
  fun metadataOnlyForBothRequestTypesByDefault() = runBlocking {
    val logger = AiRequestResponseLogger(StubModel(), directory)
    assertEquals(0.5f, logger.fractionOfTokenLimit("sample"))
    assertEquals("sample-response", logger.sendRequest("sample-system", "sample-input"))
    assertEquals("sample-response", logger.sendRequest(messages))
    assertEquals(4, files().size)
    files().forEach { assertFalse(it.readText().contains("sample")) }
    assertContains(directory.resolve("000001-request.txt").readText(), "transport=prompt-user")
    assertContains(directory.resolve("000002-request.txt").readText(), "transport=messages")
  }

  @Test
  fun explicitPayloadsPreserveOrderingAndArePrivate() = runBlocking {
    val logger = AiRequestResponseLogger(StubModel(), directory, includePayloads = true)
    logger.sendRequest("sample-system", "sample-input")
    logger.sendRequest(messages)
    val prompt = directory.resolve("000001-request.txt").readText()
    assertContains(prompt, "=== SYSTEM ===\nsample-system\n=== USER ===\nsample-input")
    val chat = directory.resolve("000002-request.txt").readText()
    assertContains(chat, "MESSAGE 0 system ===\ncontent=sample-first")
    assertContains(chat, "MESSAGE 1 user ===\ncontent=sample-next")
    assertContains(chat, "name=sample-id")
    assertContains(chat, "functionCall.name=sample-fn")
    assertEquals("sample-response", directory.resolve("000002-response.txt").readText())
    if (Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null) {
      assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
      files().forEach { assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it))) }
    }
  }

  @Test
  fun explicitPayloadsStillSuppressCredentialsAndHeaders() = runBlocking {
    val marker = "opaque-test-value"
    val logger = AiRequestResponseLogger(StubModel { marker }, directory, true, listOf(marker))
    logger.sendRequest(null, marker)
    logger.sendRequest(listOf(ChatMessage(ChatRole.User, "x", functionCall = FunctionCall("f", marker))))
    val headers = AiRequestResponseLogger(StubModel { "Proxy-AUTHORIZATION: Basic sample-data" }, directory, true)
    headers.sendRequest("api_key=sample-data", "x")
    headers.sendRequest(null, "aUtHoRiZaTiOn: Bearer sample-data")
    files().forEach {
      assertContains(it.readText(), "[redacted]")
      assertFalse(marker in it.readText() || "sample-data" in it.readText())
    }
  }

  @Test
  fun delegateFailureDoesNotLogMessagesOrCauses() = runBlocking {
    val error = IllegalStateException("opaque-detail", Exception("opaque-cause"))
    val logger = AiRequestResponseLogger(StubModel { throw error }, directory, true)
    assertSame(error, assertFailsWith<IllegalStateException> { logger.sendRequest(null, "x") })
    assertEquals(setOf("000001-request.txt", "000001-error.txt"), files().map { it.name }.toSet())
    val metadata = directory.resolve("000001-error.txt").readText()
    assertContains(metadata, "exception=IllegalStateException")
    assertFalse("opaque" in metadata)
  }

  @Test
  fun concurrentLoggersResumeAfterOldArtifacts() = runBlocking {
    val first = AiRequestResponseLogger(StubModel(), directory)
    val second = AiRequestResponseLogger(StubModel(), directory)
    val old = directory.resolve("000009-reservation.txt")
    old.writeText("prior")
    listOf(first, second).map { async(Dispatchers.Default) { it.sendRequest(null, "x") } }.awaitAll()
    assertEquals("prior", old.readText())
    assertEquals(5, files().size)
    assertTrue(Files.exists(directory.resolve("000010-response.txt")))
    assertTrue(Files.exists(directory.resolve("000011-response.txt")))
  }

  @Test
  fun publicationNeverOverwritesAnExistingResponse() = runBlocking {
    val target = directory.resolve("000001-response.txt")
    val model = StubModel {
      target.writeText("prior")
      "new"
    }
    val logger = AiRequestResponseLogger(model, directory, true)
    assertFailsWith<FileAlreadyExistsException> { logger.sendRequest(null, "x") }
    assertEquals("prior", target.readText())
    assertFalse(files().any { it.name.endsWith(".tmp") })
  }

  private fun files() = Files.list(directory).use { it.toList() }
}
