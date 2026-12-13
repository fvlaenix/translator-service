package com.fvlaenix.translation

import com.fvlaenix.translation.diagnostics.StubModel
import com.fvlaenix.translation.table.TranslationBook
import com.fvlaenix.translation.table.TranslationBookRepository
import com.fvlaenix.translation.table.TranslationData.TranslationSimpleData
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RunNameTranslationTest {
  @TempDir
  lateinit var temp: Path

  @Test
  fun deduplicatesInputsAndRoundTripsEscapedProperties() = runBlocking {
    val key = "#sample=a:b\\c"
    val value = "result=1:2\\3"
    workbook("sample2", key, "sample2")
    val output = temp.resolve("nested").resolve("result.properties")
    val count = translateNames(temp, output) { names ->
      assertEquals(listOf(key, "sample2"), names)
      translateNameBatches(StubModel { "$value\nresult2" }, "en", names)
    }
    assertEquals(2, count)
    val loaded = NamesService(output.toString())
    assertEquals(value, loaded[key])
    assertEquals("result2", loaded["sample2"])
  }

  @Test
  fun rejectsShiftedOrIncompleteModelOutput() = runBlocking {
    for (response in listOf("x", "x\n\ny", "x\ny\nz")) {
      assertFailsWith<IllegalStateException> {
        translateNameBatches(StubModel { response }, "en", listOf("a", "b"))
      }
    }
  }

  @Test
  fun legacyMappingsKeepLiteralBackslashes() {
    val file = temp.resolve("legacy.properties")
    file.writeText("# comment\nkey=ab\\ncd\\:ef\\=gh\n")
    assertEquals("ab\\ncd:ef=gh", NamesService(file.toString())["key"])
  }

  @Test
  fun emptyInputSkipsProviderAndOutput() = runBlocking {
    val output = temp.resolve("result.properties")
    assertEquals(0, translateNames(temp, output) { error("Unexpected translation") })
    assertFalse(Files.exists(output))
  }

  @Test
  fun invalidResultsAndFailuresLeaveNoFile() = runBlocking {
    workbook("sample")
    val output = temp.resolve("result.properties")
    for (invalid in listOf(emptyList(), listOf(" "), listOf("a\nb"), listOf("a", "b"))) {
      assertFailsWith<IllegalStateException> { translateNames(temp, output) { invalid } }
      assertFalse(Files.exists(output))
    }
    assertFailsWith<IllegalStateException> { translateNames(temp, output) { error("failure") } }
    assertFalse(Files.exists(output))
  }

  @Test
  fun existingOutputIsPreservedBeforeCallingProvider() = runBlocking {
    workbook("sample")
    val output = temp.resolve("result.properties")
    output.writeText("prior")
    assertFailsWith<IllegalArgumentException> { translateNames(temp, output) { error("Unexpected translation") } }
    assertEquals("prior", output.readText())
  }

  private fun workbook(vararg keys: String) {
    val rows = keys.map { TranslationSimpleData(mutableListOf("\\n<$it>", ""), 0, 1) }
    TranslationBookRepository().saveBook(TranslationBook("sample", Path.of("sample.xlsx"), rows), temp)
  }
}
