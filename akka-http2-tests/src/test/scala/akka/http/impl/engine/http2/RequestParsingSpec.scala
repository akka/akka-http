/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.engine.parsing.HttpHeaderParser
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers.{ Accept, Cookie, Host }
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.Attributes
import akka.stream.scaladsl.{ Sink, Source }
import akka.util.{ ByteString, OptionVal }
import org.scalatest.{ Inside, Inspectors }
import FrameEvent._
import akka.http.impl.engine.http2.Http2Compliance.Http2ProtocolException
import akka.http.impl.engine.http2.RequestParsing.ParseRequestResult
import akka.http.impl.engine.http2.hpack.HeaderDecompression
import akka.http.impl.engine.server.HttpAttributes
import akka.http.impl.util.AkkaSpecWithMaterializer
import org.scalatest.exceptions.TestFailedException

import java.net.InetAddress
import java.net.InetSocketAddress

class RequestParsingSpec extends AkkaSpecWithMaterializer with Inside with Inspectors {
  "RequestParsing" should {

    /** Helper to test parsing */
    def parse(
      keyValuePairs:  Seq[(String, String)],
      data:           Source[ByteString, Any],
      attributes:     Attributes,
      uriParsingMode: Uri.ParsingMode,
      settings:       ServerSettings
    ): RequestParsing.ParseRequestResult = {
      val (serverSettings, parserSettings) = {
        val updated = settings.mapParserSettings(_.withUriParsingMode(uriParsingMode))
        (updated, updated.parserSettings)
      }
      val headerParser = HttpHeaderParser(parserSettings, log)

      val encoder = new HPackEncodingSupport {}
      val frame = HeadersFrame(1, data == Source.empty, endHeaders = true, encoder.encodeHeaderPairs(keyValuePairs), None)

      val parseRequest: Http2SubStream => ParseRequestResult = RequestParsing.parseRequest(headerParser, serverSettings, attributes)

      Source.single(frame)
        .via(new HeaderDecompression(headerParser, parserSettings, serverSettings.http2Settings))
        .map { // emulate demux
          case headers: ParsedHeadersFrame =>
            Http2SubStream(
              initialHeaders = headers,
              trailingHeaders = OptionVal.None,
              data = Right(data),
              correlationAttributes = Map.empty,
              renderingFailure = OptionVal.None
            )
          case _ => throw new IllegalStateException("Unexpected frame") // compiler completeness check pleaser
        }
        .map(parseRequest)
        .runWith(Sink.head)
        .futureValue
    }

    def parseExpectOk(
      keyValuePairs:  Seq[(String, String)],
      data:           Source[ByteString, Any] = Source.empty,
      attributes:     Attributes              = Attributes(),
      uriParsingMode: Uri.ParsingMode         = Uri.ParsingMode.Relaxed,
      settings:       ServerSettings          = ServerSettings(system)): HttpRequest =
      parse(keyValuePairs, data, attributes, uriParsingMode, settings) match {
        case RequestParsing.OkRequest(req)         => req
        case RequestParsing.BadRequest(info, _, _) => fail(s"Failed parsing request: $info")
      }

    def parseExpectError(
      keyValuePairs:  Seq[(String, String)],
      data:           Source[ByteString, Any] = Source.empty,
      attributes:     Attributes              = Attributes(),
      uriParsingMode: Uri.ParsingMode         = Uri.ParsingMode.Relaxed,
      settings:       ServerSettings          = ServerSettings(system)): ErrorInfo =
      parse(keyValuePairs, data, attributes, uriParsingMode, settings) match {
        case RequestParsing.OkRequest(req)         => fail("Unexpectedly succeeded parsing request")
        case RequestParsing.BadRequest(info, _, _) => info
      }

    def parseExpectProtocolError(
      keyValuePairs:  Seq[(String, String)],
      data:           Source[ByteString, Any] = Source.empty,
      attributes:     Attributes              = Attributes(),
      uriParsingMode: Uri.ParsingMode         = Uri.ParsingMode.Relaxed,
      settings:       ServerSettings          = ServerSettings(system)): Http2ProtocolException =
      try {
        parse(keyValuePairs, data, attributes, uriParsingMode, settings)
        fail("expected parsing to throw")
      } catch {
        case futureValueEx: TestFailedException if futureValueEx.getCause.isInstanceOf[Http2ProtocolException] =>
          futureValueEx.getCause.asInstanceOf[Http2ProtocolException]
      }

    "follow RFC7540" should {

      // 8.1.2.1.  Pseudo-Header Fields

      // ... pseudo-header fields defined for responses MUST NOT
      // appear in requests.

      "not accept response pseudo-header fields in a request" in {
        val info = parseExpectError(
          keyValuePairs = Vector(
            ":scheme" -> "https",
            ":method" -> "GET",
            ":path" -> "/",
            ":status" -> "200"
          ))
        info.summary should ===("Malformed request: Pseudo-header ':status' is for responses only; it cannot appear in a request")
      }

      // All pseudo-header fields MUST appear in the header block before
      // regular header fields.  Any request or response that contains a
      // pseudo-header field that appears in a header block after a regular
      // header field MUST be treated as malformed...

      "not accept pseudo-header fields after regular headers" in {
        val pseudoHeaders = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/"
        )
        forAll(pseudoHeaders.indices: Seq[Int]) { (insertPoint: Int) =>
          // Insert the Foo header so it occurs before at least one pseudo-header
          val (before, after) = pseudoHeaders.splitAt(insertPoint)
          val modified = before ++ Vector("foo" -> "bar") ++ after
          parseExpectError(modified)
        }
      }

      // 8.1.2.2.  Connection-Specific Header Fields

      // ...any message containing connection-specific header fields MUST
      // be treated as malformed...

      "not accept connection-specific headers" in {
        // Add Connection header to indicate that Foo is a connection-specific header
        parseExpectError(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          "connection" -> "foo",
          "foo" -> "bar"
        ))
      }

