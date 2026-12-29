/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import akka.annotation.InternalApi
import akka.event.LoggingAdapter
import akka.http.impl.engine.http2.FrameEvent.ParsedHeadersFrame
import akka.http.impl.engine.rendering.DateHeaderRendering
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers.{ Host, ModeledHeader }
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.http.scaladsl.settings.ServerSettings
import akka.util.OptionVal

import scala.collection.immutable
import scala.collection.immutable.VectorBuilder
import scala.util.control.NoStackTrace

/** INTERNAL API */
@InternalApi
private[http2] class ResponseRendering(settings: ServerSettings, val log: LoggingAdapter, val dateHeaderRendering: DateHeaderRendering) extends MessageRendering[HttpResponse] {

  private def failBecauseOfMissingAttribute: Nothing =
    // attribute is missing, shutting down because we will most likely otherwise miss a response and leak a substream
    // TODO: optionally a less drastic measure would be only resetting all the active substreams
    throw new RuntimeException("Received response for HTTP/2 request without x-http2-stream-id attribute. Failing connection.")

  protected override def nextStreamId(response: HttpResponse): Int = response.attribute(Http2.streamId).getOrElse(failBecauseOfMissingAttribute)

  protected override def initialHeaderPairs(response: HttpResponse): VectorBuilder[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    // From https://tools.ietf.org/html/rfc7540#section-8.1.2.4:
    //   HTTP/2 does not define a way to carry the version or reason phrase
    //   that is included in an HTTP/1.1 status line.
    headerPairs += ":status" -> response.status.intValue.toString
  }

  protected override def omitContent(response: HttpResponse): Boolean = response.attribute(Http2.headResponse).isDefined

  override lazy val peerIdHeader: Option[(String, String)] = settings.serverHeader.map(h => h.lowercaseName -> h.value)

}

/** INTERNAL API */
@InternalApi
private[http2] class RequestRendering(
  settings:             ClientConnectionSettings,
  val log:              LoggingAdapter,
  connectionScheme:     String,
  connectionHostHeader: Host) extends MessageRendering[HttpRequest] {

  private val connectionAuthority = connectionHostHeader.value

  private val streamId = new AtomicInteger(1)
  protected override def nextStreamId(r: HttpRequest): Int = streamId.getAndAdd(2)

  protected override def initialHeaderPairs(request: HttpRequest): VectorBuilder[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    headerPairs += ":method" -> request.method.value
    val uri = request.uri
    headerPairs += ":scheme" -> (if (uri.scheme.isEmpty) connectionScheme else uri.scheme)
    val authority = if (uri.authority.isEmpty) authorityOfRelativeUri(request) else uri.authority.toString
    // RFC 9113 section 8.3.1: without authority information there must be no `:authority`
    if (authority.nonEmpty) headerPairs += ":authority" -> authority
    headerPairs += ":path" -> uri.toHttpRequestTargetOriginForm.toString
    headerPairs
  }

  // RFC 9113 section 8.3.1: `:authority` must not differ from an explicit `Host` header
  private def authorityOfRelativeUri(request: HttpRequest): String =
    request.headers.iterator
      .filter(h => h.is("host") && h.renderInRequests)
      .map(h => HttpMessageRendering.renderedFieldValueOrNull(h.value))
      .find(value => (value ne null) && value.nonEmpty)
      .getOrElse(connectionAuthority)

  override lazy val peerIdHeader: Option[(String, String)] = settings.userAgentHeader.map(h => h.lowercaseName -> h.value)

  override protected def dateHeaderRendering: DateHeaderRendering = DateHeaderRendering.Unavailable
}

