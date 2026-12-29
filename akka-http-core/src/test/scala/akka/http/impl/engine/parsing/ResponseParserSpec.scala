/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.parsing

import akka.NotUsed
import akka.http.scaladsl.settings.ParserSettings
import akka.http.scaladsl.util.FastFuture
import akka.stream.TLSProtocol._

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import org.scalatest.matchers.Matcher
import akka.util.ByteString
import akka.stream.scaladsl._
import akka.stream.{ Attributes, FlowShape, Inlet, Outlet }
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.stream.testkit.scaladsl.{ TestSink, TestSource }
import akka.http.scaladsl.util.FastFuture._
import akka.http.impl.util._
import akka.http.scaladsl.model._
import headers._
import MediaTypes._
import HttpMethods._
import HttpProtocols._
import StatusCodes._
import HttpEntity._
import ParserOutput._
import akka.http.scaladsl.model.MediaType.WithOpenCharset
import akka.http.scaladsl.settings.ParserSettings.ConflictingContentTypeHeaderProcessingMode
import akka.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import akka.testkit._

abstract class ResponseParserSpec(mode: String, newLine: String) extends AkkaSpecWithMaterializer(
  """
     akka.jvm-exit-on-fatal-error = off
     akka.http.parsing.max-response-reason-length = 21
  """
) {
  import system.dispatcher

  val ServerOnTheMove = StatusCodes.custom(331, "Server on the move")
  val TotallyUnrecognized = StatusCodes.custom(456, "Totally unrecognized")

  s"The response parsing logic should (mode: $mode)" should {
    "properly parse" should {

      // http://tools.ietf.org/html/rfc7230#section-3.3.3
      "a 200 response to a HEAD request" in new Test {
        """HTTP/1.1 200 OK
          |
          |""" should parseTo(HEAD, HttpResponse())
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // http://tools.ietf.org/html/rfc7230#section-3.3.3
      "a 204 response" in new Test {
        """HTTP/1.1 204 OK
          |
          |""" should parseTo(HttpResponse(NoContent))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a simple body" in new Test {
        collectBlocking(rawParse(
          GET,
          prep {
            """HTTP/1.1 200 Ok
              |Content-Length: 4
              |
              |ABCD"""
          })) shouldEqual Seq(Right(HttpResponse(entity = "ABCD".getBytes)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a registered custom status code" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withCustomStatusCodes(ServerOnTheMove)

        """HTTP/1.1 331 Server on the move
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(ServerOnTheMove))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with an unrecognized status code" in new Test {
        // A client must understand the class of any status code, as indicated by the first digit, and
        // treat an unrecognized status code as being equivalent to the x00 status code of that class
        // https://tools.ietf.org/html/rfc7231#section-6
        """HTTP/1.1 456 Totally unrecognized
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(TotallyUnrecognized))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a missing reason phrase" in new Test {
        s"HTTP/1.1 404 ${newLine}Content-Length: 0${newLine}${newLine}" should parseTo(HttpResponse(NotFound))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with a reason phrase that is not ASCII" in new Test {
        // the test input is encoded as UTF-8, the reason phrase is not decoded
        val responses = collectBlocking(rawParse(GET, s"HTTP/1.1 299 caf\u00e9${newLine}Content-Length: 0${newLine}${newLine}"))
        responses.map(_.map(_.status.reason)) shouldEqual Seq(Right("caf\u00c3\u00a9"))
      }

      "a response with no reason phrase and no trailing space" in new Test {
        s"""HTTP/1.1 404${newLine}Content-Length: 0${newLine}${newLine}""".stripMargin should parseTo(HEAD, HttpResponse(NotFound))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      // identical bytes in both newline modes, so register once
      if (mode == "CRLF")
        "not overflow the stack for large buffers of 100 Continue responses" in new Test {
          val numResponses = 20000
          val input = "HTTP/1.1 100 Continue\r\n\r\n".repeat(numResponses) + "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"

          val responses = collectBlocking(rawParse(GET, input))
          responses.size shouldEqual 1
          responses.head.right.get.status shouldEqual StatusCodes.OK
        }

      "a response with one header, a body, but no Content-Length header" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |
          |Foobs""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com")), "Foobs".getBytes, `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with duplicate host headers" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |Host: akka.io
          |
          |Foobs""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com"), Host("akka.io")), "Foobs".getBytes, `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with several identical Content-Type headers" in new Test {
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: text/plain; charset=UTF-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(entity = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = first" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.First)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(headers = List(`Content-Type`(ContentTypes.`application/json`)), entity = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = last" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.Last)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseTo(HttpResponse(headers = List(`Content-Type`(ContentTypes.`text/plain(UTF-8)`)), entity = HttpEntity.empty(ContentTypes.`application/json`)))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with several conflicting Content-Type headers with conflicting-content-type-header-processing-mode = no-content-type" in new Test {
        override def parserSettings: ParserSettings =
          super.parserSettings.withConflictingContentTypeHeaderProcessingMode(ConflictingContentTypeHeaderProcessingMode.NoContentType)
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Type: text/xml; charset=UTF-8
          |Content-Length: 6
          |
          |foobar""" should parseTo(
          HttpResponse(
            headers = List(
              `Content-Type`(ContentTypes.`text/plain(UTF-8)`),
              `Content-Type`(ContentTypes.`application/json`),
              `Content-Type`(ContentTypes.`text/xml(UTF-8)`)
            ), entity = HttpEntity.Strict(ContentTypes.NoContentType, ByteString("foobar"))
          ))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response with one header, no body, and no Content-Length header" in new Test {
        """HTTP/1.0 404 Not Found
          |Host: api.example.com
          |
          |""" should parseTo(HttpResponse(NotFound, List(Host("api.example.com")),
          HttpEntity.empty(ContentTypes.`application/octet-stream`), `HTTP/1.0`))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a response with 3 headers, a body and remaining content" in new Test {
        Seq("""HTTP/1.1 500 Internal Server Error
          |User-Agent: curl/7.19.7 xyz
          |Connection:close
          |Content-Length: 17
          |Content-Type: text/plain; charset=UTF-8
          |
          |Sh""", "ake your BOODY!HTTP/1.") should generalMultiParseTo(
          Right(HttpResponse(InternalServerError, List(`User-Agent`("curl/7.19.7 xyz"), Connection("close")),
            "Shake your BOODY!")))
        closeAfterResponseCompletion shouldEqual Seq(true)
      }

      "a split response (parsed byte-by-byte)" in new Test {
        prep {
          """HTTP/1.1 200 Ok
            |Content-Length: 4
            |
            |ABCD"""
        }.toCharArray.map(_.toString).toSeq should rawMultiParseTo(HttpResponse(entity = "ABCD".getBytes))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "properly parse a chunked" should {
      val start =
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Connection: lalelu
          |Content-Type: application/pdf
          |Server: spray-can
          |
          |"""
      val baseResponse = HttpResponse(headers = List(Connection("lalelu"), Server("spray-can")))

      "response start" in new Test {
        Seq(start, "rest") should generalMultiParseTo(
          Right(baseResponse.withEntity(Chunked(`application/pdf`, source()))),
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
            |10
            |0123456789"""),
          crlf("""ABCDEF
            |0
            |
            |""")) should generalMultiParseTo(
            Right(baseResponse.withEntity(Chunked(`application/pdf`, source(
              Chunk(ByteString("abc")),
              Chunk(ByteString("0123456789ABCDEF"), "some=stuff;bla"),
              Chunk(ByteString("0123456789ABCDEF"), "foo=bar"),
              Chunk(ByteString("0123456789ABCDEF")), LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end" in new Test {
        Seq(
          start,
          crlf("""0
            |
            |""")) should generalMultiParseTo(
            Right(baseResponse.withEntity(Chunked(`application/pdf`, source(LastChunk)))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "message end with extension, trailer and remaining content" in new Test {
        Seq(
          start,
          "000;nice=true\r\n" +
            crlf("""Foo: pip
            | apo
            |Bar: xyz
            |
            |HT""")) should generalMultiParseTo(
            Right(baseResponse.withEntity(Chunked(
              `application/pdf`,
              source(LastChunk("nice=true", List(RawHeader("Foo", "pip apo"), RawHeader("Bar", "xyz"))))))),
            Left(MessageStartError(400: StatusCode, ErrorInfo("Illegal HTTP message start"))))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }

      "a response configured to override a built-in media type" in new Test {
        // Override the application/json media type and give it an open instead of fixed charset.
        // This allows us to support various third-party agents which use an explicit charset.
        val openJson: WithOpenCharset =
          MediaType.customWithOpenCharset("application", "json")

        override protected def parserSettings: ParserSettings =
          super.parserSettings.withCustomMediaTypes(openJson).withMaxHeaderValueLength(64)

        """HTTP/1.1 200
          |Content-Length: 2
          |Content-Type: application/json; charset=utf-8
          |
          |{}""" should parseTo(HttpResponse(
          entity = HttpEntity.Strict(ContentType(openJson, HttpCharsets.`UTF-8`), ByteString("{}"))
        ))
        closeAfterResponseCompletion shouldEqual Seq(false)
      }
    }

    "parse a response delivered byte by byte in bounded time" should {
      // The test fails when parsing takes longer than the timeout await in collectBlocking.
      def drip(name: String, input: String, adjust: ParserSettings => ParserSettings, timeout: FiniteDuration = 10.seconds): Unit =
        name in new Test {
          override protected def parserSettings: ParserSettings = adjust(super.parserSettings)
          val result = collectBlocking(rawParse(GET, input.map(_.toString): _*).mapAsync(1) {
            case Right(response) => response.entity.dataBytes.runWith(Sink.ignore).fast.map(_ => Right(()))
            case Left(error)     => FastFuture.successful(Left(error))
          }, timeout.dilated)
          result shouldEqual Seq(Right(()))
        }

      drip("a long header value", "HTTP/1.1 200 OK\r\nX-Pad: " + "a".repeat(5000) + "\r\nContent-Length: 0\r\n\r\n", _.withMaxHeaderValueLength(8192))
      drip("a long reason phrase", "HTTP/1.1 200 " + "a".repeat(5000) + "\r\nContent-Length: 0\r\n\r\n", _.withMaxResponseReasonLength(8192))
      drip("a long chunk trailer", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX-Pad: " + "a".repeat(5000) + "\r\n\r\n", _.withMaxHeaderValueLength(8192))
      drip("a very long header value", "HTTP/1.1 200 OK\r\nX-Pad: " + "a".repeat(12000) + "\r\nContent-Length: 0\r\n\r\n", _.withMaxHeaderValueLength(16384))
      drip("a very long reason phrase", "HTTP/1.1 200 " + "a".repeat(12000) + "\r\nContent-Length: 0\r\n\r\n", _.withMaxResponseReasonLength(16384))
      drip("a chunk trailer of more than 64 KiB", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n" + (0 until 100).map(i => s"X-Pad-$i: " + "a".repeat(1000) + "\r\n").mkString + "\r\n", _.withMaxHeaderValueLength(8192).withMaxHeaderCount(128))
      drip("a chunk size line of zeros at the limit", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + "0".repeat(100000) + "\r\n\r\n", _.withMaxChunkExtLength(100001), 1500.millis)
      drip("a chunk size line of whitespace at the limit", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0" + " ".repeat(100000) + "\r\n\r\n", _.withMaxChunkExtLength(100001), 1500.millis)
      drip("a chunk extension", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0;" + "a".repeat(200) + "\r\n\r\n", identity)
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

    // identical bytes in both newline modes, so register once
    if (mode == "CRLF") {
      "frame a chunked response body" should {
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
                sub.expectNext() shouldBe a[ResponseStart]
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

        "reject a CR after the chunk data that is not followed by LF" should {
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

        "fail early on an illegal chunk termination" should {
          Seq(
            "a garbage byte right after the data" -> (("5\r\nhelloX", "Illegal chunk termination")),
            "a garbage byte after a CR" -> (("5\r\nhello\rX", "Illegal chunk termination")),
            "a bare LF" -> (("5\r\nhello\n", "Illegal chunk termination: bare LF after chunk data, CRLF required"))).foreach {
              case (name, (input, error)) =>
                s"with $name" in new Test {
                  val (pub, sub) = stepwise()
                  pub.sendNext(session(rawStart))
                  sub.expectNext() shouldBe a[ResponseStart]
                  pub.sendNext(session(input))
                  sub.expectNext(EntityStreamError(ErrorInfo(error)))
                  sub.expectComplete()
                }
            }
        }

        "not parse anything after a bare LF following the chunk data" should {
          val input = "5\r\nhello\n0\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
          val error = EntityStreamError(ErrorInfo("Illegal chunk termination: bare LF after chunk data, CRLF required"))
          "in one piece" in new Test {
            val result = outputs(Seq(rawStart + input))
            result.count(_.isInstanceOf[ResponseStart]) shouldEqual 1
            result.drop(1) shouldEqual Seq(error)
          }
          "byte by byte" in new Test {
            val result = outputs(rawStart +: input.map(_.toString))
            result.count(_.isInstanceOf[ResponseStart]) shouldEqual 1
            result.drop(1) shouldEqual Seq(error)
          }
        }

        "stop after the last chunked response of a connection" should {
          val head = "HTTP/1.1 200 OK\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n"
          val following = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
          Seq(
            "in one piece" -> Seq(head + "5\r\nhello\r\n0\r\n\r\n" + following),
            "with the data split" -> Seq(head + "5\r\nhel", "lo\r\n0\r\n\r\n" + following),
            "with the data in several reads" -> Seq(head + "5\r\nhel", "lo\r\n", "0\r\n\r\n" + following)).foreach {
              case (name, pieces) =>
                s"and not parse the bytes after it $name" in new Test {
                  val result = outputs(pieces)
                  result.count(_.isInstanceOf[ResponseStart]) shouldEqual 1
                  result.drop(1) shouldEqual Seq(hello, lastChunk, MessageEnd)
                }
            }
        }

        "enforce max-chunk-size exactly" should {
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

        "parse the input that follows a chunk that was read in many pieces like input read at once" should {
          val plainStart = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
          val chunkData = "0123456789abcdef".repeat(1024)
          // Chunks of varying size and content, so a wrong offset after the large chunk changes the output.
          val smallChunks = (0 until 150).map { i =>
            val length = i % 7 + 1
            length.toHexString + "\r\n" + (i until i + length).map(n => ('a' + n % 26).toChar).mkString + "\r\n"
          }.mkString
          val nextResponse = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n"
          val closeStart = plainStart.replace("Transfer-Encoding", "Connection: close\r\nTransfer-Encoding")

          def comparable(output: ResponseOutput): Any = output match {
            case ResponseStart(status, protocol, _, headers, _, closeRequested) => (status, protocol, headers, closeRequested)
            case other => other
          }

          // (name, start of the response, reads after the data of the large chunk, expected number of MessageEnds)
          Seq(
            ("many small chunks and the last chunk in one read", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n"), 1),
            ("many small chunks and the last chunk with an extension and trailers", plainStart, Seq("\r\n" + smallChunks + "0;e=1\r\nFoo: bar\r\nBaz: 1\r\n\r\n"), 1),
            ("many small chunks in several reads", plainStart, Seq("\r\n" + smallChunks.take(100), smallChunks.drop(100) + "0\r\n\r\n"), 1),
            ("the large chunk ending exactly at the end of a read", plainStart, Seq("\r\n", smallChunks + "0\r\n\r\n"), 1),
            ("the large chunk ending exactly at the end of a read followed by the last chunk", plainStart, Seq("\r\n", "0\r\n\r\n"), 1),
            ("the terminator CR and LF in separate reads", plainStart, Seq("\r", "\n" + smallChunks + "0\r\n\r\n"), 1),
            ("the terminator CR and LF in separate reads followed by the last chunk", plainStart, Seq("\r", "\n", "0\r\n\r\n"), 1),
            ("a pipelined response after the last chunk", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n" + nextResponse), 2),
            ("a pipelined response after trailers", plainStart, Seq("\r\n" + smallChunks + "0\r\nFoo: bar\r\n\r\n" + nextResponse), 2),
            ("a pipelined response in a read after the last chunk", plainStart, Seq("\r\n" + smallChunks + "0\r\n\r\n", nextResponse), 2),
            ("a pipelined response after the terminator in a read of its own", plainStart, Seq("\r\n", "0\r\n\r\n" + nextResponse), 2),
            ("bytes after the last chunk of a response with Connection: close", closeStart, Seq("\r\n" + smallChunks + "0\r\n\r\n" + nextResponse), 1),
            ("bytes after trailers of a response with Connection: close", closeStart, Seq("\r\n" + smallChunks + "0\r\nFoo: bar\r\n\r\n" + nextResponse), 1),
            ("an illegal terminator after small chunks", plainStart, Seq("\r\n" + smallChunks + "1\r\nxy\r\n0\r\n\r\n"), 0),
            ("an illegal chunk size after small chunks", plainStart, Seq("\r\n" + smallChunks + "g\r\n0\r\n\r\n"), 0),
            ("input that ends inside a small chunk", plainStart, Seq("\r\n" + smallChunks + "3\r\nab"), 0)).foreach {
              case (name, start, rest, messageEnds) =>
                s"with $name" in new Test {
                  val chunkInput = "4000\r\n" + chunkData
                  val whole = parseDirectly(new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log)), Seq(start + chunkInput + rest.mkString))
                  val pieces = parseDirectly(new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log)), start +: chunkInput.map(_.toString) ++: rest)
                  whole.count(_ == MessageEnd) shouldEqual messageEnds
                  whole.collect { case EntityChunk(Chunk(data, _)) => data.length }.head shouldEqual chunkData.length
                  // the small chunks must be parsed even where the input ends with an error
                  if (rest.mkString.contains(smallChunks)) whole.count(_.isInstanceOf[EntityChunk]) should be > 150
                  pieces.map(comparable) shouldEqual whole.map(comparable)
                }
            }
        }

        "not hand the large chunk read in many pieces to the parsing of a pipelined response" in new Test {
          val chunkData = "x".repeat(16 * 1024)
          val nextResponse = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
          class RecordingParser extends HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log)) {
            var fragments = Vector.empty[Int]
            override protected def parseMessage(input: ByteString, offset: Int) = {
              fragments :+= input.asByteBuffers.size
              super.parseMessage(input, offset)
            }
          }
          val parser = new RecordingParser
          val result = parseDirectly(parser, rawStart +: ("4000\r\n" + chunkData).map(_.toString) :+ ("\r\n" + "1\r\nx\r\n".repeat(100) + "0\r\n\r\n" + nextResponse))
          result.count(_.isInstanceOf[ResponseStart]) shouldEqual 2
          // The input handed to the next response (the second parseMessage call) must not keep a fragment per byte of the large chunk.
          // The input that the small chunks and the last chunk are parsed from is not observable here,
          // because no other hook exists without a production change.
          parser.fragments.size should be >= 2
          parser.fragments(1) should be < 10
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

    "accept a chunk size line of exactly 256 characters in a chunked response" in new Test {
      val result = collectBlocking(rawParse(GET, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n", "0".repeat(255) + "5\r\nhello\r\n0\r\n\r\n").mapAsync(1) {
        case Right(response) => response.entity.dataBytes.runFold(ByteString.empty)(_ ++ _).fast.map(Right(_))
        case Left(error)     => FastFuture.successful(Left(error))
      })
      result shouldEqual Seq(Right(ByteString("hello")))
    }

    "reject a chunked response with" should {
      val responseStart = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: application/pdf\r\n\r\n"

      Seq(
        "a bare LF after the chunk size" -> ("5\nhello\r\n0\r\n\r\n", "Illegal chunk framing: bare LF after chunk size, CRLF required"),
        "a bare LF after the chunk data" -> ("5\r\nhello\n0\r\n\r\n", "Illegal chunk termination: bare LF after chunk data, CRLF required"),
        "a bare LF after the extensions" -> ("5;a=b\nhello\r\n0\r\n\r\n", "Illegal chunk framing: bare LF after chunk extensions, CRLF required"),
        "a bare LF ending the trailer" -> ("0\r\n\n", "Illegal chunk framing: bare LF in chunk trailer, CRLF required"),
        "a bare LF after a trailer field" -> ("0\r\nFoo: bar\n\r\n", "Illegal chunk framing: bare LF in chunk trailer, CRLF required"),
        "a bare LF before a folded trailer line" -> ("0\r\nFoo: a\n b\r\n\r\n", "Illegal chunk framing: bare LF in chunk trailer, CRLF required"),
        "whitespace between chunk size digits" -> ("1 0\r\n0123456789abcdef\r\n", "Illegal character '0' in chunk start"),
        "an unterminated quoted extension" -> ("5;a=\"b\r\nhello\r\n", "Illegal character '\\r' in chunk extension"),
        "an empty extension value" -> ("5;a=\r\nhello\r\n", "Illegal character '\\r' in chunk extension"),
        "too many leading zeros in the chunk size" -> ("0".repeat(256) + "5\r\nhello\r\n0\r\n\r\n", "HTTP chunk size line exceeds the limit of 256 characters"),
        "too much whitespace after the chunk size" -> ("5" + " ".repeat(256) + "\r\nhello\r\n0\r\n\r\n", "HTTP chunk size line exceeds the limit of 256 characters")).foreach {
          case (name, (body, error)) =>
            name in new Test {
              Seq(responseStart, body) should generalRawMultiParseTo(
                Right(HttpResponse().withEntity(Chunked(`application/pdf`, source()))),
                Left(EntityStreamError(ErrorInfo(error))))
            }
            s"$name (byte by byte)" in new Test {
              (responseStart +: body.map(_.toString)) should generalRawMultiParseTo(
                Right(HttpResponse().withEntity(Chunked(`application/pdf`, source()))),
                Left(EntityStreamError(ErrorInfo(error))))
            }
        }

      Seq(
        "a Content-Length with whitespace between digits" -> "4 2",
        "an empty Content-Length" -> "",
        "a signed Content-Length" -> "+5").foreach {
          case (name, value) =>
            name in new Test {
              Seq(s"HTTP/1.1 200 OK\r\nContent-Length:$value\r\n\r\nhello") should
                generalRawMultiParseTo(Left(MessageStartError(400: StatusCode, ErrorInfo("Illegal `Content-Length` header value"))))
            }
        }
    }

    "reject a response with" should {
      "a Content-Length header value exceeding max-header-value-length" in new Test {
        val result = collectBlocking(rawParse(GET, "HTTP/1.1 200 OK\r\nContent-Length: " + "0".repeat(8193) + "\r\n\r\n"))
        result shouldEqual Seq(Left(MessageStartError(
          StatusCodes.RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 8192 characters"))))
      }

      "a Content-Length header value exceeding max-header-value-length delivered in small pieces" in new Test {
        val input = ("HTTP/1.1 200 OK\r\nContent-Length: " + "0".repeat(8193) + "\r\n\r\n").grouped(100).toSeq
        collectBlocking(rawParse(GET, input: _*)).head shouldEqual Left(MessageStartError(
          StatusCodes.RequestHeaderFieldsTooLarge,
          ErrorInfo("HTTP header value exceeds the configured limit of 8192 characters")))
      }

      "a Content-Length header value at max-header-value-length is accepted" in new Test {
        val result = collectBlocking(rawParse(GET, "HTTP/1.1 200 OK\r\nContent-Length: " + "0".repeat(8191) + "5\r\n\r\nhello"))
        result.map(_.isRight) shouldEqual Seq(true)
      }

      "HTTP version 1.2" in new Test {
        Seq("HTTP/1.2 200 OK") should generalMultiParseTo(Left(MessageStartError(
          400: StatusCode, ErrorInfo("The server-side protocol or HTTP version is not supported", "start of response: [48 54 54 50 2F 31 2E 32 20 32 30 30 20 4F 4B     | HTTP/1.2 200 OK]"))))
      }

      "an illegal status code" in new Test {
        Seq("HTTP/1", ".1 2000 Something") should generalMultiParseTo(Left(MessageStartError(
          400: StatusCode, ErrorInfo("Illegal response status code"))))
      }

      "illegal characters in a header value in the warn and ignore modes" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); (v, expected) <- Seq("foo\rbar" -> "foo bar", "a\u0000b" -> "a b", "foo\tba\rr" -> "foo ba r", "a\rb\u00E9" -> "a b\u00E9", "foo\u0001bar" -> "foo bar", "foo\u007Fbar" -> "foo bar", "foo\u0080bar" -> "foo bar"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            withClue(s"mode $m split=$split value $v: ") {
              firstOutput(s"HTTP/1.1 200 OK${newLine}X-A: $v${newLine}X-A: $v${newLine}X-B: b${newLine}Content-Length: 0${newLine}${newLine}", split) should matchPattern {
                case ResponseStart(_, _, _, hs, _, _) if hs.map(h => h.name -> h.value) == List("X-A" -> expected, "X-A" -> expected, "X-B" -> "b") =>
              }
            }
          }
      }

      "an illegal character inside a Transfer-Encoding value in the warn and ignore modes" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); c <- Seq("\r", "\u0000", "\u0001", "\u007F"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            withClue(s"mode $m split=$split char ${c.head.toInt}: ") {
              firstOutput(s"HTTP/1.1 200 OK${newLine}Transfer-Encoding: chun${c}ked${newLine}${newLine}0${newLine}${newLine}", split) should matchPattern {
                case MessageStartError(_, ErrorInfo("Illegal Transfer-Encoding header", _)) =>
              }
            }
          }
      }

      "a NUL byte in a header value in the warn and ignore modes, followed by a second message" in {
        import ParserSettings.IllegalResponseHeaderValueProcessingMode.{ Ignore, Warn }
        for (m <- Seq(Warn, Ignore); name <- Seq("X-A", "Content-Type"))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderValueProcessingMode(m)
            val msg = s"HTTP/1.1 200 OK${newLine}$name: a\u0000b${newLine}Server: x${newLine}Content-Length: 0${newLine}${newLine}"
            val next = s"HTTP/1.1 200 OK${newLine}$name: ab${newLine}Server: y${newLine}Content-Length: 0${newLine}${newLine}"
            withClue(s"mode $m header $name: ") {
              val headerParser = HttpHeaderParser(parserSettings, system.log)
              val out = List(msg, next, msg, next).map { m =>
                val parser = new HttpResponseParser(parserSettings, headerParser)
                parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
                parser.parseSessionBytes(SessionBytes(TLSPlacebo.dummySession, ByteString(m.getBytes("ISO-8859-1"))))
              }
              out.collect { case r: ResponseStart => r.headers.find(_.name == "Server").get.value } shouldEqual Seq("x", "y", "x", "y")
            }
          }
      }

      "a NUL byte in a header name in every name mode" in {
        import ParserSettings.IllegalResponseHeaderNameProcessingMode.{ Error, Ignore, Warn }
        for (m <- Seq(Error, Warn, Ignore); h <- Seq("\u0000:", "\u0000: v", "X-\u0000A: v"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderNameProcessingMode(m)
            withClue(s"mode $m header ${h.replace("\u0000", "<NUL>")} split=$split: ") {
              firstOutput(s"HTTP/1.1 200 OK${newLine}$h${newLine}Content-Length: 0${newLine}${newLine}", split) should matchPattern {
                case MessageStartError(_, ErrorInfo(summary, _)) if summary.contains("Illegal character") =>
              }
            }
          }
      }

      "whitespace between a header name and the colon in every name mode" in {
        import ParserSettings.IllegalResponseHeaderNameProcessingMode.{ Error, Ignore, Warn }
        for (m <- Seq(Error, Warn, Ignore); h <- Seq("Content-Length : 5", "Content-Length\t: 5", "Server : x"); split <- Seq(false, true))
          new Test {
            override protected def parserSettings: ParserSettings =
              super.parserSettings.withIllegalResponseHeaderNameProcessingMode(m)
            withClue(s"mode $m header ${h.replace("\t", "<TAB>")} split=$split: ") {
              firstOutput(s"HTTP/1.1 200 OK${newLine}$h${newLine}${newLine}hello", split) should matchPattern {
                case MessageStartError(_, ErrorInfo(summary, _)) if summary.contains("in header name") =>
              }
            }
          }
      }

      "a bare CR in a header value in the error mode" in new Test {
        for (name <- Seq("X-A", "Content-Type", "Content-Length"); v <- Seq("v\rContent-Length: 5", "5\rX: y", "\rX: y"); split <- Seq(false, true))
          withClue(s"header $name value ${v.replace("\r", "<CR>")} split=$split: ") {
            firstOutput(s"HTTP/1.1 200 OK${newLine}$name: $v${newLine}Server: x${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(_, _) =>
            }
          }
      }

      "a bare CR in the reason phrase" in new Test {
        for (reason <- Seq("Foo\rBar", "\rFoo", "Foo\r") if newLine == "\r\n" || !reason.endsWith("\r"); split <- Seq(false, true))
          withClue(s"reason ${reason.map(_.toInt)} split=$split: ") {
            firstOutput(s"HTTP/1.1 299 $reason${newLine}Content-Length: 0${newLine}${newLine}", split) should matchPattern {
              case MessageStartError(_, ErrorInfo(summary, _)) if summary.contains("reason phrase") =>
            }
          }
      }

      "a reason phrase ended by CRLF or LF" in new Test {
        for (nl <- Seq("\r\n", "\n"); split <- Seq(false, true))
          firstOutput(s"HTTP/1.1 299 Foo Bar${nl}Content-Length: 0${nl}${nl}", split) should matchPattern {
            case ResponseStart(status, _, _, _, _, _) if status.reason == "Foo Bar" =>
          }
      }

      "a DEL character in a header value" in new Test {
        Seq("HTTP/1.1 200 OK\r\nX-Fancy: foo\u007Fbar\r\nContent-Length: 0\r\n\r\n") should generalMultiParseTo(Left(
          MessageStartError(400: StatusCode, ErrorInfo("Illegal character '\\u007f' in header value"))))
      }

      "a UTF-8 lead byte without continuation bytes in a header value" in new Test {
        for (split <- Seq(false, true); v <- Seq("a\u00C3", "a\u00E2", "a\u00E2\u0082", "a\u00E9 b"))
          withClue(s"split=$split value ${v.map(c => f"${c.toInt}%02x").mkString(" ")}: ") {
            firstOutput(s"HTTP/1.1 200 OK${newLine}X-A: $v${newLine}X-B: b${newLine}Content-Length: 0${newLine}${newLine}", split) should matchPattern {
              case ResponseStart(_, _, _, hs, _, _) if hs.map(_.name) == List("X-A", "X-B") && hs(1).value == "b" =>
            }
          }
      }

      "DEL after a UTF-8 lead byte in a header value" in new Test {
        for (split <- Seq(false, true); v <- Seq("a\u00C3\u007Fb", "a\u00E2\u0082\u007Fb"))
          firstOutput(s"HTTP/1.1 200 OK${newLine}X-A: $v${newLine}X-B: b${newLine}Content-Length: 0${newLine}${newLine}", split) should matchPattern {
            case MessageStartError(_, ErrorInfo(summary, _)) if summary.startsWith("Illegal character") =>
          }
      }

      "a too-long response status reason" in new Test {
        Seq("HTTP/1.1 204 12345678", s"90123456789012${newLine}") should generalMultiParseTo(Left(
          MessageStartError(400: StatusCode, ErrorInfo("Response reason phrase exceeds the configured limit of 21 characters"))))
      }

      "more header lines than max-header-count" should {
        val max = ParserSettings(system).maxHeaderCount
        def tooMany = MessageStartError(400: StatusCode, ErrorInfo(s"HTTP message contains more than the configured limit of $max headers"))
        def response(headerLine: String, count: Int, terminator: String = "") =
          "HTTP/1.1 200 OK\n" + (headerLine + "\n").repeat(count) + terminator + "\n"

        "repeated identical Content-Length headers" in new Test {
          response("Content-Length: 0", max + 1) should parseToError(tooMany)
        }
        "repeated identical Content-Type headers" in new Test {
          response("Content-Type: text/plain", max + 1) should parseToError(tooMany)
        }
        "repeated Connection headers" in new Test {
          response("Connection: keep-alive", max + 1) should parseToError(tooMany)
        }
        "exactly max-header-count repeated Content-Length header lines" in new Test {
          response("Content-Length: 0", max) should parseToError(tooMany)
        }
        "exactly max-header-count repeated Content-Type header lines" in new Test {
          response("Content-Type: text/plain", max) should parseToError(tooMany)
        }
        "exactly max-header-count repeated Connection header lines" in new Test {
          response("Connection: keep-alive", max) should parseToError(tooMany)
        }
        "still accepts max-header-count - 1 identical Content-Length headers" in new Test {
          response("Content-Length: 0", max - 1) should parseTo(HttpResponse())
        }
        "still accepts max-header-count - 1 identical Content-Type headers" in new Test {
          response("Content-Type: text/plain; charset=UTF-8", max - 2, "Content-Length: 0\n") should parseTo(
            HttpResponse(entity = HttpEntity.empty(ContentTypes.`text/plain(UTF-8)`)))
        }
        "still accepts max-header-count - 1 Connection headers" in new Test {
          response("Connection: keep-alive", max - 2, "Content-Length: 0\n") should parseTo(
            HttpResponse(headers = List(Connection("keep-alive"))))
        }
      }

      "conflicting Content-Type headers" in new Test {
        """HTTP/1.1 200 OK
          |Content-Type: text/plain; charset=UTF-8
          |Content-Type: application/json; charset=utf-8
          |Content-Length: 0
          |
          |""" should parseToError(MessageStartError(400: StatusCode, ErrorInfo("HTTP message must not contain more than one Content-Type header")))
      }

      "multiple transfer encodings in one header" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: fancy, chunked
          |
          |""" should parseToError(MessageStartError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported")))
      }

      "multiple transfer encoding headers" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Transfer-Encoding: fancy
          |
          |""" should parseToError(MessageStartError(BadRequest, ErrorInfo("Multiple Transfer-Encoding entries not supported")))
      }

      "a malformed Transfer-Encoding header is rejected instead of framing by Content-Length" should {
        Seq("chunked,", ", chunked", "chunked,,", "chunked;q=1", "chunked ;x=y", "chunked chunked").foreach { value =>
          s"[$value]" in new Test {
            s"""HTTP/1.1 200 OK
              |Transfer-Encoding: $value
              |Content-Length: 5
              |
              |hello""" should parseToError(MessageStartError(BadRequest, ErrorInfo("Illegal Transfer-Encoding header")))
          }
        }
      }

      "transfer encoding chunked and a content length" in new Test {
        """HTTP/1.1 200 OK
          |Transfer-Encoding: chunked
          |Content-Length: 7
          |
          |""" should parseToError(MessageStartError(BadRequest, ErrorInfo("A chunked response must not contain a Content-Length header")))
      }
    }
  }

  private class Test {
    def awaitAtMost: FiniteDuration = 3.seconds.dilated
    var closeAfterResponseCompletion = Seq.empty[Boolean]

    class StrictEqualHttpResponse(val resp: HttpResponse) {
      override def equals(other: scala.Any): Boolean = other match {
        case other: StrictEqualHttpResponse =>

          this.resp.withEntity(HttpEntity.Empty) == other.resp.withEntity(HttpEntity.Empty) &&
            Await.result(this.resp.entity.toStrict(awaitAtMost), awaitAtMost) ==
            Await.result(other.resp.entity.toStrict(awaitAtMost), awaitAtMost)
      }

      override def toString = resp.toString
    }

    val rawStart = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
    // Re-parsing the size line and extension on every read adds about 9 MB. A warm JVM allocates about 4 MB here, so the test measures a second run.
    val AllocationBound = 8L * 1024 * 1024

    def session(piece: String) = SessionBytes(TLSPlacebo.dummySession, ByteString(piece))

    def outputs(pieces: Seq[String]): Seq[ResponseOutput] =
      collectBlocking(Source(pieces.toList).map(session).via(newParserStage()), 3.seconds.dilated).filterNot(_ == NeedNextRequestMethod)

    // The outputs after the response start of the single response in the input.
    def entityOutputs(pieces: Seq[String]): Seq[ResponseOutput] = {
      val result = outputs(pieces)
      result.head shouldBe a[ResponseStart]
      result.tail
    }

    // Parser outputs can be read after each piece, without ending the input.
    def stepwise(): (TestPublisher.Probe[SessionBytes], TestSubscriber.Probe[ResponseOutput]) = {
      val (pub, sub) = TestSource[SessionBytes]().via(newParserStage()).toMat(TestSink[ResponseOutput]())(Keep.both).run()
      sub.request(100)
      (pub, sub)
    }

    // Feeds the pieces straight to the parser, which gets a method for each response it is asked about.
    def parseDirectly(parser: HttpResponseParser, pieces: Seq[String]): Seq[ResponseOutput] = {
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
      val outputs = Vector.newBuilder[ResponseOutput]
      var finished = false
      def drain(first: ResponseOutput): Unit = {
        var output = first
        var drained = 0
        while (output != NeedMoreData && output != StreamEnd) {
          drained += 1
          if (drained > 10000) fail("the parser did not ask for more data")
          if (output == NeedNextRequestMethod) {
            parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
            output = parser.parseBytes(ByteString.empty)
          } else {
            outputs += output
            output = parser.onPull()
          }
        }
        if (output == StreamEnd) finished = true
      }
      pieces.foreach(piece => if (!finished) drain(parser.parseBytes(ByteString(piece))))
      if (!finished && !parser.onUpstreamFinish()) drain(parser.onPull())
      outputs.result()
    }

    // Feeds the pieces straight to a parser. Returns the bytes this thread allocated and the number of MessageEnds.
    def feedAndMeasure(pieces: Seq[ByteString]): (Long, Int) = {
      val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(GET, None))
      val threads: com.sun.management.ThreadMXBean = java.lang.management.ManagementFactory.getThreadMXBean match {
        case t: com.sun.management.ThreadMXBean if t.isThreadAllocatedMemorySupported =>
          t.setThreadAllocatedMemoryEnabled(true)
          t
        case _ => cancel("thread allocation counters are not supported on this JVM")
      }
      val allocatedBefore = threads.getThreadAllocatedBytes(Thread.currentThread().getId)
      var messageEnds = 0
      pieces.foreach { piece =>
        var output = parser.parseBytes(piece)
        var drained = 0
        // A parser that never asks for more data fails the test instead of hanging it.
        while (output != NeedMoreData) {
          drained += 1
          if (drained > 100) fail("the parser did not ask for more data")
          if (output == MessageEnd) messageEnds += 1
          output = parser.onPull()
        }
      }
      (threads.getThreadAllocatedBytes(Thread.currentThread().getId) - allocatedBefore, messageEnds)
    }

    def strictEqualify[T](x: Either[T, HttpResponse]): Either[T, StrictEqualHttpResponse] =
      x.right.map(new StrictEqualHttpResponse(_))

    def parseTo(expected: HttpResponse*): Matcher[String] = parseTo(GET, expected: _*)
    def parseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[String] =
      multiParseTo(requestMethod, expected: _*).compose(_ :: Nil)

    def multiParseTo(expected: HttpResponse*): Matcher[Seq[String]] = multiParseTo(GET, expected: _*)
    def multiParseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[Seq[String]] =
      rawMultiParseTo(requestMethod, expected: _*).compose(_ map prep)

    def rawMultiParseTo(expected: HttpResponse*): Matcher[Seq[String]] = rawMultiParseTo(GET, expected: _*)
    def rawMultiParseTo(requestMethod: HttpMethod, expected: HttpResponse*): Matcher[Seq[String]] =
      generalRawMultiParseTo(requestMethod, expected.map(Right(_)): _*)

    def parseToError(error: ResponseOutput): Matcher[String] = generalMultiParseTo(Left(error)).compose(_ :: Nil)

    def generalMultiParseTo(expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(expected: _*).compose(_ map prep)

    def generalRawMultiParseTo(expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      generalRawMultiParseTo(GET, expected: _*)
    def generalRawMultiParseTo(requestMethod: HttpMethod, expected: Either[ResponseOutput, HttpResponse]*): Matcher[Seq[String]] =
      equal(expected.map(strictEqualify))
        .matcher[Seq[Either[ResponseOutput, StrictEqualHttpResponse]]] compose { (input: Seq[String]) =>
          collectBlocking {
            rawParse(requestMethod, input: _*)
              .mapAsync(1) {
                case Right(response) => compactEntity(response.entity).fast.map(x => Right(response.withEntity(x)))
                case Left(error)     => FastFuture.successful(Left(error))
              }
          }.map(strictEqualify)
        }

    def rawParse(requestMethod: HttpMethod, input: String*): Source[Either[ResponseOutput, HttpResponse], NotUsed] =
      Source(input.toList)
        .map(bytes => SessionBytes(TLSPlacebo.dummySession, ByteString(bytes)))
        .via(newParserStage(requestMethod)).named("parser")
        .splitWhen(x => x.isInstanceOf[MessageStart] || x.isInstanceOf[EntityStreamError])
        .prefixAndTail(1)
        .collect {
          case (Seq(ResponseStart(statusCode, protocol, attributes, headers, createEntity, close)), entityParts) =>
            closeAfterResponseCompletion :+= close
            Right(new HttpResponse(statusCode, headers, attributes, createEntity(entityParts), protocol))
          case (Seq(x @ (MessageStartError(_, _) | EntityStreamError(_))), tail) =>
            tail.runWith(Sink.ignore)
            Left(x)
        }.concatSubstreams

    // input characters are sent as the bytes of the same ISO-8859-1 code points
    def firstOutput(input: String, split: Boolean): ResponseOutput = {
      val all = ByteString.fromArrayUnsafe(input.getBytes("ISO-8859-1"))
      val chunks = if (split) all.toArray.toList.map(b => ByteString(b)) else List(all)
      Source(chunks).map(SessionBytes(TLSPlacebo.dummySession, _)).via(newParserStage()).named("parser")
        .runWith(Sink.head).awaitResult(awaitAtMost)
    }

    def collectBlocking[T](source: Source[T, Any], timeout: FiniteDuration = 1000.millis.dilated): Seq[T] =
      Await.result(source.limit(100000).runWith(Sink.seq), timeout)

    protected def parserSettings: ParserSettings = ParserSettings(system)

    def newParserStage(requestMethod: HttpMethod = GET) = {
      val parser = new HttpResponseParser(parserSettings, HttpHeaderParser(parserSettings, system.log))
      parser.setContextForNextResponse(HttpResponseParser.ResponseContext(requestMethod, None))

      // Note that this GraphStage mutates the HttpMessageParser instance, use with caution.
      new GraphStage[FlowShape[SessionBytes, ResponseOutput]] {
        val in: Inlet[SessionBytes] = Inlet("HttpResponseParser.in")
        val out: Outlet[ResponseOutput] = Outlet("HttpResponseParser.out")
        override val shape: FlowShape[SessionBytes, ResponseOutput] = FlowShape(in, out)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with InHandler with OutHandler {
            override def onPush(): Unit = handleParserOutput(parser.parseSessionBytes(grab(in)))
            override def onPull(): Unit = handleParserOutput(parser.onPull())

            override def onUpstreamFinish(): Unit =
              if (parser.onUpstreamFinish()) completeStage()
              else if (isAvailable(out)) handleParserOutput(parser.onPull())

            private def handleParserOutput(output: ResponseOutput): Unit = {
              output match {
                case StreamEnd    => completeStage()
                case NeedMoreData => pull(in)
                case x            => push(out, x)
              }
            }

            setHandlers(in, out, this)
          }
      }

    }

    private def compactEntity(entity: ResponseEntity): Future[ResponseEntity] =
      entity match {
        case x: HttpEntity.Chunked => compactEntityChunks(x.chunks).fast.map(compacted => x.copy(chunks = compacted))
        case _                     => entity.toStrict(awaitAtMost)
      }

    private def compactEntityChunks(data: Source[ChunkStreamPart, Any]): Future[Source[ChunkStreamPart, Any]] =
      data.limit(100000).runWith(Sink.seq)
        .fast.map(source(_: _*))
        .fast.recover { case _: NoSuchElementException => source() }

    def prep(response: String) = response.stripMargin.replaceAll("(?<!\r)\n", newLine)
    def crlf(chunkFraming: String) = chunkFraming.stripMargin.replace("\n", "\r\n")

    def source[T](elems: T*): Source[T, NotUsed] = Source(elems.toList)
  }
}

class ResponseParserCRLFSpec extends ResponseParserSpec("CRLF", "\r\n")

class ResponseParserLFSpec extends ResponseParserSpec("LF", "\n")
