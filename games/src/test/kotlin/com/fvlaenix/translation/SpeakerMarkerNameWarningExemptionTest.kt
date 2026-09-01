package com.fvlaenix.translation

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeakerMarkerNameWarningExemptionTest {
  @Test
  fun `retained uppercase first-line marker is exempt`() {
    assertTrue(retainsUnlocalizedSpeakerMarker("TOKENA\nsrc1", "TOKENA\ndst1", "TOKENA"))
  }

  @Test
  fun `changed or missing first-line marker is not exempt`() {
    assertFalse(retainsUnlocalizedSpeakerMarker("TOKENA\nsrc1", "TOKENB\ndst1", "TOKENA"))
    assertFalse(retainsUnlocalizedSpeakerMarker("TOKENA\nsrc1", "dst1", "TOKENA"))
  }

  @Test
  fun `uppercase name in prose is not exempt`() {
    assertFalse(retainsUnlocalizedSpeakerMarker("prefix TOKENA\nsrc2", "prefix TOKENA\ndst2", "TOKENA"))
  }
}
