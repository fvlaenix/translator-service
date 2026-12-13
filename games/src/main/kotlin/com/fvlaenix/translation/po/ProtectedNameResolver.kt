package com.fvlaenix.translation.po

import com.fvlaenix.translation.NamesService

/** ASCII names need word boundaries. Non-ASCII names can occur in unsegmented text. */
internal class ProtectedNameResolver(private val names: NamesService) : RequiredNameResolver {
  override fun localizedNamePairs(source: String): Map<String, String> {
    val candidates = names.checkForName(source)
    val covered = BooleanArray(source.length)
    val required = linkedMapOf<String, String>()
    // Prefer longer matches only where they overlap, keeping separate short occurrences.
    for ((name, localized) in candidates.entries.sortedByDescending { it.key.length }) {
      if (name.isBlank()) continue
      val bounded = name.all { it.code < 128 }
      var start = source.indexOf(name, ignoreCase = true)
      while (start >= 0) {
        val end = start + name.length
        val matches = !bounded || (source.getOrNull(start - 1)?.isLetterOrDigit() != true &&
          source.getOrNull(end)?.isLetterOrDigit() != true)
        if (matches && (start until end).none { covered[it] }) {
          required[name] = localized
          covered.fill(true, start, end)
        }
        start = source.indexOf(name, startIndex = start + 1, ignoreCase = true)
      }
    }
    return required
  }
}
