package com.fvlaenix.translation.po

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PoTranslationTableMergerTest {
  @TempDir lateinit var temp: Path

  @Test
  fun `merge preserves exact rows in source order and blanks additions and source changes`() {
    val fixture = fixture("complete")
    val report = merger().merge(fixture.request)

    val rows = PO(fixture.source).readTranslationTable(fixture.canonical, Path.of("nested/game.po"))
    assertEquals(listOf("r2", "duplicate", "added", "duplicate", "changed-new", "r1"), rows.map { it.identity.msgid })
    assertEquals(listOf("R2", "D1", "", "D2", "", "R1"), rows.map(PoTableRow::translation))
    assertEquals(4, report.retainedRows)
    assertEquals(2, report.addedRows)
    assertEquals(2, report.removedRows)
    assertEquals(1, report.catalogCount)

    fixture.originalBytes.forEach { (relative, bytes) ->
      assertContentEquals(bytes, Files.readAllBytes(report.backupPath.resolve(relative)))
    }
    assertTrue(Files.isRegularFile(report.backupPath.resolve("_backup-manifest.sha256")))
    val audit = report.auditPath.readText()
    assertTrue(audit.contains("ADDED") && audit.contains("REMOVED"))
    listOf("changed-old", "changed-new", "stale translation", "removed").forEach { raw ->
      assertFalse(audit.contains(raw), "Audit exposed raw text")
    }
  }

  @Test
  fun `invalid sidecar fails before backup and leaves canonical bytes unchanged`() {
    val fixture = fixture("bad-sidecar")
    fixture.canonical.resolve("nested/game.po.keys.txt").writeText("invalid")
    val before = treeBytes(fixture.canonical)

    val error = assertFailsWith<PoTableMergeException> { merger().merge(fixture.request) }

    assertEquals(PoTableMergePhase.PREFLIGHT, error.phase)
    assertTreeEquals(before, fixture.canonical)
    assertNoRegularFiles(fixture.backups)
    assertNoRegularFiles(fixture.audits)
  }

  @Test
  fun `malformed source and unexpected canonical files fail closed during preflight`() {
    val malformed = fixture("bad-source")
    malformed.source.resolve("nested/game.po").writeText(
      "msgid \"one\"\nmsgid_plural \"many\"\nmsgstr[0] \"value\"\n"
    )
    assertEquals(
      PoTableMergePhase.PREFLIGHT,
      assertFailsWith<PoTableMergeException> { merger().merge(malformed.request) }.phase
    )
    assertTreeEquals(malformed.originalBytes, malformed.canonical)

    val unexpected = fixture("unexpected")
    unexpected.canonical.resolve("notes.txt").writeText("not permitted")
    val before = treeBytes(unexpected.canonical)
    assertEquals(
      PoTableMergePhase.PREFLIGHT,
      assertFailsWith<PoTableMergeException> { merger().merge(unexpected.request) }.phase
    )
    assertTreeEquals(before, unexpected.canonical)
  }

  @Test
  fun `injected staging audit and publication failures restore canonical tree and publish no audit`() {
    val points = listOf(
      PoTableMergeFailurePoint.DURING_STAGING,
      PoTableMergeFailurePoint.AFTER_AUDIT_STAGED,
      PoTableMergeFailurePoint.AFTER_CANONICAL_MOVED,
      PoTableMergeFailurePoint.AFTER_TABLES_PUBLISHED,
      PoTableMergeFailurePoint.AFTER_AUDIT_PUBLISHED
    )
    points.forEach { point ->
      val fixture = fixture("failure-${point.name.lowercase()}")
      val merger = PoTranslationTableMerger(FIXED_CLOCK, PoTableMergeFailureInjector { actual ->
        if (actual == point) error("injected")
      })

      val error = assertFailsWith<PoTableMergeException> { merger.merge(fixture.request) }

      assertEquals(
        if (point == PoTableMergeFailurePoint.DURING_STAGING || point == PoTableMergeFailurePoint.AFTER_AUDIT_STAGED)
          PoTableMergePhase.STAGING else PoTableMergePhase.PUBLICATION,
        error.phase
      )
      assertTreeEquals(fixture.originalBytes, fixture.canonical)
      assertNoRegularFiles(fixture.audits)
      val leftovers = Files.list(requireNotNull(fixture.canonical.parent)).use { paths ->
        paths.filter { it.fileName.toString().startsWith(".tables.rollback-") ||
          it.fileName.toString().startsWith(".po-table-") }.toList()
      }
      assertTrue(leftovers.isEmpty(), "Transaction left temporary publication state")
    }
  }

  @Test
  fun `duplicate multiplicity is deterministic when one occurrence is removed`() {
    val fixture = fixture("duplicates")
    writePo(
      fixture.source.resolve("nested/game.po"),
      listOf(
        Entry("r1", "r1"), Entry("change", "changed-old"), Entry("remove", "removed"),
        Entry("dup", "duplicate"), Entry("r2", "r2")
      )
    )

    val report = merger().merge(fixture.request)
    val rows = PO(fixture.source).readTranslationTable(fixture.canonical, Path.of("nested/game.po"))

    assertEquals(listOf("R1", "stale translation", "removed translation", "D1", "R2"), rows.map(PoTableRow::translation))
    assertEquals(1, report.removedRows)
  }

  private data class Fixture(
    val source: Path,
    val canonical: Path,
    val backups: Path,
    val audits: Path,
    val request: PoTableMergeRequest,
    val originalBytes: Map<Path, ByteArray>
  )

  private fun fixture(name: String): Fixture {
    val root = temp.resolve(name)
    val oldPo = root.resolve("old-po")
    val source = root.resolve("source-po")
    val canonical = root.resolve("tables")
    val backups = root.resolve("backups")
    val audits = root.resolve("audits")
    val catalog = Path.of("nested/game.po")
    val oldEntries = listOf(
      Entry("r1", "r1"),
      Entry("change", "changed-old"),
      Entry("remove", "removed"),
      Entry("dup", "duplicate"),
      Entry("dup", "duplicate"),
      Entry("r2", "r2")
    )
    writePo(oldPo.resolve(catalog), oldEntries)
    writePo(
      source.resolve(catalog),
      listOf(
        Entry("r2", "r2"), Entry("dup", "duplicate"), Entry("add", "added"),
        Entry("dup", "duplicate"), Entry("change", "changed-new"), Entry("r1", "r1")
      )
    )
    val codec = PO(oldPo)
    codec.createTranslationTables(canonical, blankExistingTranslations = true)
    val translations = listOf("R1", "stale translation", "removed translation", "D1", "D2", "R2")
    val rows = codec.readTranslationTable(canonical, catalog).zip(translations) { row, translation ->
      row.copy(translation = translation)
    }
    codec.writeTranslationTable(canonical, catalog, rows)
    return Fixture(
      source, canonical, backups, audits,
      PoTableMergeRequest(source, canonical, backups, audits),
      treeBytes(canonical)
    )
  }

  private data class Entry(val context: String?, val msgid: String)

  private fun writePo(path: Path, entries: List<Entry>) {
    path.parent.createDirectories()
    path.writeText(entries.joinToString("\n\n", postfix = "\n") { entry ->
      buildString {
        entry.context?.let { append("msgctxt ${quote(it)}\n") }
        append("msgid ${quote(entry.msgid)}\n")
        append("msgstr ${quote(entry.msgid)}")
      }
    })
  }

  private fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private fun treeBytes(root: Path): Map<Path, ByteArray> = Files.walk(root).use { paths ->
    paths.filter(Files::isRegularFile).toList().associate { root.relativize(it) to Files.readAllBytes(it) }
  }

  private fun assertTreeEquals(expected: Map<Path, ByteArray>, actualRoot: Path) {
    val actual = treeBytes(actualRoot)
    assertEquals(expected.keys, actual.keys)
    expected.forEach { (path, bytes) -> assertContentEquals(bytes, actual.getValue(path), path.toString()) }
  }

  private fun assertNoRegularFiles(root: Path) {
    if (!Files.exists(root)) return
    assertTrue(Files.walk(root).use { paths -> paths.noneMatch(Files::isRegularFile) })
  }

  private fun merger(): PoTranslationTableMerger = PoTranslationTableMerger(FIXED_CLOCK)

  companion object {
    private val FIXED_CLOCK = Clock.fixed(Instant.parse("2026-08-31T12:00:00Z"), ZoneOffset.UTC)
  }
}
