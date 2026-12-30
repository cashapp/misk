package misk.web.mediatype

import java.nio.charset.Charset
import java.util.Locale
import okhttp3.MediaType

/**
 * An RFC-9110 media range.
 *
 * This does not yet support structured syntax suffixes (ie. +json, +xml, etc) from RFC-6838.
 */
data class MediaRange
@JvmOverloads
constructor(
  val type: String,
  val subtype: String,
  val charset: Charset? = null,
  val qualityFactor: Double = 1.0,
  val parameters: Map<String, String> = mapOf(),
  val extensions: Map<String, String> = mapOf(),
  private val rawText: String,
) : Comparable<MediaRange> {
  override fun compareTo(other: MediaRange): Int {
    val wildcardDiff = wildcardCount - other.wildcardCount
    if (wildcardDiff != 0) return wildcardDiff

    val parameterDiff = other.parameters.size - parameters.size
    if (parameterDiff != 0) return parameterDiff

    val extensionDiff = other.extensions.size - extensions.size
    if (extensionDiff != 0) return extensionDiff

    return 0
  }

  override fun toString() = rawText

  private val wildcardCount =
    when {
      type == WILDCARD -> 2
      subtype == WILDCARD -> 1
      else -> 0
    }

  fun matcher(mediaType: MediaType): Matcher? {
    val typeMatches =
      type.equals(mediaType.type, ignoreCase = true) || type == WILDCARD || mediaType.type == WILDCARD
    val subtypeMatches =
      subtype.equals(mediaType.subtype, ignoreCase = true) || subtype == WILDCARD || mediaType.subtype == WILDCARD
    if (!typeMatches || !subtypeMatches) {
      return null
    }

    if (charset == null || mediaType.charset() == null) {
      // The media type matches, but we can't compare charsets because either the range
      // or the media type lacks a specified charset
      return Matcher(this)
    }

    if (charset != mediaType.charset()) {
      // Both specify a charset but they don't match, so we don't match
      return null
    }

    return Matcher(this, true)
  }

  class Matcher @JvmOverloads constructor(val mediaRange: MediaRange, val matchesCharset: Boolean = false) :
    Comparable<Matcher> {
    override fun compareTo(other: Matcher): Int {
      val mediaRangeComparison = mediaRange.compareTo(other.mediaRange)
      if (mediaRangeComparison != 0) return mediaRangeComparison

      if (matchesCharset && !other.matchesCharset) return -1
      if (!matchesCharset && other.matchesCharset) return 1

      return 0
    }

    override fun toString() = "$mediaRange; charset-match $matchesCharset"
  }

  companion object {
    const val WILDCARD = "*"
    val ALL_MEDIA = MediaRange(WILDCARD, WILDCARD, rawText = "*/*")

    fun parseRanges(s: String, swallowExceptions: Boolean = false): List<MediaRange> {
      return splitOutsideQuotes(s, ',').mapNotNull {
        try {
          parse(it)
        } catch (th: Throwable) {
          if (!swallowExceptions) {
            throw th
          }
          null
        }
      }
    }

    fun parse(s: String): MediaRange {
      val typeParametersAndExtensions = splitOutsideQuotes(s, ';')
      val typeParts = typeParametersAndExtensions[0].split('/')
      require(typeParts.size == 2) { "$s is not a valid media range" }

      val type = typeParts[0].trim().lowercase(Locale.ROOT)
      val subtype = typeParts[1].trim().lowercase(Locale.ROOT)
      require(type.isNotEmpty()) { "$s is not a valid media range" }
      require(subtype.isNotEmpty()) { "$s is not a valid media range" }
      require(type != WILDCARD || subtype == WILDCARD) { "$s is not a valid media range" }

      if (typeParametersAndExtensions.size == 1) {
        return MediaRange(type, subtype, rawText = s)
      }

      val parametersAndExtensions = typeParametersAndExtensions.drop(1).map { parseNameValue(it) }
      val parameters = LinkedHashMap<String, String>()
      val extensions = LinkedHashMap<String, String>()
      var charset: Charset? = null
      var qualityFactor = 1.0
      var inParameters = true

      for (p in parametersAndExtensions) {
        when {
          p.first == "q" -> {
            require(inParameters) { "$s is not a valid media range; quality factor specified multiple times" }

            qualityFactor = p.second.toDouble()
            require(qualityFactor in 0.0..1.0) {
              "$s is not a valid media range; quality factor must be between 0.0 and 1.0"
            }
            inParameters = false
          }
          p.first == "charset" -> {
            charset = Charset.forName(p.second.uppercase(Locale.ROOT))
          }
          inParameters -> parameters[p.first] = p.second
          else -> extensions[p.first] = p.second
        }
      }

      return MediaRange(type, subtype, charset, qualityFactor, parameters.toMap(), extensions.toMap(), s)
    }

    private fun parseNameValue(s: String): Pair<String, String> {
      val eqIndex = s.indexOf('=')
      require(eqIndex > 0) { "$s is not a valid name/value pair" }
      val name = s.substring(0, eqIndex).trim().lowercase(Locale.ROOT)
      val rawValue = s.substring(eqIndex + 1).trim()
      require(name.isNotEmpty()) { "$s is not a valid name/value pair" }
      require(rawValue.isNotEmpty()) { "$s is not a valid name/value pair" }
      val value =
        if (rawValue.startsWith('"')) {
          unquote(rawValue, s)
        } else {
          require('=' !in rawValue && '"' !in rawValue) { "$s is not a valid name/value pair" }
          rawValue
        }
      return name to value
    }

    private fun splitOutsideQuotes(s: String, delimiter: Char): List<String> {
      val parts = mutableListOf<String>()
      val current = StringBuilder()
      var inQuotes = false
      var escaped = false
      for (c in s) {
        when {
          escaped -> {
            current.append(c)
            escaped = false
          }
          inQuotes && c == '\\' -> {
            current.append(c)
            escaped = true
          }
          c == '"' -> {
            current.append(c)
            inQuotes = !inQuotes
          }
          !inQuotes && c == delimiter -> {
            parts.add(current.toString())
            current.setLength(0)
          }
          else -> current.append(c)
        }
      }
      parts.add(current.toString())
      return parts
    }

    private fun unquote(rawValue: String, original: String): String {
      val result = StringBuilder(rawValue.length)
      var i = 1
      while (i < rawValue.length) {
        val c = rawValue[i]
        if (c == '\\') {
          require(i + 1 < rawValue.length) { "$original is not a valid name/value pair" }
          result.append(rawValue[i + 1])
          i += 2
        } else if (c == '"') {
          require(i == rawValue.lastIndex) { "$original is not a valid name/value pair" }
          return result.toString()
        } else {
          result.append(c)
          i++
        }
      }
      throw IllegalArgumentException("$original is not a valid name/value pair")
    }
  }
}
