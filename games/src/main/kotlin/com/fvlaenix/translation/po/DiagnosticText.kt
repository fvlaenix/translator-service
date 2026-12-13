package com.fvlaenix.translation.po

/** Escapes diagnostic metadata for single-line output. This does not redact sensitive values. */
internal fun quoteDiagnosticText(value: String): String = buildString {
  append('"')
  value.forEach { character ->
    when (character) {
      '\\' -> append("\\\\")
      '"' -> append("\\\"")
      '\b' -> append("\\b")
      '\t' -> append("\\t")
      '\n' -> append("\\n")
      '\r' -> append("\\r")
      else -> if (character.isISOControl() || character == '\u2028' || character == '\u2029') {
        append("\\u")
        append(character.code.toString(16).uppercase().padStart(4, '0'))
      } else {
        append(character)
      }
    }
  }
  append('"')
}
