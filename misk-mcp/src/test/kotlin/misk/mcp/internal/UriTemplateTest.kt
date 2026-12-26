package misk.mcp.internal

import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test

class UriTemplateTest {
  @Test
  fun `a long URI that backtracks through many variables doesn't match, quickly`() {
    val template = UriTemplate("test://{+a}/{+b}/{+c}/{+d}/end")
    val uri = "test://" + "x/".repeat(1000) + "nope"

    assertTimeoutPreemptively(Duration.ofSeconds(5)) { assertNull(template.match(uri)) }
    assertEquals(
      mapOf("a" to "1/2", "b" to "3", "c" to "4", "d" to "5"),
      template.match("test://1/2/3/4/5/end")?.variables,
    )
  }

  @Test
  fun `simple variables match one segment and are percent-decoded`() {
    val template = UriTemplate("users://{userId}/profile")

    assertEquals(mapOf("userId" to "alice b"), template.match("users://alice%20b/profile")?.variables)
    assertNull(template.match("users://alice/b/profile"))
    assertNull(template.match("users://alice/settings"))
  }

  @Test
  fun `multi-byte escapes decode as UTF-8 and malformed escapes stay as they are`() {
    val template = UriTemplate("users://{userId}/profile")

    assertEquals(mapOf("userId" to "café"), template.match("users://caf%C3%A9/profile")?.variables)
    assertEquals(mapOf("userId" to "a%zz%-1%4"), template.match("users://a%zz%-1%4/profile")?.variables)
  }

  @Test
  fun `reserved variables match across segments`() {
    assertEquals(mapOf("path" to "a/b/c.txt"), UriTemplate("file:///{+path}").match("file:///a/b/c.txt")?.variables)
  }

  @Test
  fun `dot segments are resolved before matching`() {
    assertNull(UriTemplate("files://host/public/{name}").match("files://host/public/../private"))
  }

  @Test
  fun `more specific templates rank higher`() {
    val uri = "users://alice/profile"
    val specific = UriTemplate("users://{id}/profile").match(uri)!!
    val generic = UriTemplate("users://{id}/{section}").match(uri)!!
    val reserved = UriTemplate("users://{+rest}").match(uri)!!
    val simple = UriTemplate("users://{id}").match("users://alice")!!
    val reservedSimple = UriTemplate("users://{+id}").match("users://alice")!!

    assertEquals(listOf(specific, generic, reserved), listOf(reserved, specific, generic).sortedDescending())
    assert(simple > reservedSimple)
  }
}
