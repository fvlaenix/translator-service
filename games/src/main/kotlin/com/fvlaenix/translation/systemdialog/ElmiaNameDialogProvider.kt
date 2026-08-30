package com.fvlaenix.translation.systemdialog

import com.fvlaenix.translation.NamesService

class ElmiaNameDialogProvider(
  private val namesService: NamesService
) : SystemDialogProvider<ElmiaNameDialogProvider.ElmiaDialog> {
  data class ElmiaDialog(val name: String) : SystemDialogProvider.SystemDialog {
    override fun returnTransform(s: String): String {
      return "$name\n$s"
    }
  }

  override fun getSystemDialog(s: String): SystemDialogProvider.SystemDialogProviderResult<ElmiaDialog>? {
    val positionOfOpen = s.indexOfFirst { it == '「' }
    val positionOfSplit = s.indexOfFirst { it == '\n' }
    if (positionOfSplit + 1 == positionOfOpen && positionOfSplit != -1) {
      val name = s.split("\n")[0]
      // Removing an outer wrapper can leave a sentence followed by a quoted line.
      // Reject sentence endings before looking up the first line as a speaker.
      if (!isLikelyName(name)) return null
      val replacement = namesService[name]
      val isLastSymbolQuot = s.indexOfLast { it == '」' } == s.length - 1
      return SystemDialogProvider.SystemDialogProviderResult(
        ElmiaDialog(replacement),
        s.substring(positionOfOpen + 1, s.length - if (isLastSymbolQuot) 1 else 0).trim()
      )
    }
    return null
  }

  private fun isLikelyName(raw: String): Boolean {
    val name = raw.trim()
    if (name.isEmpty() || name.length > 64) return false
    if ('\\' in name) return false
    return name.last() !in setOf(
      '。', '，', '、', '；', '：', '！', '？', '…', '」', '』', '》', '）',
      '.', ',', ';', ':', '!', '?', '"'
    )
  }
}
