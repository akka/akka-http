/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.parsing

import akka.NotUsed

import scala.concurrent.Future
import scala.concurrent.duration._
import com.typesafe.config.{ Config, ConfigFactory }
import akka.util.ByteString
import akka.actor.ActorSystem
import akka.stream.scaladsl._
import akka.stream.TLSProtocol._
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.stream.testkit.scaladsl.{ TestSink, TestSource }
import org.scalatest.matchers.{ MatchResult, Matcher }
import org.scalatest.BeforeAndAfterAll
import akka.http.scaladsl.settings.{ ParserSettings, WebSocketSettings }
import akka.http.impl.engine.parsing.ParserOutput._
import akka.http.impl.settings.WebSocketSettingsImpl
import akka.http.impl.util._
import akka.http.scaladsl.model.ContentTypes.{ NoContentType, `text/plain(UTF-8)` }
import akka.http.scaladsl.model.HttpEntity._
import akka.http.scaladsl.model.HttpMethods._
import akka.http.scaladsl.model.HttpProtocols._
import akka.http.scaladsl.model.MediaType.{ WithFixedCharset, WithOpenCharset }
import akka.http.scaladsl.model.MediaTypes._
import akka.http.scaladsl.model.RequestEntityAcceptance.Expected
import akka.http.scaladsl.model.StatusCodes._
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers._
import akka.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import akka.http.scaladsl.util.FastFuture
import akka.http.scaladsl.util.FastFuture._
import akka.testkit._
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

