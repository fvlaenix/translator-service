package com.fvlaenix.translation.systemdialog

import com.fvlaenix.translation.NamesService
import com.fvlaenix.translation.systemdialog.SystemDialogUtils.removeQuotesIfNeeded
import com.fvlaenix.translation.table.TranslationBookService

/**
 * Keeps the original uppercase marker for lookup. When [localizeName] is enabled,
 * restoration uses an exact mapping if one exists and keeps the marker otherwise.
 */
class Bo10FNameDialogProvider(
  private val namesService: NamesService? = null,
  private val localizeName: Boolean = false
) : SystemDialogProvider<Bo10FNameDialogProvider.Bo10FDialog> {
  companion object {
    val REGEX = "^[A-Z]{3,}\\s*".toRegex()
  }

  data class Bo10FDialog(
    val name: String,
    val localizedName: String = name
  ) : SystemDialogProvider.SystemDialog {
    override fun returnTransform(s: String): String {
      return "$localizedName\n${removeQuotesIfNeeded(s)}"
    }
  }

  override fun getSystemDialog(s: String): SystemDialogProvider.SystemDialogProviderResult<Bo10FDialog>? {
    val nameHighFounder = REGEX.find(s)
    if (nameHighFounder != null) {
      val group = nameHighFounder.groups[0]!!
      val name = group.value.trim()
      val localizedName = if (localizeName) {
        try {
          namesService?.get(name) ?: name
        } catch (_: TranslationBookService.KeyNotFoundException) {
          name
        }
      } else {
        name
      }
      return SystemDialogProvider.SystemDialogProviderResult(
        Bo10FDialog(name, localizedName),
        s.substring(0, nameHighFounder.range.first) + s.substring(nameHighFounder.range.last + 1)
      )
    }
    return null
  }
}
