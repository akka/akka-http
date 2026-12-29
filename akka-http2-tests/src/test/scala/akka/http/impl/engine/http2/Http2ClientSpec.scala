/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.NotUsed
import akka.event.Logging
import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.impl.engine.http2.Http2Protocol.FrameType
import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import akka.http.impl.engine.server.HttpAttributes
import akka.http.impl.engine.ws.ByteStringSinkProbe
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.impl.util.LogByteStringTools
import akka.http.scaladsl.client.RequestBuilding.Get
import akka.http.scaladsl.client.RequestBuilding.Post
import akka.http.scaladsl.model.HttpEntity.Chunk
import akka.http.scaladsl.model.HttpEntity.ChunkStreamPart
import akka.http.scaladsl.model.HttpEntity.Chunked
import akka.http.scaladsl.model.HttpEntity.LastChunk
import akka.http.scaladsl.model.HttpMethods.GET
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.http.scaladsl.model.headers.CacheDirectives._
import akka.http.scaladsl.model.headers.{ Host, RawHeader, `Access-Control-Allow-Origin`, `Cache-Control`, `Content-Length`, `Content-Type` }
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.stream.Attributes
import akka.stream.Attributes.LogLevels
import akka.stream.scaladsl.BidiFlow
import akka.stream.scaladsl.Flow
import akka.stream.scaladsl.Sink
import akka.stream.scaladsl.Source
import akka.stream.testkit.TestPublisher
import akka.stream.testkit.TestSubscriber
import akka.stream.testkit.scaladsl.StreamTestKit
import akka.stream.testkit.scaladsl.TestSink
import akka.testkit.EventFilter
import akka.testkit.TestDuration
import akka.util.ByteString
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.PatienceConfiguration.Timeout

import javax.net.ssl.SSLContext
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.collection.immutable

/**
 * This tests the http2 client protocol logic.
 *
 * Tests typically:
 * * provide outgoing application-level requests
 * * if applicable: validate the constructed outgoing frames
 * * if applicable: provide response frames
 * * validate the produced application-level responses
 */
