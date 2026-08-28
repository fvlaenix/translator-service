package com.fvlaenix.translation.context

import com.fvlaenix.translation.translator.DialogTranslation
import com.fvlaenix.translation.translator.TextTranslation
import com.fvlaenix.translation.translator.Translation
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CharacterContextTest {

  @Test
  fun `selects exactly one context for each configured synthetic original-text marker`() {
    val contexts = listOf(
      context("TokenA", Regex("(?i)^\\\\c\\[\\d+]TokenA\\r?\\n")),
      context("TokenB", Regex("(?i)^\\\\c\\[\\d+]TokenB\\r?\\n")),
      context("Token C", Regex("(?is)^\\\\c\\[\\d+]Token C\\r?\\n(?=.*\\\\n\\[6])")),
      context("TokenD", Regex("(?is)^\\\\c\\[\\d+]TokenD\\r?\\n(?=.*\\\\n\\[7])"))
    )
    val inputs = mapOf(
      "TokenA" to "\\c[12]tOkEnA\r\nsynthetic",
      "TokenB" to "\\c[8]TOKENB\nsynthetic",
      "Token C" to "\\c[6]token c\nsynthetic \\n[6]",
      "TokenD" to "\\c[7]TOKEND\r\nsynthetic \\n[7]"
    )

    inputs.forEach { (expected, original) ->
      assertEquals(
        listOf(expected),
        contexts.filter { it.shouldIncludeContext(listOf(TextTranslation(original))) }.map { it.characterName }
      )
    }
  }

  @Test
  fun `does not select marker contexts for wrong actor id unrelated text or similar names`() {
    val tokenC = context("Token C", Regex("(?is)^\\\\c\\[\\d+]Token C\\r?\\n(?=.*\\\\n\\[6])"))
    val tokenD = context("TokenD", Regex("(?is)^\\\\c\\[\\d+]TokenD\\r?\\n(?=.*\\\\n\\[7])"))

    listOf(
      "\\c[6]Token C\nsynthetic \\n[7]",
      "\\c[6]Token CB\nsynthetic \\n[6]",
      "synthetic Token C \\n[6]"
    ).forEach { original ->
      assertFalse(tokenC.shouldIncludeContext(listOf(TextTranslation(original))))
    }
    assertFalse(tokenD.shouldIncludeContext(listOf(TextTranslation("\\c[7]TokenD\nsynthetic \\n[6]"))))
  }

  @Test
  fun `retains direct DialogTranslation name matching without configured markers`() {
    val context = CharacterContext("TokenA", syntheticGuidePath().toString())

    assertTrue(context.shouldIncludeContext(listOf(DialogTranslation("TokenA", "synthetic"))))
    assertFalse(context.shouldIncludeContext(listOf(DialogTranslation("tokena", "synthetic"))))
    assertFalse(context.shouldIncludeContext(listOf(TextTranslation("synthetic"))))
  }

  private fun context(name: String, marker: Regex): CharacterContext =
    CharacterContext(name, syntheticGuidePath().toString(), originalTextMatchers = listOf(marker))

  private fun syntheticGuidePath() = Files.createTempFile("character-context", ".md").also {
    Files.writeString(it, "synthetic guide")
  }
}
