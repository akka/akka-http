/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.ws

import akka.annotation.InternalApi
import akka.http.impl.util.Utf8Length
import akka.http.scaladsl.model.{ EntityStreamException, ErrorInfo }
import akka.stream.{ ActorAttributes, Supervision }
import akka.stream.scaladsl.Sink
import akka.util.{ ByteString, ByteStringBuilder }

import scala.concurrent.Future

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

  /** Collects the parts of a streamed text, fails with [[tooLarge]] if their UTF-8 encoding is longer than `maxBytes`. Materialize only once. */
  def collectText(maxBytes: Long): Sink[String, Future[TextCollector]] =
    Sink.fold[TextCollector, String](new TextCollector(maxBytes))(_ add _).addAttributes(stopOnFailure)

  /** Collects the parts of a streamed binary message, fails with [[tooLarge]] if they are longer than `maxBytes`. Materialize only once. */
  def collectBinary(maxBytes: Long): Sink[ByteString, Future[BinaryCollector]] =
    Sink.fold[BinaryCollector, ByteString](new BinaryCollector(maxBytes))(_ add _).addAttributes(stopOnFailure)

  // a resuming strategy of the materializer would drop the part that exceeds the limit
  private val stopOnFailure = ActorAttributes.supervisionStrategy(Supervision.stoppingDecider)

  final class TextCollector(maxBytes: Long) {
    private val builder = new java.lang.StringBuilder
    private var remaining = maxBytes

    def add(part: String): this.type = {
      if (maxBytes != Long.MaxValue) {
        // at least one byte per char, so a part with more chars than remaining bytes is not scanned
        remaining -= (if (part.length > remaining) part.length.toLong else Utf8Length.of(part))
        if (remaining < 0) throw tooLarge(maxBytes)
      }
      builder.append(part)
      this
    }

    def result(): String = builder.toString

    /** For tests: stays at `Long.MaxValue` when unbounded, as the parts are not counted. */
    private[ws] def remainingBytes: Long = remaining
  }

  final class BinaryCollector(maxBytes: Long) {
    private val builder = new ByteStringBuilder
    private var remaining = maxBytes

    def add(part: ByteString): this.type = {
      remaining -= part.length
      if (remaining < 0) throw tooLarge(maxBytes)
      builder.append(part)
      this
    }

    def result(): ByteString = builder.result()
  }
}
