package misk.web.mediatype

import okhttp3.MediaType

internal fun MediaType.matchesTypeAndSubtype(other: MediaType): Boolean =
  type == other.type && subtype == other.subtype

internal fun MediaRange.matchesTypeAndSubtype(other: MediaType): Boolean =
  type.equals(other.type, ignoreCase = true) && subtype.equals(other.subtype, ignoreCase = true)
