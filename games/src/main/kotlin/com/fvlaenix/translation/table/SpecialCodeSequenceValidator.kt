package com.fvlaenix.translation.table

/** Extracts the RPG Maker and ATS special-code sequence that a translation must preserve. */
internal object SpecialCodeSequenceValidator {
  fun mismatch(source: String, translation: String): Pair<List<String>, List<String>>? {
    val sourceTokens = tokens(source)
    val translationTokens = tokens(translation)
    return if (sourceTokens == translationTokens) null else sourceTokens to translationTokens
  }

  private fun tokens(text: String): List<String> {
    val tokens = mutableListOf<String>()
    var index = 0
    while (index < text.length) {
      when (text[index]) {
        '\\' -> {
          val end = escapeTokenEnd(text, index)
          tokens += text.substring(index, end)
          index = end
        }

        '/' -> {
          val end = slashTokenEnd(text, index)
          if (end == null) index++ else {
            tokens += text.substring(index, end)
            index = end
          }
        }

        else -> index++
      }
    }
    return tokens
  }

  private fun escapeTokenEnd(text: String, start: Int): Int {
    var index = start + 1
    if (index >= text.length) return index
    if (text[index] == '\\') return index + 1
    if (text[index] == '#') {
      index++
      return if (index < text.length && text[index] == '{') delimitedEnd(text, index, '{', '}') else index
    }
    if (text[index].isLetter()) {
      while (index < text.length && text[index].isLetter()) index++
      if (index < text.length && text[index] == '!') index++ // ATS conditional \S!{...}
      return when (text.getOrNull(index)) {
        '[' -> delimitedEnd(text, index, '[', ']')
        '{' -> delimitedEnd(text, index, '{', '}')
        else -> index
      }
    }
    return index + 1
  }

  private fun slashTokenEnd(text: String, start: Int): Int? {
    val code = listOf("HL", "FN", "FS", "B", "I", "O", "S", "U")
      .firstOrNull { candidate -> text.regionMatches(start + 1, candidate, 0, candidate.length, ignoreCase = true) }
      ?: return null
    return start + 1 + code.length
  }

  private fun delimitedEnd(text: String, opening: Int, open: Char, close: Char): Int {
    var depth = 0
    var index = opening
    while (index < text.length) {
      when (text[index]) {
        open -> depth++
        close -> if (--depth == 0) return index + 1
      }
      index++
    }
    return text.length
  }
}