/** INTERNAL API */
@InternalApi
private[http2] sealed abstract class MessageRendering[R <: HttpMessage] extends (R => Http2SubStream) {

  protected def log: LoggingAdapter
  protected def nextStreamId(r: R): Int
  protected def initialHeaderPairs(r: R): VectorBuilder[(String, String)]
  protected def peerIdHeader: Option[(String, String)]
  /** Whether only the headers are sent. The entity still determines the content headers. */
  protected def omitContent(r: R): Boolean = false
  protected def dateHeaderRendering: DateHeaderRendering

  def apply(r: R): Http2SubStream = {
    val headerPairs = initialHeaderPairs(r)

    if (!HttpMessageRendering.addContentHeaders(headerPairs, r.entity))
      Http2SubStream.renderingFailed(r.entity, nextStreamId(r), r.attributes.filter(_._2.isInstanceOf[RequestResponseAssociation]), HttpMessageRendering.InvalidContentTypeException)
    else renderMessage(r, headerPairs)
  }

  private def renderMessage(r: R, headerPairs: VectorBuilder[(String, String)]): Http2SubStream = {
    HttpMessageRendering.renderHeaders(r.headers, headerPairs, peerIdHeader, log, isServer = r.isResponse, shouldRenderAutoHeaders = true, dateHeaderRendering)

    val streamId = nextStreamId(r)
    // with END_STREAM on the HEADERS, neither DATA nor the trailer is sent
    val headersFrame = ParsedHeadersFrame(streamId, endStream = omitContent(r) || r.entity.isKnownEmpty, headerPairs.result(), None, None)
    val trailingHeadersFrame =
      r.attribute(AttributeKeys.trailer).map(t => HttpMessageRendering.trailerPairs(t.headers, log)) match {
        case Some(pairs) if pairs.nonEmpty =>
          OptionVal.Some(ParsedHeadersFrame(streamId, endStream = true, pairs, None, None))
        case _ => OptionVal.None
      }

    Http2SubStream(r.entity, headersFrame, trailingHeadersFrame, r.attributes.filter(_._2.isInstanceOf[RequestResponseAssociation]))
  }
}

