package com.fvlaenix.translation.table

/** Extracts the RPG Maker and ATS special-code sequence that a translation must preserve. */
internal object SpecialCodeSequenceValidator {
  enum class Mode { PROSE, SCRIPT, EXACT }

  private val bareEscapeCodes = listOf(
    "RESUB",
    "MAP",
    "PID",
    "PG",
    "LB",
    "B",
    "G",
    "I",
    "N",
    "O",
    "S",
    "U"
  )

  private val slashCodes = listOf("HL", "FN", "FS", "B", "I", "O", "S", "U")

  fun mismatch(
    source: String,
    translation: String,
    mode: Mode = Mode.PROSE
  ): Pair<List<String>, List<String>>? {
    val sourceTokens = tokens(source, mode)
    val translationTokens = tokens(translation, mode)
    if (sourceTokens == translationTokens) return null

    if (mode != Mode.PROSE) return sourceTokens to translationTokens

    // RPG Maker converts a bare \N into the same line break represented by a
    // physical LF/CRLF. Only use physical newlines as an equivalence fallback:
    // they remain non-protected when neither side changed representation.
    val sourceWithPhysicalLineBreaks = tokens(source, mode, proseLineBreakEquivalence = true)
    val translationWithPhysicalLineBreaks = tokens(translation, mode, proseLineBreakEquivalence = true)
    return if (sourceWithPhysicalLineBreaks == translationWithPhysicalLineBreaks) {
      null
    } else {
      sourceWithPhysicalLineBreaks to translationWithPhysicalLineBreaks
    }
  }

  private fun tokens(
    text: String,
    mode: Mode,
    proseLineBreakEquivalence: Boolean = false
  ): List<String> {
    val tokens = mutableListOf<String>()
    var index = 0
    while (index < text.length) {
      when (text[index]) {
        '\\' -> {
          var end = escapeTokenEnd(text, index)
          if (mode == Mode.EXACT && text.startsWith("\\\\", index) && text.getOrNull(end)?.isLetter() == true) {
            val command = escapeTokenEnd(text, index + 1)
            val suffix = text.substring(end, command)
            if (suffix.uppercase() in bareEscapeCodes || '[' in suffix || '{' in suffix) end = command
          }
          val token = text.substring(index, end)
          tokens += if (mode == Mode.PROSE) normalizeEscapeToken(token) else token
          index = end
        }

        '/' -> {
          val emphasisEnd = emphasisTokenEnd(text, index)
          if (emphasisEnd != null) {
            tokens += "/<em>"
            tokens += tokens(text.substring(index + 1, emphasisEnd - 1), mode, proseLineBreakEquivalence)
            tokens += "</em>/"
            index = emphasisEnd
          } else {
            val commandEnd = slashTokenEnd(text, index)
            if (commandEnd == null) {
              index++
            } else {
              val command = text.substring(index, commandEnd)
              tokens += if (mode == Mode.EXACT) command else command.uppercase()
              index = commandEnd
            }
          }
        }

        '#' -> {
          if (mode != Mode.PROSE && text.getOrNull(index + 1) == '{') {
            val end = delimitedEnd(text, index + 1, '{', '}')
            tokens += text.substring(index, end)
            index = end
          } else {
            index++
          }
        }

        '\r', '\n' -> {
          when {
            mode != Mode.PROSE -> tokens += "<PHYSICAL-LINE-BREAK>"
            proseLineBreakEquivalence -> tokens += "\\N"
          }
          index += if (text[index] == '\r' && text.getOrNull(index + 1) == '\n') 2 else 1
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
      val lettersStart = index
      while (index < text.length && text[index].isLetter()) index++
      var commandEnd = index
      if (commandEnd < text.length && text[commandEnd] == '!') commandEnd++ // ATS conditional \S!{...}
      return when (text.getOrNull(commandEnd)) {
        '[' -> delimitedEnd(text, commandEnd, '[', ']')
        '{' -> delimitedEnd(text, commandEnd, '{', '}')
        else -> bareEscapeEnd(text, lettersStart, index)
      }
    }
    return index + 1
  }

  private fun bareEscapeEnd(text: String, start: Int, lettersEnd: Int): Int {
    val letters = text.substring(start, lettersEnd)
    val code = bareEscapeCodes.firstOrNull { candidate -> letters.startsWith(candidate, ignoreCase = true) }
    return start + (code?.length ?: 1)
  }

  private fun normalizeEscapeToken(token: String): String {
    if (token.length < 2 || !token[1].isLetter()) return token
    var commandEnd = 1
    while (commandEnd < token.length && token[commandEnd].isLetter()) commandEnd++
    return token.substring(0, 1) + token.substring(1, commandEnd).uppercase() + token.substring(commandEnd)
  }

  private fun slashTokenEnd(text: String, start: Int): Int? {
    val code = slashCodes
      .firstOrNull { candidate -> text.regionMatches(start + 1, candidate, 0, candidate.length, ignoreCase = true) }
      ?: return null
    return start + 1 + code.length
  }

  private fun emphasisTokenEnd(text: String, start: Int): Int? {
    val close = text.indexOf('/', startIndex = start + 1)
    if (close <= start + 1) return null
    val newline = text.indexOfAny(charArrayOf('\r', '\n'), startIndex = start + 1)
    return (close + 1).takeIf { newline < 0 || close < newline }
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
