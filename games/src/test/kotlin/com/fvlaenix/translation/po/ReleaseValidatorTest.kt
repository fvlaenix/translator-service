package com.fvlaenix.translation.po

import com.fvlaenix.translation.NamesService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ReleaseValidatorTest {
  @TempDir
  lateinit var temp: Path

  private val path = Path.of("nested", "sample.po")
  private val names = ProtectedNameResolver(NamesService(mapOf("KEY" to "VALUE", "KEY2" to "VALUE2")))

  @Test
  fun `validates nested catalogs and accepts equivalent prose line breaks`() {
    val plan = fixture(
      path to listOf(Row("a", "KEY\\n1", "value\n2")),
      Path.of("scripts", "sample.po") to listOf(Row("b", "#{x}\\n1", "#{x}\\n2"))
    )
    assertEquals(ReleaseValidationReport("en", 2, 2, 1), ReleaseValidator.validate(plan))
  }

  @Test
  fun `rejects invalid language and empty source`() {
    val plan = single()
    reject(plan.copy(languageCode = "1"), "language")
    Files.delete(plan.sourcePoRoot.resolve(path))
    reject(plan, "no catalogs")
  }

  @Test
  fun `missing and extra catalogs workbooks and sidecars fail even in warning mode`() {
    for (relative in listOf(path, path.xlsxName(), path.sidecarName())) {
      val plan = single().copy(contentDiagnosticPolicy = ContentDiagnosticPolicy.WARN)
      val root = if (relative == path) plan.stagedTargetPoRoot else plan.canonicalTablesRoot
      val extra = root.resolve(relative).resolveSibling("extra-${relative.fileName}")
      extra.writeText("")
      reject(plan, "catalog paths")
      Files.delete(extra)
      Files.delete(root.resolve(relative))
      reject(plan, "catalog paths")
    }
  }

  @Test
  fun `detects reordered sidecar identities and changed canonical translations`() {
    val plan = fixture(path to listOf(Row("a", "s1", "t1"), Row("b", "s2", "t2")))
    val po = PO(plan.sourcePoRoot)
    val rows = po.readTranslationTable(plan.canonicalTablesRoot, path)
    po.writeTranslationTable(plan.canonicalTablesRoot, path, rows.reversed())
    reject(plan, "sidecar identity/order")
    po.writeTranslationTable(plan.canonicalTablesRoot, path, rows.map { it.copy(translation = "t3") })
    reject(plan, "canonical workbook")
  }

  @Test
  fun `staged identities must match and runtime contexts must be unique`() {
    val plan = single()
    plan.stagedTargetPoRoot.resolve(path).writeText("msgctxt \"b\"\nmsgid \"s\"\nmsgstr \"t\"\n")
    reject(plan, "target PO identity/order")
    val rows = listOf(Row("a", "s", "t"))
    reject(fixture(path to rows, Path.of("other.po") to rows), "Duplicate runtime")
  }

  @Test
  fun `blank translations and invalid resolver output always fail`() {
    for (blank in listOf("", "  ")) {
      reject(single(target = blank).copy(contentDiagnosticPolicy = ContentDiagnosticPolicy.WARN), "Blank translation")
    }
    reject(single().copy(requiredNames = RequiredNameResolver { mapOf("s" to "") }), "blank value")
    val failure = reject(single().copy(requiredNames = RequiredNameResolver { error("private-input") }), "resolution")
    assertFalse(failure.contains("private-input"))
  }

  @Test
  fun `retained uppercase first line exempts only its own mapping`() {
    ReleaseValidator.validate(single("KEY\ns", "KEY\nt"))
    reject(single("KEY\ns", "OTHER\nt"), "Required localized name")
    reject(single("KEY\nKEY2", "KEY\nt"), "Required localized name")
  }

  @Test
  fun `warnings locate mismatches without echoing text or protected tokens`() {
    val plan = single("\\C[31]KEY", "opaque-output")
    reject(plan, "Protected code")
    val report = ReleaseValidator.validate(plan.copy(contentDiagnosticPolicy = ContentDiagnosticPolicy.WARN))
    assertEquals(
      listOf(
        "Protected code mismatch at \"nested/sample.po\", row 1, token 1.",
        "Required localized name is absent at \"nested/sample.po\", row 1."
      ),
      report.warnings
    )
  }

  @Test
  fun `protects prose code order and script escape semantics`() {
    reject(single("\\C[1]\\I[2]", "\\I[2]\\C[1]"), "Protected code")
    for ((source, target) in listOf("\\n" to "\n", "#{x}" to "#{y}", "\\\\n" to "\\n", "\\N" to "\\n")) {
      reject(fixture(Path.of("scripts.po") to listOf(Row("a", "s$source", "t$target"))), "Protected code")
    }
  }

  private fun reject(plan: ReleaseValidationPlan, expected: String): String {
    val error = assertFailsWith<IllegalStateException> { ReleaseValidator.validate(plan) }
    return error.message.orEmpty().also { assertContains(it, expected) }
  }

  private data class Row(val context: String, val source: String, val target: String)

  private fun single(source: String = "s", target: String = "t") =
    fixture(path to listOf(Row("a", source, target)))

  private fun fixture(vararg catalogs: Pair<Path, List<Row>>): ReleaseValidationPlan {
    val root = Files.createTempDirectory(temp, "fixture")
    val plan = ReleaseValidationPlan("en", root.resolve("source"), root.resolve("tables"), root.resolve("target"), names)
    val po = PO(plan.sourcePoRoot)
    for ((relative, rows) in catalogs) {
      val file = plan.sourcePoRoot.resolve(relative)
      file.parent.createDirectories()
      file.writeText(rows.joinToString("\n\n", postfix = "\n") {
        "msgctxt \"${it.context}\"\nmsgid ${quoteDiagnosticText(it.source)}\nmsgstr \"\""
      })
      po.writeTranslationTable(plan.canonicalTablesRoot, relative, po.readCatalog(relative).zip(rows) { entry, row ->
        PoTableRow(entry.identity, row.target)
      })
    }
    po.patchFromTranslationTables(plan.canonicalTablesRoot, plan.stagedTargetPoRoot, writeBlankTranslations = true)
    return plan
  }
}
