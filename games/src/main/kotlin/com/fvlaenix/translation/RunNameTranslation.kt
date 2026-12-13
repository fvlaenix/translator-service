package com.fvlaenix.translation

import com.aallam.openai.api.logging.LogLevel
import com.aallam.openai.client.LoggingConfig
import com.fvlaenix.text.OpenAIAPIServiceImpl
import com.fvlaenix.text.OpenAIModelProvider
import com.fvlaenix.text.TextModelService
import com.fvlaenix.translation.splitter.TextSplitter
import com.fvlaenix.translation.systemdialog.ProvidersCollection
import com.fvlaenix.translation.table.NameExtractor
import com.fvlaenix.translation.table.TranslationBookRepository
import com.fvlaenix.translation.translator.TextTranslation
import com.fvlaenix.translation.translator.Translation
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

private const val USAGE = "translateNames --args='<input-directory> <output-file> <target-language> <model>'"

/** Sends extracted names to the selected OpenAI model. Authentication comes from OPENAI_TOKEN. */
suspend fun main(args: Array<String>) {
  require(args.size == 4 && args.none(String::isBlank)) { USAGE }
  val model = requireNotNull(OpenAIModelProvider.models[args[3]]) { "Unsupported model." }
  val count = try {
    translateNames(Path.of(args[0]), Path.of(args[1])) { names ->
      val token = System.getenv("OPENAI_TOKEN")?.takeIf(String::isNotBlank)
        ?: throw MissingToken()
      val client = OpenAIModelProvider.createDefaultOpenAiApi(token, LoggingConfig(logLevel = LogLevel.None))
      OpenAIAPIServiceImpl(client, model, isLogEnabled = false).use {
        translateNameBatches(it, args[2], names)
      }
    }
  } catch (_: MissingToken) {
    error("Set OPENAI_TOKEN to translate names.")
  } catch (failure: Exception) {
    // Provider and workbook exceptions can include sensitive input.
    error("Name translation failed (${failure.javaClass.simpleName}).")
  }
  println("Translated names: $count")
}

private class MissingToken : IllegalStateException()

internal suspend fun translateNameBatches(
  service: TextModelService,
  language: String,
  names: List<String>
): List<String> {
  val prompt = "Translate each name into $language. Return one result per line in input order, without commentary."
  fun render(batch: List<Translation>) = batch.joinToString("\n") { it.original }

  // Keep each key intact and reject extra lines before they can shift later mappings.
  val batches = TextSplitter(service).createBatches(names.map { TextTranslation(it) }, ::render)
  return batches.flatMap { batch ->
    val lines = service.sendRequest(prompt, render(batch)).trimEnd('\r', '\n').lines()
    check(lines.size == batch.size && lines.none(String::isBlank)) { "Invalid name translation response." }
    lines.map(String::trim)
  }
}

internal suspend fun translateNames(
  input: Path,
  output: Path,
  translate: suspend (List<String>) -> List<String>
): Int {
  require(Files.isDirectory(input)) { "Expected an input directory." }
  require(Files.notExists(output)) { "Choose a new output file." }
  val books = TranslationBookRepository().loadBooks(input)
  val extractor = NameExtractor(ProvidersCollection.defaultProvidersCollection(NamesService()))
  val names = extractor.extractUniqueNames(books).sorted()
  if (names.isEmpty()) return 0
  require(names.all { it.isSingleLine() }) { "Invalid input name." }

  val results = translate(names)
  check(results.size == names.size && results.all { it.isSingleLine() }) { "Invalid name translation batch." }
  val properties = Properties()
  names.zip(results).forEach { (name, result) -> properties.setProperty(name, result) }

  val parent = output.toAbsolutePath().parent
  Files.createDirectories(parent)
  val temporary = Files.createTempFile(parent, ".names-", ".tmp")
  try {
    Files.newBufferedWriter(temporary).use { properties.store(it, NamesService.PROPERTIES_HEADER) }
    Files.move(temporary, output)
  } finally {
    Files.deleteIfExists(temporary)
  }
  return names.size
}

private fun String.isSingleLine() = isNotBlank() && '\r' !in this && '\n' !in this
