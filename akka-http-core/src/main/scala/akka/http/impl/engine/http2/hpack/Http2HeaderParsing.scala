/*
 * Copyright (C) 2021-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2.hpack

import akka.annotation.InternalApi
import akka.http.impl.engine.http2.RequestParsing
import akka.http.impl.engine.http2.RequestParsing.parseError
import akka.http.scaladsl.model
import akka.http.scaladsl.model.HttpHeader.ParsingResult
import model.{ HttpHeader, HttpMethod, HttpMethods, IllegalUriException, ParsingException, StatusCode, StatusCodes, Uri }
import akka.http.scaladsl.settings.ParserSettings

@InternalApi
private[akka] object Http2HeaderParsing {
  sealed abstract class HeaderParser[+T](val headerName: String) {
    def parse(name: String, value: String, parserSettings: ParserSettings): T
    def get(value: AnyRef): T = value.asInstanceOf[T]
  }
  sealed abstract class Verbatim(headerName: String) extends HeaderParser[String](headerName) {
    override def parse(name: String, value: String, parserSettings: ParserSettings): String = value
  }

  object Scheme extends Verbatim(":scheme")
  object Method extends HeaderParser[HttpMethod](":method") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): HttpMethod =
      HttpMethods.getForKey(value)
        .orElse(parserSettings.customMethods(value))
        .getOrElse(RequestParsing.parseError(s"Unknown HTTP method: '${RequestParsing.escaped(value)}'", ":method"))
  }
  object PathAndQuery extends HeaderParser[(Uri.Path, Option[String])](":path") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): (Uri.Path, Option[String]) =
      if (value.length > parserSettings.maxUriLength) RequestParsing.uriTooLong(parserSettings.maxUriLength)
      else try {
        Uri.parseHttp2PathPseudoHeader(value, mode = parserSettings.uriParsingMode)
      } catch {
        case IllegalUriException(info) => throw new ParsingException(info)
      }
  }
  object Authority extends HeaderParser[Uri.Authority](":authority") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): Uri.Authority =
      try {
        Uri.parseHttp2AuthorityPseudoHeader(value /*FIXME: , mode = serverSettings.parserSettings.uriParsingMode*/ )
      } catch {
        case IllegalUriException(info) => throw new ParsingException(info)
      }
  }
  object Status extends HeaderParser[StatusCode](":status") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): StatusCode = {
      validate(value)
      val code = value.toInt
      StatusCodes.getForKey(code).orElse(parserSettings.customStatusCodes(code)).getOrElse(
        try StatusCodes.custom(code, "")
        catch { case _: IllegalArgumentException => parseError(s"Illegal response status code: $code", ":status") })
    }

    /** Checks the shape only. */
    def validate(value: String): Unit =
      if (value.length != 3 || !value.forall(c => c >= '0' && c <= '9'))
        parseError(s"Invalid :status pseudo-header: '${RequestParsing.escaped(value)}'", ":status")
  }
  object ContentType extends HeaderParser[model.ContentType]("content-type") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): model.ContentType =
      model.ContentType.parse(value) match {
        case Right(tpe) => tpe
        case Left(_) =>
          parseError(s"Invalid content-type: '${RequestParsing.escaped(value)}'", "content-type")
      }
  }
  object ContentLength extends Verbatim("content-length") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): String = {
      // digits only (RFC 9110 8.6), which also excludes signs and lists
      if (value.isEmpty || !value.forall(c => c >= '0' && c <= '9') || value.length > 18)
        parseError(s"Invalid content-length header: '${RequestParsing.escaped(value)}'", "content-length")
      value
    }
  }
  object Cookie extends Verbatim("cookie")
  object OtherHeader extends HeaderParser[HttpHeader]("<other>") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): HttpHeader =
      throw new IllegalStateException("Needs to be parsed directly")
  }

  val Parsers: Map[String, HeaderParser[AnyRef]] =
    Seq(
      Method, Scheme, Authority, PathAndQuery, ContentType, Status, ContentLength, Cookie
    ).map(p => p.headerName -> p).toMap

  def parse(name: String, value: String, parserSettings: ParserSettings): (String, AnyRef) = {
    name -> Parsers.getOrElse(name, Modeled).parse(name, value, parserSettings)
  }

  private object Modeled extends HeaderParser[HttpHeader]("<modeled>") {
    override def parse(name: String, value: String, parserSettings: ParserSettings): HttpHeader =
      HttpHeader.parse(name, value, parserSettings) match {
        case ParsingResult.Ok(header, _) => header
        case ParsingResult.Error(error)  => throw new IllegalStateException(error.detail)
      }
  }
}
