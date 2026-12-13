package com.fvlaenix.translation.po

import com.fvlaenix.translation.retainsUnlocalizedSpeakerMarker
import com.fvlaenix.translation.table.SpecialCodeSequenceValidator
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

internal fun interface RequiredNameResolver {
  fun localizedNamePairs(source: String): Map<String, String>
}

internal enum class ContentDiagnosticPolicy {
  STRICT,
  WARN
}

internal data class ReleaseValidationPlan(
  val languageCode: String,
  val sourcePoRoot: Path,
  val canonicalTablesRoot: Path,
  val stagedTargetPoRoot: Path,
  val requiredNames: RequiredNameResolver = RequiredNameResolver { emptyMap() },
  val isScriptCatalog: (Path) -> Boolean = ::isScriptCatalog,
  val contentDiagnosticPolicy: ContentDiagnosticPolicy = ContentDiagnosticPolicy.STRICT
)

internal data class ReleaseValidationReport(
  val languageCode: String,
  val catalogCount: Int,
  val entryCount: Int,
  val scriptEntryCount: Int,
  val warnings: List<String> = emptyList()
)

/** Validates one complete target-language PO release without writing any files. */
internal object ReleaseValidator {
  fun validate(plan: ReleaseValidationPlan): ReleaseValidationReport {
    check(Regex("[a-z]{2,8}(?:-[A-Za-z0-9]{2,8})*").matches(plan.languageCode)) {
      "Invalid target language code."
    }

    val sourcePo = PO(plan.sourcePoRoot)
    val targetPo = PO(plan.stagedTargetPoRoot)
    val sourcePaths = readSafely("Source PO topology") { sourcePo.catalogPaths().toSet() }
    check(sourcePaths.isNotEmpty()) { "Source PO tree contains no catalogs." }
    check(readSafely("Staged target PO topology") { targetPo.catalogPaths().toSet() } == sourcePaths) {
      "Staged target PO catalog paths do not match the source PO tree."
    }
    validateTableTopology(plan.canonicalTablesRoot, sourcePaths)

    val runtimeContexts = hashSetOf<String>()
    val warnings = mutableListOf<String>()
    var entryCount = 0
    var scriptEntryCount = 0
    sourcePaths.sortedBy(Path::toString).forEach { relative ->
      val sourceEntries = readSafely("Source PO parse failed at ${display(relative)}") {
        sourcePo.readCatalog(relative)
      }
      val tableRows = readSafely("Translation table validation failed at ${display(relative)}") {
        sourcePo.readTranslationTable(plan.canonicalTablesRoot, relative)
      }
      val targetEntries = readSafely("Staged target PO parse failed at ${display(relative)}") {
        targetPo.readCatalog(relative)
      }

      check(tableRows.map(PoTableRow::identity) == sourceEntries.map(PoCatalogEntry::identity)) {
        "Translation sidecar identity/order mismatch at ${display(relative)}."
      }
      check(targetEntries.map(PoCatalogEntry::identity) == sourceEntries.map(PoCatalogEntry::identity)) {
        "Staged target PO identity/order mismatch at ${display(relative)}."
      }
      check(targetEntries.map(PoCatalogEntry::translation) == tableRows.map(PoTableRow::translation)) {
        "Staged target PO translations do not match the canonical workbook at ${display(relative)}."
      }

      val mode = if (plan.isScriptCatalog(relative)) {
        SpecialCodeSequenceValidator.Mode.SCRIPT
      } else {
        SpecialCodeSequenceValidator.Mode.PROSE
      }
      sourceEntries.zip(tableRows).forEachIndexed { index, (source, table) ->
        val row = index + 1
        source.identity.context?.let { context ->
          check(runtimeContexts.add(context)) {
            "Duplicate runtime msgctxt ambiguity at ${display(relative)}, row $row."
          }
        }
        check(table.translation.isNotBlank()) {
          "Blank translation at ${display(relative)}, row $row."
        }
        SpecialCodeSequenceValidator.mismatch(source.identity.msgid, table.translation, mode)?.let { (expected, actual) ->
          val firstDifference = expected.zip(actual).takeWhile { (a, b) -> a == b }.size + 1
          contentDiagnostic(plan, warnings, "Protected code mismatch at ${display(relative)}, row $row, token $firstDifference.")
        }
        val requiredNames = readSafely("Required-name resolution failed at ${display(relative)}, row $row") {
          plan.requiredNames.localizedNamePairs(source.identity.msgid)
        }
        check(requiredNames.values.none(String::isBlank)) {
          "Required-name resolver returned a blank value at ${display(relative)}, row $row."
        }
        requiredNames.forEach { (sourceName, localizedName) ->
          if (!table.translation.contains(localizedName, ignoreCase = true) &&
            !retainsUnlocalizedSpeakerMarker(source.identity.msgid, table.translation, sourceName)
          ) {
            contentDiagnostic(plan, warnings, "Required localized name is absent at ${display(relative)}, row $row.")
          }
        }
      }
      entryCount += sourceEntries.size
      if (mode == SpecialCodeSequenceValidator.Mode.SCRIPT) scriptEntryCount += sourceEntries.size
    }

    return ReleaseValidationReport(plan.languageCode, sourcePaths.size, entryCount, scriptEntryCount, warnings)
  }

  private fun contentDiagnostic(
    plan: ReleaseValidationPlan,
    warnings: MutableList<String>,
    message: String
  ) {
    check(plan.contentDiagnosticPolicy == ContentDiagnosticPolicy.WARN) { message }
    warnings += message
  }

  private fun validateTableTopology(tablesRoot: Path, sourcePaths: Set<Path>) {
    check(Files.isDirectory(tablesRoot)) { "Canonical translation-table root is missing." }
    val files = readSafely("Canonical translation-table topology") {
      Files.walk(tablesRoot).use { paths -> paths.filter { it.isRegularFile() }.toList() }
    }
    val workbookPaths = files.filter { it.extension.equals("xlsx", ignoreCase = true) }
      .map { tablesRoot.relativize(it).normalize() }.toSet()
    val sidecarPaths = files.filter { it.name.endsWith(".po.keys.txt", ignoreCase = true) }
      .map { tablesRoot.relativize(it).normalize() }.toSet()
    val expectedWorkbooks = sourcePaths.map(Path::xlsxName).toSet()
    val expectedSidecars = sourcePaths.map(Path::sidecarName).toSet()
    check(workbookPaths == expectedWorkbooks) {
      "Canonical workbook catalog paths do not match the source PO tree."
    }
    check(sidecarPaths == expectedSidecars) {
      "Canonical sidecar catalog paths do not match the source PO tree."
    }
  }

  private inline fun <T> readSafely(label: String, block: () -> T): T = try {
    block()
  } catch (_: Exception) {
    throw IllegalStateException(label)
  }
}

private fun isScriptCatalog(relative: Path): Boolean =
  relative.name.equals("scripts.po", ignoreCase = true) ||
    relative.any { it.toString().equals("scripts", ignoreCase = true) }

private fun display(relative: Path): String = quoteDiagnosticText(relative.joinToString("/"))
