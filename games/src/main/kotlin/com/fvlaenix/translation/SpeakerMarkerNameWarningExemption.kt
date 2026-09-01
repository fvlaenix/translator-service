package com.fvlaenix.translation

/** Warning-only exception for a retained uppercase speaker marker before dialogue text. */
internal fun retainsUnlocalizedSpeakerMarker(source: String, translation: String, sourceName: String): Boolean {
  val marker = source.firstLineOrNull() ?: return false
  return marker == sourceName &&
    marker.isUppercaseSpeakerMarker() &&
    translation.firstLineOrNull() == marker
}

private fun String.firstLineOrNull(): String? =
  indexOf('\n').takeIf { it > 0 }?.let { substring(0, it).removeSuffix("\r") }

private fun String.isUppercaseSpeakerMarker(): Boolean =
  any(Char::isLetter) && all { !it.isLetter() || it.isUpperCase() }
