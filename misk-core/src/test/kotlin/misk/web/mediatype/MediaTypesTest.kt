package misk.web.mediatype

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MediaTypesTest {
  @Test
  fun `registered fallback and common assets`() {
    assertThat(MediaTypes.fromFileExtension("unknown").toString())
      .isEqualTo("application/octet-stream")
    assertThat(MediaTypes.fromFileExtension("woff2").toString()).isEqualTo("font/woff2")
    assertThat(MediaTypes.fromFileExtension("ttf").toString()).isEqualTo("font/ttf")
    assertThat(MediaTypes.fromFileExtension("wasm").toString()).isEqualTo("application/wasm")
    assertThat(MediaTypes.fromFileExtension("webp").toString()).isEqualTo("image/webp")
    assertThat(MediaTypes.fromFileExtension("pdf").toString()).isEqualTo("application/pdf")
  }

  @Test
  fun `javascript uses the registered type`() {
    assertThat(MediaTypes.fromFileExtension("js").toString()).isEqualTo("text/javascript")
    assertThat(MediaTypes.fromFileExtension("mjs").toString()).isEqualTo("text/javascript")
  }

  @Test
  fun `extension matching is case insensitive`() {
    assertThat(MediaTypes.fromFileExtension("PNG").toString()).isEqualTo("image/png")
    assertThat(MediaTypes.fromFileExtension("JS").toString()).isEqualTo("text/javascript")
  }

  @Test
  fun `extension matching is locale independent`() {
    val original = java.util.Locale.getDefault()
    try {
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
      assertThat(MediaTypes.fromFileExtension("ICO").toString()).isEqualTo("image/x-icon")
      assertThat(MediaTypes.fromFileExtension("GIF").toString()).isEqualTo("image/gif")
      assertThat(MediaTypes.fromFileExtension("TIFF").toString()).isEqualTo("image/tiff")
      assertThat(MediaTypes.fromFileExtension("ZIP").toString()).isEqualTo("application/zip")
    } finally {
      java.util.Locale.setDefault(original)
    }
  }
}
