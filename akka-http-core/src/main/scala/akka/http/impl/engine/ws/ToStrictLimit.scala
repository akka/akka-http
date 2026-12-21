/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.ws

import akka.annotation.InternalApi
import akka.http.impl.util.Utf8Length
import akka.http.scaladsl.model.{ EntityStreamException, ErrorInfo }
import akka.stream.StreamLimitReachedException

/** INTERNAL API */
@InternalApi private[http] object ToStrictLimit {
  def tooLarge(maxBytes: Long): EntityStreamException =
    new EntityStreamException(new ErrorInfo(
      "WebSocket message too large",
      s"The WebSocket message was longer than the maximum of $maxBytes bytes for toStrict. " +
        "The default maximum is the setting `akka.http.parsing.max-to-strict-bytes`."))

  /** Whether the UTF-8 encoding of `text` is longer than `maxBytes`. Scans only when the length does not decide. */
  def exceeds(text: String, maxBytes: Long): Boolean = {
    val length = text.length.toLong
    if (length > maxBytes) true // at least one byte per char
    else if (length * 3 <= maxBytes) false // at most three bytes per char
    else Utf8Length.of(text) > maxBytes
  }

  /** Weight of a streamed text part for `limitWeighted(maxBytes)`: its UTF-8 length, 0 when there is no bound, or the char count when that alone exceeds the bound. */
  def textWeight(maxBytes: Long): String => Long =
    if (maxBytes == Long.MaxValue) _ => 0L
    else text => if (text.length > maxBytes) text.length.toLong else Utf8Length.of(text)

  /** Rewrites only the limit failure of the `limitWeighted(maxBytes)` stage, not one from a user's own stream. */
  def mapLimitFailure(maxBytes: Long): PartialFunction[Throwable, Throwable] = {
    case e: StreamLimitReachedException if e.n == maxBytes => tooLarge(maxBytes)
  }
}
