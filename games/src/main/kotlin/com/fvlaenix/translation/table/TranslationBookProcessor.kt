package com.fvlaenix.translation.table

import com.fvlaenix.translation.NamesService
import com.fvlaenix.translation.systemdialog.Bo10FNameDialogProvider
import com.fvlaenix.translation.systemdialog.ElmiaNameDialogProvider
import com.fvlaenix.translation.systemdialog.ProvidersCollection
import com.fvlaenix.translation.systemdialog.SylphNameDialogProvider
import com.fvlaenix.translation.translator.DialogTranslation
import com.fvlaenix.translation.translator.TextTranslation
import com.fvlaenix.translation.translator.Translator
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.util.logging.Level
import java.util.logging.Logger

private val LOG = Logger.getLogger(TranslationBookProcessor::class.simpleName)

/**
 * Coordinates chunked translation of a book while preserving and restoring system dialog wrappers.
 *
 * The processor consults [NamesService] for name-only mappings, uses [ProvidersCollection]
 * to strip system dialog markers prior to translation, and merges results back into the cache.
 *
 * Not thread-safe; designed for sequential processing per book.
 */
class TranslationBookProcessor(
  private val translator: Translator,
  private val namesService: NamesService,
  private val dialogProvider: ProvidersCollection,
  private val cache: TranslationCache,
  private val logSensitiveContent: Boolean = true
) {

  /**
   * Translates a single [book] in chunks, filling in missing rows and updating the cache.
   *
   * Name-only replacements are applied first. System dialog wrappers are removed before
   * translation and restored afterwards.
   *
   * @param book Book to process.
   */
  suspend fun processBook(book: TranslationBook) = coroutineScope {
    ensureActive()
    var currentLine = 0
    while (currentLine < book.translationBook.size) {
      ensureActive()
      val finishLine = getFinishLineForSubBook(book, currentLine)
      processSubbook(book, currentLine, finishLine)
      currentLine = finishLine
    }

    validateNameTranslations(book)
    validateSpecialCodeTranslations(book)
  }

  /**
   * Processes multiple books sequentially, reporting the current file path to stdout.
   *
   * Exceptions from individual books are wrapped with the book name for context.
   *
   * @param books Collection of books to translate.
   */
  suspend fun processBooks(
    books: List<TranslationBook>,
    onBookProcessed: (TranslationBook) -> Unit = {}
  ) = coroutineScope {
    books.forEachIndexed { index, book ->
      println("Translate book ${book.path}")
      try {
        processBook(book)
        onBookProcessed(book)
      } catch (e: Exception) {
        throw Exception("Exception while processing book ${book.name}", e)
      }
    }
  }

  private fun getFinishLineForSubBook(book: TranslationBook, startLine: Int): Int {
    var currentLine = startLine
    var linesWithTranslation = 0
    while (currentLine < book.translationBook.size && linesWithTranslation < MAX_COUNT_LINES) {
      val currentString = book.translationBook[currentLine]
      if (currentString.translate == null) {
        linesWithTranslation++
      }
      currentLine++
    }
    return currentLine
  }

  private suspend fun processSubbook(book: TranslationBook, startLine: Int, endLine: Int) {
    val linesTalk = mutableMapOf<Int, ProvidersCollection.ProvidersResult>()
    val linesWithTranslation = book.translationBook.subList(startLine, endLine)
      .mapIndexed { index, translationData -> Pair(index, translationData) }

    linesWithTranslation.forEach { (_, translationData) ->
      if (translationData.translate != null) return@forEach

      try {
        val translation = namesService[translationData.toTranslate]
        translationData.translate = translation
        return@forEach
      } catch (_: TranslationBookService.KeyNotFoundException) {
      }

      if (cache.contains(translationData.toTranslate)) {
        translationData.translate = cache[translationData.toTranslate]
      }
    }

    if (linesWithTranslation.isEmpty()) return

    val linesToTranslate = linesWithTranslation.filter { (_, translateData) ->
      translateData.translate == null
    }

    if (linesToTranslate.isEmpty()) return

    val lines = linesToTranslate.mapIndexed { index, (number, translateData) ->
      val line = translateData.toTranslate
      val startResult = try {
        dialogProvider.get(line)
      } catch (e: Exception) {
        throw Exception("Exception while processing line ${startLine + number + 1}", e)
      }
      linesTalk[index] = startResult

      when (translateData) {
        is TranslationData.TranslationSimpleData -> {
          when (val firstSystem = startResult.system.firstOrNull()) {
            is Bo10FNameDialogProvider.Bo10FDialog -> DialogTranslation(
              firstSystem.name,
              startResult.result,
              translateData.translate
            )

            is ElmiaNameDialogProvider.ElmiaDialog -> DialogTranslation(
              firstSystem.name,
              startResult.result,
              translateData.translate
            )

            is SylphNameDialogProvider.SylphDialog -> DialogTranslation(
              firstSystem.name,
              startResult.result,
              translateData.translate
            )

            else -> TextTranslation(startResult.result, translateData.translate)
          }
        }

        is TranslationData.TranslationDataWithNameData -> DialogTranslation(
          translateData.name,
          startResult.result,
          translateData.translate
        )
      }
    }

    val result = try {
      translator.translate(lines)
    } catch (e: Exception) {
      if (logSensitiveContent) {
        LOG.log(Level.SEVERE, "Exception during translation of book ${book.name}", e)
      } else {
        LOG.log(Level.SEVERE, "Translation failed for book ${book.name} (${e::class.simpleName})")
      }
      null
    }

    if (result != null) {
      linesToTranslate.zip(result).forEachIndexed { index, pair ->
        val translation = pair.second.translation
        if (translation != null) {
          var resultLine = translation
          if (resultLine.startsWith("\"") && resultLine.endsWith("\"")) {
            resultLine = resultLine.substring(1, resultLine.length - 1).trim()
          }
          if (linesTalk.containsKey(index)) {
            resultLine = dialogProvider.restore(resultLine, linesTalk[index]!!)
          }
          cache.put(pair.first.second.toTranslate, resultLine)
          pair.first.second.translate = resultLine
        }
      }
    }
  }

  private fun validateNameTranslations(book: TranslationBook) {
    book.translationBook.forEachIndexed { index, translationData ->
      val namesTranslation = filterMapKeys(namesService.checkForName(translationData.toTranslate))
      namesTranslation.forEach { toTranslateName, translatedName ->
        if (translatedName == "Me") return@forEach
        if (translatedName == "Volunteer Army") return@forEach
        if (translatedName == "Common") return@forEach

        if (translationData.translate?.contains(translatedName, ignoreCase = true) == false) {
          if (logSensitiveContent) {
            println("Name \"$translatedName\" should be inside line \"${translationData.translate}\", but it isn't. Book: ${book.path}, line: $index")
          } else {
            println("A required name is absent from the translation. Book: ${book.path}, line: $index")
          }
        }
      }
    }
  }

  private fun validateSpecialCodeTranslations(book: TranslationBook) {
    book.translationBook.forEachIndexed { index, translationData ->
      val translation = translationData.translate ?: return@forEachIndexed
      val mismatch = SpecialCodeSequenceValidator.mismatch(translationData.toTranslate, translation) ?: return@forEachIndexed
      println(
        "Special-code sequence mismatch. Book: ${book.path}, line: ${index + 1}; " +
          "source=${mismatch.first}; translation=${mismatch.second}"
      )
    }
  }

  private fun filterMapKeys(map: Map<String, String>): Map<String, String> {
    val keys = map.keys.toList()
    val filteredKeys = keys.filter { key ->
      keys.none { other ->
        other != key && other.contains(key)
      }
    }
    return map.filterKeys { it in filteredKeys }
  }

  companion object {
    private const val MAX_COUNT_LINES = 55
  }
}