abstract class RequestParserSpec(mode: String, newLine: String) extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  val testConf: Config = ConfigFactory.parseString("""
    akka.event-handlers = ["akka.testkit.TestEventListener"]
    akka.loglevel = WARNING
    akka.jvm-exit-on-fatal-error = off
    akka.http.parsing.max-header-value-length = 32
    akka.http.parsing.max-uri-length = 40
    akka.http.parsing.max-content-length = infinite""")
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName, testConf)
  import system.dispatcher

  val BOLT = HttpMethod.custom("BOLT", safe = false, idempotent = true, requestEntityAcceptance = Expected, contentLengthAllowed = true)

  s"The request parsing logic should (mode: $mode)" - {
    "properly parse a request" - {
      "with no headers and no body" in new Test {
        """GET / HTTP/1.0
          |
          |""" should parseTo(HttpRequest(protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "with no headers and no body but remaining content" in new Test {
        Seq("""GET / HTTP/1.0
          |
          |POST /foo HTTP/1.0
          |
          |TRA""") /* beginning of TRACE request */ should generalMultiParseTo(
          Right(HttpRequest(GET, "/", protocol = `HTTP/1.0`)),
          Right(HttpRequest(POST, "/foo", protocol = `HTTP/1.0`)),
          Left(MessageStartError(StatusCodes.BadRequest, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(true, true)
      }

      "with one header" in new Test {
        """GET / HTTP/1.1
          |Host: example.com
          |
          |""" should parseTo(HttpRequest(headers = List(Host("example.com"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with absolute uri in request-target" in new Test {
        """GET http://127.0.0.1:8080/hello HTTP/1.1
          |Host: 127.0.0.1:8080
          |
          |""" should parseTo(HttpRequest(uri = "http://127.0.0.1:8080/hello", headers = List(Host("127.0.0.1", 8080))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with 3 headers and a body" in new Test {
        """POST /resource/yes HTTP/1.0
          |User-Agent: curl/7.19.7 xyz
          |Connection:keep-alive
          |Content-Type: text/plain; charset=UTF-8
          |Content-length:    17
          |
          |Shake your BOODY!""" should parseTo {
          HttpRequest(POST, "/resource/yes", List(`User-Agent`("curl/7.19.7 xyz"), Connection("keep-alive")),
            "Shake your BOODY!", `HTTP/1.0`)
        }
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with 3 headers, a body and remaining content" in new Test {
        """POST /resource/yes HTTP/1.0
          |User-Agent: curl/7.19.7 xyz
          |Connection:keep-alive
          |Content-length:    17
          |
          |Shake your BOODY!GET / HTTP/1.0
          |
          |""" should parseTo(
          HttpRequest(POST, "/resource/yes", List(`User-Agent`("curl/7.19.7 xyz"), Connection("keep-alive")),
            "Shake your BOODY!".getBytes, `HTTP/1.0`),
          HttpRequest(protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(false, true)
      }

      "with multi-line headers" in new Test {
        """DELETE /abc HTTP/1.0
          |User-Agent: curl/7.19.7
          | abc
          |    xyz
          |Accept: */*
          |Connection: close,
          | fancy
          |
          |""" should parseTo {
          HttpRequest(DELETE, "/abc", List(`User-Agent`("curl/7.19.7 abc xyz"), Accept(MediaRanges.`*/*`),
            Connection("close", "fancy")), protocol = `HTTP/1.0`)
        }
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "byte-by-byte" in new Test {
        prep {
          """PUT /resource/yes HTTP/1.1
            |Content-length:    4
            |Host: x
            |
            |ABCDPATCH"""
        }.toCharArray.map(_.toString).toSeq should generalRawMultiParseTo(
          Right(HttpRequest(PUT, "/resource/yes", List(Host("x")), "ABCD".getBytes)),
          Left(MessageStartError(400, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with a custom HTTP method" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMethods(BOLT)

        """BOLT / HTTP/1.0
          |
          |""" should parseTo(HttpRequest(BOLT, "/", protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "with several identical `Content-Type` headers" in new Test {
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: application/pdf
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x")), HttpEntity.empty(`application/pdf`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = first" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.First)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x"), `Content-Type`(`text/plain(UTF-8)`)), HttpEntity.empty(`application/pdf`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = last" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.Last)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x"), `Content-Type`(`application/pdf`)), HttpEntity.empty(`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with several conflicting `Content-Type` headers with conflicting-content-type-header-processing-mode = no-content-type" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.NoContentType)
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpRequest(GET, "/data", List(Host("x"), `Content-Type`(`application/pdf`), `Content-Type`(`text/plain(UTF-8)`)), HttpEntity.empty(NoContentType)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with a request target starting with a double-slash" in new Test {
        """GET //foo HTTP/1.0
          |
          |""" should parseTo(HttpRequest(GET, Uri("http://x//foo").toHttpRequestTargetOriginForm, protocol = `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "with additional fields in Strict-Transport-Security header" in new Test {
        """GET /hsts HTTP/1.1
          |Host: x
          |Strict-Transport-Security: max-age=1; preload; dummy
          |
          |""" should parseTo(HttpRequest(
          GET,
          "/hsts",
          headers = List(Host("x"), `Strict-Transport-Security`(1, None)),
          protocol = `HTTP/1.1`))

        """GET /hsts HTTP/1.1
          |Host: x
          |Strict-Transport-Security: max-age=1; dummy; preload
          |
          |""" should parseTo(HttpRequest(
          GET,
          "/hsts",
          headers = List(Host("x"), `Strict-Transport-Security`(1, None)),
          protocol = `HTTP/1.1`))
      }
    }

    "properly parse a chunked request" - {
      val start =
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Content-Type: application/pdf
          |Host: ping
          |
          |"""
      val baseRequest = HttpRequest(PATCH, "/data", List(Connection("lalelu"), Host("ping")))

      "request start" in new Test {
        Seq(start, "rest") should generalMultiParseTo(
          Right(baseRequest.withEntity(HttpEntity.Chunked(`application/pdf`, source()))),
          Left(EntityStreamError(ErrorInfo("Illegal character 'r' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message chunk with and without extension" in new Test {
        Seq(
          start +
            crlf("""3
              |abc
              |10;some=stuff;bla
              |0123456789ABCDEF
              |"""),
          "10;foo=",
          crlf("""bar
            |0123456789ABCDEF
            |A
            |0123456789"""),
          crlf("""
            |0
            |
            |""")) should generalMultiParseTo(
            Right(baseRequest.withEntity(Chunked(`application/pdf`, source(
              Chunk(ByteString("abc")),
              Chunk(ByteString("0123456789ABCDEF"), "some=stuff;bla"),
              Chunk(ByteString("0123456789ABCDEF"), "foo=bar"),
              Chunk(ByteString("0123456789"), ""),
              LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end" in new Test {
        Seq(
          start,
          crlf("""0
            |
            |""")) should generalMultiParseTo(
            Right(baseRequest.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "with incorrect but harmless whitespace after chunk size" in new Test {
        Seq(
          start,
          crlf(s"""|0${"  " /* explicit trailing spaces */ }
              |
              |""")) should generalMultiParseTo(
            Right(baseRequest.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end with extension and trailer" in new Test {
        Seq(
          start,
          "000;nice=true\r\n" +
            crlf("""Foo: pip
            | apo
            |Bar: xyz
            |
            |""")) should generalMultiParseTo(
            Right(baseRequest.withEntity(Chunked(
              `application/pdf`,
              source(LastChunk("nice=true", List(RawHeader("Foo", "pip apo"), RawHeader("Bar", "xyz"))))))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "don't overflow the stack for large buffers of chunks" in new Test {
        override val awaitAtMost = 10000.millis.dilated

        val numChunks = 12000 // failed starting from 4000 with sbt started with `-Xss2m`
        val oneChunk = "1\r\nz\r\n"
        val manyChunks = (oneChunk * numChunks) + "0\r\n"

        val result = multiParse(newParser)(Seq(prep(start + manyChunks)))
        val HttpEntity.Chunked(_, chunks) = result.head.right.get.req.entity
        val strictChunks = chunks.limit(100000).runWith(Sink.seq).awaitResult(awaitAtMost)
        strictChunks.size shouldEqual numChunks
      }
    }

    // identical bytes in both newline modes, so register once
    if (mode == "CRLF") {
      val pipelined = Map(
        "without entity" -> "GET / HTTP/1.1\r\nHost: a\r\n\r\n",
        "with strict entity" -> "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 1\r\n\r\nx",
        "with only a last chunk" -> "POST / HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
      pipelined.foreach {
        case (name, request) =>
          s"not overflow the stack for large buffers of pipelined requests $name" in new Test {
            override val awaitAtMost = 10000.millis.dilated

            val numRequests = 10000
            val result = multiParse(newParser)(Seq(request.repeat(numRequests)))
            result.size shouldEqual numRequests
            all(result) shouldBe a[Right[_, _]]
          }
      }
    }

    "parse a message delivered byte by byte in bounded time" - {
      // The test fails when parsing takes longer than the 10 second await in multiParse.
      def drip(name: String, input: String, adjust: ParserSettings => ParserSettings): Unit =
        name in new Test {
          override val awaitAtMost = 10.seconds.dilated
          override protected def parserSettings: ParserSettings = adjust(super.parserSettings)
          val result = multiParse(newParser)(input.map(_.toString).toSeq)
          result.size shouldEqual 1
          result.head.isRight shouldEqual true
        }

      drip("a long header value", "GET / HTTP/1.1\r\nHost: x\r\nX-Pad: " + "a".repeat(5000) + "\r\n\r\n", _.withMaxHeaderValueLength(8192))
      drip("a long header name", "GET / HTTP/1.1\r\nHost: x\r\n" + "A".repeat(5000) + ": v\r\n\r\n", _.withMaxHeaderNameLength(8192))
      drip("a long URI", "GET /" + "a".repeat(5000) + " HTTP/1.1\r\nHost: x\r\n\r\n", _.withMaxUriLength(8192))
      drip("a long chunk trailer", "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX-Pad: " + "a".repeat(5000) + "\r\n\r\n", _.withMaxHeaderValueLength(8192))
      drip("a very long header value", "GET / HTTP/1.1\r\nHost: x\r\nX-Pad: " + "a".repeat(12000) + "\r\n\r\n", _.withMaxHeaderValueLength(16384))
      drip("a very long URI", "GET /" + "a".repeat(12000) + " HTTP/1.1\r\nHost: x\r\n\r\n", _.withMaxUriLength(16384))
      drip("a chunk trailer of more than 64 KiB", "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n" + (0 until 100).map(i => s"X-Pad-$i: " + "a".repeat(1000) + "\r\n").mkString + "\r\n", _.withMaxHeaderValueLength(8192).withMaxHeaderCount(128))
      drip("a chunk extension", "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n0;" + "a".repeat(200) + "\r\n\r\n", identity)
    }

    // identical bytes in both newline modes, so register once
    if (mode == "CRLF") {
      "frame a chunked request body" - {
        val hello = EntityChunk(Chunk(ByteString("hello")))
        val lastChunk = EntityChunk(LastChunk)

        Seq(
          ("in one piece", Seq("5\r\nhello\r\n"), Chunk(ByteString("hello"))),
          ("with the data split", Seq("5\r\nhel", "lo\r\n"), Chunk(ByteString("hello"))),
          ("with the CRLF split after the data", Seq("5\r\nhello", "\r\n"), Chunk(ByteString("hello"))),
          ("with the CRLF split between CR and LF", Seq("5\r\nhello\r", "\n"), Chunk(ByteString("hello"))),
          ("with an extension and the data split", Seq("5;a=b\r\nhel", "lo\r\n"), Chunk(ByteString("hello"), "a=b"))).foreach {
            case (name, pieces, chunk) =>
              s"emit a chunk when its data and CRLF have arrived $name" in new Test {
                val (pub, sub) = stepwise()
                pub.sendNext(session(rawStart))
                sub.expectNext() shouldBe a[RequestStart]
                pieces.init.foreach { piece =>
                  pub.sendNext(session(piece))
                  sub.expectNoMessage(50.millis)
                }
                pub.sendNext(session(pieces.last))
                sub.expectNext(EntityChunk(chunk))
                sub.cancel()
              }
          }

        {
          val input = "5;some=stuff;bla\r\nhello\r\n3;x=y\r\nabc\r\n0;nice=true\r\nFoo: pip\r\n\r\n"
          val expected = Seq(
            EntityChunk(Chunk(ByteString("hello"), "some=stuff;bla")),
            EntityChunk(Chunk(ByteString("abc"), "x=y")),
            EntityChunk(LastChunk("nice=true", List(RawHeader("Foo", "pip")))),
            MessageEnd)
          "keep the extensions of data chunks and of the last chunk" in new Test {
            entityOutputs(Seq(rawStart + input)) shouldEqual expected
          }
          "keep the extensions of data chunks and of the last chunk when the data is split" in new Test {
            entityOutputs(Seq(rawStart + "5;some=stuff;bla\r\nhel", "lo\r\n3;x=y\r\nabc\r\n0;nice=true\r\nFoo: pip\r\n\r\n")) shouldEqual expected
          }
          "keep the extensions of data chunks and of the last chunk byte by byte" in new Test {
            entityOutputs(rawStart +: input.map(_.toString)) shouldEqual expected
          }
          "keep the extension of a last chunk without trailer" in new Test {
            entityOutputs(Seq(rawStart + "0;nice=true\r\n\r\n")) shouldEqual Seq(EntityChunk(LastChunk("nice=true", Nil)), MessageEnd)
          }
        }

        "reject a CR after the chunk data that is not followed by LF" - {
          val error = EntityStreamError(ErrorInfo("Illegal chunk termination"))
          "in one piece" in new Test {
            entityOutputs(Seq(rawStart + "5\r\nhello\rX0\r\n\r\n")) shouldEqual Seq(error)
          }
          "byte by byte" in new Test {
            entityOutputs(rawStart +: "5\r\nhello\rX0\r\n\r\n".map(_.toString)) shouldEqual Seq(error)
          }
        }

        "accept a CR and LF after the chunk data that are delivered separately" in new Test {
          entityOutputs(Seq(rawStart + "5\r\nhello\r", "\n0\r\n\r\n")) shouldEqual Seq(hello, lastChunk, MessageEnd)
        }

        "fail early on an illegal chunk termination" - {
          Seq(
            "a garbage byte right after the data" -> (("5\r\nhelloX", "Illegal chunk termination")),
            "a garbage byte after a CR" -> (("5\r\nhello\rX", "Illegal chunk termination")),
            "a bare LF" -> (("5\r\nhello\n", "Illegal chunk termination: bare LF after chunk data, CRLF required"))).foreach {
              case (name, (input, error)) =>
                s"with $name" in new Test {
                  val (pub, sub) = stepwise()
                  pub.sendNext(session(rawStart))
                  sub.expectNext() shouldBe a[RequestStart]
                  pub.sendNext(session(input))
                  sub.expectNext(EntityStreamError(ErrorInfo(error)))
                  sub.expectComplete()
                }
            }
        }

        "not parse anything after a bare LF following the chunk data" - {
          val input = "5\r\nhello\n0\r\n\r\nGET /second HTTP/1.1\r\nHost: a\r\n\r\n"
          val error = EntityStreamError(ErrorInfo("Illegal chunk termination: bare LF after chunk data, CRLF required"))
          "in one piece" in new Test {
            val result = outputs(Seq(rawStart + input))
            result.count(_.isInstanceOf[RequestStart]) shouldEqual 1
            result.drop(1) shouldEqual Seq(error)
          }
          "byte by byte" in new Test {
            val result = outputs(rawStart +: input.map(_.toString))
            result.count(_.isInstanceOf[RequestStart]) shouldEqual 1
            result.drop(1) shouldEqual Seq(error)
          }
        }

        "stop after the last chunked request of a connection" - {
          val head = "POST /first HTTP/1.1\r\nHost: a\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n"
          val pipelined = "GET /second HTTP/1.1\r\nHost: a\r\n\r\n"
          Seq(
            "in one piece" -> Seq(head + "5\r\nhello\r\n0\r\n\r\n" + pipelined),
            "with the data split" -> Seq(head + "5\r\nhel", "lo\r\n0\r\n\r\n" + pipelined),
            "with the data in several reads" -> Seq(head + "5\r\nhel", "lo\r\n", "0\r\n\r\n" + pipelined)).foreach {
              case (name, pieces) =>
                s"and not parse the bytes after it $name" in new Test {
                  val result = outputs(pieces)
                  result.count(_.isInstanceOf[RequestStart]) shouldEqual 1
                  result.drop(1) shouldEqual Seq(hello, lastChunk, MessageEnd)
                }
            }
          "and parse a pipelined request without Connection: close" in new Test {
            val result = outputs(Seq(head.replace("Connection: close\r\n", "") + "5\r\nhello\r\n0\r\n\r\n" + pipelined))
            result.count(_.isInstanceOf[RequestStart]) shouldEqual 2
          }
        }

        "enforce max-chunk-size exactly" - {
          trait SmallChunkTest extends Test {
            override protected def parserSettings: ParserSettings = super.parserSettings.withMaxChunkSize(10)
          }
          val data = "0123456789"
          val error = EntityStreamError(ErrorInfo("HTTP chunk size exceeds the configured limit of 10 bytes"))
          "accepts a chunk of max-chunk-size" in new SmallChunkTest {
            entityOutputs(Seq(rawStart + s"a\r\n$data\r\n0\r\n\r\n")) shouldEqual
              Seq(EntityChunk(Chunk(ByteString(data))), EntityChunk(LastChunk), MessageEnd)
          }
          "accepts a chunk of max-chunk-size byte by byte" in new SmallChunkTest {
            entityOutputs(rawStart +: s"a\r\n$data\r\n0\r\n\r\n".map(_.toString)) shouldEqual
              Seq(EntityChunk(Chunk(ByteString(data))), EntityChunk(LastChunk), MessageEnd)
          }
          "rejects a chunk of max-chunk-size + 1" in new SmallChunkTest {
            entityOutputs(Seq(rawStart + s"b\r\n${data}a\r\n0\r\n\r\n")) shouldEqual Seq(error)
          }
          "rejects a chunk of max-chunk-size + 1 byte by byte" in new SmallChunkTest {
            entityOutputs(rawStart +: s"b\r\n${data}a\r\n0\r\n\r\n".map(_.toString)) shouldEqual Seq(error)
          }
        }

        "not copy chunk data for every piece of a chunked body" in new Test {
          val chunkSize = 65000
          val chunk = "%x\r\n".format(chunkSize) + "x".repeat(chunkSize) + "\r\n"
          val input = ByteString(rawStart + chunk.repeat(4) + "0\r\n\r\n")
          // Separate arrays, so the parser sees a chain of fragments as real reads produce.
          val pieces = input.grouped(8).map(piece => ByteString.fromArray(piece.toArray)).toVector
          val (allocated, messageEnds) = feedAndMeasure(pieces)
          messageEnds shouldEqual 1
          info(s"allocated $allocated bytes")
          // Copying the buffered chunk data on every piece would allocate more than a gigabyte.
          allocated should be < 64L * 1024 * 1024
        }

        "parse the input that follows a chunk that was read in many pieces like input read at once" - {
          val plainStart = "PATCH /data HTTP/1.1\r\nTransfer-Encoding: chunked\r\nHost: ping\r\n\r\n"
          val chunkData = "0123456789abcdef".repeat(1024)
          // Chunks of varying size and content, so a wrong offset after the large chunk changes the output.
          val smallChunks = (0 until 150).map { i =>
            val length = i % 7 + 1
            length.toHexString + "\r\n" + (i until i + length).map(n => ('a' + n % 26).toChar).mkString + "\r\n"
          }.mkString
          val nextRequest = "POST /next HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n"
          val closeStart = plainStart.replace("Host: ping", "Host: ping\r\nConnection: close")

          def comparable(output: RequestOutput): Any = output match {
            case RequestStart(method, uri, protocol, _, headers, _, expect100Continue, closeRequested) =>
              (method, uri, protocol, headers, expect100Continue, closeRequested)
            case other => other
          }

          // (name, start of the request, reads after the data of the large chunk, expected number of MessageEnds)
          Seq(
            ("many small chunks and the last chunk in one read", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n"), 1),
            ("many small chunks and the last chunk with an extension and trailers", plainStart, Seq("\r\n" + smallChunks + "0;e=1\r\nFoo: bar\r\nBaz: 1\r\n\r\n"), 1),
            ("many small chunks in several reads", plainStart, Seq("\r\n" + smallChunks.take(100), smallChunks.drop(100) + "0\r\n\r\n"), 1),
            ("the large chunk ending exactly at the end of a read", plainStart, Seq("\r\n", smallChunks + "0\r\n\r\n"), 1),
            ("the large chunk ending exactly at the end of a read followed by the last chunk", plainStart, Seq("\r\n", "0\r\n\r\n"), 1),
            ("the terminator CR and LF in separate reads", plainStart, Seq("\r", "\n" + smallChunks + "0\r\n\r\n"), 1),
            ("the terminator CR and LF in separate reads followed by the last chunk", plainStart, Seq("\r", "\n", "0\r\n\r\n"), 1),
            ("a pipelined request after the last chunk", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n" + nextRequest), 2),
            ("a pipelined request after trailers", plainStart, Seq("\r\n" + smallChunks + "0\r\nFoo: bar\r\n\r\n" + nextRequest), 2),
            ("a pipelined request in a read after the last chunk", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n", nextRequest), 2),
            ("a pipelined request after the terminator in a read of its own", plainStart, Seq("\r\n", "0\r\n\r\n" + nextRequest), 2),
            ("bytes after the last chunk of a request with Connection: close", closeStart, Seq("\r\n" + smallChunks + "0\r\n\r\n" + nextRequest), 1),
            ("bytes after trailers of a request with Connection: close", closeStart, Seq("\r\n" + smallChunks + "0\r\nFoo: bar\r\n\r\n" + nextRequest), 1),
            ("an illegal terminator after small chunks", plainStart, Seq("\r\n" + smallChunks + "1\r\nxy\r\n0\r\n\r\n"), 0),
            ("an illegal chunk size after small chunks", plainStart, Seq("\r\n" + smallChunks + "g\r\n0\r\n\r\n"), 0),
            ("input that ends inside a small chunk", plainStart, Seq("\r\n" + smallChunks + "3\r\nab"), 0)).foreach {
              case (name, start, rest, messageEnds) =>
                s"with $name" in new Test {
                  val chunkInput = "4000\r\n" + chunkData
                  val whole = outputs(Seq(start + chunkInput + rest.mkString))
                  val pieces = outputs(start +: chunkInput.map(_.toString) ++: rest)
                  whole.count(_ == MessageEnd) shouldEqual messageEnds
                  whole.collect { case EntityChunk(Chunk(data, _)) => data.length }.head shouldEqual chunkData.length
                  // the small chunks must be parsed even where the input ends with an error
                  if (rest.mkString.contains(smallChunks)) whole.count(_.isInstanceOf[EntityChunk]) should be > 150
                  pieces.map(comparable) shouldEqual whole.map(comparable)
                }
            }
        }

        "not parse a long chunk extension again for every read of the chunk data" in new Test {
          val chunkSize = 16 * 1024
          val extension = "a".repeat(255)
          val input = ByteString(rawStart + "%x;%s\r\n".format(chunkSize, extension) + "x".repeat(chunkSize) + "\r\n0\r\n\r\n")
          val pieces = input.map(b => ByteString.fromArray(Array(b))).toVector
          // The first run warms up the JVM and the stream machinery, so that only the second is measured.
          feedAndMeasure(pieces)
          val (allocated, messageEnds) = feedAndMeasure(pieces)
          messageEnds shouldEqual 1
          info(s"allocated $allocated bytes")
          allocated should be < AllocationBound
        }
      }
    }

    "properly parse a chunked transfer encoding request" in new Test {
      """PATCH /data HTTP/1.1
        |Transfer-Encoding: chunked
        |Content-Type: application/pdf
        |Host: ping
        |
        |""" + crlf("0\n\n") should parseTo(HttpRequest(PATCH, "/data", List(Host("ping")), HttpEntity.Chunked(`application/pdf`, source(LastChunk))))
      closeAfterResponseCompletion shouldEqual Seq(false)
    }

    "support `rawRequestUriHeader` setting" in new Test {
      override protected def newParser: HttpRequestParser =
        new HttpRequestParser(parserSettings, websocketSettings, rawRequestUriHeader = true, headerParser = HttpHeaderParser(parserSettings, system.log))

      """GET /f%6f%6fbar?q=b%61z HTTP/1.1
        |Host: ping
        |Content-Type: application/pdf
        |
        |""" should parseTo(
        HttpRequest(
          GET,
          "/foobar?q=b%61z",
          List(
            `Raw-Request-URI`("/f%6f%6fbar?q=b%61z"),
            Host("ping")),
          HttpEntity.empty(`application/pdf`)))
    }

    "support custom media type parsing" in new Test {
      val `application/custom`: WithFixedCharset =
        MediaType.customWithFixedCharset("application", "custom", HttpCharsets.`UTF-8`)

      val `APPLICATION/CuStOm+JsOn`: WithFixedCharset =
        MediaType.customWithFixedCharset("APPLICATION", "CuStOm+JsOn", HttpCharsets.`UTF-8`)

      override protected def parserSettings: ParserSettings =
        super.parserSettings.withCustomMediaTypes(`application/custom`, `APPLICATION/CuStOm+JsOn`)

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/custom
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`application/custom`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/custom+json
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`APPLICATION/CuStOm+JsOn`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: APPLICATION/CUSTOM+JSON
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity.empty(`APPLICATION/CuStOm+JsOn`)))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: application/json
        |Content-Length: 3
        |
        |123""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity(ContentTypes.`application/json`, "123")))

      """POST / HTTP/1.1
        |Host: ping
        |Content-Type: text/plain; charset=UTF-8
        |Content-Length: 8
        |
        |abcdefgh""" should parseTo(
        HttpRequest(
          POST,
          "/",
          List(Host("ping")),
          HttpEntity(ContentTypes.`text/plain(UTF-8)`, "abcdefgh")))
    }

    "support custom media types that override existing media types" in new Test {
      // Override the application/json media type and give it an open instead of fixed charset.
      // This allows us to support various third-party agents which use an explicit charset.
      val openJson: WithOpenCharset =
        MediaType.customWithOpenCharset("application", "json")

      override protected def parserSettings: ParserSettings =
        super.parserSettings.withCustomMediaTypes(openJson).withMaxHeaderValueLength(64)

      """POST /abc HTTP/1.1
        |Host: ping
        |Content-Type: application/json
        |Content-Length: 0
        |
        |""" should parseTo(
        HttpRequest(
          POST,
          "/abc",
          List(Host("ping")),
          HttpEntity.empty(ContentType.WithMissingCharset(openJson))))

      """POST /def HTTP/1.1
        |Host: ping
        |Content-Type: application/json; charset=utf-8
        |Content-Length: 3
        |
        |123""" should parseTo(
        HttpRequest(
          POST,
          "/def",
          List(Host("ping")),
          HttpEntity(ContentType(openJson, HttpCharsets.`UTF-8`), "123")))

      """POST /ghi HTTP/1.1
        |Host: ping
        |Content-Type: application/json; charset=us-ascii
        |Content-Length: 8
        |
        |abcdefgh""" should parseTo(
        HttpRequest(
          POST,
          "/ghi",
          List(Host("ping")),
          HttpEntity(ContentType(openJson, HttpCharsets.`US-ASCII`), "abcdefgh")))
    }

    "reject a message chunk with" - {
      val start =
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Host: ping
          |
          |"""
      val baseRequest = HttpRequest(PATCH, "/data", List(Connection("lalelu"), Host("ping")),
        HttpEntity.Chunked(`application/octet-stream`, source()))

      "an illegal char after chunk size" in new Test {
        Seq(
          start,
          """15_;
            |""") should generalMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo("Illegal character '_' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an illegal char in chunk size" in new Test {
        Seq(start, "bla") should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("Illegal character 'l' in chunk start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "too-long chunk extension" in new Test {
        Seq(start, "3;" + ("x" * 257)) should generalMultiParseTo(
          Right(baseRequest),
          Left(EntityStreamError(ErrorInfo("HTTP chunk extension length exceeds configured limit of 256 characters"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      def rejected(group: String)(cases: (String, String, String)*): Unit =
        group - {
          cases.foreach {
            case (name, body, expectedError) =>
              name in new Test {
                Seq(rawStart + body) should rawEntityStreamError(expectedError)
              }
              s"$name (byte by byte)" in new Test {
                (rawStart + body).map(_.toString).toSeq should rawEntityStreamError(expectedError)
              }
          }
        }

      rejected("a bare LF in chunk framing")(
        ("after chunk size", "5\nhello\r\n0\r\n\r\n", "bare LF after chunk size"),
        ("after chunk data", "5\r\nhello\n0\r\n\r\n", "bare LF after chunk data"),
        ("after extensions", "5;a=b\nhello\r\n0\r\n\r\n", "bare LF after chunk extensions"),
        ("after last chunk size", "0\n\r\n", "bare LF after chunk size"),
        ("ending the chunk trailer", "0\r\n\n", "bare LF in chunk trailer"),
        ("ending a chunk trailer with headers", "0\r\nFoo: bar\r\n\n", "bare LF in chunk trailer"),
        ("after a chunk trailer header", "0\r\nFoo: bar\n\r\n", "bare LF in chunk trailer"),
        ("before a folded chunk trailer line", "0\r\nFoo: a\n b\r\n\r\n", "bare LF in chunk trailer"),
        ("in a later line of a folded chunk trailer", "0\r\nFoo: a\r\n b\n c\r\n\r\n", "bare LF in chunk trailer"),
        ("before a folded chunk trailer line with a tab", "0\r\nFoo: a\n\tb\r\n\r\n", "bare LF in chunk trailer"))

      rejected("an illegal chunk size line")(
        ("whitespace between size digits", "1 0\r\n0123456789abcdef\r\n0\r\n\r\n", "Illegal character '0' in chunk start"),
        ("leading whitespace", " 5\r\nhello\r\n0\r\n\r\n", "Illegal character ' ' in chunk start"),
        ("whitespace between digits and non-digit", "a b\r\n", "Illegal character 'b' in chunk start"),
        ("empty size line", "\r\nhello\r\n0\r\n\r\n", "Illegal character '\\r' in chunk start"),
        ("extension without size", ";a=b\r\nhello\r\n0\r\n\r\n", "Illegal character ';' in chunk start"),
        ("too many leading zeros", "0".repeat(300) + "5\r\nhello\r\n0\r\n\r\n", "HTTP chunk size line exceeds the limit of 256 characters"),
        ("too much whitespace after the size", "5" + " ".repeat(300) + "\r\nhello\r\n0\r\n\r\n", "HTTP chunk size line exceeds the limit of 256 characters"),
        ("too many zeros in the last chunk size", "0".repeat(300) + "\r\n\r\n", "HTTP chunk size line exceeds the limit of 256 characters"))

      "a chunk size line at the limit" - {
        val max = 256
        Seq(
          "leading zeros" -> (("0".repeat(max - 1) + "5", "0".repeat(max) + "5")),
          "whitespace after the size" -> (("5" + " ".repeat(max - 1), "5" + " ".repeat(max))),
          "an extension after the size" -> (("0".repeat(max - 1) + "5;a=b", "0".repeat(max) + "5;a=b"))).foreach {
            case (name, (ok, tooLong)) =>
              s"accepts $name up to $max characters" in new Test {
                Seq(rawStart + ok + "\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
              }
              s"accepts $name up to $max characters (byte by byte)" in new Test {
                (rawStart + ok + "\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq should rawEntityNotFailing
              }
              s"rejects $name beyond $max characters" in new Test {
                Seq(rawStart + tooLong + "\r\nhello\r\n0\r\n\r\n") should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
              }
              s"rejects $name beyond $max characters (byte by byte)" in new Test {
                (rawStart + tooLong + "\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
              }
          }
        "applies the limit to every chunk size line" - {
          val firstChunk = "3\r\nabc\r\n"
          "accepts 256 characters after a previous chunk" in new Test {
            assertNoError(Seq(rawStart + firstChunk + "0".repeat(max - 1) + "5\r\nhello\r\n0\r\n\r\n"))
            assertNoError((rawStart + firstChunk + "0".repeat(max - 1) + "5\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq)
          }
          "rejects 257 characters after a previous chunk" in new Test {
            Seq(rawStart + firstChunk + "0".repeat(max) + "5\r\nhello\r\n0\r\n\r\n") should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
            (rawStart + firstChunk + "0".repeat(max) + "5\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
          }
        }
        "accepts a last chunk size line of 256 characters" in new Test {
          assertNoError(Seq(rawStart + "0".repeat(max) + "\r\n\r\n"))
          assertNoError((rawStart + "0".repeat(max) + "\r\n\r\n").map(_.toString).toSeq)
        }
        "rejects a last chunk size line of 257 characters" in new Test {
          Seq(rawStart + "0".repeat(max + 1) + "\r\n\r\n") should rawEntityStreamError("chunk size line exceeds the limit of 256 characters")
          (rawStart + "0".repeat(max + 1) + "\r\n\r\n").map(_.toString).toSeq should rawEntityStreamError("chunk size line exceeds the limit of 256 characters")
        }
        "rejects an over-long size line before the line end arrives" in new Test {
          val input = rawStart + "0".repeat(max + 1)
          Seq(input) should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
          input.map(_.toString).toSeq should rawEntityStreamError(s"HTTP chunk size line exceeds the limit of $max characters")
        }
        "does not fail before the limit while the line end is missing" in new Test {
          val partial = rawStart + "0".repeat(max)
          // only the truncation error from the closed input, not a limit error
          Seq(partial) shouldNot rawEntityStreamError("exceeds configured limit")
          partial.map(_.toString).toSeq shouldNot rawEntityStreamError("exceeds configured limit")
        }
        "applies the extension limit separately from the size line" in new Test {
          Seq(rawStart + "5;" + "x".repeat(max) + "\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
          Seq(rawStart + "0".repeat(max - 1) + "5;" + "x".repeat(max) + "\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
        }
      }

      "a small max-chunk-ext-length" - {
        trait SmallExtTest extends Test {
          override protected def parserSettings: ParserSettings = super.parserSettings.withMaxChunkExtLength(1)
        }
        "accepts well-formed size lines" in new SmallExtTest {
          Seq(rawStart + "5\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
          Seq(rawStart + "0000000005\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
          (rawStart + "0000000005\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq should rawEntityNotFailing
          assertNoError(Seq(rawStart + "10\r\n0123456789abcdef\r\n0\r\n\r\n"))
        }
        "rejects a size line beyond the floor of 16 characters" in new SmallExtTest {
          Seq(rawStart + "0".repeat(16) + "5\r\nhello\r\n0\r\n\r\n") should rawEntityStreamError("HTTP chunk size line exceeds the limit of 16 characters")
          Seq(rawStart + "5" + " ".repeat(16) + "\r\nhello\r\n0\r\n\r\n") should rawEntityStreamError("HTTP chunk size line exceeds the limit of 16 characters")
        }
        "accepts a size line of exactly 16 characters" in new SmallExtTest {
          Seq(rawStart + "0".repeat(15) + "5\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
        }
      }

      rejected("a malformed chunk extension")(
        ("unterminated quoted string", "5;a=\"unterminated\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("bare CR in extension", "5;a=b\rc\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("bare CR followed by another extension", "5;a=b\r;c=d\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("control character", "5;a=\u0001\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("missing name", "5;=b\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("illegal name character", "5;a b=c\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("empty value", "5;a=\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("empty extension", "5;\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("trailing semicolon", "5;a;\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("data after closing quote", "5;a=\"b\"c\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("control character in quoted string", "5;a=\"x\u0001\"\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("CR in quoted pair", "5;a=\"\\\r\"\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("equals sign inside token value", "5;a=b=c\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("second equals sign after quoted value", "5;a=\"b\" =c\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("whitespace only after semicolon", "5;  \r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("token after whitespace in value", "5;a=b c\r\nhello\r\n0\r\n\r\n", "in chunk extension"),
        ("DEL in quoted string", "5;a=\"x\u007f\"\r\nhello\r\n0\r\n\r\n", "in chunk extension"))

      "a well-formed chunk extension" - {
        Seq(
          "plain" -> "a=b",
          "name only" -> "a",
          "several" -> "a=b;c;d=\"e\"",
          "whitespace around separators" -> "a = b",
          "empty quoted string" -> "a=\"\"",
          "quoted string with escapes and semicolon" -> "a=\"x y\\\"z;\"",
          "obs-text in quoted string" -> "a=\"\u00e9\"",
          "whitespace after semicolon" -> " a=b",
          "whitespace after token value before next extension" -> "a=b ;c=d",
          "trailing whitespace after token value" -> "a=b ",
          "whitespace after quoted value" -> "a=\"q\" ;c",
          "tab in quoted string" -> "a=\"x\ty\"").foreach {
            case (name, extension) =>
              name in new Test {
                val body = s"5;$extension\r\nhello\r\n0\r\n\r\n"
                Seq(rawStart + body) should rawEntityNotFailing
              }
              s"$name (byte by byte)" in new Test {
                (rawStart + s"5;$extension\r\nhello\r\n0\r\n\r\n").map(_.toString).toSeq should rawEntityNotFailing
              }
          }
        "leading zeros in chunk size" in new Test {
          Seq(rawStart + "0".repeat(100) + "5\r\nhello\r\n0\r\n\r\n") should rawEntityNotFailing
        }
        "whitespace after chunk size" in new Test {
          Seq(rawStart + "5 \r\nhello\r\n0 ;a=b\r\n\r\n") should rawEntityNotFailing
        }
      }

      "too-large chunk size" in new Test {
        Seq(
          start,
          """1a2b3c4d5e
            |""") should generalMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo("HTTP chunk size exceeds the configured limit of 1048576 bytes"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an illegal chunk termination" in new Test {
        Seq(
          start,
          crlf("""3
            |abcde""")) should generalMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo("Illegal chunk termination"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "an illegal header in the trailer" in new Test {
        Seq(
          start,
          "0\r\nF@oo: pip") should generalMultiParseTo(
            Right(baseRequest),
            Left(EntityStreamError(ErrorInfo("Illegal character '@' in header name"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "reject a request with" - {
      "an illegal HTTP method" in new Test {
        "get " should parseToError(NotImplemented, ErrorInfo("Unsupported HTTP method", "get"))
        "GETX " should parseToError(NotImplemented, ErrorInfo("Unsupported HTTP method", "GETX"))
      }

      "a too long HTTP method" in new Test {
        "ABCDEFGHIJKLMNOPQ " should
          parseToError(
            BadRequest,
            ErrorInfo(
              "Unsupported HTTP method",
              "HTTP method too long (started with 'ABCDEFGHIJKLMNOP'). Increase `akka.http.server.parsing.max-method-length` to support HTTP methods with more characters."))
      }

      "two Content-Length headers" in new Test {
        """GET / HTTP/1.1
          |Content-Length: 3
          |Content-Length: 4
          |
          |foo""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message must not contain more than one Content-Length header"))
      }

      "two Host headers" in new Test {
        """GET / HTTP/1.1
          |Host: api.example.com
          |Host: akka.io
          |
          |foo""" should parseToError(
          BadRequest,
          ErrorInfo("HTTP message must not contain more than one Host header"))
      }

      "a too-long URI" in new Test {
        "GET /2345678901234567890123456789012345678901 HTTP/1.1" should parseToError(
          UriTooLong,
          ErrorInfo("URI length exceeds the configured limit of 40 characters"))
      }

      "more header lines than max-header-count" - {
        val max = ParserSettings(system).maxHeaderCount
        def tooMany = ErrorInfo(s"HTTP message contains more than the configured limit of $max headers")
        def request(headerLine: String, count: Int) =
          "GET / HTTP/1.1\nHost: x\n" + (headerLine + "\n").repeat(count) + "\n"

        "repeated identical Content-Length headers" in new Test {
          request("Content-Length: 0", max + 1) should parseToError(BadRequest, tooMany)
        }
        "repeated identical Content-Type headers" in new Test {
          request("Content-Type: text/plain", max + 1) should parseToError(BadRequest, tooMany)
        }
        "repeated Connection headers" in new Test {
          request("Connection: keep-alive", max + 1) should parseToError(BadRequest, tooMany)
        }
        "repeated other headers" in new Test {
          request("X-Foo: bar", max + 1) should parseToError(BadRequest, tooMany)
        }
        "a large number of repeated Content-Length headers" in new Test {
          request("Content-Length: 0", 10000) should parseToError(BadRequest, tooMany)
        }
        "exactly max-header-count header lines including Host, with repeated Content-Length" in new Test {
          request("Content-Length: 0", max - 1) should parseToError(BadRequest, tooMany)
        }
        "exactly max-header-count header lines including Host, with repeated Content-Type" in new Test {
          request("Content-Type: text/plain", max - 1) should parseToError(BadRequest, tooMany)
        }
        "exactly max-header-count header lines including Host, with repeated Connection" in new Test {
          request("Connection: keep-alive", max - 1) should parseToError(BadRequest, tooMany)
        }
        "still accepts max-header-count - 1 headers" in new Test {
          request("X-Foo: bar", max - 2) should parseTo(
            HttpRequest(headers = Host("x") :: List.fill(max - 2)(RawHeader("X-Foo", "bar"))))
        }
        "still accepts max-header-count - 1 identical Content-Length headers" in new Test {
          request("Content-Length: 0", max - 2) should parseTo(HttpRequest(headers = List(Host("x"))))
        }
        "still accepts max-header-count - 1 identical Content-Type headers" in new Test {
          request("Content-Type: text/plain; charset=UTF-8", max - 2) should parseTo(
            HttpRequest(headers = List(Host("x")), entity = HttpEntity.empty(`text/plain(UTF-8)`)))
        }
        "still accepts max-header-count - 1 Connection headers" in new Test {
          request("Connection: keep-alive", max - 2) should parseTo(
            HttpRequest(headers = List(Host("x"), Connection("keep-alive"))))
        }
      }

      "HTTP version 1.2" in new Test {
        """GET / HTTP/1.2
          |""" should parseToError(
          HttpVersionNotSupported,
          ErrorInfo("The server does not support the HTTP protocol version used in the request."))
      }

      "with an illegal char in a header name" in new Test {
        """GET / HTTP/1.1
          |User@Agent: curl/7.19.7""" should parseToError(BadRequest, ErrorInfo("Illegal character '@' in header name"))
      }

      "with illegal characters in a header value in the warn and ignore modes" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); (v, expected) <- Seq("foo\rbar" -> "foo bar", "a\u0000b" -> "a b", "foo\tba\rr" -> "foo ba r", "a\rb\u00E9" -> "a b\u00E9", "foo\u0001bar" -> "foo bar", "foo\u007Fbar" -> "foo bar", "foo\u0080bar" -> "foo bar"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            withClue(s"mode $m split=$split value $v: ") {
              firstOutput(s"GET / HTTP/1.1${newLine}X-A: $v${newLine}X-A: $v${newLine}X-B: b${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
                case RequestStart(_, _, _, _, hs, _, _, _) if hs.map(h => h.name -> h.value) == List("X-A" -> expected, "X-A" -> expected, "X-B" -> "b", "Host" -> "x") =>
              }
            }
          }
      }

      "with an illegal character inside a framing header value in the warn and ignore modes" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); c <- Seq("\r", "\u0000", "\u0001", "\u007F"); (h, summary) <- Seq(s"Transfer-Encoding: chun${c}ked" -> "Illegal Transfer-Encoding header", s"Content-Length: 1${c}0" -> "Illegal `Content-Length` header value"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            withClue(s"mode $m split=$split char ${c.head.toInt} $summary: ") {
              firstOutput(s"POST / HTTP/1.1${newLine}Host: x${newLine}$h${newLine}${newLine}0${newLine}${newLine}", split) should matchPattern {
                case MessageStartError(BadRequest, ErrorInfo(`summary`, _)) =>
              }
            }
          }
      }

      "with a LF instead of the space before the HTTP version" in new Test {
        for (target <- Seq("/a", "/"); split <- Seq(false, true))
          withClue(s"target $target split=$split: ") {
            firstOutput(s"GET $target\nHTTP/1.1${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(HttpVersionNotSupported, _) =>
            }
          }
      }

      "with a bare CR or a tab instead of the space before the HTTP version" in new Test {
        for (sep <- Seq("\r", "\t"); target <- Seq("/a", "/"); split <- Seq(false, true))
          withClue(s"sep ${sep.head.toInt} target $target split=$split: ") {
            firstOutput(s"GET $target${sep}HTTP/1.1${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(BadRequest, _) =>
            }
          }
      }

      "with a NUL byte in a header name in every name mode" in {
        import ParserSettings.IllegalResponseHeaderNameProcessingMode.{ Error, Ignore, Warn }
        for (m <- Seq(Error, Warn, Ignore); h <- Seq("\u0000:", "\u0000: v", "X-\u0000A: v"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderNameProcessingMode(m)
            withClue(s"mode $m header ${h.replace("\u0000", "<NUL>")} split=$split: ") {
              firstOutput(s"GET / HTTP/1.1${newLine}$h${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
                case MessageStartError(BadRequest, ErrorInfo(summary, _)) if summary.contains("Illegal character") =>
              }
            }
          }
      }

      "with whitespace between a header name and the colon in every name mode" in {
        import ParserSettings.IllegalResponseHeaderNameProcessingMode.{ Error, Ignore, Warn }
        for (m <- Seq(Error, Warn, Ignore); h <- Seq("Content-Length : 5", "Content-Length\t: 5", "Transfer-Encoding : chunked", "X-A : v"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderNameProcessingMode(m)
            withClue(s"mode $m header ${h.replace("\t", "<TAB>")} split=$split: ") {
              firstOutput(s"POST / HTTP/1.1${newLine}Host: x${newLine}$h${newLine}${newLine}hello", split) should matchPattern {
                case MessageStartError(BadRequest, ErrorInfo(summary, _)) if summary.contains("in header name") =>
              }
            }
          }
      }

      "with a bare CR in a header value in the error mode" in new Test {
        for (name <- Seq("X-A", "Content-Type", "Content-Length"); v <- Seq("v\rContent-Length: 5", "5\rX: y", "\rX: y"); split <- Seq(false, true))
          withClue(s"header $name value ${v.replace("\r", "<CR>")} split=$split: ") {
            firstOutput(s"GET / HTTP/1.1${newLine}$name: $v${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(BadRequest, _) =>
            }
          }
      }

      "with a request line without a version" in new Test {
        for (split <- Seq(false, true))
          withClue(s"split=$split: ") {
            firstOutput(s"GET /${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(HttpVersionNotSupported, _) =>
            }
          }
      }

      "with a NUL byte in a header value in the warn mode, followed by a second message" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); name <- Seq("X-A", "Content-Type"))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            val msg = s"GET / HTTP/1.1${newLine}$name: a\u0000b${newLine}Host: x${newLine}${newLine}"
            val next = s"GET / HTTP/1.1${newLine}$name: ab${newLine}Host: y${newLine}${newLine}"
            withClue(s"mode $m header $name: ") {
              val out = Source(List(msg, next, msg, next).map(m => SessionBytes(TLSPlacebo.dummySession, ByteString(m.getBytes("ISO-8859-1")))))
                .via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)
              out.collect { case r: RequestStart => r.headers.last.value } shouldEqual Seq("x", "y", "x", "y")
            }
          }
      }

      "with a bare CR or a tab in the request target" in new Test {
        for (bad <- Seq("/a\rb", "/a\tb"); split <- Seq(false, true))
          withClue(s"target ${bad.map(c => c.toInt)} split=$split: ") {
            firstOutput(s"GET $bad HTTP/1.1${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(BadRequest, _) =>
            }
          }
      }

      "with a request line ending in CRLF or LF after the HTTP version" in new Test {
        for (nl <- Seq("\r\n", "\n"); split <- Seq(false, true))
          firstOutput(s"GET /a HTTP/1.1${nl}Host: x${nl}${nl}", split) should matchPattern {
            case RequestStart(_, _, _, _, _, _, _, _) =>
          }
      }

      "with a DEL or NUL character in a header value" in new Test {
        "GET / HTTP/1.1\r\nX-Fancy: foo\u007Fbar\r\n\r\n" should parseToError(BadRequest, ErrorInfo("Illegal character '\\u007f' in header value"))
        "GET / HTTP/1.1\r\nX-Fancy: foo\u0000bar\r\n\r\n" should parseToError(BadRequest, ErrorInfo("Illegal character '\\u0000' in header value"))
      }

      "with a UTF-8 lead byte without continuation bytes in a header value" in new Test {
        for (split <- Seq(false, true); v <- Seq("a\u00C3", "a\u00C0", "a\u00C1", "a\u00F5", "a\u00E2", "a\u00E2\u0082", "a\u00E9 b"))
          withClue(s"split=$split value ${v.map(c => f"${c.toInt}%02x").mkString(" ")}: ") {
            firstOutput(s"GET / HTTP/1.1${newLine}X-A: $v${newLine}X-B: b${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
              case RequestStart(_, _, _, _, hs, _, _, _) if hs.map(_.name) == List("X-A", "X-B", "Host") && hs(1).value == "b" =>
            }
          }
      }

      "with DEL after a UTF-8 lead byte in a header value" in new Test {
        for (split <- Seq(false, true); v <- Seq("a\u00C3\u007Fb", "a\u00E2\u0082\u007Fb"))
          firstOutput(s"GET / HTTP/1.1${newLine}X-A: $v${newLine}X-B: b${newLine}${newLine}", split) should matchPattern {
            case MessageStartError(BadRequest, ErrorInfo(summary, _)) if summary.startsWith("Illegal character") =>
          }
      }

      "with a valid multi-byte UTF-8 sequence in a header value" in new Test {
        for (split <- Seq(false, true))
          firstOutput(s"GET / HTTP/1.1${newLine}X-A: \u00C3\u00A9 \u00E2\u0082\u00AC \u00F0\u009F\u0098\u0080${newLine}X-B: b${newLine}Host: x${newLine}${newLine}", split) should matchPattern {
            case RequestStart(_, _, _, _, hs, _, _, _) if hs.map(h => h.name -> h.value) == List("X-A" -> "\u00E9 \u20AC \uD83D\uDE00", "X-B" -> "b", "Host" -> "x") =>
          }
      }

      "with a too-long header name" in new Test {
        """|GET / HTTP/1.1
          |UserxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxAgent: curl/7.19.7""" should parseToError(
          RequestHeaderFieldsTooLarge, ErrorInfo("HTTP header name exceeds the configured limit of 64 characters"))
      }

      "with a too-long header-value" in new Test {
        """|GET / HTTP/1.1
          |Fancy: 123456789012345678901234567890123""" should parseToError(
          RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with a Content-Length header value exceeding max-header-value-length" in new Test {
        ("GET / HTTP/1.1\r\nHost: x\r\nContent-Length: " + "0".repeat(40) + "5\r\n\r\nhello") should parseToError(
          RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
      }

      "with a Content-Length header value exactly at max-header-value-length" - {
        val atLimit = "GET / HTTP/1.1\r\nHost: x\r\nContent-Length: " + "0".repeat(31) + "5\r\n\r\nhello"
        "whole" in new Test {
          multiParse(newParser)(Seq(atLimit)).map(_.isRight) shouldEqual Seq(true)
        }
        "byte by byte" in new Test {
          multiParse(newParser)(atLimit.map(_.toString).toSeq).map(_.isRight) shouldEqual Seq(true)
        }
        "one character more is rejected" in new Test {
          ("GET / HTTP/1.1\r\nHost: x\r\nContent-Length: " + "0".repeat(32) + "5\r\n\r\nhello") should parseToError(
            RequestHeaderFieldsTooLarge,
            ErrorInfo("HTTP header value exceeds the configured limit of 32 characters"))
        }
      }

      "with a Content-Length header value of leading zeros delivered byte by byte" in new Test {
        val input = ("GET / HTTP/1.1\r\nHost: x\r\nContent-Length: " + "0".repeat(40) + "5\r\n\r\nhello").map(_.toString).toSeq
        multiParse(newParser)(input).collectFirst { case Left(MessageStartError(status, info)) => (status, info) } shouldEqual
          Some((RequestHeaderFieldsTooLarge, ErrorInfo("HTTP header value exceeds the configured limit of 32 characters")))
      }

      "with an invalid Content-Length header value" in new Test {
        """GET / HTTP/1.0
          |Content-Length: 1.5
          |
          |abc""" should parseToError(BadRequest, ErrorInfo("Illegal `Content-Length` header value"))
      }

      "with Content-Length > Long.MaxSize" in new Test {
        // content-length = (Long.MaxValue + 1) * 10, which is 0 when calculated overflow
        """PUT /resource/yes HTTP/1.1
          |Content-length: 92233720368547758080
          |Host: x
          |
          |""" should parseToError(400: StatusCode, ErrorInfo("`Content-Length` header value must not exceed 63-bit integer range"))
      }

      "with Content-Length wrapping a full 64-bit range" in new Test {
        // content-length = 2^64 + 4, which is 4 when calculated overflow
        """PUT /resource/yes HTTP/1.1
          |Content-length: 18446744073709551620
          |Host: x
          |
          |abcd""" should parseToError(400: StatusCode, ErrorInfo("`Content-Length` header value must not exceed 63-bit integer range"))
      }

      "with several conflicting `Content-Type` headers" in new Test {
        """GET /data HTTP/1.1
          |Host: x
          |Content-Type: application/pdf
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseToError(400: StatusCode, ErrorInfo("HTTP message must not contain more than one Content-Type header"))
      }

      "with an illegal entity using CONNECT" in new Test {
        """CONNECT /resource/yes HTTP/1.1
          |Transfer-Encoding: chunked
          |Host: x
          |
          |""" should parseToError(422: StatusCode, ErrorInfo("CONNECT requests must not have an entity"))
      }
      "with an illegal entity using HEAD" in new Test {
        """HEAD /resource/yes HTTP/1.1
          |Content-length: 3
          |Host: x
          |
          |foo""" should parseToError(422: StatusCode, ErrorInfo("HEAD requests must not have an entity"))
      }
      "with an illegal entity using TRACE" in new Test {
        """TRACE /resource/yes HTTP/1.1
          |Transfer-Encoding: chunked
          |Host: x
          |
          |""" should parseToError(422: StatusCode, ErrorInfo("TRACE requests must not have an entity"))
      }

      "a request with an unsupported transfer encoding" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Unsupported Transfer-Encoding 'fancy'"))
      }

      "a chunked request with additional transfer encodings" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: fancy, chunked
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a chunked request with additional transfer encodings after chunked in multiple headers" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Transfer-Encoding: fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a chunked request with additional transfer encodings after chunked in one header" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked, fancy
          |Content-Type: application/pdf
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported"))
      }

      "a malformed Transfer-Encoding header is rejected instead of framing by Content-Length" - {
        Seq("chunked,", ", chunked", "chunked,,", "chunked;q=1", "chunked ;x=y", "chunked chunked", "\"chunked\"", "chunked, \u00e9").foreach { value =>
          s"[$value]" in new Test {
            Seq(s"PATCH /data HTTP/1.1\r\nHost: ping\r\nTransfer-Encoding: $value\r\nContent-Length: 5\r\n\r\nhello") should
              rawMessageStartError(BadRequest)
          }
        }
      }

      "Content-Length with interior whitespace or no digits" - {
        Seq("42 42", "4\t2", "", " ", "+5", "-5").foreach { value =>
          s"[$value]" in new Test {
            Seq(s"PUT /data HTTP/1.1\r\nHost: ping\r\nContent-Length:$value\r\n\r\nhello") should
              rawMessageStartError(BadRequest)
          }
        }
      }

      "a bare CR at the start of a header line (rejected, not folded into the header name)" in new Test {
        "POST /hdr HTTP/1.1\r\nHost: x\r\n\rContent-Length: 34\r\n\r\n" should parseToError(
          BadRequest, ErrorInfo("Illegal character '\\r' in header name"))
      }

      "a bare CR at the start of a header line after a line ended by a bare LF" in new Test {
        Seq("POST /hdr HTTP/1.1\nHost: x\n\rContent-Length: 34\n\n") should generalRawMultiParseTo(
          Left(MessageStartError(BadRequest, ErrorInfo("Illegal character '\\r' in header name"))))
      }

      "a bare CR at the start of a header line when the read ends right after the CR" in new Test {
        Seq("POST /hdr HTTP/1.1\r\nHost: x\r\n\r", "Content-Length: 34\r\n\r\n") should generalRawMultiParseTo(
          Left(MessageStartError(BadRequest, ErrorInfo("Illegal character '\\r' in header name"))))
      }

      "a bare CR at the start of a header line when illegal header names are ignored" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withIllegalResponseHeaderNameProcessingMode(ParserSettings.IllegalResponseHeaderNameProcessingMode.Ignore)
        Seq(s"POST /hdr HTTP/1.1\r\nHost: x\r\n\rContent-Length: 34\r\n\r\n${"x" * 34}") should generalRawMultiParseTo(
          Left(MessageStartError(BadRequest, ErrorInfo("Illegal character '\\r' in header name"))))
      }

      "a request with whitespace before the colon of a header, without parsing its body as a request, when illegal header names are ignored" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withIllegalResponseHeaderNameProcessingMode(ParserSettings.IllegalResponseHeaderNameProcessingMode.Ignore)
        val body = "GET /body HTTP/1.1\r\nHost: x\r\n\r\n"
        Seq(s"POST /hdr HTTP/1.1\r\nHost: x\r\nContent-Length : ${body.length}\r\n\r\n$body") should generalRawMultiParseTo(
          Left(MessageStartError(BadRequest, ErrorInfo("Illegal character ' ' in header name"))))
      }

      "a header line without a colon followed by another header line when illegal header names are ignored" in new Test {
        override protected def parserSettings: ParserSettings =
          super.parserSettings.withIllegalResponseHeaderNameProcessingMode(ParserSettings.IllegalResponseHeaderNameProcessingMode.Ignore)
        Seq("POST /hdr HTTP/1.1\r\nHost: x\r\nfoo\r\nContent-Length: 5\r\n\r\nhello") should generalRawMultiParseTo(
          Left(MessageStartError(BadRequest, ErrorInfo("Illegal character '\\r' in header name"))))
      }

      "a chunked request with a content length" in new Test {
        """PATCH /data HTTP/1.1
          |Transfer-Encoding: chunked
          |Content-Type: application/pdf
          |Content-Length: 7
          |Host: ping
          |
          |0
          |
          |""" should parseToError(BadRequest, ErrorInfo("A chunked request must not contain a Content-Length header"))
      }
    }
  }

  override def afterAll() = TestKit.shutdownActorSystem(system)

  private class Test {
    def awaitAtMost: FiniteDuration = 3.seconds.dilated
    var closeAfterResponseCompletion = Seq.empty[Boolean]

    class StrictEqualHttpRequest(val req: HttpRequest) {
      override def equals(other: scala.Any): Boolean = other match {
        case other: StrictEqualHttpRequest =>
          this.req.withEntity(HttpEntity.Empty) == other.req.withEntity(HttpEntity.Empty) &&
            this.req.entity.toStrict(awaitAtMost).awaitResult(awaitAtMost) ==
            other.req.entity.toStrict(awaitAtMost).awaitResult(awaitAtMost)
      }

      override def toString = req.toString
    }

    def strictEqualify[T](x: Either[T, HttpRequest]): Either[T, StrictEqualHttpRequest] =
      x.right.map(new StrictEqualHttpRequest(_))

    def parseTo(expected: HttpRequest*): Matcher[String] =
      multiParseTo(expected: _*).compose(_ :: Nil)

    def multiParseTo(expected: HttpRequest*): Matcher[Seq[String]] = multiParseTo(newParser, expected: _*)
    def multiParseTo(parser: HttpRequestParser, expected: HttpRequest*): Matcher[Seq[String]] =
      rawMultiParseTo(parser, expected: _*).compose(_ map prep)

    def rawMultiParseTo(expected: HttpRequest*): Matcher[Seq[String]] =
      rawMultiParseTo(newParser, expected: _*)
    def rawMultiParseTo(parser: HttpRequestParser, expected: HttpRequest*): Matcher[Seq[String]] =
      generalRawMultiParseTo(parser, expected.map(Right(_)): _*)

    // input characters are sent as the bytes of the same ISO-8859-1 code points
    def firstOutput(input: String, split: Boolean): RequestOutput = {
      val all = ByteString.fromArrayUnsafe(input.getBytes("ISO-8859-1"))
      val chunks = if (split) all.toArray.toList.map(b => ByteString(b)) else List(all)
      Source(chunks).map(SessionBytes(TLSPlacebo.dummySession, _)).via(newParser).named("parser")
        .runWith(Sink.head).awaitResult(awaitAtMost)
    }

    val rawStart = "PATCH /data HTTP/1.1\r\nTransfer-Encoding: chunked\r\nHost: ping\r\n\r\n"

    def rawMessageStartError(status: StatusCode): Matcher[Seq[String]] =
      Matcher { input =>
        val result = multiParse(newParser)(input)
        MatchResult(
          result.exists { case Left(MessageStartError(`status`, _)) => true; case _ => false },
          s"expected MessageStartError($status) but got $result", "got expected error")
      }

    def rawEntityStreamError(expectedText: String): Matcher[Seq[String]] =
      Matcher { input =>
        val errors = scala.util.Try(multiParse(newParser)(input)) match {
          case scala.util.Failure(e) => Seq(e.toString)
          case scala.util.Success(results) =>
            results.collect { case Left(EntityStreamError(info)) => info.formatPretty }
        }
        MatchResult(
          errors.exists(_.contains(expectedText)),
          s"expected an entity error containing [$expectedText] but got $errors", "got expected error")
      }

    def assertNoError(input: Seq[String]): Unit = {
      val r = multiParse(newParser)(input)
      withClue(s"got $r: ") { (r.size == 1 && r.forall(_.isRight)) shouldEqual true }
    }

    // Accepts only input that parses to the single chunked request with body "hello" (or none for a size-only line).
    def rawEntityNotFailing: Matcher[Seq[String]] =
      Matcher { input =>
        val outcome = scala.util.Try(multiParse(newParser)(input).map(_.map(_.req.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).awaitResult(awaitAtMost))))
        MatchResult(
          outcome.isSuccess && outcome.get == Seq(Right(ByteString("hello"))),
          s"expected a single request with body hello but got $outcome", "got expected request")
      }

    // The stream runs on the dispatcher threads of this system, so their allocation counters are summed.
    def feedAndMeasure(pieces: Seq[ByteString]): (Long, Int) = {
      val threads: com.sun.management.ThreadMXBean = java.lang.management.ManagementFactory.getThreadMXBean match {
        case t: com.sun.management.ThreadMXBean if t.isThreadAllocatedMemorySupported =>
          t.setThreadAllocatedMemoryEnabled(true)
          t
        case _ => cancel("thread allocation counters are not supported on this JVM")
      }
      def allocatedByDispatchers(): Map[Long, Long] = {
        val ids = threads.getAllThreadIds
        ids.zip(threads.getThreadAllocatedBytes(ids)).zip(threads.getThreadInfo(ids)).collect {
          case ((id, bytes), info) if info != null && info.getThreadName.startsWith(system.name) => id -> bytes
        }.toMap
      }
      val before = allocatedByDispatchers()
      val messageEnds = Source(pieces.toList).map(piece => SessionBytes(TLSPlacebo.dummySession, piece)).via(newParser)
        .runWith(Sink.fold(0)((count, output) => if (output == MessageEnd) count + 1 else count)).awaitResult(30.seconds.dilated)
      val after = allocatedByDispatchers()
      (after.map { case (id, bytes) => bytes - before.getOrElse(id, 0L) }.sum, messageEnds)
    }

    // Re-parsing the size line and extension on every read adds about 9 MB. A warm JVM allocates about 4 MB here, so the test measures a second run.
    val AllocationBound = 8L * 1024 * 1024

    def session(piece: String) = SessionBytes(TLSPlacebo.dummySession, ByteString(piece))

    def outputs(pieces: Seq[String]): Seq[RequestOutput] =
      Source(pieces.toList).map(session).via(newParser).runWith(Sink.seq).awaitResult(awaitAtMost)

    // The outputs after the request start of the single request in the input.
    def entityOutputs(pieces: Seq[String]): Seq[RequestOutput] = {
      val result = outputs(pieces)
      result.head shouldBe a[RequestStart]
      result.tail
    }

    // Parser outputs can be read after each piece, without ending the input.
    def stepwise(): (TestPublisher.Probe[SessionBytes], TestSubscriber.Probe[RequestOutput]) = {
      val (pub, sub) = TestSource[SessionBytes]().via(newParser).toMat(TestSink[RequestOutput]())(Keep.both).run()
      sub.request(100)
      (pub, sub)
    }

    def parseToError(status: StatusCode, info: ErrorInfo): Matcher[String] =
      generalMultiParseTo(Left(MessageStartError(status, info))).compose(_ :: Nil)

    def generalMultiParseTo(expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(expected: _*).compose(_ map prep)

    def generalRawMultiParseTo(expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(newParser, expected: _*)
    def generalRawMultiParseTo(
      parser:   HttpRequestParser,
      expected: Either[RequestOutput, HttpRequest]*): Matcher[Seq[String]] =
      equal(expected.map(strictEqualify))
        .matcher[Seq[Either[RequestOutput, StrictEqualHttpRequest]]] compose multiParse(parser)

    def multiParse(parser: HttpRequestParser)(input: Seq[String]): Seq[Either[RequestOutput, StrictEqualHttpRequest]] =
      Source(input.toList)
        .map(bytes => SessionBytes(TLSPlacebo.dummySession, ByteString(bytes)))
        .via(parser).named("parser")
        .splitWhen(x => x.isInstanceOf[MessageStart] || x.isInstanceOf[EntityStreamError])
        .prefixAndTail(1)
        .collect {
          case (Seq(RequestStart(method, uri, protocol, attrs, headers, createEntity, _, close)), entityParts) =>
            closeAfterResponseCompletion :+= close
            Right(HttpRequest(method, uri, headers, createEntity(entityParts), protocol))
          case (Seq(x @ (MessageStartError(_, _) | EntityStreamError(_))), rest) =>
            rest.runWith(Sink.cancelled)
            Left(x)
        }
        .concatSubstreams
        .flatMapConcat { x =>
          Source.future {
            x match {
              case Right(request) => compactEntity(request.entity).fast.map(x => Right(request.withEntity(x)))
              case Left(error)    => FastFuture.successful(Left(error))
            }
          }
        }
        .map(strictEqualify)
        .limit(100000).runWith(Sink.seq)
        .awaitResult(awaitAtMost)

    protected def parserSettings: ParserSettings = ParserSettings(system)
    protected def websocketSettings: WebSocketSettings = WebSocketSettingsImpl.serverFromRoot(system.settings.config)
    protected def newParser = new HttpRequestParser(parserSettings, websocketSettings, false, HttpHeaderParser(parserSettings, system.log))

    private def compactEntity(entity: RequestEntity): Future[RequestEntity] =
      entity match {
        case x: Chunked => compactEntityChunks(x.chunks).fast.map(compacted => x.copy(chunks = source(compacted: _*)))
        case _          => entity.toStrict(awaitAtMost)
      }

    private def compactEntityChunks(data: Source[ChunkStreamPart, Any]): Future[Seq[ChunkStreamPart]] =
      data.limit(100000).runWith(Sink.seq)
        .fast.recover { case _: NoSuchElementException => Nil }

    def prep(response: String) = response.stripMargin.replaceAll("(?<!\r)\n", newLine)
    def crlf(chunkFraming: String) = chunkFraming.stripMargin.replace("\n", "\r\n")
  }

  def source[T](elems: T*): Source[T, NotUsed] = Source(elems.toList)
}

class RequestParserCRLFSpec extends RequestParserSpec("CRLF", "\r\n")

class RequestParserLFSpec extends RequestParserSpec("LF", "\n")
