package com.fvlaenix.translation.po

import com.fvlaenix.translation.NamesService
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ProtectedNameResolverTest {
  private val resolver = ProtectedNameResolver(
    NamesService(mapOf("ABC" to "X", "ABC_DEF" to "Y", "\u4E00" to "Z", "" to "unused"))
  )

  @Test
  fun asciiBoundariesIgnoreCaseAndAllowUnderscores() {
    assertEquals(emptyMap(), resolver.localizedNamePairs("xABC ABC1 1ABC ABCx"))
    assertEquals(mapOf("ABC" to "X"), resolver.localizedNamePairs("xABC_aBc_0"))
  }

  @Test
  fun nonAsciiMatchesWithinUnsegmentedText() {
    assertEquals(mapOf("\u4E00" to "Z"), resolver.localizedNamePairs("x\u4E00y"))
  }

  @Test
  fun longestMatchWinsWithoutHidingIndependentOccurrences() {
    assertEquals(mapOf("ABC_DEF" to "Y"), resolver.localizedNamePairs("abc_def"))
    assertEquals(mapOf("ABC_DEF" to "Y", "ABC" to "X"), resolver.localizedNamePairs("abc_def ABC"))
  }
}
