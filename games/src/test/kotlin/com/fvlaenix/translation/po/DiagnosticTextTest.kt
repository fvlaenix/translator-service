package com.fvlaenix.translation.po

import kotlin.test.Test
import kotlin.test.assertEquals

class DiagnosticTextTest {
  @Test
  fun `quotes empty and printable metadata`() {
    assertEquals("\"\"", quoteDiagnosticText(""))
    assertEquals("\"Café 42\"", quoteDiagnosticText("Café 42"))
  }

  @Test
  fun `escapes quotes backslashes and line separators`() {
    assertEquals(
      "\"a\\\"b\\\\c\\b\\t\\n\\r\\u0000\\u001B\\u007F\\u0085\\u2028\\u2029\"",
      quoteDiagnosticText("a\"b\\c\b\t\n\r\u0000\u001b\u007f\u0085\u2028\u2029")
    )
  }
}
