/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.model.ws

import java.util.concurrent.CompletionStage

import akka.stream.{ Materializer, StreamLimitReachedException, javadsl }
import akka.stream.scaladsl.Source
import akka.util.{ ByteString, ByteStringBuilder }
import akka.http.impl.settings.ParserSettingsImpl
import akka.http.impl.util.Utf8Length
import akka.http.scaladsl.model.{ EntityStreamException, ErrorInfo }

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

//#message-model
/**
 * The ADT for WebSocket messages. A message can either be a binary or a text message.
 */
sealed trait Message extends akka.http.javadsl.model.ws.Message

object Message {
  private[ws] def tooLarge(maxBytes: Long): EntityStreamException =
    new EntityStreamException(new ErrorInfo(
      "WebSocket message too large",
      s"The WebSocket message was longer than the maximum of $maxBytes bytes for toStrict. " +
        "The default maximum is the setting `akka.http.parsing.max-to-strict-bytes`."))
}

/**
 * Represents a WebSocket text message. A text message can either be a [[TextMessage.Strict]] in which case
 * the complete data is already available or it can be [[TextMessage.Streamed]] in which case `textStream`
 * will return a Source streaming the data as it comes in.
 */
sealed trait TextMessage extends akka.http.javadsl.model.ws.TextMessage with Message {
  /**
   * The contents of this message as a stream.
   */
  def textStream: Source[String, _]

  /**
   * Collects all possible parts and returns a potentially future Strict Message for easier processing.
   * The Future is failed with a TimeoutException if the stream is not completed after the given timeout,
   * or with an [[akka.http.scaladsl.model.EntityStreamException]] if the UTF-8 encoding of the collected text is
   * longer than the maximum number of bytes configured in `akka.http.parsing.max-to-strict-bytes` (default 8m).
   * This applies to a strict message as well. Set that setting to `infinite` to collect without a limit,
   * or use the overload that takes an explicit `maxBytes`.
   *
   * Note that this method reads the limit from the `akka.http.parsing` section only, as
   * [[akka.http.scaladsl.model.HttpEntity#toStrict]] does. It does not follow
   * `akka.http.server.parsing.max-to-strict-bytes` or `akka.http.client.parsing.max-to-strict-bytes`.
   * To use a different limit, pass an explicit `maxBytes`.
   */
  def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[TextMessage.Strict] =
    toStrict(timeout, ParserSettingsImpl(fm.system).maxToStrictBytes)

  /**
   * Collects all possible parts and returns a potentially future Strict Message for easier processing.
   * The Future is failed with a TimeoutException if the stream is not completed after the given timeout,
   * or with an [[akka.http.scaladsl.model.EntityStreamException]] if the UTF-8 encoding of the collected text
   * is longer than `maxBytes` bytes. This applies to a strict message as well.
   */
  def toStrict(timeout: FiniteDuration, maxBytes: Long)(implicit fm: Materializer): Future[TextMessage.Strict] =
    this match {
      case TextMessage.Strict(text) =>
        if (Utf8Length.of(text) > maxBytes) Future.failed(Message.tooLarge(maxBytes))
        else Future.successful(TextMessage.Strict(text))
      case TextMessage.Streamed(textStream) => textStream
        .limitWeighted(maxBytes)(Utf8Length.of)
        .mapError { case _: StreamLimitReachedException => Message.tooLarge(maxBytes) }
        .completionTimeout(timeout)
        .runFold(new StringBuilder())((b, s) => b.append(s))
        .map(b => b.toString)(fm.executionContext)
        .map(text => TextMessage.Strict(text))(fm.executionContext)
    }

  /** Java API */
  override def getStreamedText: javadsl.Source[String, _] = textStream.asJava
  override def asScala: TextMessage = this
  override def toStrict(timeoutMillis: Long, materializer: Materializer): CompletionStage[TextMessage.Strict] = toStrict(timeoutMillis.millis)(materializer).asJava
}
//#message-model
object TextMessage {
  def apply(text: String): Strict = Strict(text)
  def apply(textStream: Source[String, Any]): TextMessage =
    Streamed(textStream)

  /**
   * A strict [[TextMessage]] that contains the complete data as a [[String]].
   */
  final case class Strict(text: String) extends TextMessage {
    def textStream: Source[String, _] = Source.single(text)
    override def toString: String = s"TextMessage.Strict($text)"

    /** Java API */
    override def getStrictText: String = text
    override def isStrict: Boolean = true
  }