/** INTERNAL API */
@InternalApi
private[http2] object HttpMessageRendering {
  val InvalidContentTypeException: Throwable =
    new IllegalArgumentException("The content-type of the entity cannot be rendered as an HTTP/2 field value (it contains CR, LF, NUL or a character above 0xFF)") with NoStackTrace

  /**
   * Mutates `headerPairs` adding headers related to content (type and length).
   * Returns false, without adding anything, if the content type cannot be rendered. Dropping it would let the peer guess the type.
   */
  def addContentHeaders(headerPairs: VectorBuilder[(String, String)], entity: HttpEntity): Boolean = {
    val hasContentType = entity.contentType ne ContentTypes.NoContentType
    val contentType = if (hasContentType) renderedFieldValueOrNull(entity.contentType.toString) else null
    if (hasContentType && (contentType eq null)) false
    else {
      if (hasContentType) headerPairs += "content-type" -> contentType
      entity.contentLengthOption.foreach(headerPairs += "content-length" -> _.toString)
      true
    }
  }

  /** Connection-specific fields, which HTTP/2 forbids in trailers; `te` is only allowed with the value `trailers`. */
  def isDroppedFromTrailer(lowercaseName: String, value: String): Boolean =
    lowercaseName == "connection" || lowercaseName == "transfer-encoding" || RequestParsing.isLegacyConnectionField(lowercaseName) ||
      (lowercaseName == "te" && value.trim.compareToIgnoreCase("trailers") != 0)

  /**
   * RFC 9113 §8.2.1: a rendered field name must be a non-empty lowercase token.
   * Pseudo-header names (starting with ':') are reserved and must not come from an application header.
   */
  private[http2] def isValidRenderedFieldName(name: String): Boolean = {
    // ':' is not a token char, so this also rejects pseudo-header names
    val len = name.length
    var i = 0
    while (i < len) {
      val c = name.charAt(i)
      if (c >= 128 || !lowercaseTokenChars(c)) return false
      i += 1
    }
    len > 0
  }

  private val lowercaseTokenChars: Array[Boolean] = {
    val chars = new Array[Boolean](128)
    ("abcdefghijklmnopqrstuvwxyz0123456789" + "!#$%&'*+-.^_`|~").foreach(c => chars(c) = true)
    chars
  }

  /**
   * Returns `value` without surrounding SP and HTAB, or null if HTTP/2 cannot carry it. Returns the same instance if there
   * is nothing to trim.
   *
   * RFC 9113 §8.2.1: field values must not contain NUL, CR or LF, or start or end with SP or HTAB. Characters above 0xFF
   * are rejected as well, HPACK would truncate them to their low byte, which could turn them into one of those.
   */
  private[http2] def renderedFieldValueOrNull(value: String): String = {
    val len = value.length
    var i = 0
    while (i < len) {
      val c = value.charAt(i)
      // the first condition is false for nearly all characters
      if (c <= '\r' && (c == '\r' || c == '\n' || c == '\u0000') || c > 0xFF) return null
      i += 1
    }
    if (len > 0 && (isWhitespace(value.charAt(0)) || isWhitespace(value.charAt(len - 1)))) trimFieldValue(value)
    else value
  }

  private def isWhitespace(c: Char): Boolean = c == ' ' || c == '\t'

  private def trimFieldValue(value: String): String = {
    var start = 0
    var end = value.length
    while (start < end && isWhitespace(value.charAt(start))) start += 1
    while (end > start && isWhitespace(value.charAt(end - 1))) end -= 1
    value.substring(start, end)
  }

  /** Fields the HTTP/2 engine renders itself or that HTTP/2 forbids; an application must not set them as a plain header. */
  private[http2] def isEngineManagedField(lowercaseName: String, value: String): Boolean =
    lowercaseName == "content-length" || lowercaseName == "content-type" || isDroppedFromTrailer(lowercaseName, value)

  /** Lowercases the names and drops the fields HTTP/2 does not allow in trailers or that fail field validation. */
  def trailerPairs(trailers: immutable.Seq[(String, String)], log: LoggingAdapter): immutable.Seq[(String, String)] =
    trailers.iterator.flatMap {
      case (rawName, rawValue) =>
        val name = rawName.toLowerCase(Locale.ROOT)
        val value = renderedFieldValueOrNull(rawValue)
        val reason =
          if (!isValidRenderedFieldName(name)) "it is not a valid HTTP/2 field name"
          else if (value eq null) invalidValueReason
          else if (isEngineManagedField(name, value)) "it is managed by the HTTP/2 engine and must not be set explicitly"
          else null
        if (reason eq null) Some(name -> value)
        else {
          logSuppressed(log, "trailer", name, rawValue, reason, warn = false)
          None
        }
    }.toVector

  private val invalidValueReason = "its value contains a character that HTTP/2 cannot carry (CR, LF, NUL or above 0xFF)"

  private val maxLoggedLength = 40

  private def escapedForLog(s: String): String = {
    val short = if (s.length > maxLoggedLength) s.take(maxLoggedLength) + "..." else s
    // U+2028 and U+2029 are line separators that Character.isISOControl does not cover
    short.map(c => if (c == '\u2028' || c == '\u2029') "\\u%04x".format(c.toInt) else akka.http.impl.engine.parsing.escape(c)).mkString
  }

  /** Logs the field name and the first characters of the value, escaped so field content cannot forge log lines. */
  private def logSuppressed(log: LoggingAdapter, kind: String, name: String, value: String, reason: String, warn: Boolean): Unit = {
    val template = "Explicitly set HTTP {} '{}' with value '{}' is ignored, {}"
    if (warn) log.warning(template, kind, escapedForLog(name), escapedForLog(value), reason)
    else log.debug(template, kind, escapedForLog(name), escapedForLog(value), reason)
  }

  def renderHeaders(
    headers:                 immutable.Seq[HttpHeader],
    log:                     LoggingAdapter,
    isServer:                Boolean,
    shouldRenderAutoHeaders: Boolean,
    dateHeaderRendering:     DateHeaderRendering
  ): Seq[(String, String)] = {
    val headerPairs = new VectorBuilder[(String, String)]()
    renderHeaders(headers, headerPairs, None, log, isServer, shouldRenderAutoHeaders, dateHeaderRendering)
    headerPairs.result()
  }

  /**
   * Mutates `headerPairs` adding any valid header from `headersSeq`.
   * @param peerIdHeader a header providing extra information (e.g. vendor and version) about the
   *                     peer. For example, a User-Agent on the client or a Server header on the server.
   */
  def renderHeaders(
    headersSeq:              immutable.Seq[HttpHeader],
    headerPairs:             VectorBuilder[(String, String)],
    peerIdHeader:            Option[(String, String)],
    log:                     LoggingAdapter,
    isServer:                Boolean,
    shouldRenderAutoHeaders: Boolean,
    dateHeaderRendering:     DateHeaderRendering
  ): Unit = {
    def suppressionWarning(h: HttpHeader, msg: String): Unit =
      logSuppressed(log, "header", h.name, h.value, msg, warn = true)
    // invalid fields can come from a peer or proxy on every message, so only debug
    def invalidFieldDebug(h: HttpHeader, msg: String): Unit =
      logSuppressed(log, "header", h.name, h.value, msg, warn = false)

    def duplicateFieldDebug(h: HttpHeader): Unit =
      logSuppressed(log, "header", h.name, h.value, "the field was already set by an earlier header", warn = false)

    val it = headersSeq.iterator
    var peerIdSeen, dateSeen = false
    // returns whether the field was added
    def addHeader(h: HttpHeader): Boolean = {
      val name = h.lowercaseName
      // the names of modeled headers are constants
      if (!h.isInstanceOf[ModeledHeader] && !HttpMessageRendering.isValidRenderedFieldName(name)) { invalidFieldDebug(h, "it is not a valid HTTP/2 field name"); false }
      else {
        val value = HttpMessageRendering.renderedFieldValueOrNull(h.value)
        if (value eq null) { invalidFieldDebug(h, invalidValueReason); false }
        // it would differ from `:authority`
        else if (!isServer && value.isEmpty && name == "host") { invalidFieldDebug(h, "it is empty"); false }
        else if (HttpMessageRendering.isEngineManagedField(name, value)) {
          // a proxy may forward te, so that one is only logged at debug
          if (name == "te") invalidFieldDebug(h, "its value is not 'trailers'")
          else suppressionWarning(h, "it is managed by the HTTP/2 engine and must not be set explicitly")
          false
        } else {
          headerPairs += name -> value
          true
        }
      }
    }

    while (it.hasNext) {
      import akka.http.scaladsl.model.headers._
      val header = it.next()
      if ((header.renderInResponses && isServer) || (header.renderInRequests && !isServer)) {
        header match {
          case x: Server if isServer =>
            if (peerIdSeen) duplicateFieldDebug(x) else peerIdSeen = addHeader(x)

          case x: `User-Agent` if !isServer =>
            if (peerIdSeen) duplicateFieldDebug(x) else peerIdSeen = addHeader(x)

          case x: Date =>
            if (dateSeen) duplicateFieldDebug(x) else dateSeen = addHeader(x)

          case x if RequestParsing.isLegacyConnectionField(x.lowercaseName) =>
            // proxies often forward these, so not a warning
            log.debug("Connection-specific HTTP header '{}' is not allowed for HTTP/2 and is ignored", x.name)

          case x: CustomHeader if (x is "date") || (x is "server") || (x is "user-agent") =>
            suppressionWarning(x, "illegal CustomHeader")

          case x: CustomHeader =>
            addHeader(x)
            ()

          case x: RawHeader if (x is "content-type") || (x is "content-length") || (x is "transfer-encoding") ||
            (x is "date") || (x is "server") || (x is "user-agent") || (x is "connection") =>
            suppressionWarning(x, "illegal RawHeader")

          case x: `Content-Length` =>
            suppressionWarning(x, "explicit `Content-Length` header is not allowed. Use the appropriate HttpEntity subtype.")

          case x: `Content-Type` =>
            suppressionWarning(x, "explicit `Content-Type` header is not allowed. Set `HttpResponse.entity.contentType` instead.")

          case x: `Transfer-Encoding` =>
            suppressionWarning(x, "`Transfer-Encoding` header is not allowed for HTTP/2")

          case x: Connection =>
            suppressionWarning(x, "`Connection` header is not allowed for HTTP/2")

          case x =>
            addHeader(x)
            ()
        }
      }
    }

    if (shouldRenderAutoHeaders && !dateSeen && isServer) {
      headerPairs += dateHeaderRendering.renderHeaderPair()
    }

    if (shouldRenderAutoHeaders && !peerIdSeen) {
      peerIdHeader match {
        case Some((name, rawValue)) =>
          val value = renderedFieldValueOrNull(rawValue)
          if (value ne null) headerPairs += name -> value
          else logSuppressed(log, "header", name, rawValue, invalidValueReason, warn = false)
        case None =>
      }
    }

  }

}