class Http2ClientSpec extends AkkaSpecWithMaterializer("""
    akka.http.client.remote-address-header = on
    akka.http.client.http2.log-frames = on
    akka.http.client.http2.completion-timeout = 500ms
  """)
  with Eventually {

  override implicit val patience = PatienceConfig(5.seconds, 5.seconds)
  override def failOnSevereMessages: Boolean = true

  "The Http/2 client implementation" should {
    "support simple round-trips" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with NetProbes {

        val defaultExpectedHeaders = Seq(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":authority" -> "www.example.com",
          ":path" -> "/",
          "content-length" -> "0",
          "user-agent" -> ClientConnectionSettings(system).userAgentHeader.get.value
        )

        def requestResponseRoundtrip(
          streamId:         Int,
          request:          HttpRequest,
          expectedHeaders:  Seq[(String, String)],
          response:         Seq[FrameEvent],
          expectedResponse: HttpResponse
        ): Unit = {
          user.emitRequest(request)

          network.expectDecodedResponseHEADERSPairs(streamId) should contain theSameElementsAs (expectedHeaders.filter(_._1 != "date"))
          response.foreach(network.sendFrame)

          val receivedResponse = user.expectResponse()
          receivedResponse.status shouldBe expectedResponse.status
          receivedResponse.headers shouldBe expectedResponse.headers
          receivedResponse.entity.contentType shouldBe expectedResponse.entity.contentType
          receivedResponse.entity.dataBytes.runFold(ByteString())(_ ++ _).futureValue shouldBe expectedResponse.entity.dataBytes.runFold(ByteString())(_ ++ _).futureValue
        }
      }

      "GET request in one HEADERS frame" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          request = HttpRequest(uri = "https://www.example.com/"),
          expectedHeaders = defaultExpectedHeaders,
          response = Seq(
            // TODO shouldn't this produce an error since stream '1' is already the outgoing stream?
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None)
          ),
          expectedResponse = HPackSpecExamples.FirstResponse
        )
      }

      "GOAWAY when the response has an invalid headers frame" inAssertAllStagesStopped new TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(HttpRequest(uri = "http://www.example.com/"))
        network.expect[HeadersFrame]()

        val headerBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendFrame(HeadersFrame(streamId, endStream = true, endHeaders = true, headerBlock, None))

        val (_, error) = network.expectGOAWAY(1)
        error should ===(ErrorCode.COMPRESSION_ERROR)

        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("COMPRESSION_ERROR")
        network.toNet.expectComplete()
      }

      "GOAWAY when the response has a frame larger than the max frame size" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(HttpRequest(uri = "http://www.example.com/"))
        network.expect[HeadersFrame]()

        network.sendFrame(FrameType.DATA, ByteFlag.Zero, 1, ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize + 1)))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.FRAME_SIZE_ERROR)

        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("FRAME_SIZE_ERROR")
        network.toNet.expectComplete()
      }

      "GOAWAY when the response to a second request on different stream has an invalid headers frame" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          request = HttpRequest(uri = "https://www.example.com/"),
          expectedHeaders = defaultExpectedHeaders,
          response = Seq(
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None)
          ),
          expectedResponse = HPackSpecExamples.FirstResponse
        )

        user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
        network.expect[HeadersFrame]()

        val incorrectHeaderBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendHEADERS(3, endStream = true, endHeaders = true, headerBlockFragment = incorrectHeaderBlock)

        val (_, errorCode) = network.expectGOAWAY(3)
        errorCode should ===(ErrorCode.COMPRESSION_ERROR)
      }

      "fail the response with the cause when a response header value contains DEL" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200", "x-note" -> "a\u007Fb")))
        val error = user.responseIn.expectError()
        error.getMessage should include("Illegal character")
        error.getMessage should not include ":status"
      }

      "deliver the trailers of a valid trailer block" inAssertAllStagesStopped new WaitingForChunkedResponse {
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq("grpc-status" -> "0", "x-trace" -> "1")))
        chunksIn.expectNext().asInstanceOf[LastChunk].trailer.map(h => h.name -> h.value) should ===(List("grpc-status" -> "0", "x-trace" -> "1"))
        chunksIn.expectComplete()
      }

      Seq(
        ("non-numeric content-length", Seq(":status" -> "200", "content-length" -> "abc"), "content-length"),
        ("19 digit content-length", Seq(":status" -> "200", "content-length" -> ("9" * 19)), "content-length"),
        ("repeated content-length", Seq(":status" -> "200", "content-length" -> "5", "content-length" -> "5"), "more than one content-length"),
        ("non-numeric :status", Seq(":status" -> "abc"), "Invalid :status"),
        ("too short :status", Seq(":status" -> "20"), "Invalid :status"),
        ("too long :status", Seq(":status" -> "2000"), "Invalid :status"),
        ("out of range :status", Seq(":status" -> "099"), "Illegal response status code"),
        ("unknown pseudo-header", Seq(":status" -> "200", ":unknown" -> "x"), ":unknown"),
        ("uppercase header name", Seq(":status" -> "200", "X-Upper" -> "x"), "X-Upper"),
        ("connection header", Seq(":status" -> "200", "connection" -> "close"), "Connection"),
        ("NUL in value", Seq(":status" -> "200", "x-foo" -> "a\u0000b"), "Illegal character '\\u0000' in value of header 'x-foo'"),
        ("CR in value", Seq(":status" -> "200", "x-foo" -> "a\rb"), "Illegal character '\\r' in value of header 'x-foo'"),
        ("LF in value", Seq(":status" -> "200", "x-foo" -> "a\nb"), "Illegal character '\\n' in value of header 'x-foo'"),
        ("CRLF in name", Seq(":status" -> "200", "x\r\ny" -> "x"), "Illegal character '\\r' in header name 'x\\r\\ny'"),
        ("control character in cookie", Seq(":status" -> "200", "cookie" -> "a=b\u0001"), "Illegal character"),
        ("request pseudo-header", Seq(":status" -> "200", ":path" -> "/"), "':path'"),
        ("missing :status", Seq("x-foo" -> "x"), "Mandatory pseudo-header ':status'")
      ).foreach {
          case (name, headerPairs, expectedMessage) =>
            s"fail the connection with PROTOCOL_ERROR for malformed response ($name)" inAssertAllStagesStopped new TestSetup with NetProbes {
              user.responseIn.request(1)
              user.emitRequest(Get("/"))
              network.expectDecodedHEADERS(1, endStream = true)
              network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
              val error = user.responseIn.expectError()
              error shouldBe a[Http2Compliance.Http2ProtocolException]
              error.asInstanceOf[Http2Compliance.Http2ProtocolException].errorCode should ===(ErrorCode.PROTOCOL_ERROR)
              error.getMessage should include(expectedMessage)
              error.getMessage should startWith("Malformed response: ")
              error.getMessage should not include "Malformed request"
              error.getMessage.exists(c => c == '\r' || c == '\n' || c == '\u0000') should ===(false)
            }
        }

      Seq(200, 299, 520, 530).foreach { code =>
        s"accept response with :status $code and a body" inAssertAllStagesStopped new TestSetup with NetProbes {
          user.responseIn.request(1)
          user.emitRequest(Get("/"))
          network.expectDecodedHEADERS(1, endStream = true)
          network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> code.toString)))
          val response = user.expectResponse()
          response.status.intValue should ===(code)
          network.sendDATA(1, endStream = true, ByteString("hello"))
          ByteStringSinkProbe(response.entity.dataBytes).expectBytes(5)
        }
      }

      Seq(204, 304).foreach { code =>
        s"accept response with :status $code and END_STREAM" inAssertAllStagesStopped new TestSetup with NetProbes {
          user.responseIn.request(1)
          user.emitRequest(Get("/"))
          network.expectDecodedHEADERS(1, endStream = true)
          network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> code.toString)))
          user.expectResponse().status.intValue should ===(code)
          network.expectNoBytes()
        }
      }

      "GOAWAY(PROTOCOL_ERROR) when DATA arrives on stream 0" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendFrame(FrameType.DATA, ByteFlag.Zero, 0, ByteString("a"))
        val (_, errorCode) = network.expectGOAWAY()
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)
      }

      "use custom status codes from the parser settings for unregistered codes" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings: ClientConnectionSettings =
          super.settings.withParserSettings(
            super.settings.parserSettings.withCustomStatusCodes(StatusCodes.custom(700, "Custom", "", isSuccess = true, allowsEntity = true)))

        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "700")))
        val status = user.expectResponse().status
        status.intValue should ===(700)
        status.reason should ===("Custom")
      }

      "prefer registered status codes over custom status codes from the parser settings" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings: ClientConnectionSettings =
          super.settings.withParserSettings(
            super.settings.parserSettings.withCustomStatusCodes(StatusCodes.custom(200, "Custom", "")))

        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200")))
        user.expectResponse().status.reason should ===("OK")
      }

      "report the cause when a response header is rejected during decompression" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200", "connection" -> "close")))
        user.responseIn.expectError().getMessage should include("Header 'Connection' must not be used with HTTP/2")
      }

      "drop connection-specific response header fields and deliver the response" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(
          ":status" -> "200", "keep-alive" -> "timeout=5", "x-before" -> "1", "upgrade" -> "h2,h2c", "proxy-connection" -> "keep-alive", "x-after" -> "2")))
        val response = user.expectResponse()
        response.status should ===(StatusCodes.OK)
        response.headers.map(h => h.name -> h.value) should ===(Seq("x-before" -> "1", "x-after" -> "2"))
      }

      abstract class WaitingForChunkedResponse extends TestSetup with NetProbes {
        user.responseIn.request(1)
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(1, endStream = true)
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200", "content-type" -> "application/octet-stream")))
        val chunksIn = user.expectResponse().entity.asInstanceOf[Chunked].chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
        network.sendDATA(1, endStream = false, ByteString("abc"))
        chunksIn.request(3)
        chunksIn.expectNext() should be(Chunk(ByteString("abc")))
      }

      "keep valid trailers and drop connection-specific fields in a trailer block" inAssertAllStagesStopped new WaitingForChunkedResponse {
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(
          "grpc-status" -> "0", "keep-alive" -> "timeout=5", "x-trace" -> "1")))
        chunksIn.expectNext().asInstanceOf[LastChunk].trailer.map(h => h.name -> h.value) should ===(List("grpc-status" -> "0", "x-trace" -> "1"))
        chunksIn.expectComplete()
      }

      Seq(
        ("DEL in value", Seq("grpc-status" -> "0", "x-note" -> "a\u007Fb"), "Illegal character"),
        ("uppercase name", Seq("grpc-status" -> "0", "X-Trace" -> "1"), "X-Trace"),
        ("NUL in value", Seq("grpc-status" -> "0", "x-trace" -> "a\u0000b"), "Illegal character '\\u0000' in value of header 'x-trace'"),
        ("CRLF in name", Seq("grpc-status" -> "0", "x\r\ny" -> "1"), "Illegal character '\\r' in header name 'x\\r\\ny'"),
        ("pseudo-header", Seq("grpc-status" -> "0", ":status" -> "200"), ":status"),
        ("request pseudo-header", Seq("grpc-status" -> "0", ":path" -> "/"), ":path"),
        ("connection header", Seq("grpc-status" -> "0", "connection" -> "close"), "Connection")
      ).foreach {
          case (name, headerPairs, expectedMessage) =>
            s"fail the entity stream with the cause for a malformed trailer block ($name)" inAssertAllStagesStopped new WaitingForChunkedResponse {
              network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
              val error = chunksIn.expectError()
              error shouldBe a[Http2Compliance.Http2ProtocolException]
              error.getMessage should startWith("Malformed response trailer: ")
              error.getMessage should include(expectedMessage)
              error.getMessage.exists(c => c == '\r' || c == '\n' || c == '\u0000') should ===(false)
            }
        }

      "GOAWAY when the response has headers mid stream" inAssertAllStagesStopped new TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)

        network.sendHEADERS(streamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          RawHeader("content-type", "application/octet-stream")
        ))

        val response = user.expectResponse()
        response.entity shouldBe a[Chunked]

        network.sendDATA(streamId, endStream = false, ByteString("asdf"))
        network.expectFrameFlagsStreamIdAndPayload(FrameType.WINDOW_UPDATE)

        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader("X-mid-stream", "badvalue")))

        val goAwayFrame = network.expect[GoAwayFrame]()
        goAwayFrame.errorCode should ===(ErrorCode.PROTOCOL_ERROR)
        goAwayFrame.debug.utf8String should ===("Got unexpected mid-stream HEADERS frame")
      }

      "GOAWAY with PROTOCOL_ERROR when the server sends HEADERS on an odd stream the client never opened" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId = 1, endStream = true)

        // the client opens every stream itself, so stream 1001 is idle; a response on it is a protocol error
        network.sendHEADERS(1001, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200", "x-unsolicited" -> "yes")))

        network.expect[GoAwayFrame]().errorCode should ===(ErrorCode.PROTOCOL_ERROR)

        // no response is delivered, the request in flight on stream 1 fails with the connection
        user.responseIn.request(1)
        user.responseIn.expectError()
      }

      "GOAWAY with PROTOCOL_ERROR when the server sends HEADERS on an even (server-initiated) stream" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId = 1, endStream = true)

        network.sendHEADERS(2, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq(":status" -> "200", "x-unsolicited" -> "even")))

        network.expect[GoAwayFrame]().errorCode should ===(ErrorCode.PROTOCOL_ERROR)

        // no response is delivered, the request in flight on stream 1 fails with the connection
        user.responseIn.request(1)
        user.responseIn.expectError()
      }

      "Three consecutive GET requests" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        import akka.http.scaladsl.model.headers.CacheDirectives._
        import headers.`Cache-Control`
        val requestHeaders = defaultExpectedHeaders
        requestResponseRoundtrip(
          streamId = 1,
          request = HttpRequest(GET, "https://www.example.com/"),
          expectedHeaders = requestHeaders,
          response = Seq(
            HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None)
          ),
          expectedResponse = HPackSpecExamples.FirstResponse
        )
        requestResponseRoundtrip(
          streamId = 3,
          request = HttpRequest(GET, uri = "https://www.example.com/", Vector(`Cache-Control`(`no-cache`))),
          expectedHeaders = requestHeaders :+ ("cache-control" -> "no-cache"),
          response = Seq(
            HeadersFrame(streamId = 3, endStream = true, endHeaders = true, HPackSpecExamples.C62SecondResponseWithHuffman, None)
          ),
          expectedResponse = HPackSpecExamples.SecondResponse
        )
        requestResponseRoundtrip(
          streamId = 5,
          request = HttpRequest(HttpMethods.GET, "https://www.example.com/", Vector(RawHeader("custom-key", "custom-value"))),
          expectedHeaders = requestHeaders :+ ("custom-key" -> "custom-value"),
          response = Seq(
            HeadersFrame(streamId = 5, endStream = true, endHeaders = true, HPackSpecExamples.C63ThirdResponseWithHuffman, None)
          ),
          expectedResponse = HPackSpecExamples.ThirdResponseModeled
        )
      }

      "accept response with one HEADERS and one CONTINUATION frame" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expect[HeadersFrame]()

        val headerBlock = HPackSpecExamples.C61FirstResponseWithHuffman
        val fragment1 = headerBlock.take(8) // must be grouped by octets
        val fragment2 = headerBlock.drop(8)
        network.sendHEADERS(0x1, endStream = true, endHeaders = false, fragment1)
        network.sendCONTINUATION(0x1, endHeaders = true, fragment2)
        user.expectResponse().headers should be(HPackSpecExamples.FirstResponse.headers)
      }

      "accept response with one HEADERS and two CONTINUATION frames" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expect[HeadersFrame]()

        val headerBlock = HPackSpecExamples.C61FirstResponseWithHuffman
        val fragment1 = headerBlock.take(8) // must be grouped by octets
        val fragment2 = headerBlock.drop(8).take(8)
        val fragment3 = headerBlock.drop(16)
        network.sendHEADERS(0x1, endStream = true, endHeaders = false, fragment1)
        network.sendCONTINUATION(0x1, endHeaders = false, fragment2)
        network.sendCONTINUATION(0x1, endHeaders = true, fragment3)
        user.expectResponse().headers should be(HPackSpecExamples.FirstResponse.headers)
      }

      "reject a response header block that exceeds max-header-block-size" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings: ClientConnectionSettings = super.settings.mapHttp2Settings(_.withMaxHeaderBlockSize(50))

        user.emitRequest(Get("https://www.example.com/"))
        network.expect[HeadersFrame]()

        network.sendHEADERS(0x1, endStream = true, endHeaders = false, ByteString(Array.fill(40)(0.toByte)))
        network.sendCONTINUATION(0x1, endHeaders = false, ByteString(Array.fill(40)(0.toByte)))

        val (_, errorCode) = network.expectGOAWAY(1)
        errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
      }

      "automatically add `date` header" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expectDecodedHEADERS(0x1, endStream = true).headers.exists(_.is("date"))
      }

      "parse headers to modeled headers" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("https://www.example.com/"))
        network.expect[HeadersFrame]()

        network.sendHEADERS(0x1, true, Seq(
          RawHeader(":status", "401"),
          RawHeader("cache-control", "no-cache"),
          RawHeader("cache-control", "max-age=1000"),
          RawHeader("access-control-allow-origin", "*")
        ))

        val response = user.expectResponse()
        response.status should be(StatusCodes.Unauthorized)
        response.headers should contain(`Cache-Control`(`no-cache`))
        response.headers should contain(`Cache-Control`(`max-age`(1000)))
        response.headers should contain(`Access-Control-Allow-Origin`.`*`)
      }

      "acknowledge change to SETTINGS_HEADER_TABLE_SIZE in next HEADER frame" inAssertAllStagesStopped new TestSetup with NetProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 8192)
        network.expectSettingsAck()

        user.emitRequest(Get("/"))
        val headerPayload = network.expectHeaderBlock(1)

        // Dynamic Table Size Update (https://tools.ietf.org/html/rfc7541#section-6.3) is
        //
        // 0   1   2   3   4   5   6   7
        // +---+---+---+---+---+---+---+---+
        // | 0 | 0 | 1 |   Max size (5+)   |
        // +---+---------------------------+
        //
        // 8192 is 10000000000000 = 14 bits, i.e. needs more than 4 bits
        // 8192 - 16 = 8176 = 111111 1110000
        // 001 11111 = 63
        // 1 1110000 = 225
        // 0 0111111 = 63

        val dynamicTableUpdateTo8192 = ByteString(63, 225, 63)
        headerPayload.take(3) shouldBe dynamicTableUpdateTo8192
      }
    }

    "handle interim responses" should {
      Seq(HttpMethods.GET, HttpMethods.HEAD).foreach { method =>
        Seq(100, 101, 103, 199).foreach { code =>
          s"skip a $code response to a $method request and deliver the response that follows" inAssertAllStagesStopped new TwoRequestsInFlight(HttpRequest(method, "/")) {
            sendStatus(1, code, endStream = false)
            expectNothingSent()
            sendStatus(1, 200, endStream = true)
            user.expectResponse().status should ===(StatusCodes.OK)
            secondStreamShouldWork()
          }
        }
      }
      Seq(
        "1ab" -> Seq(":status" -> "1ab"),
        "10" -> Seq(":status" -> "10"),
        "1000" -> Seq(":status" -> "1000"),
        "103 and 200" -> Seq(":status" -> "103", ":status" -> "200"),
        "103 twice" -> Seq(":status" -> "103", ":status" -> "103"),
        "103 and 204" -> Seq(":status" -> "103", ":status" -> "204"),
        "204 twice" -> Seq(":status" -> "204", ":status" -> "204")
      ).foreach {
          case (name, headerPairs) =>
            s"not skip a response with a malformed :status ($name)" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
              user.responseIn.request(1)
              network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
              val error = user.responseIn.expectError()
              error shouldBe a[Http2Compliance.Http2ProtocolException]
              error.getMessage should startWith("Malformed response: ")
              error.getMessage should include(":status")
            }
        }
      "keep other requests working when a 1xx response ends the stream" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        sendStatus(1, 103, endStream = true)
        user.expectResponse()
        streamShouldBeReleased()
        secondStreamShouldWork()
      }
      "skip several interim responses in a row and deliver the entity of the response that follows" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        Seq(100, 103, 103, 102).foreach(sendStatus(1, _, endStream = false))
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", "5"), RawHeader("x-final", "yes")))
        val response = user.expectResponse()
        response.status should ===(StatusCodes.OK)
        response.headers should ===(Seq(RawHeader("x-final", "yes")))
        network.sendDATA(1, endStream = true, ByteString("hello"))
        ByteStringSinkProbe(response.entity.dataBytes).expectUtf8EncodedString("hello")
        secondStreamShouldWork()
      }
      "keep sending the request entity after an interim response" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 100, endStream = false)
        entityDataOut.sendNext(ByteString("abc"))
        network.expectDATA(1, endStream = false, ByteString("abc"))
        sendStatus(1, 103, endStream = false)
        entityDataOut.sendNext(ByteString("def"))
        entityDataOut.sendComplete()
        network.expectDATA(1, endStream = true, ByteString("def"))
        sendStatus(1, 103, endStream = false)
        sendStatus(1, 200, endStream = true)
        user.expectResponse().status should ===(StatusCodes.OK)
        secondStreamShouldWork()
      }
      "keep sending the request entity when the response after an interim response is complete" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 103, endStream = false)
        sendStatus(1, 200, endStream = true)
        user.expectResponse().status should ===(StatusCodes.OK)
        entityDataOut.sendNext(ByteString("abc"))
        entityDataOut.sendComplete()
        network.expectDATA(1, endStream = true, ByteString("abc"))
        secondStreamShouldWork()
      }
      "fail the connection stream when the peer resets a stream after an interim response" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 103, endStream = false)
        network.sendRST_STREAM(1, ErrorCode.REFUSED_STREAM)
        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage shouldBe "Stream with ID [1] was closed by peer with code REFUSED_STREAM(0x07)"
        entityDataOut.expectCancellation()
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "GOAWAY with PROTOCOL_ERROR when DATA follows an interim response" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        sendStatus(1, 103, endStream = false)
        network.sendDATA(1, endStream = true, ByteString("a"))
        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "deliver the response up to the GOAWAY last stream id and refuse the other request after interim responses" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        sendStatus(1, 103, endStream = false)
        sendStatus(3, 103, endStream = false)
        network.sendFrame(GoAwayFrame(1, ErrorCode.NO_ERROR))
        sendStatus(1, 103, endStream = false)
        sendStatus(1, 200, endStream = true)
        user.expectResponse().status should ===(StatusCodes.OK)
        user.responseIn.expectError().getMessage should include("REFUSED_STREAM")
      }
    }
    "handle 204 and 304 responses that do not end the stream" should {
      val responses = for { method <- Seq(HttpMethods.GET, HttpMethods.HEAD); code <- Seq(204, 304) } yield (method, code)

      responses.foreach {
        case (method, code) =>
          def expectNoContentResponse(setup: TwoRequestsInFlight): Unit = {
            setup.network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", code.toString), RawHeader("content-length", "5")))
            val response = setup.user.expectResponse()
            response.status.intValue should ===(code)
            response.entity.isKnownEmpty should ===(true)
          }

          s"end the stream without a reset on an empty DATA frame ($method, $code)" inAssertAllStagesStopped new TwoRequestsInFlight(HttpRequest(method, "/")) {
            expectNoContentResponse(this)
            network.sendDATA(1, endStream = false, ByteString.empty)
            network.sendDATA(1, endStream = true, ByteString.empty)
            expectNothingSent()
            streamShouldBeReleased()
            secondStreamShouldWork()
          }
          s"end the stream without a reset on trailers ($method, $code)" inAssertAllStagesStopped new TwoRequestsInFlight(HttpRequest(method, "/")) {
            expectNoContentResponse(this)
            network.sendHEADERS(1, endStream = true, Seq(RawHeader("x-trailer", "a")))
            expectNothingSent()
            streamShouldBeReleased()
            secondStreamShouldWork()
          }
          s"reset the stream on DATA with content and credit it once ($method, $code)" inAssertAllStagesStopped new TwoRequestsInFlight(HttpRequest(method, "/")) {
            expectNoContentResponse(this)
            (1 to 10).foreach(_ => network.sendPaddedDATA(1, ByteString.empty, 255))
            network.sendPaddedDATA(1, ByteString("abcde"), 255)
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR))
            network.sendDATAInFrames(1, 2 * Http2Protocol.InitialMaxFrameSize) // sent before the peer saw the reset
            network.expectNoFramesExceptWindowUpdates()
            network.streamWindowUpdates should be(empty)
            network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
            streamShouldBeReleased()
            secondStreamShouldWork()
          }
      }
      "keep sending the request entity when the server ends the stream first" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 204, endStream = false)
        user.expectResponse().status should ===(StatusCodes.NoContent)
        network.sendDATA(1, endStream = true, ByteString.empty)
        entityDataOut.sendNext(ByteString("abc"))
        entityDataOut.sendComplete()
        network.expectDATA(1, endStream = true, ByteString("abc"))
        streamShouldBeReleased()
        secondStreamShouldWork()
      }
      "not reset the stream when the request entity ends first" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 204, endStream = false)
        user.expectResponse().status should ===(StatusCodes.NoContent)
        entityDataOut.sendNext(ByteString("abc"))
        entityDataOut.sendComplete()
        network.expectDATA(1, endStream = true, ByteString("abc"))
        expectNothingSent()
        network.sendDATA(1, endStream = true, ByteString.empty)
        expectNothingSent()
        streamShouldBeReleased()
        secondStreamShouldWork()
      }
      "cancel the request entity when DATA with content arrives" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 204, endStream = false)
        user.expectResponse().status should ===(StatusCodes.NoContent)
        network.sendDATA(1, endStream = false, ByteString("a"))
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, ErrorCode.PROTOCOL_ERROR))
        entityDataOut.expectCancellation()
        streamShouldBeReleased()
        secondStreamShouldWork()
      }
      "keep the stream open until the server resets it when the server does not end it" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        sendStatus(1, 204, endStream = false)
        user.expectResponse().status should ===(StatusCodes.NoContent)
        user.emitRequest(Get("/third"))
        network.expectNoBytes(100.millis) // both streams are in use
        network.sendRST_STREAM(1, ErrorCode.NO_ERROR)
        network.expect[HeadersFrame]().streamId should ===(5)
        sendStatus(5, 200, endStream = true)
        user.expectResponse().status should ===(StatusCodes.OK)
        secondStreamShouldWork()
      }
      "complete the connection after the completion timeout when the server does not end the stream" inAssertAllStagesStopped new TwoRequestsInFlight(Get("/")) {
        sendStatus(1, 204, endStream = false)
        user.expectResponse().status should ===(StatusCodes.NoContent)
        secondStreamShouldWork()
        user.requestOut.sendComplete()
        user.responseIn.expectComplete()
        network.toNet.expectComplete()
      }
    }

    "support stream for response data" should {
      abstract class WaitingForResponse extends TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val TheStreamId = network.expect[HeadersFrame]().streamId
      }
      abstract class WaitingForResponseData extends WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
      }
      "send data frames to entity stream" inAssertAllStagesStopped new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        entityDataIn.expectBytes(data1)

        val data2 = ByteString("zyxwvu")
        network.sendDATA(TheStreamId, endStream = false, data2)
        entityDataIn.expectBytes(data2)

        val data3 = ByteString("mnopq")
        network.sendDATA(TheStreamId, endStream = true, data3)
        entityDataIn.expectBytes(data3)
        entityDataIn.expectComplete()
      }
      "handle content-length and content-type of incoming response" inAssertAllStagesStopped new WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          `Content-Type`(ContentTypes.`application/json`),
          `Content-Length`(2000)
        ))

        val response = user.expectResponse()
        response.entity.contentType should ===(ContentTypes.`application/json`)

        // FIXME: contentLength is not reported in all cases with HTTP/2
        // see https://github.com/akka/akka-http/issues/3843
        // response.entity.isIndefiniteLength should ===(false)
        // response.entity.contentLengthOption should ===(Some(2000L))

        network.sendDATA(TheStreamId, endStream = false, ByteString("x" * 1000))
        network.sendDATA(TheStreamId, endStream = true, ByteString("x" * 1000))

        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.expectBytes(2000)
        entityDataIn.expectComplete()
      }
      def withMaxContentLength(settings: ClientConnectionSettings, max: Long = 10) = settings.withParserSettings(settings.parserSettings.withMaxContentLength(max))
      abstract class WaitingForResponseWithLength(length: Long) extends WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          `Content-Type`(ContentTypes.`application/octet-stream`),
          `Content-Length`(length)
        ))
        val response = user.expectResponse()
      }
      "fail entity stream when declared content-length exceeds max-content-length" inAssertAllStagesStopped new WaitingForResponseWithLength(100) {
        override def settings: ClientConnectionSettings = withMaxContentLength(super.settings)
        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        network.sendDATA(TheStreamId, endStream = false, ByteString("x" * 50))
        entityDataIn.request(1)
        entityDataIn.expectError() shouldBe an[EntityStreamSizeException]
      }
      "accept entity with declared content-length within max-content-length" inAssertAllStagesStopped new WaitingForResponseWithLength(10) {
        override def settings: ClientConnectionSettings = withMaxContentLength(super.settings)
        network.sendDATA(TheStreamId, endStream = true, ByteString("x" * 10))
        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.expectBytes(10)
        entityDataIn.expectComplete()
      }
      Seq(200 -> "HEAD-style", 204 -> "204", 304 -> "304").foreach {
        case (status, name) =>
          s"not fail a $name response without body that declares a content-length over max-content-length" inAssertAllStagesStopped new TestSetup with NetProbes {
            override def settings: ClientConnectionSettings = withMaxContentLength(super.settings)
            user.emitRequest(if (status == 200) HttpRequest(HttpMethods.HEAD, "/") else Get("/"))
            val TheStreamId = network.expect[HeadersFrame]().streamId
            network.sendHEADERS(TheStreamId, endStream = true, Seq(
              RawHeader(":status", status.toString),
              `Content-Length`(100)
            ))
            val response = user.expectResponse()
            response.status.intValue shouldBe status
            response.entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
          }
      }
      "not limit entities without declared content-length by default" inAssertAllStagesStopped new WaitingForResponseData {
        override def settings: ClientConnectionSettings = withMaxContentLength(super.settings)
        val chunk = ByteString("abcdefgh")
        (1 to 3).foreach { _ =>
          network.sendDATA(TheStreamId, endStream = false, chunk)
          entityDataIn.expectBytes(chunk)
        }
        network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
        entityDataIn.expectComplete()
      }
      "fail entities without declared content-length when limit-undeclared-length-entities is enabled" inAssertAllStagesStopped new WaitingForResponseData {
        override def settings: ClientConnectionSettings =
          withMaxContentLength(super.settings).mapHttp2Settings(_.withLimitUndeclaredLengthEntities(true))
        network.sendDATA(TheStreamId, endStream = false, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("abcdefgh"))
        network.sendDATA(TheStreamId, endStream = false, ByteString("ijklmnop"))
        entityDataIn.expectError() shouldBe an[EntityStreamSizeException]
      }
      abstract class WaitingForResponseWithContentLength(contentLength: Long, request: HttpRequest = Get("/")) extends TestSetup with NetProbes {
        user.emitRequest(request)
        val TheStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", contentLength.toString)))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()

        def expectResetSkippingWindowUpdates(): Unit = {
          var header = network.expectFrameHeader()
          while (header.frameType == FrameType.WINDOW_UPDATE) {
            network.expectBytes(header.payloadLength)
            header = network.expectFrameHeader()
          }
          header.frameType shouldEqual FrameType.RST_STREAM
          ErrorCode.byId(network.expectBytes(header.payloadLength).iterator.getInt(java.nio.ByteOrder.BIG_ENDIAN)) shouldEqual ErrorCode.PROTOCOL_ERROR
        }
      }
      "reset the stream if less data than the content-length is received" inAssertAllStagesStopped new WaitingForResponseWithContentLength(5) {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abc"))
        network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
        entityDataIn.expectError().getMessage should include("content-length")
      }
      "reset the stream if more data than the content-length is received" inAssertAllStagesStopped new WaitingForResponseWithContentLength(3) {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcde"))
        network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
        entityDataIn.expectError().getMessage should include("content-length")
      }
      "reset the stream as soon as the data exceeds the content-length" inAssertAllStagesStopped new WaitingForResponseWithContentLength(3) {
        network.sendDATA(TheStreamId, endStream = false, ByteString("ab"))
        network.sendDATA(TheStreamId, endStream = false, ByteString("cd"))
        expectResetSkippingWindowUpdates()
      }
      "reset the stream if content-length is 0 but DATA is received" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", "0")))
        user.expectResponse()
        network.sendDATA(streamId, endStream = true, ByteString("a"))
        network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
      }
      "keep the connection working after a WINDOW_UPDATE with zero increment while the response is being received" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        network.sendWINDOW_UPDATE(streamId, 0)
        network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
        entityDataIn.expectError()
        network.sendFrame(PingFrame(ack = false, ByteString(1, 2, 3, 4, 5, 6, 7, 8)))
        network.collectFramesUntil(_.isInstanceOf[PingFrame]).last should matchPattern { case PingFrame(true, _) => }
      }
      "fail the response entity and reset the stream if content-length is positive but the response has no body" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200"), RawHeader("content-length", "5")))
        network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
        val response = user.expectResponse()
        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.ensureSubscription()
        entityDataIn.expectError().getMessage should include("content-length")
      }
      "accept data matching the content-length" inAssertAllStagesStopped new WaitingForResponseWithContentLength(5) {
        network.sendDATA(TheStreamId, endStream = false, ByteString("ab"))
        network.sendDATA(TheStreamId, endStream = true, ByteString("cde"))
        entityDataIn.expectBytes(ByteString("ab"))
        entityDataIn.expectBytes(ByteString("cde"))
        entityDataIn.expectComplete()
      }
      "accept padded data matching the content-length without counting the padding" inAssertAllStagesStopped new WaitingForResponseWithContentLength(3) {
        network.sendFrame(FrameType.DATA, new ByteFlag(0x8), TheStreamId, ByteString(4, 'a'.toInt, 'b'.toInt, 'c'.toInt, 0, 0, 0, 0))
        network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
        entityDataIn.expectBytes(ByteString("abc"))
        entityDataIn.expectComplete()
      }
      "accept a response to a HEAD request with content-length and no data" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(HttpRequest(HttpMethods.HEAD, "/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200"), RawHeader("content-length", "1234")))
        user.expectResponse().status should ===(StatusCodes.OK)
        connectionShouldStillBeUsable()
      }
      "accept a 304 response with content-length and no data" inAssertAllStagesStopped new TestSetup with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "304"), RawHeader("content-length", "1234")))
        user.expectResponse().status should ===(StatusCodes.NotModified)
        connectionShouldStillBeUsable()
      }
      "accept a response without content-length and with data" inAssertAllStagesStopped new WaitingForResponseData {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
        entityDataIn.expectBytes(ByteString("abcdef"))
        entityDataIn.expectComplete()
      }
      "fail entity stream if peer sends RST_STREAM frame" inAssertAllStagesStopped new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)

        entityDataIn.expectBytes(data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val error = entityDataIn.expectError()
        error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"
      }
      "not fail the whole connection when one stream is RST twice" inAssertAllStagesStopped new WaitingForResponseData {
        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        val error = entityDataIn.expectError()
        error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"

        // https://http2.github.io/http2-spec/#StreamStates
        // Endpoints MUST ignore WINDOW_UPDATE or RST_STREAM frames received in this state,
        network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)

        connectionShouldStillBeUsable()
      }
      "fail the connection stream without GOAWAY when the peer resets a stream before sending response headers" inAssertAllStagesStopped new WaitingForResponse {
        network.sendRST_STREAM(TheStreamId, ErrorCode.REFUSED_STREAM)

        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error shouldBe a[PeerClosedStreamException]
        error.getMessage shouldBe "Stream with ID [1] was closed by peer with code REFUSED_STREAM(0x07)"
        user.requestOut.expectCancellation()
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "fail the connection stream when the peer resets a stream with NO_ERROR before sending response headers" inAssertAllStagesStopped new WaitingForResponse {
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("NO_ERROR")
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "fail other requests in flight when the peer resets one stream before sending response headers" inAssertAllStagesStopped new WaitingForResponse {
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId

        network.sendRST_STREAM(TheStreamId, ErrorCode.REFUSED_STREAM)

        user.responseIn.ensureSubscription()
        user.responseIn.expectError() shouldBe a[PeerClosedStreamException]
        secondStreamId should not be TheStreamId
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "carry the correlation attributes of the reset request only and fail other response entities generically" inAssertAllStagesStopped new TestSetup with NetProbes {
        case class RequestTag(id: String) extends RequestResponseAssociation
        user.emitRequest(Get("/first").addAttribute(AttributeKey[RequestTag]("tag"), RequestTag("first")))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(firstStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val firstEntityIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        firstEntityIn.ensureSubscription()

        user.emitRequest(Get("/second").addAttribute(AttributeKey[RequestTag]("tag"), RequestTag("second")))
        val secondStreamId = network.expect[HeadersFrame]().streamId
        network.sendRST_STREAM(secondStreamId, ErrorCode.REFUSED_STREAM)

        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error shouldBe a[PeerClosedStreamException]
        error.asInstanceOf[Http2StreamHandling.RequestStreamResetException].correlationAttributes.values.toSeq shouldBe Seq(RequestTag("second"))
        firstEntityIn.expectError() should ===(Http2StreamHandling.ConnectionWasAbortedException)
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "keep the normal end when the peer sends RST_STREAM(NO_ERROR) after a complete response" inAssertAllStagesStopped new WaitingForResponseData {
        network.sendDATA(TheStreamId, endStream = true, ByteString("done"))
        entityDataIn.expectBytes(ByteString("done"))
        entityDataIn.expectComplete()

        network.pollForWindowUpdates(100.millis)
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

        connectionShouldStillBeUsable()
      }
      // the client reads the first chunk of a response entity eagerly, so the data has to span several chunks to stay buffered
      abstract class WaitingForResponseDataInSmallChunks extends WaitingForResponseData {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2))
      }
      "keep a complete partly read response entity readable when the peer sends RST_STREAM(NO_ERROR)" inAssertAllStagesStopped new WaitingForResponseDataInSmallChunks {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

        entityDataIn.expectBytes(ByteString("cdefgh"))
        entityDataIn.expectComplete()

        network.pollForWindowUpdates(100.millis)
        connectionShouldStillBeUsable()
      }
      "keep a complete response entity readable and cancel the request entity when the peer sends RST_STREAM(NO_ERROR) while the request is still streaming" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with NetProbes {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2))

        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val streamId = network.expect[HeadersFrame]().streamId
        entityDataOut.sendNext(ByteString("abc"))
        network.expectDATA(streamId, endStream = false, ByteString("abc"))
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))

        network.sendRST_STREAM(streamId, ErrorCode.NO_ERROR)
        entityDataOut.expectCancellation()
        // the peer may answer request DATA that was in flight with further resets
        network.sendRST_STREAM(streamId, ErrorCode.STREAM_CLOSED)
        user.emitRequest(Get("/"))
        network.expectNoFramesExceptWindowUpdates() // the response entity is not read yet, so the only stream is in use

        entityDataIn.expectBytes(ByteString("cdefgh"))
        entityDataIn.expectComplete()
        network.collectFramesUntil(_.isInstanceOf[HeadersFrame]).last.asInstanceOf[HeadersFrame].streamId shouldBe (streamId + 2)
      }
      "deliver the trailer of a complete response when the peer sends RST_STREAM(NO_ERROR)" inAssertAllStagesStopped new WaitingForResponse {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2))

        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val chunksIn = user.expectResponse().entity.asInstanceOf[Chunked].chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
        network.sendDATA(TheStreamId, endStream = false, ByteString("abcd"))
        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
        chunksIn.requestNext() should be(Chunk(ByteString("ab")))
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
        network.collectFramesUntilPingAck() // the reset was handled

        chunksIn.requestNext() should be(Chunk(ByteString("cd")))
        chunksIn.requestNext().asInstanceOf[LastChunk].trailer.map(h => h.name -> h.value) should ===(List("grpc-status" -> "0"))
        chunksIn.expectComplete()
      }
      "credit the connection window for a complete response entity reset with NO_ERROR" inAssertAllStagesStopped new WaitingForResponseData {
        network.sendDATAInFrames(TheStreamId, 60000)
        network.sendDATA(TheStreamId, endStream = true, ByteString("end"))
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

        entityDataIn.expectBytes(60003).length should ===(60003)
        entityDataIn.expectComplete()
        network.pollForWindowUpdates(100.millis)
        network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2

        connectionShouldStillBeUsable()
      }
      "fail a complete partly read response entity when the peer sends RST_STREAM with an error code" inAssertAllStagesStopped new WaitingForResponseDataInSmallChunks {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))
        network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)

        entityDataIn.expectError().getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"
      }
      "fail a response entity when the peer sends RST_STREAM(NO_ERROR) before it finished sending" inAssertAllStagesStopped new WaitingForResponseData {
        network.sendDATA(TheStreamId, endStream = false, ByteString("done"))
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)

        entityDataIn.expectError().getMessage should include("NO_ERROR")
      }
      "ignore a WINDOW_UPDATE with zero increment for a complete partly read response entity" inAssertAllStagesStopped new WaitingForResponseDataInSmallChunks {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))
        network.sendWINDOW_UPDATE(TheStreamId, 0)
        network.expectNoFramesExceptWindowUpdates()

        entityDataIn.expectBytes(ByteString("cdefgh"))
        entityDataIn.expectComplete()
        connectionShouldStillBeUsable()
      }
      "ignore DATA and trailing HEADERS after a complete response entity that was reset with NO_ERROR" inAssertAllStagesStopped new WaitingForResponseDataInSmallChunks {
        network.sendDATA(TheStreamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
        network.sendDATA(TheStreamId, endStream = false, ByteString("x"))
        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
        network.expectNoFramesExceptWindowUpdates()

        entityDataIn.expectBytes(ByteString("cdefgh"))
        entityDataIn.expectComplete()
        connectionShouldStillBeUsable()
      }
      "send GOAWAY when the peer sends WINDOW_UPDATE with zero increment for an idle stream" inAssertAllStagesStopped new TestSetup {
        network.sendWINDOW_UPDATE(3, 0)

        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "send GOAWAY when the peer sends RST_STREAM for an idle stream" inAssertAllStagesStopped new TestSetup {
        network.sendRST_STREAM(3, ErrorCode.CANCEL)

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "not fail the whole connection when data frames are received after stream was cancelled" inAssertAllStagesStopped new WaitingForResponseData {
        entityDataIn.cancel()
        network.expectRST_STREAM(TheStreamId)

        network.sendDATA(TheStreamId, endStream = false, ByteString("test"))
        network.pollForWindowUpdates(100.millis) // data for the closed stream still counts toward the connection window

        connectionShouldStillBeUsable()
      }
      "send RST_STREAM if entity stream is canceled" inAssertAllStagesStopped new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        entityDataIn.expectBytes(data1)

        network.pollForWindowUpdates(10.millis)

        entityDataIn.cancel()
        network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
      }
      "return credit for buffered response data when the entity is cancelled" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        (0 until 5).foreach { i =>
          val entityDataOut = TestPublisher.probe[ByteString]()
          user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
          val streamId = network.expect[HeadersFrame]().streamId
          network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
          val entityDataIn = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))
          entityDataIn.ensureSubscription() // no demand, so the data stays buffered
          network.sendDATAInFrames(streamId, 60000)
          network.pollForWindowUpdates(100.millis) // the prefetched first chunk gets credited
          entityDataIn.cancel()
          val frames = network.collectFramesUntilRstStream()
          frames.last should ===(RstStreamFrame(streamId, ErrorCode.CANCEL))
          frames.collect { case w: WindowUpdateFrame if w.streamId == streamId => w } should be(empty) // the stream is closed
          entityDataOut.expectCancellation()
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
      }
      "free the stream for the next request when the entity is cancelled" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with NetProbes {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        user.emitRequest(Get("/"))
        network.expectNoBytes(100.millis) // the only stream is in use

        entityDataIn.cancel()
        network.expectRST_STREAM(streamId, ErrorCode.CANCEL)
        network.expect[HeadersFrame]().streamId shouldBe (streamId + 2)
      }
      "cancel the request entity, fail the response entity and free the stream when the response data exceeds the stream-level window" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with NetProbes {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 4).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val response = user.expectResponse()
        entityDataOut.sendNext(ByteString("abc"))
        network.expectDATA(streamId, endStream = false, ByteString("abc"))
        user.emitRequest(Get("/"))
        network.expectNoBytes(100.millis.dilated) // the only stream is in use

        // one byte more than the stream window allows, nothing reads the response entity
        ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(chunk => network.sendFrame(DataFrame(streamId, endStream = false, chunk)))
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataOut.expectCancellation()
        ByteStringSinkProbe(response.entity.dataBytes).expectError() should be theSameInstanceAs Http2StreamHandling.FlowControlViolatedException

        // the stream slot is free, so the pending request is sent
        val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
        frames.last.asInstanceOf[HeadersFrame].streamId shouldBe (streamId + 2)
        frames.init.foreach(_ shouldBe a[WindowUpdateFrame]) // no GOAWAY
      }
      "keep the stream slot of a fully received response entity until it is read when the request entity fails" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with NetProbes {
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val response = user.expectResponse()
        network.sendDATA(streamId, endStream = true, ByteString("abc"))
        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $streamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new RuntimeException("request failed") with scala.util.control.NoStackTrace)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.INTERNAL_ERROR))
        }
        user.emitRequest(Get("/"))
        network.expectNoBytes(100.millis) // the response entity is not read yet

        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.expectBytes(ByteString("abc"))
        entityDataIn.expectComplete()
        network.expect[HeadersFrame]().streamId shouldBe (streamId + 2)
      }
      "send out WINDOW_UPDATE frames when request data is read so that the stream doesn't stall" inAssertAllStagesStopped new WaitingForResponseData {
        (1 to 10).foreach { _ =>
          val bytesSent = network.sendWindowFullOfData(TheStreamId)
          bytesSent should be > 0
          entityDataIn.expectBytes(bytesSent)
          network.pollForWindowUpdates(10.millis)
          network.remainingWindowForIncomingData(TheStreamId) should be > 0
        }
      }
      "backpressure until response entity stream is read (don't send out unlimited WINDOW_UPDATE before)" inAssertAllStagesStopped new WaitingForResponseData {
        var totallySentBytes = 0
        // send data until we don't receive any window updates from the implementation any more
        eventually(Timeout(1.second.dilated)) {
          totallySentBytes += network.sendWindowFullOfData(TheStreamId)
          // the implementation may choose to send a few window update until internal buffers are filled
          network.pollForWindowUpdates(10.millis)
          network.remainingWindowForIncomingData(TheStreamId) shouldBe 0
        }

        // now drain entity source
        entityDataIn.expectBytes(totallySentBytes)

        eventually(Timeout(1.second.dilated)) {
          network.pollForWindowUpdates(10.millis)
          network.remainingWindowForIncomingData(TheStreamId) should be > 0
        }
      }
      "send WINDOW_UPDATE frames for padding-only DATA frames" inAssertAllStagesStopped new WaitingForResponseData {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        // 129 frames of 256 bytes take the windows below half of their size
        (1 to 129).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
        eventually(Timeout(3.seconds.dilated)) {
          network.pollForWindowUpdates(100.millis)
          network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
          network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize
        }
      }
      "restore the windows after padded DATA frames were consumed" inAssertAllStagesStopped new WaitingForResponseData {
        override def settings: ClientConnectionSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        (1 to 100).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString("ab"), 200))
        entityDataIn.expectBytes(ByteString("ab" * 100))
        network.pollForWindowUpdates(100.millis)

        // 100 padded frames used 20300 bytes of both windows, consuming one more frame of 16384 bytes takes
        // the unused window below half of its size, which makes the peer top up both windows to the configured size
        network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize)))
        entityDataIn.expectBytes(Http2Protocol.InitialMaxFrameSize)
        eventually(Timeout(3.seconds.dilated)) {
          network.pollForWindowUpdates(100.millis)
          network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
          network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize
        }
      }
      "send data frames to entity stream and ignore trailing headers" inAssertAllStagesStopped new WaitingForResponseData {
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        entityDataIn.expectBytes(data1)

        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
        // This '.request(1)' can be removed when we move to Akka 2.6, since that has
        // https://github.com/akka/akka-core/pull/28467
        entityDataIn.request(1)
        entityDataIn.expectComplete()
      }
      "send data frames to entity stream and consume trailing headers" inAssertAllStagesStopped new WaitingForResponse {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val chunksIn =
          user.expectResponse()
            .entity.asInstanceOf[Chunked]
            .chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
        val data1 = ByteString("abcdef")
        network.sendDATA(TheStreamId, endStream = false, data1)
        chunksIn.request(2)
        chunksIn.expectNext() should be(Chunk(data1))

        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))

        val last = chunksIn.expectNext()
        last.asInstanceOf[LastChunk].trailer.head should be(RawHeader("grpc-status", "0"))

        chunksIn.expectComplete()
      }
    }

    "support streaming for sending request entity data" should {
      abstract class WaitingForRequestData extends TestSetup {
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val TheStreamId = network.expect[HeadersFrame]().streamId

        // the peer may still credit windows after the reset, but must send no DATA; the PING ack marks the end
        def expectNoFramesExceptWindowUpdates(): Unit = {
          val pingData = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
          network.sendFrame(PingFrame(ack = false, pingData))
          var header = network.expectFrameHeader()
          while (header.frameType == FrameType.WINDOW_UPDATE) {
            network.expectBytes(header.payloadLength)
            header = network.expectFrameHeader()
          }
          header.frameType shouldEqual FrameType.PING
          network.expectBytes(header.payloadLength) shouldEqual pingData
          network.expectNoBytes(100.millis)
        }
      }
      "complete a fully received response entity when the request entity fails afterwards" inAssertAllStagesStopped new WaitingForRequestData {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val response = user.expectResponse()
        network.sendDATAInFrames(TheStreamId, 59000)
        network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new RuntimeException("request failed") with scala.util.control.NoStackTrace)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
        }

        val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
        entityDataIn.expectBytes(60000).length should ===(60000)
        entityDataIn.expectComplete()
        network.pollForWindowUpdates(300.millis)
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        network.streamWindowUpdates should be(empty) // the peer already ended the stream
        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        network.sendFrame(PingFrame(ack = false, ByteString(1, 2, 3, 4, 5, 6, 7, 8)))
        val frames = network.collectFramesUntil(_.isInstanceOf[PingFrame])
        frames.init.foreach(_ shouldBe a[WindowUpdateFrame])
        frames.collect { case w: WindowUpdateFrame if w.streamId == TheStreamId => w } should be(empty)
      }
      "return credit for a fully received response entity that is cancelled after the request entity failed" inAssertAllStagesStopped new WaitingForRequestData {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))
        entityDataIn.ensureSubscription()
        network.sendDATAInFrames(TheStreamId, 59000)
        network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
        network.pollForWindowUpdates(100.millis)
        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new RuntimeException("request failed") with scala.util.control.NoStackTrace)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
        }

        entityDataIn.cancel()
        network.pollForWindowUpdates(300.millis)
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        expectNoFramesExceptWindowUpdates() // the stream was reset already
      }
      "fail an incomplete response entity with a stream-level exception that carries the cause and return credit when the request entity fails" inAssertAllStagesStopped new WaitingForRequestData {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        network.sendDATAInFrames(TheStreamId, 60000)
        val cause = new RuntimeException("request failed") with scala.util.control.NoStackTrace
        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(cause)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
        }

        val failure = entityDataIn.expectError()
        failure shouldBe a[Http2StreamHandling.OutgoingFailedException]
        failure.getCause should ===(cause)
        network.pollForWindowUpdates(300.millis)
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
      }
      "ignore RST_STREAM for a kept response entity and free the stream once it is read" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with NetProbes {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = user.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]()(system.classicSystem))
        entityDataIn.ensureSubscription() // no demand, so the data stays buffered
        network.sendDATAInFrames(streamId, 59000)
        network.sendDATA(streamId, endStream = true, ByteString(new Array[Byte](1000)))
        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $streamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new RuntimeException("request failed") with scala.util.control.NoStackTrace)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.INTERNAL_ERROR))
        }
        user.emitRequest(Get("/"))
        network.expectNoBytes(100.millis) // the stream slot is held by the kept entity

        network.sendRST_STREAM(streamId, ErrorCode.CANCEL)
        network.expectNoFramesExceptWindowUpdates() // the slot is still held
        entityDataIn.toStrict(3.seconds.dilated).map(_.length).sum should ===(60000)
        val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame]) // the pending request is sent, so the slot is free
        frames.last.asInstanceOf[HeadersFrame].streamId shouldBe (streamId + 2)
        frames.init.foreach(_ shouldBe a[WindowUpdateFrame]) // no GOAWAY
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
      }
      "cancel the request entity and send nothing after RST_STREAM if the response entity is cancelled" inAssertAllStagesStopped new WaitingForRequestData {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        entityDataOut.sendNext(ByteString("abc"))
        network.expectDATA(TheStreamId, endStream = false, ByteString("abc"))

        entityDataIn.cancel()
        network.expectRST_STREAM(TheStreamId, ErrorCode.CANCEL)
        entityDataOut.expectCancellation()
        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        expectNoFramesExceptWindowUpdates()
      }
      "cancel the request entity and send nothing after RST_STREAM if the response has no body but a positive content-length" inAssertAllStagesStopped new WaitingForRequestData {
        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader(":status", "200"), RawHeader("content-length", "5")))
        network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
        entityDataOut.expectCancellation()
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        entityDataIn.expectError().getMessage should include("content-length")

        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        network.sendWINDOW_UPDATE(0, 1000)
        expectNoFramesExceptWindowUpdates()
      }
      "cancel the request entity and send nothing after RST_STREAM if the response data exceeds its content-length" inAssertAllStagesStopped new WaitingForRequestData {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", "3")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        network.sendDATA(TheStreamId, endStream = false, ByteString("abcd"))
        entityDataIn.expectError().getMessage should include("content-length")
        entityDataOut.expectCancellation()
        var header = network.expectFrameHeader()
        while (header.frameType == FrameType.WINDOW_UPDATE) {
          network.expectBytes(header.payloadLength)
          header = network.expectFrameHeader()
        }
        header.frameType shouldEqual FrameType.RST_STREAM
        network.expectBytes(header.payloadLength)

        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        expectNoFramesExceptWindowUpdates()
      }
      "encode Content-Length and Content-Type headers" inAssertAllStagesStopped new TestSetup {
        val request = Post("/", HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde")))
        user.emitRequest(request)
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = 0x1, endStream = false).toMap
        pairs should contain(":method" -> "POST")
        pairs should contain("content-length" -> "5")
        pairs should contain("content-type" -> "application/octet-stream")
      }
      "fail only the request whose content-type cannot be rendered, without sending frames for it" inAssertAllStagesStopped new TestSetup with NetProbes {
        def withParam(value: String) =
          ContentType(MediaType.customWithOpenCharset("text", "x", params = Map("a" -> value)), HttpCharsets.`UTF-8`)
        val invalid = Seq(
          withParam("x\r\ny: z"),
          withParam("x\u010D\u010Ay: z"),
          ContentType(MediaType.customWithOpenCharset("text", "x\r\ny"), HttpCharsets.`UTF-8`))

        case class RequestId(id: Int) extends RequestResponseAssociation
        val requestIdAttr = AttributeKey[RequestId]("requestId")

        invalid.zipWithIndex.foreach {
          case (contentType, idx) =>
            val entityDataOut = TestPublisher.probe[ByteString]()
            EventFilter.warning(pattern = "HTTP/2 Request for \\[stream \\d+\\] .*content-type.*", occurrences = 1).intercept {
              user.emitRequest(Post("/", HttpEntity(contentType, Source.fromPublisher(entityDataOut))).addAttribute(requestIdAttr, RequestId(idx)))
              val response = user.expectResponse()
              response.status shouldBe StatusCodes.InternalServerError
              response.attribute(requestIdAttr) shouldBe Some(RequestId(idx))
              val cause = response.attribute(AttributeKeys.requestRenderingFailure).get
              cause.getMessage should include("content-type of the entity cannot be rendered")
              val entityDataIn = ByteStringSinkProbe(response.entity.dataBytes)
              entityDataIn.ensureSubscription()
              entityDataIn.expectError() should ===(cause)
            }
            entityDataOut.expectCancellation()
            network.expectNoBytes(100.millis)

            user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde"))))
            val headersFrame = network.expect[HeadersFrame]()
            network.decodeHeaders(headersFrame.headerBlockFragment) should contain("content-type" -> "application/octet-stream")
            network.expectDATA(headersFrame.streamId, endStream = true, ByteString("abcde"))
            // a 500 from the server does not have the attribute
            network.sendHEADERS(headersFrame.streamId, endStream = true, Seq(RawHeader(":status", "500")))
            val serverResponse = user.expectResponse()
            serverResponse.status shouldBe StatusCodes.InternalServerError
            serverResponse.attribute(AttributeKeys.requestRenderingFailure) shouldBe None
        }
      }
      "send entity data as data frames" inAssertAllStagesStopped new WaitingForRequestData {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        val data2 = ByteString("efghij")
        entityDataOut.sendNext(data2)
        network.expectDATA(TheStreamId, endStream = false, data2)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }
      "parse priority frames" inAssertAllStagesStopped new WaitingForRequestData {
        network.sendPRIORITY(TheStreamId, exclusiveFlag = true, 0, 5)
        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }
      "deliver a response that completes while the request is still being sent and keep the connection after RST_STREAM(NO_ERROR)" inAssertAllStagesStopped new WaitingForRequestData {
        // RFC 9113 section 8.1: the server may respond early and then reset the stream with NO_ERROR
        network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse().status should ===(StatusCodes.OK)

        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
        entityDataOut.expectCancellation()

        connectionShouldStillBeUsable()
      }
      "deliver the response entity that is still being received while the request is being sent after RST_STREAM(NO_ERROR)" inAssertAllStagesStopped new WaitingForRequestData {
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(TheStreamId, endStream = true, ByteString("done"))
        entityDataIn.expectBytes(ByteString("done"))
        entityDataIn.expectComplete()

        network.pollForWindowUpdates(100.millis)
        network.sendRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
        entityDataOut.expectCancellation()

        connectionShouldStillBeUsable()
      }
      "cancel entity data source and fail the connection stream when peer sends RST_STREAM before response headers" inAssertAllStagesStopped new WaitingForRequestData {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.REFUSED_STREAM)
        entityDataOut.expectCancellation()

        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("REFUSED_STREAM")
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "handle RST_STREAM while waiting for a window update" inAssertAllStagesStopped new WaitingForRequestData {
        val entitySize = 70000
        entityDataOut.sendNext(ByteString(Array.fill[Byte](entitySize)(0x23))) // 70000 > Http2Protocol.InitialWindowSize
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the window

        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // enough stream-level WINDOW, but too little connection-level WINDOW
        network.expectNoBytes(100.millis)

        // now the demuxer is in the WaitingForConnectionWindow state, reset the stream after the response headers
        network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

        entityDataOut.expectCancellation()
        entityDataIn.ensureSubscription()
        entityDataIn.expectError().getMessage should include("CANCEL")
        network.expectNoBytes(100.millis)

        // now increase connection-level window again and see if everything still works
        network.sendWINDOW_UPDATE(0, 10000)
        network.expectNoBytes(100.millis) // don't expect anything, stream has been cancelled in the meantime

        connectionShouldStillBeUsable()
      }
      "handle RST_STREAM while waiting for a window update before the response headers" inAssertAllStagesStopped new WaitingForRequestData {
        entityDataOut.sendNext(ByteString(Array.fill[Byte](70000)(0x23)))
        network.sendWINDOW_UPDATE(TheStreamId, 10000)
        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)
        network.expectNoBytes(100.millis)

        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

        entityDataOut.expectCancellation()
        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("CANCEL")
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }
      "handle unknown frames while waiting for a window update" inAssertAllStagesStopped new WaitingForRequestData {
        user.emitRequest(Get("/secondRequest"))
        val otherRequestStreamId = network.expect[HeadersFrame]().streamId

        val entitySize = 70000
        entityDataOut.sendNext(ByteString(Array.fill[Byte](entitySize)(0x23))) // 70000 > Http2Protocol.InitialWindowSize
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the window

        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // enough stream-level WINDOW, but too little connection-level WINDOW
        network.expectNoBytes(100.millis)

        // now the stream handler is in the OpenSendingData state, and waiting for the
        // response headers, unexpectedly send response data:
        network.sendDATA(TheStreamId, endStream = false, ByteString("surprise!"))

        entityDataOut.expectCancellation()
        network.expectGOAWAY(otherRequestStreamId)

        // the connection is closed, the other request fails as well
        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("PROTOCOL_ERROR")
        user.requestOut.expectCancellation()
        network.toNet.expectComplete()
      }

      abstract class StreamingRequestSent extends TestSetup {
        val streamId = 0x1
        val requestStream = TestPublisher.probe[ByteString]()
        user.emitRequest(HttpRequest(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStream))))
        network.expectDecodedHEADERS(streamId, endStream = false)
        requestStream.expectRequest()
      }
      "reset the stream with STREAM_CLOSED for DATA after the server ended the response while the request is still being sent" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        network.sendDATA(streamId, endStream = false, ByteString("x"))
        network.collectFramesUntil(_.isInstanceOf[RstStreamFrame]).last should ===(RstStreamFrame(streamId, ErrorCode.STREAM_CLOSED))
        requestStream.expectCancellation()
        network.sendFrame(PingFrame(ack = false, ByteString(1, 2, 3, 4, 5, 6, 7, 8)))
        network.collectFramesUntil(_.isInstanceOf[PingFrame]).last should matchPattern { case PingFrame(true, _) => }
      }
      "answer PUSH_PROMISE with GOAWAY after the server ended the response while the request is still being sent" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        network.sendFrame(PushPromiseFrame(streamId, endHeaders = true, 2, ByteString.empty))
        network.expectGOAWAY(streamId)._2 should ===(ErrorCode.PROTOCOL_ERROR)
        requestStream.expectCancellation()
      }
      "reset the stream and fail the response like for RST_STREAM after a WINDOW_UPDATE with zero increment before the response" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendWINDOW_UPDATE(streamId, 0)
        network.expectRST_STREAM(streamId, ErrorCode.PROTOCOL_ERROR)
        requestStream.expectCancellation()
        network.expectGOAWAY()
        user.responseIn.ensureSubscription()
        user.responseIn.expectError().getMessage should include("was reset by this client with code PROTOCOL_ERROR")
      }
      "send RST_STREAM when request entity data stream fails immediately" in new StreamingRequestSent {
        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
      }

      "send RST_STREAM when request entity data stream fails" in new StreamingRequestSent {
        requestStream.sendNext(ByteString("abc"))
        network.expectDATA(streamId, false, ByteString("abc"))

        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
      }

      def causes(error: Throwable): Seq[Throwable] = Iterator.iterate(error)(_.getCause).takeWhile(_ ne null).toSeq

      "fail the response when the request entity fails after the first chunk before any response" inAssertAllStagesStopped new StreamingRequestSent {
        val boom = new RuntimeException("boom")
        requestStream.sendNext(ByteString("abc"))
        network.expectDATA(streamId, false, ByteString("abc"))

        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(boom)
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
        user.responseIn.ensureSubscription()
        causes(user.responseIn.expectError()) should contain(boom)
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }

      "fail the response when the request entity fails before the first chunk" inAssertAllStagesStopped new StreamingRequestSent {
        val boom = new RuntimeException("boom")
        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(boom)
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
        user.responseIn.ensureSubscription()
        causes(user.responseIn.expectError()) should contain(boom)
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }

      "fail the response and close the connection when the request entity fails while its data waits for the connection window" inAssertAllStagesStopped new StreamingRequestSent {
        val boom = new RuntimeException("boom")
        network.sendWINDOW_UPDATE(streamId, 10000) // enough window for the stream but not for the connection
        requestStream.sendNext(ByteString(new Array[Byte](70000)))
        network.expectDATA(streamId, false, Http2Protocol.InitialWindowSize)
        network.expectNoBytes(100.millis)

        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(boom)
          network.expectRST_STREAM(streamId, ErrorCode.INTERNAL_ERROR)
        }
        user.responseIn.ensureSubscription()
        causes(user.responseIn.expectError()) should contain(boom)
        network.expectGOAWAY(0) should ===((0, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
      }

      "keep a complete response readable when the request entity fails after the server answered" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityProbe = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = true, ByteString("done"))

        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.INTERNAL_ERROR))
        }
        entityProbe.expectBytes(ByteString("done"))
        entityProbe.expectComplete()
        user.emitRequest(Get("/"))
        network.expect[HeadersFrame]().streamId shouldBe (streamId + 2)
      }

      "fail only the response entity when the request entity fails after the server started answering" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityProbe = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = false, ByteString("partial"))
        entityProbe.expectBytes(ByteString("partial"))

        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          requestStream.sendError(new RuntimeException("boom"))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.INTERNAL_ERROR))
        }
        entityProbe.expectError() shouldBe a[Http2StreamHandling.OutgoingFailedException]
        user.emitRequest(Get("/"))
        network.expect[HeadersFrame]().streamId shouldBe (streamId + 2)
      }

      "keep receiving the response entity when the request entity completes first" inAssertAllStagesStopped new StreamingRequestSent {
        network.sendFrame(HeadersFrame(streamId = 1, endStream = false, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        val response = user.expectResponse()
        val entityProbe = ByteStringSinkProbe(response.entity.dataBytes)

        requestStream.sendComplete()
        network.expectDATA(streamId, endStream = true, ByteString.empty)
        network.sendDATA(streamId, endStream = false, ByteString("abc"))
        entityProbe.expectBytes(ByteString("abc"))
        network.sendDATA(streamId, endStream = true, ByteString("def"))
        entityProbe.expectBytes(ByteString("def"))
        entityProbe.expectComplete()
      }

      "treat request entity failing with PeerClosedStreamException(NO_ERROR) as a graceful cancellation" in new StreamingRequestSent {
        requestStream.sendNext(ByteString("abc"))
        network.expectDATA(streamId, false, ByteString("abc"))

        // The request entity source fails with a NO_ERROR PeerClosedStreamException, i.e. a graceful
        // "stop sending" signal. That is not an error, so it should not be logged as a warning and
        // should be forwarded as CANCEL rather than INTERNAL_ERROR.
        EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 0).intercept {
          requestStream.sendError(new PeerClosedStreamException(19251, ErrorCode.NO_ERROR))
          network.expectRST_STREAM(streamId, ErrorCode.CANCEL)
        }
      }
    }

    "free the stream slot when the client resets a stream while the user still holds the request or the response" should {
      // The server allows one stream, so a pending request is only sent once the reset stream is gone.
      abstract class SingleSlotUpload extends TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.responseIn.request(10)
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        val streamId = network.expect[HeadersFrame]().streamId

        def sendResponseHeaders(): Unit = network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))

        def sendWindowOverflow(): Unit = network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))

        def expectSlotFree(): Unit = {
          user.emitRequest(Get("/"))
          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          frames.last.asInstanceOf[HeadersFrame].streamId shouldBe (streamId + 2)
          frames.init.foreach(_ shouldBe a[WindowUpdateFrame]) // no GOAWAY
        }
      }
      abstract class SingleSlotGet extends TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)) with NetProbes {
        user.responseIn.request(10)
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId

        def expectSlotFree(): Unit = {
          user.emitRequest(Get("/"))
          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          frames.last.asInstanceOf[HeadersFrame].streamId shouldBe (streamId + 2)
          frames.init.foreach(_ shouldBe a[WindowUpdateFrame]) // no GOAWAY
        }
      }

      "fail the request and the connection and cancel the upload when a WINDOW_UPDATE overflows the stream window before the response headers" inAssertAllStagesStopped new SingleSlotUpload {
        entityDataOut.sendNext(ByteString("abc"))
        network.expectDATA(streamId, endStream = false, ByteString("abc"))

        sendWindowOverflow()
        val frames = network.collectFramesUntilRstStream()
        frames.exists(_.isInstanceOf[GoAwayFrame]) shouldBe false // no GOAWAY before the RST_STREAM
        frames.last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataOut.expectCancellation()
        user.responseIn.expectError() match {
          case e: Http2StreamHandling.RequestStreamResetException =>
            e.numericErrorCode shouldBe ErrorCode.FLOW_CONTROL_ERROR.id
            e.getMessage shouldBe s"Stream with ID [$streamId] was reset by this client with code FLOW_CONTROL_ERROR(0x03)"
          case other => fail(s"unexpected $other")
        }
        val goAway = network.expect[GoAwayFrame]()
        goAway.lastStreamId shouldBe 0
        goAway.errorCode should ===(ErrorCode.NO_ERROR)
      }
      "fail the response entity, cancel the upload and free the slot when a WINDOW_UPDATE overflows the stream window before the response is complete" inAssertAllStagesStopped new SingleSlotUpload {
        sendResponseHeaders()
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = false, ByteString("abc"))
        entityDataIn.expectBytes(ByteString("abc"))

        sendWindowOverflow()
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataOut.expectCancellation()
        entityDataIn.expectError()
        network.sendDATA(streamId, endStream = false, ByteString("late")) // sent before the server saw the RST_STREAM
        network.expectNoFramesExceptWindowUpdates()
        expectSlotFree()
      }
      "cancel the upload and keep a complete response readable after a WINDOW_UPDATE with zero increment" inAssertAllStagesStopped new SingleSlotUpload {
        override def settings = super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2))

        sendResponseHeaders()
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = true, ByteString("abcdefgh"))
        entityDataIn.expectBytes(ByteString("ab"))

        network.sendWINDOW_UPDATE(streamId, 0)
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.PROTOCOL_ERROR))
        entityDataOut.expectCancellation()
        network.sendWINDOW_UPDATE(streamId, 0) // sent before the server saw the RST_STREAM
        network.expectNoFramesExceptWindowUpdates()

        entityDataIn.expectBytes(ByteString("cdefgh"))
        entityDataIn.expectComplete()
        expectSlotFree()
      }
      "cancel the upload and keep a complete response readable when a WINDOW_UPDATE overflows the stream window" inAssertAllStagesStopped new SingleSlotUpload {
        // the small chunk size splits the response entity into several chunks
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000))

        sendResponseHeaders()
        val response = user.expectResponse()
        val data = ByteString(Array.tabulate[Byte](60000)(_.toByte))
        data.grouped(Http2Protocol.InitialMaxFrameSize).foreach(network.sendDATA(streamId, endStream = false, _))
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader("grpc-status", "0")))

        sendWindowOverflow()
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataOut.expectCancellation()
        sendWindowOverflow() // sent before the server saw the RST_STREAM
        network.expectNoFramesExceptWindowUpdates()

        val chunksIn = response.entity.asInstanceOf[Chunked].chunks.runWith(TestSink[ChunkStreamPart]()(system.classicSystem))
        val chunks = Vector.fill(6)(chunksIn.requestNext())
        chunks.map(_.data()).reduce(_ ++ _) should ===(data)
        chunksIn.requestNext() should ===(LastChunk("", Seq(RawHeader("grpc-status", "0"))))
        chunksIn.expectComplete()

        network.expectNoFramesExceptWindowUpdates()
        network.streamWindowUpdates should be(empty) // the server already ended the stream
        // credited once while the data was read: the flow controller credits when less than half of the window is reserved
        network.remainingWindowForIncomingDataOnConnection should ===(45535)
        expectSlotFree()
      }
      "fail the response entity and free the slot when the response data exceeds the stream window after the request was sent completely" inAssertAllStagesStopped new SingleSlotGet {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 4).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entityDataIn.ensureSubscription()
        ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(chunk => network.sendFrame(DataFrame(streamId, endStream = false, chunk)))
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataIn.expectError() should be theSameInstanceAs Http2StreamHandling.FlowControlViolatedException
        network.expectNoFramesExceptWindowUpdates()
        expectSlotFree()
      }
      "send RST_STREAM before the next request each time a server violates the content-length" inAssertAllStagesStopped new SingleSlotGet {
        // each round: the client sends HEADERS only after it sent RST_STREAM for the previous stream
        (0 until 5).foldLeft(streamId) { (id, _) =>
          network.sendHEADERS(id, endStream = false, Seq(RawHeader(":status", "200"), RawHeader("content-length", "1")))
          val entityDataIn = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
          user.emitRequest(Get("/"))
          network.sendDATA(id, endStream = false, ByteString("ab"))
          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          frames.collect { case r: RstStreamFrame => r } should ===(Seq(RstStreamFrame(id, ErrorCode.PROTOCOL_ERROR)))
          frames.indexWhere(_.isInstanceOf[RstStreamFrame]) should be < frames.indexWhere(_.isInstanceOf[HeadersFrame])
          entityDataIn.expectError()
          frames.last.asInstanceOf[HeadersFrame].streamId
        }
      }
    }

    "respect flow-control" should {
      "accept window updates when done sending the request" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(0x1, endStream = true)

        // Server randomly sends a window update even though we're already done sending the request,
        // which may happen since window updating is asynchronous:
        network.sendWINDOW_UPDATE(0x1, 20)
        network.sendHEADERS(0x1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq((":status", "200"))))
        user.expectResponse()
      }
    }

    "send settings" should {
      abstract class SettingsSetup extends TestSetupWithoutHandshake with NetProbes {
        def expectSetting(expected: Setting): Unit = {
          network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS().settings should contain(expected)
        }
      }

      "disable Push via SETTINGS_ENABLE_PUSH" in new SettingsSetup {
        expectSetting(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0))
      }
    }

    "reject invalid settings from the server" should {
      def rejects(setting: Setting, error: ErrorCode) = {
        new TestSetupWithoutHandshake with NetProbes {
          network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
          network.expectSETTINGS()
          network.sendFrame(SettingsFrame(immutable.Seq(setting)))
          network.expectGOAWAY()._2 should ===(error)
          network.toNet.expectComplete() // rejected SETTINGS must not be acknowledged
        }
      }
      "SETTINGS_ENABLE_PUSH of 1 with PROTOCOL_ERROR" in
        rejects(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 1), ErrorCode.PROTOCOL_ERROR)
      "SETTINGS_ENABLE_PUSH of 2 with PROTOCOL_ERROR" in
        rejects(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 2), ErrorCode.PROTOCOL_ERROR)
      "SETTINGS_MAX_FRAME_SIZE below the minimum with PROTOCOL_ERROR" in
        rejects(Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MinFrameSize - 1), ErrorCode.PROTOCOL_ERROR)
      "SETTINGS_MAX_FRAME_SIZE above the maximum with PROTOCOL_ERROR" in
        rejects(Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MaxFrameSize + 1), ErrorCode.PROTOCOL_ERROR)
      "SETTINGS_MAX_FRAME_SIZE of 0xFFFFFFFF with PROTOCOL_ERROR" in
        rejects(Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, 0xFFFFFFFF), ErrorCode.PROTOCOL_ERROR)
      "SETTINGS_ENABLE_PUSH of 0 is accepted" in new TestSetup(Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, 0)) with NetProbes {
        connectionShouldStillBeUsable()
      }
    }

    "respect settings" should {
      "received SETTINGS_MAX_CONCURRENT_STREAMS should limit the number of outgoing streams" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)
      ) with NetProbes {
        val request = HttpRequest(uri = "https://www.example.com/")
        // server set a very small SETTINGS_MAX_CONCURRENT_STREAMS, so an attempt from the
        // client to open more streams should backpressure
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request) // this emit succeeds but is buffered

        // expect frames for 1 3 and 5
        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        network.expect[HeadersFrame]().streamId shouldBe (5)
        // expect silence on the line
        network.expectNoBytes(100.millis)

        // close 1 and 3
        network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        user.emitRequest(request)
        user.emitRequest(request)
        // expect 7 and 9 on the line
        network.expect[HeadersFrame]().streamId shouldBe (7)
        network.expect[HeadersFrame]().streamId shouldBe (9)
        network.expectNoBytes(100.millis)

        // close 5 7 9
        network.sendFrame(HeadersFrame(streamId = 5, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(HeadersFrame(streamId = 7, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(HeadersFrame(streamId = 9, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        user.emitRequest(request)
        // expect 11 the line
        network.expect[HeadersFrame]().streamId shouldBe (11)
        network.expect[HeadersFrame]().streamId shouldBe (13)
      }
      abstract class BeforeServerSettingsSetup extends TestSetupWithoutHandshake with NetProbes {
        val request = HttpRequest(uri = "https://www.example.com/")
        network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS()

        // offers one request more than the assumed limit before any SETTINGS frame of the server arrived
        (1 to Http2Protocol.AssumedMaxConcurrentStreams + 1).foreach(_ => user.emitRequest(request))
        (0 until Http2Protocol.AssumedMaxConcurrentStreams).foreach { i =>
          network.expect[HeadersFrame]().streamId shouldBe (2 * i + 1)
        }
        network.expectNoBytes(100.millis)

        def completeStream(streamId: Int): Unit = {
          network.sendFrame(HeadersFrame(streamId, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
          user.expectResponse()
        }
      }
      "assume 100 concurrent streams until the SETTINGS of the server arrive" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        completeStream(1)
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "replace the assumed limit with a higher SETTINGS_MAX_CONCURRENT_STREAMS of the server" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 200))))
        network.expectSettingsAck()
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "replace the assumed limit with a lower SETTINGS_MAX_CONCURRENT_STREAMS of the server" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 99))))
        network.expectSettingsAck()
        completeStream(1)
        network.expectNoBytes(100.millis)
        completeStream(3)
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "not limit the streams when the server announces SETTINGS_MAX_CONCURRENT_STREAMS of 2^32-1" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 0xFFFFFFFF))))
        network.expectSettingsAck()
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "not limit the streams when the first SETTINGS of the server has no SETTINGS_MAX_CONCURRENT_STREAMS" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 65535))))
        network.expectSettingsAck()
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "not limit the streams when the first SETTINGS of the server is empty" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq.empty))
        network.expectSettingsAck()
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "keep an announced limit when a later SETTINGS of the server has no SETTINGS_MAX_CONCURRENT_STREAMS" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 100))))
        network.expectSettingsAck()
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 65535))))
        network.expectSettingsAck()
        network.expectNoBytes(100.millis)
        completeStream(1)
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "keep an announced limit when a later SETTINGS of the server is empty" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(SettingsFrame(immutable.Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 100))))
        network.expectSettingsAck()
        network.sendFrame(SettingsFrame(immutable.Seq.empty))
        network.expectSettingsAck()
        network.expectNoBytes(100.millis)
      }
      "send the waiting request when the caller cancels the entity of a response" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendHEADERS(1, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()
        network.expectNoBytes(100.millis)

        entity.cancel()
        network.expectRST_STREAM(1, ErrorCode.CANCEL)
        network.expect[HeadersFrame]().streamId shouldBe (201)
      }
      "complete the terminating connection when the caller cancels the entity of the last stream" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()

        network.sendFrame(GoAwayFrame(streamId, ErrorCode.NO_ERROR))
        network.expectNoBytes(100.millis)

        entity.cancel()
        network.expectRST_STREAM(streamId, ErrorCode.CANCEL)
        expectGracefulCompletion()
      }
      "complete the terminating connection when the caller cancels the entity of the last stream with eager network demand" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()

        network.sendFrame(GoAwayFrame(streamId, ErrorCode.NO_ERROR))
        expectPingRoundTrip(network)

        network.toNet.request(50)
        entity.cancel()
        network.expectRST_STREAM(streamId, ErrorCode.CANCEL)
        expectGracefulCompletion()
      }
      "refuse the opened streams and not hang the request waiting for capacity when the server sends GOAWAY" inAssertAllStagesStopped new BeforeServerSettingsSetup {
        network.sendFrame(GoAwayFrame(1, ErrorCode.NO_ERROR))
        network.expectNoBytes(100.millis)
        completeStream(1)

        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        user.requestOut.expectCancellation()
        network.toNet.expectComplete()
      }
      "increasing SETTINGS_MAX_CONCURRENT_STREAMS should flush backpressured outgoing streams" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)
      ) with NetProbes {
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request) // this emit succeeds but is buffered

        // expect frames for 1 and 3
        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        // expect silence on the line
        network.expectNoBytes(100.millis)

        // Increasing the capacity...
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 4)
        network.expectSettingsAck()

        // ... should let frame 5 pass
        network.expect[HeadersFrame]().streamId shouldBe (5)
      }
      "decreasing SETTINGS_MAX_CONCURRENT_STREAMS should keep backpressure outgoing streams until limit is respected" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)
      ) with NetProbes {
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request) // this emit succeeds but is buffered

        // expect frames for 1 3 and 5
        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        network.expect[HeadersFrame]().streamId shouldBe (5)
        network.expectNoBytes(100.millis)

        // Decreasing the capacity...
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)
        network.expectSettingsAck()

        network.expectNoBytes(100.millis)

        network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.expectNoBytes(100.millis)

        // Once 1 and 3 are closed, there'll be capacity for 7 to go through
        network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.expect[HeadersFrame]().streamId shouldBe (7)
        // .. but not enough capacity for 9
        user.emitRequest(request)
        network.expectNoBytes(100.millis)

      }
    }

    "support streaming for receiving response entity data" should {
      abstract class WaitingForResponseSetup extends TestSetup with NetProbes {
        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)
      }
      "support trailing headers for responses" inAssertAllStagesStopped new WaitingForResponseSetup {
        network.sendHEADERS(streamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          RawHeader("content-type", "application/octet-stream")
        ))

        val response = user.expectResponse()
        response.entity shouldBe a[Chunked]

        network.sendDATA(streamId, endStream = false, ByteString("asdf"))
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader("grpc-status", "0")))

        val chunks = response.entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq).futureValue
        chunks(0) should be(Chunk("asdf"))
        chunks(1) should be(LastChunk(extension = "", List(RawHeader("grpc-status", "0"))))
      }

    }

    "expose synthetic headers" should {
      "expose Tls-Session-Info" inAssertAllStagesStopped new TestSetup {
        lazy val expectedSession = SSLContext.getDefault.createSSLEngine.getSession

        override def settings: ClientConnectionSettings =
          super.settings.withParserSettings(
            super.settings.parserSettings
              .withIncludeTlsSessionInfoHeader(true)
              // let's sneak in test coverage of the attribute here as well as it requires the same setup
              .withIncludeSslSessionAttribute(true))

        override def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) =
          BidiFlow.fromGraph(client.withAttributes(
            HttpAttributes.tlsSessionInfo(expectedSession)
          ))

        val streamId = 0x1
        user.emitRequest(Get("/"))
        network.expectDecodedHEADERS(streamId, endStream = true)

        network.sendHEADERS(streamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          RawHeader("content-type", "application/octet-stream")
        ))

        val response = user.expectResponse()
        val tlsSessionInfoHeader = response.header[headers.`Tls-Session-Info`].get
        tlsSessionInfoHeader.session shouldBe expectedSession
        response.attribute(AttributeKeys.sslSession).get.session shouldBe expectedSession
      }
    }

    "support for configurable ping" should {
      "send pings when there is an active but slow stream from client" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings = super.settings.mapHttp2Settings(_.withPingInterval(500.millis))
        val streamId = 0x1
        val requestStream = TestPublisher.probe[ByteString]()
        user.emitRequest(HttpRequest(
          protocol = HttpProtocols.`HTTP/2.0`,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStream))))
        network.expectDecodedHEADERS(streamId, endStream = false)
        network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but server counts from emitting last frame, so it's not really 500ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
        network.expectNoBytes(2.millis) // no data after ping
      }
      "send pings when there is an active but slow stream to client" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
        }
        val streamId = 0x1
        user.emitRequest(HttpRequest(
          protocol = HttpProtocols.`HTTP/2.0`,
        ))
        network.expectDecodedHEADERS(streamId)

        network.sendHEADERS(streamId, endStream = false, Seq(
          RawHeader(":status", "200"),
          RawHeader("content-type", "application/octet-stream")
        ))
        user.expectResponse()
        network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but server counts from emitting last frame, so it's not really 500ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
      }

      "send GOAWAY when ping ack times out" inAssertAllStagesStopped new TestSetup with NetProbes {
        override def settings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(800.millis).withPingTimeout(400.millis))
        }
        val streamId = 0x1
        val requestStream = TestPublisher.probe[ByteString]()
        user.emitRequest(HttpRequest(
          protocol = HttpProtocols.`HTTP/2.0`,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStream))))
        network.expectDecodedHEADERS(streamId, endStream = false)
        network.expectNoBytes(250.millis) // no data for 800ms interval should trigger ping (but server counts from emitting last frame, so it's not really 800ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
        network.expectNoBytes(200.millis) // timeout is 400ms second from server emitting ping, (so not really 400ms here)
        val (_, errorCode) = network.expectGOAWAY(streamId)
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)
      }
    }

    "handle the server closing the connection" should {
      val connectionClosedMessage = "The server closed the HTTP/2 connection before the response was complete"

      // two GET requests, chunks of 2 bytes so that a response entity can be partly read, and no window updates for small DATA frames
      abstract class TwoGetsInFlight extends TwoRequestsInFlight(Get("/first")) {
        override def settings = super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2))

        def sendCompleteResponse(streamId: Int, data: String): Unit = {
          sendStatus(streamId, 200, endStream = false)
          network.sendDATA(streamId, endStream = true, ByteString(data))
        }
        def expectEntity(response: HttpResponse, data: String): Unit = {
          val entity = ByteStringSinkProbe(response.entity.dataBytes)
          entity.expectUtf8EncodedString(data)
          entity.expectComplete()
        }
        /** Reads one chunk per `pause` until the entity completes. */
        def expectSlowlyReadEntity(entity: ByteStringSinkProbe, data: String, pause: FiniteDuration = 500.millis): Unit = {
          data.grouped(2).foreach { chunk =>
            Thread.sleep(pause.toMillis)
            entity.expectUtf8EncodedString(chunk)
          }
          entity.expectComplete()
        }
      }

      "stop when the server closes an idle connection" inAssertAllStagesStopped new TestSetup with NetProbes {
        network.fromNet.sendComplete()
        network.toNet.expectComplete()
        user.responseIn.expectSubscriptionAndComplete()
        user.requestOut.expectCancellation()
      }
      "keep a complete response readable that was not read yet" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        val response = user.expectResponse()
        network.fromNet.sendComplete()

        // the other request does not wait until the entity is read
        user.responseIn.expectComplete()
        network.toNet.expectComplete()
        user.requestOut.expectCancellation()
        expectEntity(response, "abcdef")
      }
      "keep the rest of a complete, partly read response readable" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.expectUtf8EncodedString("ab")
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()

        entity.expectUtf8EncodedString("cdef")
        entity.expectComplete()
      }
      "deliver the trailer of a complete response" inAssertAllStagesStopped new TwoGetsInFlight {
        sendStatus(1, 200, endStream = false)
        network.sendDATA(1, endStream = false, ByteString("ab"))
        network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
        val response = user.expectResponse()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()

        val chunks = response.entity.asInstanceOf[Chunked].chunks.runWith(Sink.seq).futureValue
        chunks shouldEqual Seq(Chunk("ab"), LastChunk(extension = "", List(RawHeader("grpc-status", "0"))))
      }
      "deliver complete responses that the caller did not take yet" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        sendCompleteResponse(3, "ghijkl")
        network.fromNet.sendComplete()
        network.toNet.expectComplete()

        val first = user.expectResponse()
        val second = user.expectResponse()
        user.responseIn.expectComplete()
        expectEntity(second, "ghijkl")
        expectEntity(first, "abcdef")
      }
      "fail a response entity that is not complete, also when it was read up to the end" inAssertAllStagesStopped new TwoGetsInFlight {
        sendStatus(1, 200, endStream = false)
        val firstEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(1, endStream = false, ByteString("ab"))
        firstEntity.expectUtf8EncodedString("ab")
        network.expect[WindowUpdateFrame]() // stream credit for the consumed data
        sendStatus(3, 200, endStream = false)
        val secondEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        secondEntity.ensureSubscription()
        network.fromNet.sendComplete()

        firstEntity.expectError().getMessage shouldBe connectionClosedMessage
        secondEntity.expectError().getMessage shouldBe connectionClosedMessage
        user.responseIn.expectComplete()
        network.toNet.expectComplete()
      }
      "cancel the request entity and keep the complete response readable" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 200, endStream = false)
        network.sendDATA(1, endStream = true, ByteString("abc"))
        val response = user.expectResponse()
        network.fromNet.sendComplete()

        entityDataOut.expectCancellation()
        user.responseIn.expectComplete()
        val entity = ByteStringSinkProbe(response.entity.dataBytes)
        entity.expectUtf8EncodedString("abc")
        entity.expectComplete()
      }
      "keep a complete response readable that the server reset with NO_ERROR before the close" inAssertAllStagesStopped new StreamedRequestAndSecondInFlight {
        sendStatus(1, 200, endStream = false)
        network.sendDATA(1, endStream = true, ByteString("abc"))
        val response = user.expectResponse()
        network.sendRST_STREAM(1, ErrorCode.NO_ERROR)
        entityDataOut.expectCancellation()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        val entity = ByteStringSinkProbe(response.entity.dataBytes)
        entity.expectUtf8EncodedString("abc")
        entity.expectComplete()
      }
      "keep waiting responses when the request side fails after the close" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        network.fromNet.sendComplete()
        network.toNet.expectComplete()
        user.requestOut.sendError(new RuntimeException("request source failed"))

        val response = user.expectResponse()
        user.responseIn.expectComplete()
        expectEntity(response, "abcdef")
      }
      "keep waiting responses for longer than the completion-timeout after a GOAWAY when the request side completed" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.mapHttp2Settings(_.withCompletionTimeout(500.millis))
        user.requestOut.sendComplete()
        sendStatus(1, 204, endStream = true)
        sendStatus(3, 204, endStream = true)
        network.sendFrame(GoAwayFrame(3, ErrorCode.NO_ERROR))
        Thread.sleep(1000)

        user.expectResponse().status shouldBe StatusCodes.NoContent
        user.expectResponse().status shouldBe StatusCodes.NoContent
        user.responseIn.expectComplete()
      }
      "stop when the caller cancels the kept response entity" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.expectUtf8EncodedString("ab")
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        entity.cancel()
      }
      "fail a kept response entity that is not read within the idle-timeout" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.withIdleTimeout(1.second)
        sendCompleteResponse(1, "abcdefghij")
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.expectUtf8EncodedString("ab")
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        entity.expectUtf8EncodedString("cd") // reading after the close only postpones the limit
        entity.expectError().getMessage shouldBe
          "The server closed the HTTP/2 connection and no response entity was read within akka.http.client.idle-timeout"
      }
      "keep an entity that is read for longer than the idle-timeout" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.withIdleTimeout(1.second)
        val data = "abcdefghijklmnopqrstuvwx"
        sendCompleteResponse(1, data)
        val response = user.expectResponse()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        expectSlowlyReadEntity(ByteStringSinkProbe(response.entity.dataBytes), data, pause = 200.millis)
      }
      "keep an unread entity while another one is read for longer than the idle-timeout" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.withIdleTimeout(1.second)
        val data = "abcdefghijklmnopqrstuvwx"
        sendCompleteResponse(1, data)
        sendCompleteResponse(3, "yz")
        val first = user.expectResponse()
        val second = user.expectResponse()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        expectSlowlyReadEntity(ByteStringSinkProbe(first.entity.dataBytes), data, pause = 200.millis)
        expectEntity(second, "yz")
      }
      "keep an unread entity when the idle-timeout is infinite" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.withIdleTimeout(Duration.Inf)
        sendCompleteResponse(1, "abcdef")
        val response = user.expectResponse()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        expectEntity(response, "abcdef")
      }
      "stop checking for unread entities when all of them are read" in {
        val logLevel = system.eventStream.logLevel
        system.eventStream.setLogLevel(Logging.DebugLevel) // before the stage creates its logger
        try StreamTestKit.assertAllStagesStopped {
          new TwoGetsInFlight {
            override def settings = super.settings.withIdleTimeout(500.millis)
            sendCompleteResponse(1, "abcdef")
            sendStatus(3, 204, endStream = true)
            val response = user.expectResponse()
            network.fromNet.sendComplete()
            EventFilter.debug(start = "The server closed the HTTP/2 connection and no response entity", occurrences = 0).intercept {
              expectEntity(response, "abcdef")
              Thread.sleep(2000) // the other response waits for the caller, so the stage stays
            }
            user.expectResponse().status shouldBe StatusCodes.NoContent
            user.responseIn.expectComplete()
          }
        } finally system.eventStream.setLogLevel(logLevel)
      }
      "keep an entity that is read for longer than the ping-timeout" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.mapHttp2Settings(_.withPingInterval(1.second).withPingTimeout(500.millis))
        sendCompleteResponse(1, "abcdefghijkl")
        val response = user.expectResponse()
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        expectSlowlyReadEntity(ByteStringSinkProbe(response.entity.dataBytes), "abcdefghijkl")
      }
      "keep an entity that is read for longer than the completion-timeout when the request side completed before the close" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.mapHttp2Settings(_.withCompletionTimeout(1.second))
        sendCompleteResponse(1, "abcdefgh")
        val response = user.expectResponse()
        user.requestOut.sendComplete()
        expectPingRoundTrip(network) // the client handled the completion before the close
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        expectSlowlyReadEntity(ByteStringSinkProbe(response.entity.dataBytes), "abcdefgh")
      }
      "keep waiting responses for longer than the completion-timeout when the request side completes after the close" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        sendCompleteResponse(3, "ghijkl")
        network.fromNet.sendComplete()
        network.toNet.expectComplete()
        user.requestOut.sendComplete()
        Thread.sleep(1000)

        val first = user.expectResponse()
        val second = user.expectResponse()
        user.responseIn.expectComplete()
        expectEntity(first, "abcdef")
        expectEntity(second, "ghijkl")
      }
      "keep an entity readable that is large enough for a connection window update" inAssertAllStagesStopped new TwoGetsInFlight {
        override def settings = super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(8000))
        val data = ByteString("x" * 16000)
        sendStatus(1, 200, endStream = false)
        network.sendDATA(1, endStream = false, data)
        network.sendDATA(1, endStream = false, data)
        network.sendDATA(1, endStream = true, data)
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.fromNet.sendComplete()
        user.responseIn.expectComplete()
        network.toNet.expectComplete()

        entity.expectBytes(data ++ data ++ data)
        entity.expectComplete()
      }
      "refuse a request that arrives after the close while a complete response waits for the caller" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        sendStatus(3, 204, endStream = true) // frees the stream for a third request
        network.fromNet.sendComplete()
        network.toNet.expectComplete()
        user.emitRequest(Get("/third"))

        val first = user.expectResponse()
        user.expectResponse().status shouldBe StatusCodes.NoContent
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe 5
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        expectEntity(first, "abcdef")
      }
      "ask for no more requests after the close while responses wait for the caller" inAssertAllStagesStopped new TestSetup with NetProbes {
        val streamIds = Seq(1, 3, 5, 7)
        streamIds.foreach { streamId =>
          user.emitRequest(Get("/"))
          network.expect[HeadersFrame]().streamId shouldBe streamId
        }
        streamIds.foreach(network.sendHEADERS(_, endStream = true, Seq(RawHeader(":status", "204"))))
        network.fromNet.sendComplete()
        network.toNet.expectComplete()

        user.emitRequest(Get("/refused")) // the stage had already asked for this one
        user.emitRequest(Get("/kept-back")) // fills the input buffer
        user.requestOut.expectNoMessage(200.millis)

        streamIds.foreach(_ => user.expectResponse().status shouldBe StatusCodes.NoContent)
        user.responseIn.expectError() shouldBe a[Http2StreamHandling.RequestStreamResetException]
        user.requestOut.expectCancellation()
      }
      "refuse the request above the last stream id of a GOAWAY right before the close" inAssertAllStagesStopped new TwoGetsInFlight {
        sendCompleteResponse(1, "abcdef")
        val response = user.expectResponse()
        network.sendFrame(GoAwayFrame(1, ErrorCode.NO_ERROR))
        network.fromNet.sendComplete()

        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe 3
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        expectEntity(response, "abcdef")
      }
    }

    "handle incoming GOAWAY from server" should {

      "close the connection when receiving GOAWAY with no active streams" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()

        // Server signals it will not accept more streams
        network.sendFrame(GoAwayFrame(streamId, ErrorCode.NO_ERROR))

        // Client should close the connection gracefully
        expectGracefulCompletion()
      }

      "wait for in-progress stream to complete before closing when receiving GOAWAY with active streams" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId

        // Server sends GOAWAY *before* the response — stream is still active
        network.sendFrame(GoAwayFrame(streamId, ErrorCode.NO_ERROR))

        // Connection must NOT be closed yet: the stream is still in flight
        network.toNet.expectNoBytes(100.millis)

        // Now the server delivers the response for the in-flight stream
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()

        // Only now should the client close the connection gracefully
        expectGracefulCompletion()
      }

      "fail a request on a stream above the last stream id of the GOAWAY and complete the lower stream first" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()

        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe secondStreamId
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        network.toNet.expectComplete()
      }

      "fail the request at once when all streams are above the last stream id of the GOAWAY" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        network.expect[HeadersFrame]()

        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))

        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        network.toNet.expectComplete()
      }

      "not answer RST_STREAM for a stream above the last stream id with RST_STREAM" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        network.sendRST_STREAM(secondStreamId, ErrorCode.REFUSED_STREAM)
        expectPingRoundTrip(network)

        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        user.responseIn.ensureSubscription()
        user.responseIn.expectError() shouldBe a[PeerClosedStreamException]
        network.toNet.expectComplete()
      }

      "refuse a request sent after the GOAWAY without opening a stream" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        expectPingRoundTrip(network)
        user.emitRequest(Get("/third"))
        network.expectNoBytes(100.millis.dilated)

        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        user.responseIn.ensureSubscription()
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe secondStreamId
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
        error.asInstanceOf[Http2StreamHandling.RequestStreamResetException].refusedRequests.map(_._1) shouldBe Seq(secondStreamId, secondStreamId + 2)
        network.toNet.expectComplete()
      }

      "ignore RST_STREAM for a stream above the last stream id whose response entity failed at the GOAWAY" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(secondStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        entity.expectError()
        network.sendRST_STREAM(secondStreamId, ErrorCode.REFUSED_STREAM)
        expectPingRoundTrip(network)

        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        expectGracefulCompletion()
      }

      "fail the response entity of a stream above the last stream id of the GOAWAY and close the connection" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()
        network.sendDATA(streamId, endStream = false, ByteString("partial"))
        entity.expectBytes(ByteString("partial"))
        network.expect[WindowUpdateFrame]() // credit for the consumed data, connection and stream
        network.expect[WindowUpdateFrame]()

        network.sendFrame(GoAwayFrame(0, ErrorCode.ENHANCE_YOUR_CALM))

        val error = entity.expectError()
        error shouldBe a[PeerClosedStreamException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe streamId
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.ENHANCE_YOUR_CALM.id
        error.getMessage should include("GOAWAY with code ENHANCE_YOUR_CALM(0x0b) and last stream id [0]")
        expectGracefulCompletion()
      }

      "fail the response entity above the last stream id and complete the one at the last stream id" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(firstStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val firstEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        firstEntity.ensureSubscription()
        network.sendHEADERS(secondStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val secondEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        secondEntity.ensureSubscription()

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))

        secondEntity.expectError().asInstanceOf[PeerClosedStreamException].streamId shouldBe secondStreamId
        network.sendDATA(firstStreamId, endStream = true, ByteString("done"))
        firstEntity.expectBytes(ByteString("done"))
        firstEntity.expectComplete()
        network.expect[WindowUpdateFrame]() // connection credit for the first DATA frame
        expectGracefulCompletion()
      }

      abstract class TwoOpenResponses extends TestSetup {
        override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

        val firstRequestData = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/first", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(firstRequestData))))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(firstStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val firstEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        firstEntity.ensureSubscription()
        network.sendHEADERS(secondStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val secondEntity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        secondEntity.ensureSubscription()

        def completeFirstStream(): Unit = {
          firstRequestData.sendComplete()
          network.expectDATA(firstStreamId, endStream = true, ByteString.empty)
          network.sendDATA(firstStreamId, endStream = true, ByteString("done"))
          firstEntity.expectBytes(ByteString("done"))
          firstEntity.expectComplete()
          expectGracefulCompletion()
        }
      }

      "reset a stream with INTERNAL_ERROR when its entity is a response entity cut off by GOAWAY(NO_ERROR)" inAssertAllStagesStopped new TwoOpenResponses {
        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        val error = secondEntity.expectError()
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.NO_ERROR.id

        EventFilter.warning(pattern = s"HTTP/2 Request stream for \\[stream $firstStreamId\\] failed with '.*GOAWAY.*'. Resetting stream\\.", occurrences = 1).intercept {
          firstRequestData.sendError(error)
          network.expectRST_STREAM(firstStreamId, ErrorCode.INTERNAL_ERROR)
        }
      }

      "credit the connection window for unread data of a response entity above the last stream id" inAssertAllStagesStopped new TwoOpenResponses {
        network.sendDATAInFrames(secondStreamId, 60000)
        network.expectNoFramesExceptWindowUpdates()
        network.remainingWindowForIncomingDataOnConnection should be < 10000

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        secondEntity.expectError()
        network.expectNoFramesExceptWindowUpdates()
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)

        completeFirstStream()
      }

      "credit late DATA and ignore other late frames on a failed stream above the last stream id" inAssertAllStagesStopped new TwoOpenResponses {
        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        secondEntity.expectError()

        network.sendDATAInFrames(secondStreamId, 40000)
        network.sendWINDOW_UPDATE(secondStreamId, 1000)
        network.sendHEADERS(secondStreamId, endStream = true, Seq(RawHeader("trailer", "value")))
        network.expectNoFramesExceptWindowUpdates()
        network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        network.streamWindowUpdates should be(empty)

        completeFirstStream()
      }

      "ignore a late response for a request above the last stream id" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        network.sendHEADERS(secondStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        expectPingRoundTrip(network)

        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        user.responseIn.expectError().asInstanceOf[PeerClosedStreamException].streamId shouldBe secondStreamId
        network.toNet.expectComplete()
      }

      abstract class SendingRequest extends TestSetup {
        val requestData = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestData))))
        val streamId = network.expect[HeadersFrame]().streamId
        requestData.expectRequest()
      }

      "cancel the request entity and fail the response entity of a stream above the last stream id" inAssertAllStagesStopped new SendingRequest {
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()

        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
        requestData.expectCancellation()
        entity.expectError() shouldBe a[PeerClosedStreamException]
        expectGracefulCompletion()
      }

      "cancel the request entity and keep a completely received response entity above the last stream id readable" inAssertAllStagesStopped new SendingRequest {
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val response = user.expectResponse()
        network.sendDATA(streamId, endStream = true, ByteString("complete"))
        network.expectNoFramesExceptWindowUpdates()

        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
        requestData.expectCancellation()
        network.sendWINDOW_UPDATE(streamId, 1000)
        expectPingRoundTrip(network)

        val entity = ByteStringSinkProbe(response.entity.dataBytes)
        entity.expectBytes(ByteString("complete"))
        entity.expectComplete()
        expectGracefulCompletion()
      }

      abstract class CompleteUnreadResponseAboveLastStreamId extends TestSetup {
        override def settings = super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(2)) // keeps most of the data buffered

        user.emitRequest(Get("/"))
        val streamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(streamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        network.sendDATA(streamId, endStream = true, ByteString("abcdefgh"))
        entity.expectBytes(ByteString("ab"))
        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
        network.expectNoFramesExceptWindowUpdates()
      }
      "keep a completely received response entity readable when the server resets its stream after the GOAWAY" inAssertAllStagesStopped new CompleteUnreadResponseAboveLastStreamId {
        network.sendRST_STREAM(streamId, ErrorCode.REFUSED_STREAM)
        network.expectNoFramesExceptWindowUpdates()
        entity.expectBytes(ByteString("cdefgh"))
        entity.expectComplete()
        user.responseIn.expectComplete()
      }
      "send no RST_STREAM when a completely received response entity is cancelled after the GOAWAY" inAssertAllStagesStopped new CompleteUnreadResponseAboveLastStreamId {
        entity.cancel()
        user.responseIn.expectComplete()
        network.toNet.expectComplete()
      }

      "cancel the request entity of a stream above the last stream id when the response has ended" inAssertAllStagesStopped new SendingRequest {
        network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()

        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
        requestData.expectCancellation()
        expectGracefulCompletion()
      }

      "ignore RST_STREAM for a stream above the last stream id that was never opened" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        network.sendRST_STREAM(firstStreamId + 2, ErrorCode.CANCEL)
        expectPingRoundTrip(network)

        network.sendHEADERS(firstStreamId, endStream = true, Seq(RawHeader(":status", "200")))
        user.expectResponse()
        expectGracefulCompletion()
      }

      "fail the refused request only after an open response entity at or below the last stream id has ended" inAssertAllStagesStopped new TestSetup {
        user.emitRequest(Get("/first"))
        val firstStreamId = network.expect[HeadersFrame]().streamId
        user.emitRequest(Get("/second"))
        val secondStreamId = network.expect[HeadersFrame]().streamId
        network.sendHEADERS(firstStreamId, endStream = false, Seq(RawHeader(":status", "200")))
        val entity = ByteStringSinkProbe(user.expectResponse().entity.dataBytes)
        entity.ensureSubscription()

        network.sendFrame(GoAwayFrame(firstStreamId, ErrorCode.NO_ERROR))
        expectPingRoundTrip(network)
        user.responseIn.expectNoMessage(100.millis.dilated)

        network.sendDATA(firstStreamId, endStream = true, ByteString.empty)
        entity.expectComplete()
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe secondStreamId
        // the client may credit the connection window for the data it consumed
        val windowUpdate = network.expectFrameHeader()
        windowUpdate.frameType shouldEqual FrameType.WINDOW_UPDATE
        network.expectBytes(windowUpdate.payloadLength)
        network.toNet.expectComplete()
      }

      "report a request refused by the GOAWAY while responses wait for the user" inAssertAllStagesStopped new TestSetup {
        val streamIds = (1 to 4).map { i =>
          user.emitRequest(Get(s"/$i"))
          network.expect[HeadersFrame]().streamId
        }
        streamIds.foreach(id => network.sendHEADERS(id, endStream = true, Seq(RawHeader(":status", "200"))))
        expectPingRoundTrip(network)

        network.sendFrame(GoAwayFrame(streamIds.last, ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
        user.emitRequest(Get("/late"))

        streamIds.foreach(_ => user.expectResponse())
        val error = user.responseIn.expectError()
        error shouldBe a[Http2StreamHandling.RequestStreamResetException]
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe streamIds.last + 2
        error.asInstanceOf[PeerClosedStreamException].numericErrorCode shouldBe ErrorCode.REFUSED_STREAM.id
      }

      "keep the request side open until the responses that wait for the user are delivered" inAssertAllStagesStopped new TestSetup {
        val streamIds = (1 to 3).map { i =>
          user.emitRequest(Get(s"/$i"))
          network.expect[HeadersFrame]().streamId
        }
        streamIds.take(2).foreach(id => network.sendHEADERS(id, endStream = true, Seq(RawHeader(":status", "200"))))
        expectPingRoundTrip(network)

        network.sendFrame(GoAwayFrame(streamIds(1), ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
        user.requestOut.expectRequest() // refilling the input buffer, but no cancellation
        user.requestOut.expectNoMessage(200.millis.dilated)

        user.expectResponse()
        user.expectResponse()
        val error = user.responseIn.expectError()
        error.asInstanceOf[PeerClosedStreamException].streamId shouldBe streamIds(2)
        user.requestOut.expectCancellation()
      }

      "report a request that arrives while the refusal waits for responses to be delivered" inAssertAllStagesStopped new TestSetup {
        val streamIds = (1 to 3).map { i =>
          user.emitRequest(Get(s"/$i"))
          network.expect[HeadersFrame]().streamId
        }
        streamIds.take(2).foreach(id => network.sendHEADERS(id, endStream = true, Seq(RawHeader(":status", "200"))))
        expectPingRoundTrip(network)

        network.sendFrame(GoAwayFrame(streamIds(1), ErrorCode.NO_ERROR))
        network.toNet.expectComplete()
        user.emitRequest(Get("/late"))

        user.expectResponse()
        user.expectResponse()
        val error = user.responseIn.expectError()
        error.asInstanceOf[Http2StreamHandling.RequestStreamResetException].refusedRequests.map(_._1) shouldBe
          Seq(streamIds(2), streamIds(2) + 2)
      }

      "drop a request that arrives after the completion was delivered" inAssertAllStagesStopped new TestSetup {
        user.responseIn.ensureSubscription()
        network.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
        expectGracefulCompletion()

        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitRequest(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        entityDataOut.expectCancellation()
        user.requestOut.expectRequest() // refilling the input buffer, but no cancellation
        user.requestOut.expectNoMessage(100.millis.dilated)
        user.requestOut.sendComplete()
      }
    }

    "delay stage completion" should {

      "until in-flight responses are received" inAssertAllStagesStopped new TestSetup with NetProbes {
        // Given an in-flight request...
        user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
        network.expectDecodedResponseHEADERSPairs(1)
        // ... and a completed user handler
        user.requestOut.sendComplete()

        network.sendFrame(
          HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None)
        )
        // Then the user can still consume the response
        user.expectResponse()
        user.responseIn.expectComplete()
      }

      "until in-flight streaming responses are received" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 3)
      ) with NetProbes {
        // Given several in-flight requests...
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        user.emitRequest(request)
        // ... and backpressured requests...
        user.emitRequest(request) // this emit succeeds but is buffered

        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        network.expect[HeadersFrame]().streamId shouldBe (5)
        network.expectNoBytes(100.millis)

        // ... and some request already got their response (canary round-trip)
        network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        val resp1: HttpResponse = user.expectResponse()

        // ... and a completed user handler.
        user.requestOut.sendComplete()

        // When the first few response-frames arrive...
        network.sendFrame(HeadersFrame(streamId = 3, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        // Then the backpressured in-flight streams proceed (sending pending requests)...
        network.expect[HeadersFrame]().streamId shouldBe (7)
        network.sendFrame(HeadersFrame(streamId = 5, endStream = false, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 5, endStream = true, ByteString("Hello World 5!")))
        network.sendFrame(HeadersFrame(streamId = 7, endStream = false, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 7, endStream = true, ByteString("Hello World 7!")))
        //... and it is possible to consume all responses (from stream 1 to stream 7)
        val resp3: HttpResponse = user.expectResponse()
        val resp5: HttpResponse = user.expectResponse()
        val resp7: HttpResponse = user.expectResponse()

        private val eventualEntities: Seq[Future[HttpEntity.Strict]] =
          Seq(resp1, resp3, resp5, resp7).map(_.entity.toStrict(100.millis))
        private val entities: Seq[HttpEntity.Strict] = Future.sequence(eventualEntities).futureValue
        // The complete entity of the responses is available
        entities shouldBe Seq(
          HttpEntity.Empty, // 1 has no data
          HttpEntity.Empty, // 3 has no data
          HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello World 5!")),
          HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello World 7!"))
        )

        // Completion doesn't happen until entities are consumed
        user.responseIn.expectComplete()
      }

      "until in-flight streaming requests are fully sent (after response is already complete) (uncommon)" inAssertAllStagesStopped new TestSetup with NetProbes {
        val requestStreamProbe = TestPublisher.probe[ByteString]()
        val requestEntity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(requestStreamProbe))

        // Given several in-flight requests...
        val request = HttpRequest(method = HttpMethods.POST, uri = "https://www.example.com/", entity = requestEntity)
        user.emitRequest(request)

        network.expectDecodedResponseHEADERSPairs(1, endStream = false)

        // ... and some request already got their response (canary round-trip)
        network.sendFrame(HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        user.expectResponse()

        requestStreamProbe.sendNext(ByteString("hello"))
        network.expectDATA(1, endStream = false, ByteString("hello"))

        // now closing user out
        user.requestOut.sendComplete()

        // stage needs to stay alive to send rest of request entity
        requestStreamProbe.sendNext(ByteString("world"))
        network.expectDATA(1, endStream = false, ByteString("world"))

        // queueing more data in the multiplexer without immediately fetching it on the network
        requestStreamProbe.sendNext(ByteString("almost"))
        requestStreamProbe.sendNext(ByteString(" done"))
        requestStreamProbe.sendComplete()
        network.expectDATA(1, endStream = true, ByteString("almost done"))

        // Completion doesn't happen until entities are sent
        user.responseIn.expectComplete()
        network.toNet.expectComplete()
        network.fromNet.expectCancellation()
      }

      "until a timeout occurs" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)
      ) with NetProbes {
        // Given several in-flight requests...
        val request = HttpRequest(uri = "https://www.example.com/")
        user.emitRequest(request)
        user.emitRequest(request)
        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        // got a complete response for 1 but but not for 3
        network.sendFrame(HeadersFrame(streamId = 1, endStream = false, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None))
        network.sendFrame(DataFrame(streamId = 1, endStream = true, ByteString("Hello World 1!")))
        user.expectResponse()

        // Then the user handler completes
        user.requestOut.sendComplete()

        // The streams is on hold until stream '3' finishes...
        // 400 millis is slightly less than the value of "akka.http.client.http2.completion-timeout"
        user.responseIn.expectNoMessage(400.millis)

        // Eventually, completion happens after a timeout
        user.responseIn.expectComplete()
      }

      "actually complete as soon as required if there are no open (in-flight) streams" inAssertAllStagesStopped new TestSetup with NetProbes {
        // Given a request...
        user.emitRequest(HttpRequest(uri = "https://www.example.com/"))
        network.expectDecodedResponseHEADERSPairs(1)
        // ... and return response for that request (so there's nothing in-flight)
        network.sendFrame(
          HeadersFrame(streamId = 1, endStream = true, endHeaders = true, HPackSpecExamples.C61FirstResponseWithHuffman, None)
        )
        user.expectResponse()

        // When the user completes the stream
        user.requestOut.sendComplete()

        // Then all stages are stopped
        user.responseIn.expectComplete()
      }

    }

  }

  implicit class InWithStoppedStages(name: String) {
    def inAssertAllStagesStopped(runTest: => TestSetupWithoutHandshake with NetProbes) =
      name in StreamTestKit.assertAllStagesStopped {
        val setup = runTest

        // force connection to shutdown (in case it is an invalid state)
        setup.network.fromNet.sendError(new RuntimeException)
        setup.network.toNet.cancel()
        setup.user.requestOut.sendComplete()

        // and then assert that all stages, substreams in particular, are stopped
      }
  }

  protected /* To make ByteFlag warnings go away */ abstract class TestSetupWithoutHandshake {
    implicit def ec: ExecutionContext = system.dispatcher

    private lazy val responseIn = TestSubscriber.probe[HttpResponse]()
    private lazy val requestOut = TestPublisher.probe[HttpRequest]()

    def netFlow: Flow[ByteString, ByteString, NotUsed]

    // hook to modify client, for example to add attributes
    def modifyClient(client: BidiFlow[HttpRequest, ByteString, ByteString, HttpResponse, NotUsed]) = client

    // hook to modify client settings
    def settings = ClientConnectionSettings(system)

    final def theClient: BidiFlow[ByteString, HttpResponse, HttpRequest, ByteString, NotUsed] =
      modifyClient(Http2Blueprint.clientStack(settings, system.log, NoOpTelemetry, "https", Host("www.example.com")))
        .atop(LogByteStringTools.logByteStringBidi("network-plain-text").addAttributes(Attributes(LogLevels(Logging.DebugLevel, Logging.DebugLevel, Logging.DebugLevel))))
        .reversed

    netFlow
      .join(theClient)
      .join(Flow.fromSinkAndSource(Sink.fromSubscriber(responseIn), Source.fromPublisher(requestOut)))
      .withAttributes(Attributes.inputBuffer(1, 1))
      .run()

    lazy val user = new UserSide(requestOut, responseIn)
  }

  class UserSide(val requestOut: TestPublisher.Probe[HttpRequest], val responseIn: TestSubscriber.Probe[HttpResponse]) {
    def expectResponse(): HttpResponse = responseIn.requestNext()
    def emitRequest(request: HttpRequest): Unit = requestOut.sendNext(request)
  }

  /** Basic TestSetup that has already passed the exchange of the connection preface */
  abstract class TestSetup(initialServerSettings: Setting*) extends TestSetupWithoutHandshake with NetProbes {
    network.toNet.expectBytes(Http2Protocol.ClientConnectionPreface)
    network.expectSETTINGS()

    network.sendFrame(SettingsFrame(immutable.Seq.empty ++ initialServerSettings))
    network.expectSettingsAck()

    def connectionShouldStillBeUsable(): Unit = {
      user.emitRequest(Get("/"))
      val streamId = network.expect[HeadersFrame]().streamId
      network.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "418")))
      user.expectResponse().status should be(StatusCodes.ImATeapot)
    }
  }

  /** Two requests on streams 1 and 3, which are all the streams that the server allows. */
  abstract class TwoRequestsInFlight(first: HttpRequest) extends TestSetup(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 2)) {
    // no window updates for small DATA frames
    override def settings = super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

    user.emitRequest(first)
    network.expect[HeadersFrame]().streamId should ===(1)
    user.emitRequest(Get("/second"))
    network.expect[HeadersFrame]().streamId should ===(3)

    def sendStatus(streamId: Int, code: Int, endStream: Boolean): Unit =
      network.sendHEADERS(streamId, endStream, Seq(RawHeader(":status", code.toString)))

    def expectNothingSent(): Unit = expectPingRoundTrip(network)

    /** A third request only gets a stream once stream 1 is released. */
    def streamShouldBeReleased(): Unit = {
      user.emitRequest(Get("/third"))
      network.expect[HeadersFrame]().streamId should ===(5)
      sendStatus(5, 200, endStream = true)
      user.expectResponse().status should ===(StatusCodes.OK)
    }

    def secondStreamShouldWork(): Unit = {
      sendStatus(3, 200, endStream = false)
      val response = user.expectResponse()
      response.status should ===(StatusCodes.OK)
      network.sendDATA(3, endStream = true, ByteString("second"))
      ByteStringSinkProbe(response.entity.dataBytes).expectUtf8EncodedString("second")
    }
  }

  /** The entity of the request on stream 1 is still being sent. */
  abstract class StreamedRequestAndSecondInFlight(val entityDataOut: TestPublisher.Probe[ByteString] = TestPublisher.probe[ByteString]())
    extends TwoRequestsInFlight(Post("/", HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))

  /** Provides the net flow as `toNet` and `fromNet` probes for manual stream interaction */
  trait NetProbes extends TestSetupWithoutHandshake {
    private lazy val framesOut: Http2FrameProbe = Http2FrameProbe()
    private lazy val toNet: ByteStringSinkProbe = framesOut.plainDataProbe
    private lazy val fromNet: TestPublisher.Probe[ByteString] = TestPublisher.probe[ByteString]()

    override def netFlow: Flow[ByteString, ByteString, NotUsed] =
      Flow.fromSinkAndSource(toNet.sink, Source.fromPublisher(fromNet))

    def expectGracefulCompletion(): Unit = {
      user.responseIn.expectComplete()
      toNet.expectComplete()
    }

    lazy val network = new NetworkSide(fromNet, toNet, framesOut)
  }
  /** A PING round trip shows that the client handled all earlier frames and sent nothing else in between. */
  def expectPingRoundTrip(network: NetworkSide): Unit = {
    val pingData = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
    network.sendFrame(PingFrame(ack = false, pingData))
    val header = network.expectFrameHeader()
    header.frameType shouldEqual FrameType.PING
    network.expectBytes(header.payloadLength) shouldEqual pingData
  }

  class NetworkSide(val fromNet: TestPublisher.Probe[ByteString], val toNet: ByteStringSinkProbe, val framesOut: Http2FrameProbe) extends WindowTracking with Http2FrameHpackSupport {
    override def frameProbeDelegate: Http2FrameProbe = framesOut

    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)
  }
}