  final case class Streamed(textStream: Source[String, _]) extends TextMessage {
    override def toString: String = s"TextMessage.Streamed($textStream)"

    /** Java API */
    override def getStrictText: String = throw new IllegalStateException("Cannot get strict text for streamed message.")
    override def isStrict: Boolean = false
  }
}

/**
 * Represents a WebSocket binary message. A binary message can either be [[BinaryMessage.Strict]] in which case
 * the complete data is already available or it can be [[BinaryMessage.Streamed]] in which case `dataStream`
 * will return a Source streaming the data as it comes in.
 */
//#message-model
sealed trait BinaryMessage extends akka.http.javadsl.model.ws.BinaryMessage with Message {
  /**
   * The contents of this message as a stream.
   */
  def dataStream: Source[ByteString, _]

  /**
   * Collects all possible parts and returns a potentially future Strict Message for easier processing.
   * The Future is failed with a TimeoutException if the stream is not completed after the given timeout,
   * or with an [[akka.http.scaladsl.model.EntityStreamException]] if the collected data is larger than the
   * maximum number of bytes configured in `akka.http.parsing.max-to-strict-bytes` (default 8m).
   * This applies to a strict message as well. Set that setting to `infinite` to collect without a limit,
   * or use the overload that takes an explicit `maxBytes`.
   *
   * Note that this method reads the limit from the `akka.http.parsing` section only, as
   * [[akka.http.scaladsl.model.HttpEntity#toStrict]] does. It does not follow
   * `akka.http.server.parsing.max-to-strict-bytes` or `akka.http.client.parsing.max-to-strict-bytes`.
   * To use a different limit, pass an explicit `maxBytes`.
   */
  def toStrict(timeout: FiniteDuration)(implicit fm: Materializer): Future[BinaryMessage.Strict] =
    toStrict(timeout, ParserSettingsImpl(fm.system).maxToStrictBytes)

  /**
   * Collects all possible parts and returns a potentially future Strict Message for easier processing.
   * The Future is failed with a TimeoutException if the stream is not completed after the given timeout,
   * or with an [[akka.http.scaladsl.model.EntityStreamException]] if the collected data is larger than
   * `maxBytes` bytes. This applies to a strict message as well.
   */
  def toStrict(timeout: FiniteDuration, maxBytes: Long)(implicit fm: Materializer): Future[BinaryMessage.Strict] =
    this match {
      case BinaryMessage.Strict(binary) =>
        if (binary.length.toLong > maxBytes) Future.failed(Message.tooLarge(maxBytes))
        else Future.successful(BinaryMessage.Strict(binary))
      case BinaryMessage.Streamed(binaryStream) => binaryStream
        .limitWeighted(maxBytes)(_.length.toLong)
        .mapError { case _: StreamLimitReachedException => Message.tooLarge(maxBytes) }
        .completionTimeout(timeout)
        .runFold(new ByteStringBuilder())((b, e) => b.append(e))
        .map(b => b.result())(fm.executionContext)
        .map(binary => BinaryMessage.Strict(binary))(fm.executionContext)
    }

  /** Java API */
  override def getStreamedData: javadsl.Source[ByteString, _] = dataStream.asJava
  override def asScala: BinaryMessage = this
  override def toStrict(timeoutMillis: Long, materializer: Materializer): CompletionStage[BinaryMessage.Strict] = toStrict(timeoutMillis.millis)(materializer).asJava
}
//#message-model
object BinaryMessage {
  def apply(data: ByteString): Strict = Strict(data)
  def apply(dataStream: Source[ByteString, Any]): BinaryMessage =
    Streamed(dataStream)

  /**
   * A strict [[BinaryMessage]] that contains the complete data as a [[akka.util.ByteString]].
   */
  final case class Strict(data: ByteString) extends BinaryMessage {
    def dataStream: Source[ByteString, _] = Source.single(data)
    override def toString: String = s"BinaryMessage.Strict($data)"

    /** Java API */
    override def getStrictData: ByteString = data
    override def isStrict: Boolean = true
  }
  final case class Streamed(dataStream: Source[ByteString, _]) extends BinaryMessage {
    override def toString: String = s"BinaryMessage.Streamed($dataStream)"

    /** Java API */
    override def getStrictData: ByteString = throw new IllegalStateException("Cannot get strict data for streamed message.")
    override def isStrict: Boolean = false
  }
}
