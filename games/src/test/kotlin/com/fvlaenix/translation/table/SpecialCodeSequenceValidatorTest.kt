package com.fvlaenix.translation.table

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SpecialCodeSequenceValidatorTest {
  @Test
  fun `bare line break code does not consume following translated prose`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "TokenA\\nsource data",
      "TokenA\\ntarget data"
    ))
  }

  @Test
  fun `bare line break code and physical newline are equivalent`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "TokenA\\nsource data",
      "TokenA\ntarget data"
    ))
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "TokenA\r\nsource data",
      "TokenA\\ntarget data"
    ))
  }

  @Test
  fun `physical newline cannot hide a genuinely removed line break code`() {
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "TOKENA\nsrcA\\nsrcB",
      "TOKENA\ndstA dstB"
    ))
  }

  @Test
  fun `physical-only layout remains outside special-code validation`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "First line\nSecond line",
      "Première ligne Deuxième ligne"
    ))
  }

  @Test
  fun `escape and slash command names are case insensitive`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "\\C[1]Name\\C[0] \\Sshadow/S",
      "\\c[1]Nom\\c[0] \\sshadow/s"
    ))
  }

  @Test
  fun `command arguments and sequence remain protected`() {
    val mismatch = assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "\\C[1]Name\\I[4]",
      "\\i[4]Name\\c[2]"
    ))

    assertEquals(listOf("\\C[1]", "\\I[4]"), mismatch.first)
    assertEquals(listOf("\\I[4]", "\\C[2]"), mismatch.second)
  }

  @Test
  fun `translated slash emphasis preserves formatting without becoming slash S`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "Text /sample/.",
      "Texte /exemple/."
    ))
  }

  @Test
  fun `emphasis starting with a formatting-code letter is still emphasis`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "Example... /Second line/...",
      "Exemple... /Deuxième ligne/..."
    ))
  }

  @Test
  fun `emphasis follows Ruby precedence and still validates nested codes`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "/Shadowed \\C[1]name\\C[0]/ /S",
      "/Nom \\c[1]ombré\\c[0]/ /s"
    ))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "/Shadowed \\C[1]name\\C[0]/",
      "/Nom ombré/"
    ))
  }

  @Test
  fun `emphasis cannot cross a physical newline`() {
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "/first line\nsecond line/",
      "/première ligne deuxième ligne/"
    ))
  }

  @Test
  fun `long bracketed N-family commands stay intact`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "\\N[1] \\NN[2] \\NSW[4] \\NWT[3]",
      "\\n[1] \\nn[2] \\nsw[4] \\nwt[3]"
    ))
  }

  @Test
  fun `missing emphasis or slash command is rejected`() {
    assertNotNull(SpecialCodeSequenceValidator.mismatch("Use /important words/.", "Use important words."))
    assertNotNull(SpecialCodeSequenceValidator.mismatch("\\Sshadow/S", "shadow"))
  }

  @Test
  fun `delimited conditional code remains exact apart from command case`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "\\S!{12:hidden text}",
      "\\s!{12:hidden text}"
    ))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "\\S!{12:hidden text}",
      "\\s!{13:hidden text}"
    ))
  }

  @Test
  fun `script mode does not equate literal line break escape with a physical newline`() {
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "puts \\n value",
      "puts\n value",
      SpecialCodeSequenceValidator.Mode.SCRIPT
    ))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "puts \\n value",
      "puts \\N value",
      SpecialCodeSequenceValidator.Mode.SCRIPT
    ))
  }

  @Test
  fun `script mode preserves Ruby interpolation tokens in order`() {
    assertNull(SpecialCodeSequenceValidator.mismatch(
      "actor=#{actor.name}; value=#{amount}",
      "personnage=#{actor.name}; valeur=#{amount}",
      SpecialCodeSequenceValidator.Mode.SCRIPT
    ))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(
      "actor=#{actor.name}; value=#{amount}",
      "personnage=actor; valeur=#{amount}",
      SpecialCodeSequenceValidator.Mode.SCRIPT
    ))
  }

  @Test
  fun `exact mode preserves the order and count of physical breaks among codes`() {
    val exact = SpecialCodeSequenceValidator.Mode.EXACT
    val source = "\\C[1]First\r\nSecond\\C[0]"
    assertNull(SpecialCodeSequenceValidator.mismatch(source, "\\C[1]One\nTwo\\C[0]", exact))
    listOf(
      "\\C[1]One Two\\C[0]",
      "\\C[1]One\\nTwo\\C[0]",
      "\\C[1]One\n\nTwo\\C[0]",
      "\\C[1]One\\C[0]\nTwo",
      "\\C[0]One\nTwo\\C[1]"
    ).forEach { changed ->
      assertNotNull(SpecialCodeSequenceValidator.mismatch(source, changed, exact))
    }
    assertNotNull(SpecialCodeSequenceValidator.mismatch("One", "One\rTwo", exact))
  }

  @Test
  fun `exact mode protects case and interpolation while allowing prose edits`() {
    val exact = SpecialCodeSequenceValidator.Mode.EXACT
    val source = "\\BFirst #{value}/B"
    assertNull(SpecialCodeSequenceValidator.mismatch(source, "\\BSecond #{value}/B", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, "\\bFirst #{value}/B", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, "\\BFirst #{value}/b", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, "\\BFirst #{other}/B", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, "#{value}\\BFirst/B", exact))
  }

  @Test
  fun `exact mode checks commands following doubled backslashes`() {
    val exact = SpecialCodeSequenceValidator.Mode.EXACT
    val source = """\\C[1]Sample\\N"""
    assertNull(SpecialCodeSequenceValidator.mismatch(source, """\\C[1]Example\\N""", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, """\\C[2]Sample\\N""", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, """\\C[1]Sample\\n""", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch(source, """\C[1]Sample\\N""", exact))
    assertNotNull(SpecialCodeSequenceValidator.mismatch("""\\S!{1:x}""", """\\S!{2:x}""", exact))
  }
}
