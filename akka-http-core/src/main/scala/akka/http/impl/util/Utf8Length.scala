/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.util

import akka.annotation.InternalApi

/** INTERNAL API */
@InternalApi private[http] object Utf8Length {

  /**
   * Number of bytes of the UTF-8 encoding of the text, without allocating. An unpaired surrogate
   * counts as 3 bytes, so a surrogate pair split over two parts is never counted below its size.
   */
  def of(text: CharSequence): Long = {
    val length = text.length
    var i = 0
    var bytes = 0L
    while (i < length) {
      val c = text.charAt(i)
      if (c < 0x80) bytes += 1
      else if (c < 0x800) bytes += 2
      else if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
        bytes += 4
        i += 1
      } else bytes += 3
      i += 1
    }
    bytes
  }
}
