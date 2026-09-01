package com.fvlaenix.translation.po

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

data class PoTableMergeRequest(
  val sourcePoRoot: Path,
  val canonicalTablesRoot: Path,
  val backupRoot: Path,
  val auditRoot: Path
)

data class PoTableMergeReport(
  val retainedRows: Int,
  val addedRows: Int,
  val removedRows: Int,
  val catalogCount: Int,
  val backupPath: Path,
  val auditPath: Path
)

enum class PoTableMergePhase { PREFLIGHT, BACKUP, STAGING, VALIDATION, PUBLICATION }

class PoTableMergeException(val phase: PoTableMergePhase) :
  IllegalStateException("PO translation-table merge failed during ${phase.name.lowercase()}.")

internal enum class PoTableMergeFailurePoint {
  AFTER_BACKUP_VERIFIED,
  DURING_STAGING,
  AFTER_AUDIT_STAGED,
  AFTER_CANONICAL_MOVED,
  AFTER_TABLES_PUBLISHED,
  AFTER_AUDIT_PUBLISHED
}

internal fun interface PoTableMergeFailureInjector {
  fun failAt(point: PoTableMergeFailurePoint)
}

class PoTranslationTableMerger internal constructor(
  private val clock: Clock = Clock.systemDefaultZone(),
  private val failureInjector: PoTableMergeFailureInjector = PoTableMergeFailureInjector { }
) {
  fun merge(request: PoTableMergeRequest): PoTableMergeReport {
    var phase = PoTableMergePhase.PREFLIGHT
    var sourceTables: Path? = null
    var staging: Path? = null
    var auditStaging: Path? = null
    var rollback: Path? = null
    var publishedTables = false
    var publishedAudit = false
    var finalAudit: Path? = null
    try {
      val paths = validateRequest(request)
      val sourceCatalogs = poCatalogs(paths.source)
      val canonicalCatalogs = tableCatalogs(paths.canonical)
      val codec = PO(paths.source)
      val oldRows = canonicalCatalogs.associateWith { codec.readTranslationTable(paths.canonical, it) }
      val preparedSourceTables = Files.createTempDirectory(requireNotNull(paths.canonical.parent), ".po-table-source-")
      sourceTables = preparedSourceTables
      codec.createTranslationTables(preparedSourceTables, blankExistingTranslations = true)
      require(tableCatalogs(preparedSourceTables) == sourceCatalogs)
      val originalSnapshot = snapshot(paths.canonical, includeManifest = true)

      phase = PoTableMergePhase.BACKUP
      val backup = createVerifiedBackup(paths.canonical, paths.backups, originalSnapshot)
      failureInjector.failAt(PoTableMergeFailurePoint.AFTER_BACKUP_VERIFIED)

      phase = PoTableMergePhase.STAGING
      staging = Files.createTempDirectory(requireNotNull(paths.canonical.parent), ".po-table-merge-")
      val audit = mutableListOf<AuditEntry>()
      var retained = 0
      var added = 0
      sourceCatalogs.forEach { catalog ->
        val sourceRows = codec.readTranslationTable(preparedSourceTables, catalog)
        val queues = oldRows[catalog].orEmpty().groupBy(PoTableRow::identity)
          .mapValues { (_, rows) -> ArrayDeque(rows) }.toMutableMap()
        val merged = sourceRows.mapIndexed { index, sourceRow ->
          val queue = queues[sourceRow.identity]
          val retainedRow = if (queue == null || queue.isEmpty()) null else queue.removeFirst()
          if (retainedRow == null) {
            added++
            audit += AuditEntry("ADDED", catalog, index + 1, sourceRow.identity)
            sourceRow.copy(translation = "")
          } else {
            retained++
            sourceRow.copy(translation = retainedRow.translation)
          }
        }
        queues.values.flatten().forEachIndexed { index, row ->
          audit += AuditEntry("REMOVED", catalog, index + 1, row.identity)
        }
        codec.writeTranslationTable(staging, catalog, merged)
        failureInjector.failAt(PoTableMergeFailurePoint.DURING_STAGING)
      }
      (canonicalCatalogs - sourceCatalogs.toSet()).sortedBy(Path::toString).forEach { catalog ->
        oldRows.getValue(catalog).forEachIndexed { index, row ->
          audit += AuditEntry("REMOVED", catalog, index + 1, row.identity)
        }
      }
      val removed = audit.count { it.kind == "REMOVED" }

      paths.audits.createDirectories()
      auditStaging = Files.createTempFile(paths.audits, ".po-table-merge-audit-", ".tsv")
      writeAudit(auditStaging, audit)
      failureInjector.failAt(PoTableMergeFailurePoint.AFTER_AUDIT_STAGED)

      phase = PoTableMergePhase.VALIDATION
      validateStaging(codec, staging, sourceCatalogs, retained + added)
      require(snapshot(paths.canonical, includeManifest = true) == originalSnapshot)

      phase = PoTableMergePhase.PUBLICATION
      rollback = uniqueSibling(paths.canonical, ".${paths.canonical.fileName}.rollback-")
      atomicMove(paths.canonical, rollback)
      failureInjector.failAt(PoTableMergeFailurePoint.AFTER_CANONICAL_MOVED)
      atomicMove(staging, paths.canonical)
      staging = null
      publishedTables = true
      failureInjector.failAt(PoTableMergeFailurePoint.AFTER_TABLES_PUBLISHED)
      finalAudit = uniqueVersionPath(paths.audits, "po-table-merge", ".tsv")
      atomicMove(auditStaging, finalAudit)
      auditStaging = null
      publishedAudit = true
      failureInjector.failAt(PoTableMergeFailurePoint.AFTER_AUDIT_PUBLISHED)
      deleteTree(rollback)
      rollback = null
      deleteTree(sourceTables)
      sourceTables = null
      return PoTableMergeReport(retained, added, removed, sourceCatalogs.size, backup, finalAudit)
    } catch (_: Throwable) {
      if (phase == PoTableMergePhase.PUBLICATION) {
        runCatching { if (publishedAudit) finalAudit?.let(Files::deleteIfExists) }
        runCatching { if (publishedTables) deleteTree(request.canonicalTablesRoot.toAbsolutePath().normalize()) }
        runCatching { rollback?.let { atomicMove(it, request.canonicalTablesRoot.toAbsolutePath().normalize()) } }
      }
      deleteTree(staging)
      deleteTree(sourceTables)
      auditStaging?.let { runCatching { Files.deleteIfExists(it) } }
      throw PoTableMergeException(phase)
    }
  }

  private data class ValidPaths(val source: Path, val canonical: Path, val backups: Path, val audits: Path)

  private fun validateRequest(request: PoTableMergeRequest): ValidPaths {
    val paths = listOf(request.sourcePoRoot, request.canonicalTablesRoot, request.backupRoot, request.auditRoot)
      .map { it.toAbsolutePath().normalize() }
    val (source, canonical, backups, audits) = paths
    require(Files.isDirectory(source) && Files.isDirectory(canonical))
    require(source != canonical && !backups.startsWith(canonical) && !audits.startsWith(canonical))
    require(!canonical.startsWith(backups) && !canonical.startsWith(audits) && backups != audits)
    validateNoLinks(source)
    validateNoLinks(canonical)
    require(poCatalogs(source).isNotEmpty())
    require(tableCatalogs(canonical).isNotEmpty())
    return ValidPaths(source, canonical, backups, audits)
  }

  private fun poCatalogs(root: Path): List<Path> = strictFiles(root) { it.name.endsWith(".po") }

  private fun tableCatalogs(root: Path): List<Path> {
    val files = strictFiles(root) { it.name.endsWith(".xlsx") || it.name.endsWith(".po.keys.txt") }
    val workbooks = files.filter { it.name.endsWith(".xlsx") }.map { it.resolveSibling("${it.nameWithoutExtension}.po") }.toSet()
    val sidecars = files.filter { it.name.endsWith(".po.keys.txt") }
      .map { it.resolveSibling(it.name.removeSuffix(".keys.txt")) }.toSet()
    require(workbooks == sidecars)
    return workbooks.sortedBy(Path::toString)
  }

  private fun strictFiles(root: Path, allowed: (Path) -> Boolean): List<Path> = Files.walk(root).use { paths ->
    paths.filter { it != root }.map { root.relativize(it) }.peek { relative ->
      val absolute = root.resolve(relative)
      require(Files.isDirectory(absolute) || Files.isRegularFile(absolute) && allowed(relative))
    }.filter { Files.isRegularFile(root.resolve(it)) }.sorted().toList()
  }

  private fun validateNoLinks(root: Path) {
    Files.walk(root).use { paths -> paths.forEach { require(!Files.isSymbolicLink(it)) } }
  }

  private fun createVerifiedBackup(root: Path, backupRoot: Path, expected: List<TreeEntry>): Path {
    backupRoot.createDirectories()
    val staging = Files.createTempDirectory(backupRoot, ".po-table-backup-")
    try {
      copyTree(root, staging)
      require(snapshot(staging, includeManifest = false) == expected)
      Files.writeString(staging.resolve(MANIFEST), manifest(expected), StandardCharsets.UTF_8)
      require(snapshot(staging, includeManifest = false) == expected)
      val destination = uniqueVersionPath(backupRoot, "translation-tables", "")
      atomicMove(staging, destination)
      require(snapshot(destination, includeManifest = false) == expected)
      return destination
    } finally {
      deleteTree(staging)
    }
  }

  private fun validateStaging(codec: PO, staging: Path, catalogs: List<Path>, expectedRows: Int) {
    require(tableCatalogs(staging) == catalogs)
    require(catalogs.sumOf { codec.readTranslationTable(staging, it).size } == expectedRows)
  }

  private fun writeAudit(path: Path, entries: List<AuditEntry>) {
    val lines = buildList {
      add("PO_TABLE_MERGE_AUDIT\t1")
      add("kind\tcatalog\toccurrence\tidentity_sha256\tcontext_sha256")
      entries.forEach { entry ->
        add(listOf(entry.kind, encode(entry.catalog.toString()), entry.occurrence.toString(), identityHash(entry.identity),
          entry.identity.context?.let(::hash).orEmpty()).joinToString("\t"))
      }
    }
    Files.writeString(path, lines.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
  }

  private data class AuditEntry(val kind: String, val catalog: Path, val occurrence: Int, val identity: PoTableIdentity)
  private data class TreeEntry(val kind: Char, val relative: String, val size: Long, val hash: String)

  private fun snapshot(root: Path, includeManifest: Boolean): List<TreeEntry> = Files.walk(root).use { paths ->
    paths.filter { it != root }.map { path ->
      val relative = root.relativize(path).toString().replace('\\', '/')
      if (Files.isDirectory(path)) TreeEntry('D', relative, 0, "")
      else TreeEntry('F', relative, Files.size(path), hash(Files.readAllBytes(path)))
    }.filter { includeManifest || it.relative != MANIFEST }.toList()
      .sortedWith(compareBy(TreeEntry::relative, TreeEntry::kind))
  }

  private fun manifest(entries: List<TreeEntry>): String = entries.joinToString("\n", postfix = "\n") {
    "${it.kind}\t${it.size}\t${it.hash}\t${encode(it.relative)}"
  }

  private fun copyTree(source: Path, target: Path) {
    Files.walk(source).use { paths -> paths.sorted().forEach { path ->
      val destination = target.resolve(source.relativize(path))
      if (Files.isDirectory(path)) destination.createDirectories() else Files.copy(path, destination)
    } }
  }

  private fun deleteTree(path: Path?) {
    if (path == null || !Files.exists(path)) return
    runCatching { Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
  }

  private fun atomicMove(source: Path, target: Path) {
    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
  }

  private fun uniqueSibling(path: Path, prefix: String): Path {
    var candidate = requireNotNull(path.parent).resolve(prefix + timestamp())
    var suffix = 1
    while (Files.exists(candidate)) candidate = path.parent.resolve(prefix + timestamp() + "-${suffix++}")
    return candidate
  }

  private fun uniqueVersionPath(root: Path, prefix: String, suffix: String): Path {
    var candidate = root.resolve("$prefix-${timestamp()}$suffix")
    var index = 1
    while (Files.exists(candidate)) candidate = root.resolve("$prefix-${timestamp()}-${index++}$suffix")
    return candidate
  }

  private fun timestamp(): String = LocalDateTime.now(clock).format(TIMESTAMP)
  private fun identityHash(identity: PoTableIdentity): String = hash(
    (identity.context ?: "\u0000") + "\u0001" + identity.msgid
  )
  private fun hash(value: String): String = hash(value.toByteArray(StandardCharsets.UTF_8))
  private fun hash(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
  private fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

  companion object {
    private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    private const val MANIFEST = "_backup-manifest.sha256"
  }
}