      "not accept TE with other values than 'trailers'" in {

        // The only exception to this is the TE header field, which MAY be
        // present in an HTTP/2 request; when it is, it MUST NOT contain any
        // value other than "trailers".
        parseExpectError(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          "te" -> "chunked",
        ))

      }

      "not accept DEL or other control characters in header values" in {
        for (c <- Seq('\u007F', '\u0000', '\u0001', '\u001F'))
          withClue(f"char ${c.toInt}%02x: ") {
            parseExpectError(Vector(
              ":method" -> "GET",
              ":scheme" -> "https",
              ":path" -> "/",
              "X-Fancy" -> s"foo${c}bar"
            ))
          }
      }

      "accept TE with 'trailers' as value" in {
        parseExpectOk(Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          "te" -> "trailers",
        ))
      }

      // 8.1.2.3.  Request Pseudo-Header Fields

      // The ":method" pseudo-header field includes the HTTP method
      // ...

      "parse the ':method' pseudo-header correctly" in {
        val methods = Seq("GET", "POST", "DELETE", "OPTIONS")
        forAll(methods) { (method: String) =>
          val request: HttpRequest = parseExpectOk(
            keyValuePairs = Vector(
              ":method" -> method,
              ":scheme" -> "https",
              ":path" -> "/"
            ))
          request.method.value should ===(method)
        }
      }

      // The ":scheme" pseudo-header field includes the scheme portion of
      // the target URI ([RFC3986], Section 3.1).
      //
      // ":scheme" is not restricted to "http" and "https" schemed URIs.  A
      // proxy or gateway can translate requests for non-HTTP schemes,
      // enabling the use of HTTP to interact with non-HTTP services.

      "parse the ':scheme' pseudo-header correctly" in {
        // ws/wss are not supported in HTTP/2, but they're useful for this test.
        // We're restricted in what we can test because the HttpRequest class
        // can't be constructed with any other schemes.
        val schemes = Seq("http", "https", "ws", "wss")
        forAll(schemes) { (scheme: String) =>
          val request: HttpRequest = parseExpectOk(
            keyValuePairs = Vector(
              ":method" -> "POST",
              ":scheme" -> scheme,
              ":path" -> "/"
            ))
          request.uri.scheme should ===(scheme)
        }
      }

      // The ":authority" pseudo-header field includes the authority
      // portion of the target URI ([RFC3986], Section 3.2).

      "follow RFC3986 for the ':path' pseudo-header" should {

        "parse a valid ':authority' (without userinfo)" in {
          // Examples from RFC3986
          val authorities = Seq(
            ("", "", None),
            ("ftp.is.co.za", "ftp.is.co.za", None),
            ("www.ietf.org", "www.ietf.org", None),
            ("[2001:db8::7]", "2001:db8::7", None),
            ("192.0.2.16:80", "192.0.2.16", Some(80)),
            ("example.com:8042", "example.com", Some(8042))
          )
          forAll(authorities) {
            case (authority, host, optPort) =>
              val request: HttpRequest = parseExpectOk(
                keyValuePairs = Vector(
                  ":method" -> "POST",
                  ":scheme" -> "https",
                  ":authority" -> authority,
                  ":path" -> "/"
                ))
              request.uri.authority.host.address should ===(host)
              request.uri.authority.port should ===(optPort.getOrElse(0))
          }
        }

        "reject an invalid ':authority'" in {

          val authorities = Seq("?", " ", "@", ":")
          forAll(authorities) { authority =>
            val info = parseExpectError(
              keyValuePairs = Vector(
                ":method" -> "POST",
                ":scheme" -> "https",
                ":authority" -> authority,
                ":path" -> "/"
              ))
            info.summary should include("http2-authority-pseudo-header")
          }
        }
      }

      // ... The authority
      // MUST NOT include the deprecated "userinfo" subcomponent for "http"
      // or "https" schemed URIs.

      // [Can't test any schemes that would allow userinfo, since restrictions
      // on HttpRequest objects mean we can only test http, https, ws and wss schemes,
      // none of which should probably allow userinfo in the authority.]
      "not accept a 'userinfo' value in the :authority pseudo-header for http and https" in {
        // Examples from RFC3986
        val authorities = Seq(
          "@localhost",
          "John.Doe@example.com",
          "cnn.example.com&story=breaking_news@10.0.0.1"
        )
        val schemes = Seq("http", "https")
        forAll(schemes) { (scheme: String) =>
          forAll(authorities) { (authority: String) =>
            val info = parseExpectError(
              keyValuePairs = Vector(
                ":method" -> "POST",
                ":scheme" -> scheme,
                ":authority" -> authority,
                ":path" -> "/"
              ))
            info.summary should startWith("Illegal http2-authority-pseudo-header")
          }
        }
      }

      // The ":path" pseudo-header field includes the path and query parts
      // of the target URI (the "path-absolute" production and optionally a
      // '?' character followed by the "query" production (see Sections 3.3
      // and 3.4 of [RFC3986]).

      "follow RFC3986 for the ':path' pseudo-header" should {

        def parsePath(path: String, uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri = {
          parseExpectOk(Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> path), uriParsingMode = uriParsingMode).uri
        }

        def parsePathExpectError(path: String, uriParsingMode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): ErrorInfo =
          parseExpectError(Seq(":method" -> "GET", ":scheme" -> "https", ":path" -> path), uriParsingMode = uriParsingMode)

        // sub-delims  = "!" / "$" / "&" / "'" / "(" / ")"
        //             / "*" / "+" / "," / ";" / "="

        // unreserved  = ALPHA / DIGIT / "-" / "." / "_" / "~"

        // path          = path-abempty    ; begins with "/" or is empty
        //               / path-absolute   ; begins with "/" but not "//"
        //               / path-noscheme   ; begins with a non-colon segment
        //               / path-rootless   ; begins with a segment
        //               / path-empty      ; zero characters
        // path-abempty  = *( "/" segment )
        // path-absolute = "/" [ segment-nz *( "/" segment ) ]
        // path-noscheme = segment-nz-nc *( "/" segment )
        // path-rootless = segment-nz *( "/" segment )
        // path-empty    = 0<pchar>
        // segment       = *pchar
        // segment-nz    = 1*pchar
        // segment-nz-nc = 1*( unreserved / pct-encoded / sub-delims / "@" )
        // ; non-zero-length segment without any colon ":"
        // pchar         = unreserved / pct-encoded / sub-delims / ":" / "@"

        val pchar: Seq[Char] = {
          // RFC 3986, 2.3. Unreserved Characters
          // unreserved  = ALPHA / DIGIT / "-" / "." / "_" / "~"
          val alphaDigit = for ((min, max) <- Seq(('a', 'z'), ('A', 'Z'), ('0', '9')); c <- min to max) yield c
          val unreserved = alphaDigit ++ Seq('-', '.', '_', '~')

          // RFC 3986, 2.2. Reserved Characters
          // sub-delims  = "!" / "$" / "&" / "'" / "(" / ")"
          //             / "*" / "+" / "," / ";" / "="
          val subDelims = Seq('!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=')

          // RFC 3986, 3.3. Path
          // pchar         = unreserved / pct-encoded / sub-delims / ":" / "@"
          unreserved ++ subDelims ++ Seq(':', '@')
        }

        val absolutePaths = Seq[(String, String)](
          "/" -> "/",
          "/foo" -> "/foo", "/foo/" -> "/foo/", "/foo//" -> "/foo//", "/foo///" -> "/foo///",
          "/foo/bar" -> "/foo/bar", "/foo//bar" -> "/foo//bar", "/foo//bar/" -> "/foo//bar/",
          "/a=b" -> "/a=b", "/%2f" -> "/%2F", "/x:0/y:1" -> "/x:0/y:1"
        ) ++ pchar.map {
            case '.' => "/." -> "/"
            case c   => ("/" + c) -> ("/" + c)
          }

        "parse a ':path' containing a 'path-absolute'" in {
          forAll(absolutePaths) {
            case (input, output) =>
              val uri = parsePath(input)
              uri.path.toString should ===(output)
              uri.rawQueryString should ===(None)
          }
        }

        "reject a ':path' that doesn't start with a 'path-absolute'" in {
          val invalidAbsolutePaths = Seq(
            "/ ", "x", "1", "%2f", "-", ".", "_", "~",
            "?", "&", "=", "#", ":", "?", "#", "[", "]", "@", " ",
            "http://localhost/foo"
          )
          forAll(invalidAbsolutePaths) { (absPath: String) =>
            val info = parsePathExpectError(absPath)
            info.summary should include("http2-path-pseudo-header")
          }
        }

        "reject a ':path' that doesn't start with a 'path-absolute' (not planning to fix)" in pendingUntilFixed {
          val invalidAbsolutePaths = Seq(
            // Illegal for path-absolute in RFC3986 to start with multiple slashes
            "//", "//x"
          )
          forAll(invalidAbsolutePaths) { (absPath: String) =>
            val info = parsePathExpectError(absPath, uriParsingMode = Uri.ParsingMode.Strict)
            info.summary should include("http2-path-pseudo-header")
          }
        }

        // query       = *( pchar / "/" / "?" )

        "parse a ':path' containing a 'query'" in {
          val queryChar: Seq[Char] = pchar ++ Seq('/', '?')

          val queries: Seq[(String, Option[Uri.Query])] = Seq(
            "" -> None,
            "name=ferret" -> Some(Uri.Query("name" -> "ferret")),
            "name=ferret&color=purple" -> Some(Uri.Query("name" -> "ferret", "color" -> "purple")),
            "field1=value1&field2=value2&field3=value3" -> Some(Uri.Query("field1" -> "value1", "field2" -> "value2", "field3" -> "value3")),
            "field1=value1&field1=value2&field2=value3" -> Some(Uri.Query("field1" -> "value1", "field1" -> "value2", "field2" -> "value3")),
            "first=this+is+a+field&second=was+it+clear+%28already%29%3F" -> Some(Uri.Query("first" -> "this is a field", "second" -> "was it clear (already)?")),
            "e0a72cb2a2c7" -> None
          ) ++ queryChar.map((c: Char) => (c.toString -> None))

          forAll(absolutePaths.take(3)) {
            case (inputPath, expectedOutputPath) =>
              forAll(queries) {
                case (rawQueryString, optParsedQuery) =>
                  val uri = parsePath(inputPath + "?" + rawQueryString)
                  uri.path.toString should ===(expectedOutputPath)
                  uri.rawQueryString should ===(Some(rawQueryString))

                  // How form-encoded query strings are parsed is not strictly part of the HTTP/2 and URI RFCs,
                  // but lets do a quick sanity check to ensure that form-encoded query strings are correctly
                  // parsed into values further up the parsing stack.
                  optParsedQuery.foreach { (expectedParsedQuery: Uri.Query) =>
                    uri.query() should contain theSameElementsAs (expectedParsedQuery)
                  }
              }
          }
        }

        "reject a ':path' containing an invalid 'query'" in pendingUntilFixed {
          val invalidQueries: Seq[String] = Seq(
            ":", "/", "?", "#", "[", "]", "@", " "
          )

          forAll(absolutePaths.take(3)) {
            case (inputPath, _) =>
              forAll(invalidQueries) { (query: String) =>
                parsePathExpectError(inputPath + "?" + query, uriParsingMode = Uri.ParsingMode.Strict)
              }
          }
        }

      }

      // ... A request in asterisk form includes the
      // value '*' for the ":path" pseudo-header field.

      "handle a ':path' with an asterisk" in pendingUntilFixed {
        val request: HttpRequest = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "OPTIONS",
            ":scheme" -> "http",
            ":path" -> "*"
          ))
        request.uri.toString should ===("*") // FIXME: Compare in a better way
      }

      // [The ":path"] pseudo-header field MUST NOT be empty for "http" or "https"
      // URIs...

      "reject empty ':path' pseudo-headers for http and https" in {
        val schemes = Seq("http", "https")
        forAll(schemes) { (scheme: String) =>
          parseExpectError(
            keyValuePairs = Vector(
              ":method" -> "POST",
              ":scheme" -> scheme,
              ":path" -> ""
            ))
        }
      }

      // The exception to this rule is an
      // OPTIONS request for an "http" or "https" URI that does not include
      // a path component; these MUST include a ":path" pseudo-header field
      // with a value of '*' (see [RFC7230], Section 5.3.4).

      // [already tested above]

      // All HTTP/2 requests MUST include exactly one valid value for the
      // ":method", ":scheme", and ":path" pseudo-header fields, unless it is
      // a CONNECT request (Section 8.3).  An HTTP request that omits
      // mandatory pseudo-header fields is malformed

      // [assume CONNECT not supported]

      "reject requests without a mandatory pseudo-headers" in {
        val mandatoryPseudoHeaders = Seq(":method", ":scheme", ":path")
        forAll(mandatoryPseudoHeaders) { (name: String) =>
          val ex = parseExpectProtocolError(
            keyValuePairs = Vector(
              ":scheme" -> "https",
              ":method" -> "GET",
              ":path" -> "/"
            ).filter(_._1 != name))
          ex.getMessage should ===(s"Malformed request: Mandatory pseudo-header '$name' missing")
        }
      }

      "reject requests with more than one pseudo-header" in {
        val pseudoHeaders = Seq(":method" -> "POST", ":scheme" -> "http", ":path" -> "/other", ":authority" -> "example.org")
        forAll(pseudoHeaders) {
          case (name: String, alternative: String) =>
            val ex = parseExpectProtocolError(
              keyValuePairs = Vector(
                ":scheme" -> "https",
                ":method" -> "GET",
                ":authority" -> "akka.io",
                ":path" -> "/"
              ) :+ (name -> alternative))
            ex.getMessage should ===(s"Malformed request: Pseudo-header '$name' must not occur more than once")
        }
      }

      // 8.1.2.5.  Compressing the Cookie Header Field

      // If there are multiple Cookie header fields after
      // decompression, these MUST be concatenated into a single octet string
      // using the two-octet delimiter of 0x3B, 0x20 (the ASCII string "; ")
      // before being passed into ... a generic HTTP server application.

      "compress multiple 'cookie' headers into one modeled header" in {
        val cookieHeaders: Seq[(Seq[String], String)] = Vector(
          Seq("a=b") -> "a=b",
          Seq("a=b", "c=d") -> "a=b; c=d",
          Seq("a=b", "c=d", "e=f") -> "a=b; c=d; e=f",
          Seq("a=b; c=d", "e=f") -> "a=b; c=d; e=f",
          Seq("a=b", "c=d; e=f") -> "a=b; c=d; e=f"
        )
        forAll(cookieHeaders) {
          case (inValues, outValue) =>
            val httpRequest: HttpRequest = parseExpectOk(
              Vector(
                ":method" -> "GET",
                ":scheme" -> "https",
                ":authority" -> "localhost:8000",
                ":path" -> "/"
              ) ++ inValues.map("cookie" -> _)
            )
            val receivedCookieValues: Seq[String] = httpRequest.headers.collect {
              case c @ Cookie(_) => c.value
            }
            receivedCookieValues should contain theSameElementsAs Vector(outValue)
        }
      }

      // 8.1.3.  Examples

      "parse GET example" in {
        val request: HttpRequest = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "GET",
            ":scheme" -> "https",
            ":path" -> "/resource",
            "host" -> "example.org",
            "accept" -> "image/jpeg"
          ))

        request.method should ===(HttpMethods.GET)
        request.uri.scheme should ===("https")
        request.uri.authority.host should ===(Uri.Host(""))
        request.uri.path should ===(Uri.Path./("resource"))
        request.uri.authority.port should ===(0)
        request.uri.authority.userinfo should ===("")
        request.attribute(Http2.streamId) should be(Some(1))
        request.headers should contain theSameElementsAs Vector(
          Host(Uri.Host("example.org")),
          Accept(MediaRange(MediaTypes.`image/jpeg`))
        )
        request.entity should ===(HttpEntity.Empty)
        request.protocol should ===(HttpProtocols.`HTTP/2.0`)
      }

      "parse POST example" in {
        val request: HttpRequest = parseExpectOk(
          keyValuePairs = Vector(
            ":method" -> "POST",
            ":scheme" -> "https",
            ":path" -> "/resource",
            "content-type" -> "image/jpeg",
            "host" -> "example.org",
            "content-length" -> "123"
          ),
          data = Source(Vector(ByteString(Array.fill(123)(0x00.toByte))))
        )

        request.method should ===(HttpMethods.POST)
        request.uri.scheme should ===("https")
        request.uri.authority.host should ===(Uri.Host(""))
        request.uri.path should ===(Uri.Path./("resource"))
        request.uri.authority.port should ===(0)
        request.uri.authority.userinfo should ===("")
        request.attribute(Http2.streamId) should be(Some(1))
        request.headers should contain theSameElementsAs Vector(
          Host(Uri.Host("example.org"))
        )
        inside(request.entity) {
          case entity: HttpEntity =>
            // FIXME: contentLength is not reported in all cases with HTTP/2
            // see https://github.com/akka/akka-http/issues/3843
            // entity.contentLength should ===(123.toLong)
            entity.contentType should ===(ContentType(MediaTypes.`image/jpeg`))
        }
        request.protocol should ===(HttpProtocols.`HTTP/2.0`)
      }

    }

    // Tests that don't come from an RFC document...

    "parse GET https://localhost:8000/ correctly" in {
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/"
        ))

      request.method should ===(HttpMethods.GET)
      request.uri.scheme should ===("https")
      request.uri.authority.host should ===(Uri.Host("localhost"))
      request.uri.authority.port should ===(8000)
      request.uri.authority.userinfo should ===("")
      request.attribute(Http2.streamId) should be(Some(1))
      request.headers shouldBe empty
      request.entity should ===(HttpEntity.Empty)
      request.protocol should ===(HttpProtocols.`HTTP/2.0`)
    }

    "reject requests with multiple content length headers" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/",
          "content-length" -> "123",
          "content-length" -> "124",
        ))
      info.summary should ===(s"Malformed request: HTTP message must not contain more than one content-length header")
    }

    "reject requests with multiple content type headers" in {
      val info = parseExpectError(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/",
          "content-type" -> "text/json",
          "content-type" -> "text/json",
        ))
      info.summary should ===(s"Malformed request: HTTP message must not contain more than one content-type header")
    }

    "reject malformed header fields" should {
      val basePseudo = Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/")

      "reject unknown pseudo-headers" in {
        val info = parseExpectError(basePseudo :+ (":foo" -> "bar"))
        info.summary should ===("Malformed request: Unknown pseudo-header ':foo'")
      }

      "reject unknown pseudo-headers after regular headers" in {
        parseExpectError((basePseudo :+ ("x-a" -> "b")) :+ (":foo" -> "bar"))
      }

      "reject a bare ':' header name" in {
        parseExpectError(basePseudo :+ (":" -> "bar"))
      }

      "accept all token characters in header names" in {
        val name = "a0z!#$%&'*+-.^_`|~"
        val req = parseExpectOk(basePseudo :+ (name -> "v"))
        req.headers.exists(_.lowercaseName == name) should ===(true)
      }

      "reject header names with uppercase letters" in {
        val info = parseExpectError(basePseudo :+ ("X-Foo" -> "bar"))
        info.summary should ===("Malformed request: Illegal character 'X' in header name 'X-Foo'")
      }

      "reject header names with illegal characters" in {
        forAll(Seq("x foo", "x:foo", "x\u007ffoo", "x\tfoo", "x\u0000y")) { name =>
          parseExpectError(basePseudo :+ (name -> "bar"))
        }
      }

      "not repeat control characters in error messages" in {
        def clean(info: ErrorInfo) = info.summary.exists(c => c == '\r' || c == '\n' || c == '\u0000') should ===(false)
        forAll(Seq("x\r\ny", "x\u0000y", "x\ny")) { name =>
          clean(parseExpectError(basePseudo :+ (name -> "bar")))
        }
        forAll(Seq("a\u0000b", "a\rb", "a\nb")) { value =>
          clean(parseExpectError(basePseudo :+ ("x-foo" -> value)))
          forAll(Seq("cookie", "content-type", "content-length", "te")) { name =>
            clean(parseExpectError(basePseudo :+ (name -> value)))
          }
        }
        clean(parseExpectError(basePseudo.updated(0, ":method" -> "GE\rT")))
        clean(parseExpectError(basePseudo :+ ("x-foo" -> "a\u0001b")))
        clean(parseExpectError(basePseudo :+ ("te" -> "x\u0001")))
      }

      "reject header values with NUL, CR or LF" in {
        forAll(Seq("a\u0000b", "a\rb", "a\nb", "a\r\nx-injected: b")) { value =>
          parseExpectError(basePseudo :+ ("x-foo" -> value))
        }
      }

      "reject NUL, CR and LF in values of specially parsed headers" in {
        forAll(Seq("\u0000", "\r", "\n")) { illegal =>
          forAll(Seq("cookie", "content-type", "content-length")) { name =>
            parseExpectError(basePseudo :+ (name -> s"a${illegal}b"))
          }
          forAll(Seq(":path", ":authority", ":method", ":scheme")) { name =>
            parseExpectError(basePseudo.map { case (n, v) => if (n == name) n -> (v + illegal) else n -> v })
          }
        }
      }

      "reject header values with other control characters (via the HTTP/1 header parser)" in {
        forAll(Seq("a\u0001b", "a\u001fb")) { value =>
          parseExpectError(basePseudo :+ ("x-foo" -> value))
        }
      }

      "reject connection-specific headers" in {
        forAll(Seq("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")) { name =>
          parseExpectError(basePseudo :+ (name -> "keep-alive"))
        }
        parseExpectError(basePseudo :+ ("te" -> "gzip"))
      }

      "accept 'te: trailers'" in {
        parseExpectOk(basePseudo :+ ("te" -> "trailers")).headers.map(_.lowercaseName) should contain("te")
      }

      "reject requests with an invalid content-length" in {
        forAll(Seq("abc", "-1", "+5", "", " 5", "5 ", "5, 5", "0x10", "99999999999999999999", "9" * 19)) { value =>
          val info = parseExpectError(basePseudo :+ ("content-length" -> value))
          info.summary should startWith("Malformed request: ")
          info.summary should include("content-length")
        }
      }

      "accept a content-length of 18 digits" in {
        parseExpectOk(basePseudo :+ ("content-length" -> ("1" * 18)), data = Source.single(ByteString("x")))
      }

      "accept requests with a numeric content-length" in {
        parseExpectOk(basePseudo :+ ("content-length" -> "0")).entity.isKnownEmpty should ===(true)
        parseExpectOk(basePseudo :+ ("content-length" -> "12"), data = Source.single(ByteString("x" * 12))).entity.isKnownEmpty should ===(false)
      }
    }

    "reject requests with too many headers" in {
      val maxHeaderCount = ServerSettings(system).parserSettings.maxHeaderCount
      val info = parseExpectError((0 to (maxHeaderCount + 1)).map(n => s"x-my-header-$n" -> n.toString).toVector)
      info.summary should ===(s"Malformed request: HTTP message contains more than the configured limit of $maxHeaderCount headers")
    }

    "accept a :path of exactly max-uri-length characters" in {
      val path = "/" + "a".repeat(ServerSettings(system).parserSettings.maxUriLength - 1)
      parseExpectOk(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> path))
        .uri.path.toString should ===(path)
    }

    "reject a :path longer than max-uri-length" in {
      val maxUriLength = 2048
      val settings = ServerSettings(system).mapParserSettings(_.withMaxUriLength(maxUriLength))
      val path = "/" + "a".repeat(maxUriLength)
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> path), Source.empty, Attributes(), Uri.ParsingMode.Relaxed, settings)) {
        case bad: RequestParsing.BadRequest =>
          bad.status should ===(StatusCodes.UriTooLong)
          bad.info.summary should ===(s"URI length exceeds the configured limit of $maxUriLength characters")
      }
    }

    "answer a header value longer than max-header-value-length with 431" in {
      val value = "a".repeat(ServerSettings(system).parserSettings.maxHeaderValueLength + 1)
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/", "x-long" -> value), Source.empty, Attributes(), Uri.ParsingMode.Relaxed, ServerSettings(system))) {
        case bad: RequestParsing.BadRequest => bad.status should ===(StatusCodes.RequestHeaderFieldsTooLarge)
      }
    }

    "reject oversized values of the headers that parseRequest treats specially" should {

      val settings = ServerSettings(system)

      def maxLength: Int = settings.parserSettings.maxHeaderValueLength
      def tooLong(c: String): String = c * (maxLength + 1)
      val pseudoHeaders = Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/")
      def replacing(name: String, value: String) = pseudoHeaders.map { case (n, v) => n -> (if (n == name) value else v) }

      def expectStatus(headers: Seq[(String, String)]) =
        parse(headers, Source.empty, Attributes(), Uri.ParsingMode.Relaxed, ServerSettings(system)) match {
          case bad: RequestParsing.BadRequest => bad.status should ===(StatusCodes.RequestHeaderFieldsTooLarge)
          // don't print the request, it contains the oversized value
          case _: RequestParsing.OkRequest    => fail(s"Request was accepted, expected it to be rejected with ${StatusCodes.RequestHeaderFieldsTooLarge}")
        }

      ":method" in expectStatus(replacing(":method", tooLong("A")))
      ":scheme" in expectStatus(replacing(":scheme", tooLong("a")))
      ":path" in expectStatus(replacing(":path", "/" + "a" * maxLength))
      ":authority" in expectStatus(replacing(":authority", tooLong("a")))
      ":status" in expectStatus(pseudoHeaders :+ (":status" -> tooLong("2")))
      "content-type" in expectStatus(pseudoHeaders :+ ("content-type" -> ("text/plain; x=" + tooLong("a"))))
      "content-length" in expectStatus(pseudoHeaders :+ ("content-length" -> tooLong("1")))
      "cookie" in expectStatus(pseudoHeaders :+ ("cookie" -> ("a=" + tooLong("b"))))
      "cookie that is only too long once the fields are joined" in {
        val cookie = "cookie" -> ("a=" + "b" * (maxLength / 2))
        expectStatus(pseudoHeaders :+ cookie :+ cookie)
      }
    }

    "answer a header value with an illegal character with 400" in {
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/", "x-fancy" -> "foo\u007Fbar"), Source.empty, Attributes(), Uri.ParsingMode.Relaxed, ServerSettings(system))) {
        case bad: RequestParsing.BadRequest => bad.status should ===(StatusCodes.BadRequest)
      }
    }

    "answer other malformed requests with 400" in {
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/", "content-type" -> "bogus"), Source.empty, Attributes(), Uri.ParsingMode.Relaxed, ServerSettings(system))) {
        case bad: RequestParsing.BadRequest => bad.status should ===(StatusCodes.BadRequest)
      }
    }

    "answer a :path after a regular header with 400" in {
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", "foo" -> "bar", ":path" -> "/"), Source.empty, Attributes(), Uri.ParsingMode.Relaxed, ServerSettings(system))) {
        case bad: RequestParsing.BadRequest =>
          bad.status should ===(StatusCodes.BadRequest)
          bad.info.summary should ===("Malformed request: Pseudo-header field ':path' must not appear after a regular header")
      }
    }

    "answer an unparsable :path with 400" in {
      inside(parse(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/%zz"), Source.empty, Attributes(), Uri.ParsingMode.Strict, ServerSettings(system))) {
        case bad: RequestParsing.BadRequest => bad.status should ===(StatusCodes.BadRequest)
      }
    }

    "answer a :scheme that is not allowed in a request URI with 400 and one message prefix" in {
      val info = parseExpectError(Vector(":method" -> "GET", ":scheme" -> "ftp", ":authority" -> "localhost:8000", ":path" -> "/"))
      info.summary should ===("Malformed request: Invalid request URI: `uri` must have scheme \"http\", \"https\", \"ws\", \"wss\" or no scheme")
      info.errorHeaderName should ===("")
    }

    "escape the offending :scheme characters in the 400 message" in {
      val info = parseExpectError(Vector(":method" -> "GET", ":scheme" -> "ht\ttp", ":authority" -> "localhost:8000", ":path" -> "/"))
      info.summary should startWith("Malformed request: Invalid request URI: ")
      info.summary should not include "\t"
      info.errorHeaderName should ===("")
    }

    "answer a :path starting with // without :authority with 400" in {
      val info = parseExpectError(Vector(":method" -> "GET", ":scheme" -> "https", ":path" -> "//x"))
      info.summary should startWith("Malformed request: Invalid request URI: ")
      info.summary should not include "Malformed request: Invalid request URI: Malformed"
      info.errorHeaderName should ===("")
    }

    "answer a HEAD or TRACE request with an entity with 400" in {
      forAll(Seq("HEAD", "TRACE")) { method =>
        // HEADERS without END_STREAM, so the request has an entity
        val info = parseExpectError(
          Vector(":method" -> method, ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> "/"),
          data = Source.single(ByteString("x")))
        info.summary should ===(s"Malformed request: Requests with method '$method' must have an empty entity")
        info.errorHeaderName should ===("")
      }
    }

    "count the query towards max-uri-length of the :path" in {
      val maxUriLength = 2048
      val settings = ServerSettings(system).mapParserSettings(_.withMaxUriLength(maxUriLength))
      val ok = "/?" + "a".repeat(maxUriLength - 2)
      parseExpectOk(
        Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> ok),
        settings = settings).uri.rawQueryString should ===(Some("a".repeat(maxUriLength - 2)))
      val info = parseExpectError(Vector(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> (ok + "a")), settings = settings)
      info.summary should ===(s"URI length exceeds the configured limit of $maxUriLength characters")
    }

    "add remote address request attribute if enabled" in {
      val theAddress = InetAddress.getByName("127.5.2.1")
      val request: HttpRequest = parseExpectOk(
        keyValuePairs = Vector(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "localhost:8000",
          ":path" -> "/"
        ), settings = ServerSettings(system).withRemoteAddressAttribute(true),
        attributes = HttpAttributes.remoteAddress(new InetSocketAddress(theAddress, 8080))
      )
      request.attributes(AttributeKeys.remoteAddress) should equal(RemoteAddress(theAddress, Some(8080)))
    }
  }
}
