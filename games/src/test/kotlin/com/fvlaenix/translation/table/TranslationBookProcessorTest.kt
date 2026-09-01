package com.fvlaenix.translation.table

import com.fvlaenix.translation.NamesService
import com.fvlaenix.translation.systemdialog.ProvidersCollection
import com.fvlaenix.translation.translator.FakeTranslator
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.test.assertEquals

class TranslationBookProcessorTest {
  @Test
  fun `warnings omit names and text including special code arguments`() = runBlocking {
    checkWarnings(logSensitiveContent = false)
    checkWarnings(logSensitiveContent = true)
  }

  private suspend fun checkWarnings(logSensitiveContent: Boolean) {
    val processor = TranslationBookProcessor(
      translator = FakeTranslator(),
      namesService = NamesService(mapOf("TokenA" to "MappedA")),
      dialogProvider = ProvidersCollection(emptyList()),
      cache = TranslationCache(),
      logSensitiveContent = logSensitiveContent
    )
    val book = TranslationBook(
      name = "example.xlsx",
      path = Path.of("diagnostics/example.xlsx"),
      translationBook = listOf(
        TranslationData.TranslationSimpleData(
          mutableListOf("TokenA \\S!{1:source sample}", "TokenB \\S!{2:target sample}"),
          sourceColumn = 0,
          targetColumn = 1
        )
      )
    )
    val originalOut = System.out
    val output = ByteArrayOutputStream()

    try {
      System.setOut(PrintStream(output, true, StandardCharsets.UTF_8))
      processor.processBook(book)
    } finally {
      System.setOut(originalOut)
    }

    assertEquals(
      listOf(
        "WARNING: A required name is absent from the translation. Book: diagnostics/example.xlsx, line: 0",
        "Special-code sequence mismatch. Book: diagnostics/example.xlsx, line: 1"
      ),
      output.toString(StandardCharsets.UTF_8).trim().lines()
    )
  }
}
