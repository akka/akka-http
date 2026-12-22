/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2
package client

import akka.annotation.InternalApi
import akka.event.LoggingAdapter
import akka.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import akka.http.impl.engine.http2.hpack.Http2HeaderParsing
import akka.http.impl.engine.http2.RequestParsing._
import akka.http.impl.engine.parsing.{ HttpHeaderParser, ParsingException => InternalParsingException }
import akka.http.impl.engine.server.HttpAttributes
import akka.http.scaladsl.model
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers.`Tls-Session-Info`
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.stream.Attributes
import akka.util.OptionVal

import javax.net.ssl.SSLSession
import scala.annotation.tailrec
import scala.collection.immutable.VectorBuilder

@InternalApi
private[http2] object ResponseParsing {
  def parseResponse(httpHeaderParser: HttpHeaderParser, settings: ClientConnectionSettings, attributes: Attributes, log: LoggingAdapter): Http2SubStream => HttpResponse = { subStream =>

    val tlsSessionInfoHeader: Option[`Tls-Session-Info`] =
      if (settings.parserSettings.includeTlsSessionInfoHeader) {
        attributes.get[HttpAttributes.TLSSessionInfo].map(sslSessionInfo =>
          model.headers.`Tls-Session-Info`(sslSessionInfo.session))
      } else None

    val sslSessionAttribute: Option[SSLSession] =
      if (settings.parserSettings.includeSslSessionAttribute)
        attributes.get[HttpAttributes.TLSSessionInfo].map(_.session)
      else
        None

    def statusCodeFor(value: String): StatusCode =
      try Http2HeaderParsing.Status.parse(":status", value, settings.parserSettings)
      catch { case e: ParsingException => malformedResponse(e.info.summary.stripPrefix("Malformed request: ")) }

    @tailrec
    def rec(
      remainingHeaders:  Seq[(String, AnyRef)],
      status:            StatusCode                = null,
      contentType:       OptionVal[ContentType]    = OptionVal.None,
      contentLength:     Long                      = -1,
      seenRegularHeader: Boolean                   = false,
      headers:           VectorBuilder[HttpHeader] = new VectorBuilder[HttpHeader]
    ): HttpResponse =
      if (remainingHeaders.isEmpty) {
        // https://httpwg.org/specs/rfc7540.html#rfc.section.8.1.2.4: these pseudo header fields are mandatory for a response
        if (status eq null) malformedResponse("Mandatory pseudo-header ':status' missing")
        // other 1xx responses are skipped before (RFC 9113 section 8.1)
        if (status.intValue < 200) malformedResponse(s"A 1xx response must not end the stream, but status was ${status.intValue}")

        val entity = subStream.createEntity(
          contentLength, contentType,
          settings.parserSettings.maxContentLength,
          settings.http2Settings.limitUndeclaredLengthEntities)

        // user access to tls session info
        if (tlsSessionInfoHeader.isDefined) headers += tlsSessionInfoHeader.get

        val response = HttpResponse(
          status = status,
          headers = headers.result(),
          entity = entity,
          HttpProtocols.`HTTP/2.0`
        ).withAttributes(subStream.correlationAttributes)
        sslSessionAttribute match {
          case Some(sslSession) => response.addAttribute(AttributeKeys.sslSession, SslSessionInfo(sslSession))
          case None             => response
        }

      } else remainingHeaders.head match {
        case (":status", statusCodeValue: String) =>
          if (status ne null) malformedResponse("Pseudo-header ':status' must not occur more than once")
          if (seenRegularHeader) malformedResponse("Pseudo-header field ':status' must not appear after a regular header")
          rec(remainingHeaders.tail, statusCodeFor(statusCodeValue), contentType, contentLength, seenRegularHeader, headers)

        case ("content-type", contentTypeValue: ContentType) =>
          if (contentType.isEmpty)
            rec(remainingHeaders.tail, status, OptionVal.Some(contentTypeValue), contentLength, seenRegularHeader, headers)
          else
            malformedResponse("HTTP message must not contain more than one content-type header")

        case ("content-type", ct: String) =>
          if (contentType.isEmpty) {
            val contentTypeValue = ContentType.parse(ct).right.getOrElse(malformedResponse(s"Invalid content-type: '$ct'"))
            rec(remainingHeaders.tail, status, OptionVal.Some(contentTypeValue), contentLength, seenRegularHeader, headers)
          } else malformedResponse("HTTP message must not contain more than one content-type header")

        case ("content-length", length: String) =>
          if (contentLength == -1) {
            val contentLengthValue = length.toLong
            if (contentLengthValue < 0) malformedResponse("HTTP message must not contain a negative content-length header")
            rec(remainingHeaders.tail, status, contentType, contentLengthValue, seenRegularHeader, headers)
          } else malformedResponse("HTTP message must not contain more than one content-length header")

        case (name, _) if name.startsWith(":") =>
          malformedResponse(s"Unexpected pseudo-header '$name' in response")

        case (name, _) if isLegacyConnectionField(name) =>
          // servers that predate this check still send these
          log.debug("Dropping connection-specific response header field [{}] that is not allowed in HTTP/2", name)
          rec(remainingHeaders.tail, status, contentType, contentLength, seenRegularHeader, headers)

        case (_, httpHeader: HttpHeader) =>
          rec(remainingHeaders.tail, status, contentType, contentLength, seenRegularHeader = true, headers += httpHeader)

        case (name, value: String) =>
          val httpHeader = parseResponseHeaderPair(httpHeaderParser, name, value, "response")
          validateHeader(httpHeader)
          rec(remainingHeaders.tail, status, contentType, contentLength, seenRegularHeader = true, headers += httpHeader)

        case _ => throw new IllegalStateException("Unexpected remaining header") // compiler completeness check pleaser
      }

    subStream.initialHeaders.headerParseErrorDetails.foreach(details => malformedResponse(details.info.summary.stripPrefix("Malformed request: ")))
    rec(subStream.initialHeaders.keyValuePairs)
  }

  /** Parses a header field, reporting failures as the protocol error the client otherwise throws. */
  private[http2] def parseResponseHeaderPair(httpHeaderParser: HttpHeaderParser, name: String, value: String, what: String): HttpHeader =
    try parseHeaderPair(httpHeaderParser, name, value)
    catch {
      case e: ParsingException         => throw new Http2ProtocolException(s"Malformed $what: ${e.info.summary.stripPrefix("Malformed request: ")}")
      case e: InternalParsingException => throw new Http2ProtocolException(s"Malformed $what: ${e.info.summary.stripPrefix("Malformed request: ")}")
    }

  private def malformedResponse(msg: String): Nothing =
    throw new Http2ProtocolException(s"Malformed response: $msg")
}
