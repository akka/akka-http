/*
 * Copyright (C) 2018-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import java.net.InetSocketAddress
import akka.NotUsed
import akka.event.Logging
import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.impl.engine.http2.Http2Protocol.Flags
import akka.http.impl.engine.http2.Http2Protocol.FrameType
import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import akka.http.impl.engine.http2.framing.FrameRenderer
import akka.http.impl.engine.server.{ HttpAttributes, ServerTerminator }
import akka.http.impl.engine.ws.ByteStringSinkProbe
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.impl.util.LogByteStringTools
import akka.http.scaladsl.Http
import akka.http.scaladsl.client.RequestBuilding.Get
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers.CacheDirectives
import akka.http.scaladsl.model.headers.RawHeader
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.{ Attributes, DelayOverflowStrategy, OverflowStrategy }
import akka.stream.Attributes.LogLevels
import akka.stream.scaladsl.{ BidiFlow, Flow, Keep, Sink, Source, SourceQueueWithComplete }
import akka.stream.testkit.TestPublisher.{ ManualProbe, Probe }
import akka.stream.testkit.scaladsl.StreamTestKit
import akka.stream.testkit.TestPublisher
import akka.stream.testkit.TestSubscriber
import akka.testkit._
import akka.util.{ ByteString, ByteStringBuilder }

import scala.annotation.nowarn
import javax.net.ssl.SSLContext
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.PatienceConfiguration.Timeout

import java.nio.ByteOrder
import scala.collection.immutable
import scala.concurrent.duration._
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.util.Success

/**
 * This tests the http2 server protocol logic.
 *
 * Tests typically:
 * * provide incoming data frames
 * * if applicable: validate the constructed incoming application-level request
 * * if applicable: provide application-level response
 * * validate the produced response frames
 */
class Http2ServerSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.remote-address-header = on
    akka.http.server.http2.log-frames = on
    akka.http.server.http2.goaway-grace-period = 10ms
  """)
  with Eventually {
  override def failOnSevereMessages: Boolean = true

  "The Http/2 server implementation" should {
    "support simple round-trips" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with RequestResponseProbes {
        def requestResponseRoundtrip(
          streamId:                    Int,
          requestHeaderBlock:          ByteString,
          expectedRequest:             HttpRequest,
          response:                    HttpResponse,
          expectedResponseHeaderBlock: ByteString
        ): Unit = {
          network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
          user.expectRequest() shouldBe expectedRequest

          user.emitResponse(streamId, response)
          val headerPayload = network.expectHeaderBlock(streamId)
          headerPayload shouldBe expectedResponseHeaderBlock
        }
      }

      "GET request in one HEADERS frame" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
          expectedRequest = HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.FirstResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman
        )
      }
      "GOAWAY when invalid headers frame" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed] =
          Flow[HttpRequest].map { req =>
            HttpResponse(entity = req.entity).addAttribute(Http2.streamId, req.attribute(Http2.streamId).get)
          }

        val headerBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendHEADERS(1, endStream = false, endHeaders = true, headerBlockFragment = headerBlock)

        val (_, errorCode) = network.expectGOAWAY(0) // since we have not processed any stream
        errorCode should ===(ErrorCode.COMPRESSION_ERROR)
      }
      "GOAWAY when second request on different stream has invalid headers frame" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        requestResponseRoundtrip(
          streamId = 1,
          requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
          expectedRequest = HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.FirstResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman
        )

        // example from: https://github.com/summerwind/h2spec/blob/master/4_3.go#L18
        val incorrectHeaderBlock = hex"00 00 01 01 05 00 00 00 01 40"
        network.sendHEADERS(3, endStream = false, endHeaders = true, headerBlockFragment = incorrectHeaderBlock)

        val (_, errorCode) = network.expectGOAWAY(1) // since we have successfully started processing stream `1`
        errorCode should ===(ErrorCode.COMPRESSION_ERROR)
      }
      "respond with 400 to malformed requests and keep the connection usable" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val valid = Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        val malformed = Seq(
          valid :+ (":unknown" -> "x"),
          valid :+ ("X-Upper" -> "x"),
          valid :+ ("content-length" -> "abc"),
          valid ++ Seq("content-length" -> "5", "content-length" -> "5"),
          valid :+ ("x-nul" -> "a\u0000b"),
          valid :+ ("x bad" -> "x"),
          valid :+ ("keep-alive" -> "timeout=5")
        )
        user.requestIn.request(1)
        malformed.zipWithIndex.foreach {
          case (headerPairs, idx) =>
            val badStream = 1 + idx * 4
            val goodStream = badStream + 2
            network.sendHEADERS(badStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.expectDecodedResponseHEADERSPairs(badStream, endStream = false).head should ===(":status" -> "400")
            network.expectDATAFrame(badStream)

            network.sendHEADERS(goodStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(valid))
            user.expectRequestRaw().attribute(Http2.streamId) should ===(Some(goodStream))
            user.emitResponse(goodStream, HttpResponse())
            network.expectDecodedHEADERS(goodStream).status should ===(StatusCodes.OK)
        }
      }
      "respond with 400 to a request whose pseudo-headers form an invalid URI and keep the connection usable" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val valid = Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        // the :scheme value is only validated when the Uri is assembled, so an illegal scheme fails
        // the request construction rather than header parsing; it must stay a per-stream 400, not a GOAWAY
        val malformed = Seq(
          Seq(":method" -> "GET", ":scheme" -> "ht tp", ":authority" -> "example.com", ":path" -> "/"),
          Seq(":method" -> "GET", ":scheme" -> "ht\ttp", ":authority" -> "example.com", ":path" -> "/")
        )
        user.requestIn.request(1)
        malformed.zipWithIndex.foreach {
          case (headerPairs, idx) =>
            val badStream = 1 + idx * 4
            val goodStream = badStream + 2
            network.sendHEADERS(badStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.expectDecodedResponseHEADERSPairs(badStream, endStream = false).head should ===(":status" -> "400")
            network.expectDATAFrame(badStream)

            network.sendHEADERS(goodStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(valid))
            user.expectRequestRaw().attribute(Http2.streamId) should ===(Some(goodStream))
            user.emitResponse(goodStream, HttpResponse())
            network.expectDecodedHEADERS(goodStream).status should ===(StatusCodes.OK)
        }
      }
      "respond with 400 to a HEAD or TRACE request with an entity and keep the connection usable" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val valid = Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        user.requestIn.request(1)
        Seq("HEAD", "TRACE").zipWithIndex.foreach {
          case (method, idx) =>
            val badStream = 1 + idx * 4
            val goodStream = badStream + 2
            val headerPairs = Seq(":method" -> method, ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/", "content-length" -> "6")
            network.sendHEADERS(badStream, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            val isHead = method == "HEAD" // answered without content
            network.expectDecodedResponseHEADERSPairs(badStream, endStream = isHead).head should ===(":status" -> "400")
            if (!isHead) network.expectDATAFrame(badStream)
            // the client has not ended its side of the stream, so the server resets it after the response
            network.expectRST_STREAM(badStream, ErrorCode.NO_ERROR)

            network.sendHEADERS(goodStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(valid))
            user.expectRequestRaw().attribute(Http2.streamId) should ===(Some(goodStream))
            user.emitResponse(goodStream, HttpResponse())
            network.expectDecodedHEADERS(goodStream).status should ===(StatusCodes.OK)
        }
      }
      "respond with 400 to a HEAD or TRACE request with an entity of undeclared length" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        user.requestIn.request(1)
        Seq("HEAD", "TRACE").zipWithIndex.foreach {
          case (method, idx) =>
            val streamId = 1 + idx * 2
            val headerPairs = Seq(":method" -> method, ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.sendDATA(streamId, endStream = true, ByteString("entity"))
            if (idx == 0) network.expectWindowUpdate() // the first DATA frame tops up the connection window
            val isHead = method == "HEAD" // answered without content
            network.expectDecodedResponseHEADERSPairs(streamId, endStream = isHead).head should ===(":status" -> "400")
            if (!isHead) network.expectDATAFrame(streamId)
        }
      }
      "reject a HEAD request at the first byte of content without waiting for END_STREAM" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        user.requestIn.request(1)
        val headerPairs = Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        network.sendDATA(1, endStream = false, ByteString("e"))
        nextFrameTypeAfterWindowUpdates(network) should ===(FrameType.HEADERS)
        nextFrameTypeAfterWindowUpdates(network) should ===(FrameType.RST_STREAM)
      }
      "respond right away to a CONNECT request, or a request with an invalid header name, without END_STREAM" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        user.requestIn.request(1)
        Seq(
          Seq(":method" -> "CONNECT", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/"),
          Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/", "X-Upper" -> "value")
        ).zipWithIndex.foreach {
            case (headerPairs, idx) =>
              val streamId = 1 + idx * 2
              network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
              val isHead = headerPairs.head._2 == "HEAD" // answered without content
              network.expectDecodedResponseHEADERSPairs(streamId, endStream = isHead).head should ===(":status" -> "400")
              if (!isHead) network.expectDATAFrame(streamId)
              network.expectRST_STREAM(streamId, ErrorCode.NO_ERROR)
          }
      }
      "accept a HEAD or TRACE request that is ended by an empty DATA frame" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        Seq("HEAD", "TRACE").zipWithIndex.foreach {
          case (method, idx) =>
            val streamId = 1 + idx * 2
            val headerPairs = Seq(":method" -> method, ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
            user.requestIn.request(1)
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.sendDATA(streamId, endStream = false, ByteString.empty)
            if (idx == 0) network.expectWindowUpdate() // the first DATA frame tops up the connection window
            user.requestIn.expectNoMessage(100.millis)
            network.sendDATA(streamId, endStream = true, ByteString.empty)

            val request = user.expectRequestRaw()
            request.method.value should ===(method)
            request.entity should ===(HttpEntity.Empty)
            user.emitResponse(streamId, HttpResponse())
            network.expectDecodedHEADERS(streamId).status should ===(StatusCodes.OK)
        }
      }
      "accept a HEAD or TRACE request without content that is ended by trailers" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        Seq("HEAD", "TRACE").zipWithIndex.foreach {
          case (method, idx) =>
            val streamId = 1 + idx * 2
            val headerPairs = Seq(":method" -> method, ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
            user.requestIn.request(1)
            network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.sendHEADERS(streamId, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq("x-trailer" -> "value")))

            val request = user.expectRequestRaw()
            request.method.value should ===(method)
            request.entity should ===(HttpEntity.Empty)
            user.emitResponse(streamId, HttpResponse())
            network.expectDecodedHEADERS(streamId).status should ===(StatusCodes.OK)
        }
      }
      "respond with 400 to a HEAD request with content below min-collect-strict-entity-size that is ended by trailers" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
        user.requestIn.request(1)
        val headerPairs = Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        network.sendDATA(1, endStream = false, ByteString("abc"))
        network.expectWindowUpdate() // the first DATA frame tops up the connection window
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq("x-trailer" -> "value")))
        network.expectDecodedResponseHEADERSPairs(1, endStream = true).head should ===(":status" -> "400")
      }
      "reset a HEAD request that is ended by trailers without its declared content" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
        user.requestIn.request(1)
        val headerPairs = Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/", "content-length" -> "5")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(Seq("x-trailer" -> "value")))
        nextFrameTypeAfterWindowUpdates(network) should ===(FrameType.RST_STREAM)
      }
      "fail the connection if a HEAD request continues with HEADERS without END_STREAM" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        user.requestIn.request(1)
        val headerPairs = Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> "/")
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(headerPairs))
        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(Seq("x-trailer" -> "value")))
        nextFrameTypeAfterWindowUpdates(network) should ===(FrameType.GOAWAY)
      }
      "respond without content to a HEAD request with a header error found in decompression" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        def head(path: String, extra: (String, String)*) =
          Seq(":method" -> "HEAD", ":scheme" -> "https", ":authority" -> "example.com", ":path" -> path) ++ extra
        val malformed = Seq(
          "414" -> head("/" + "a".repeat(maxUriLength)),
          "400" -> head("/", "X-Upper" -> "value"),
          "400" -> head("/", "content-length" -> "abc"),
          "400" -> head("/", "connection" -> "close"))
        user.requestIn.request(1)
        malformed.zipWithIndex.foreach {
          case ((status, headerPairs), idx) =>
            val badStream = 1 + idx * 4
            val goodStream = badStream + 2
            network.sendHEADERS(badStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(headerPairs))
            network.expectDecodedResponseHEADERSPairs(badStream, endStream = true).head should ===(":status" -> status)

            network.sendHEADERS(goodStream, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders("/")))
            user.expectRequestRaw().attribute(Http2.streamId) should ===(Some(goodStream))
            user.emitResponse(goodStream, HttpResponse())
            network.expectDecodedHEADERS(goodStream).status should ===(StatusCodes.OK)
        }
      }
      "answer a HEAD request with the headers of the response only and cancel its entity" inAssertAllStagesStopped new TestSetup with HandlerFunctionSupport {
        val streamed = TestPublisher.probe[ByteString]()
        val entities = Map[String, ResponseEntity](
          "/strict" -> HttpEntity("hello"),
          "/default" -> HttpEntity(ContentTypes.`application/octet-stream`, 1000, Source.fromPublisher(streamed)),
          "/chunked" -> HttpEntity(ContentTypes.`application/octet-stream`, Source.repeat(ByteString("abc"))),
          "/empty" -> HttpEntity.Empty)
        override def handler: HttpRequest => Future[HttpResponse] = req =>
          Future.successful(HttpResponse(entity = entities(req.uri.path.toString))
            .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("x-trailer", "value") :: Nil)))

        def expectHeadResponse(streamId: Int, path: String): Map[String, String] = {
          network.sendRequest(streamId, HttpRequest(HttpMethods.HEAD, "https://example.com" + path))
          network.expectDecodedResponseHEADERSPairs(streamId, endStream = true).toMap
        }
        expectHeadResponse(1, "/strict").get("content-length") should ===(Some("5"))
        expectHeadResponse(3, "/default").get("content-length") should ===(Some("1000"))
        streamed.expectCancellation()
        expectHeadResponse(5, "/chunked").get("content-length") should ===(None)
        expectHeadResponse(7, "/empty")(":status") should ===("200")

        // no DATA or trailers in between, and a GET on the same connection still gets them
        network.sendRequest(9, HttpRequest(HttpMethods.GET, "https://example.com/strict"))
        network.expectDecodedResponseHEADERSPairs(9, endStream = false).head should ===(":status" -> "200")
        network.expectDATA(9, endStream = false, ByteString("hello"))
        network.expectDecodedResponseHEADERSPairs(9, endStream = true) should ===(Seq("x-trailer" -> "value"))
      }
      "reset only the stream of a response whose content-type cannot be rendered" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        def withParam(value: String) =
          ContentType(MediaType.customWithOpenCharset("text", "x", params = Map("a" -> value)), HttpCharsets.`UTF-8`)
        val invalid = Seq(
          withParam("x\r\ny: z"),
          withParam("x\u010D\u010Ay: z"),
          ContentType(MediaType.customWithOpenCharset("text", "x\r\ny"), HttpCharsets.`UTF-8`))

        invalid.zipWithIndex.foreach {
          case (contentType, idx) =>
            val badStream = 1 + idx * 4
            val goodStream = badStream + 2
            network.sendRequest(badStream, Get("/"))
            user.expectRequest()
            val entityDataOut = TestPublisher.probe[ByteString]()
            EventFilter.warning(pattern = s"HTTP/2 Response for \\[stream $badStream\\] .*content-type.*", occurrences = 1).intercept {
              user.emitResponse(badStream, HttpResponse(entity = HttpEntity(contentType, Source.fromPublisher(entityDataOut))))
              // no HEADERS or DATA frame comes before the RST_STREAM
              network.expectRST_STREAM(badStream, ErrorCode.INTERNAL_ERROR)
            }
            entityDataOut.expectCancellation()

            network.sendRequest(goodStream, Get("/"))
            user.expectRequest()
            user.emitResponse(goodStream, HttpResponse(entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, "ok")))
            network.expectDecodedResponseHEADERSPairs(goodStream, endStream = false).toMap should contain("content-type" -> "text/plain; charset=UTF-8")
            network.expectDATA(goodStream, endStream = true, ByteString("ok"))
        }
      }
      "Three consecutive GET requests" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        import CacheDirectives._
        import headers.`Cache-Control`
        requestResponseRoundtrip(
          streamId = 1,
          requestHeaderBlock = HPackSpecExamples.C41FirstRequestWithHuffman,
          expectedRequest = HttpRequest(HttpMethods.GET, "http://www.example.com/", protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.FirstResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C61FirstResponseWithHuffman
        )
        requestResponseRoundtrip(
          streamId = 3,
          requestHeaderBlock = HPackSpecExamples.C42SecondRequestWithHuffman,
          expectedRequest = HttpRequest(
            method = HttpMethods.GET,
            uri = "http://www.example.com/",
            headers = Vector(`Cache-Control`(`no-cache`)),
            protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.SecondResponse,
          // our hpack compressor chooses the non-huffman form probably because it seems to have same length
          expectedResponseHeaderBlock = HPackSpecExamples.C52SecondResponseWithoutHuffman
        )
        requestResponseRoundtrip(
          streamId = 5,
          requestHeaderBlock = HPackSpecExamples.C43ThirdRequestWithHuffman,
          expectedRequest = HttpRequest(
            method = HttpMethods.GET,
            uri = "https://www.example.com/index.html",
            headers = RawHeader("custom-key", "custom-value") :: Nil,
            protocol = HttpProtocols.`HTTP/2.0`),
          response = HPackSpecExamples.ThirdResponse,
          expectedResponseHeaderBlock = HPackSpecExamples.C63ThirdResponseWithHuffman
        )
      }
      "GET request in one HEADERS and one CONTINUATION frame" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
        val fragment1 = headerBlock.take(8) // must be grouped by octets
        val fragment2 = headerBlock.drop(8)

        network.sendHEADERS(1, endStream = true, endHeaders = false, fragment1)
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)
        network.sendCONTINUATION(1, endHeaders = true, fragment2)

        val request = user.expectRequestRaw()

        request.method shouldBe HttpMethods.GET
        request.uri shouldBe Uri("http://www.example.com/")

        val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
        user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
        val headerPayload = network.expectHeaderBlock(1)
        headerPayload shouldBe HPackSpecExamples.C61FirstResponseWithHuffman
      }
      "GET request in one HEADERS and two CONTINUATION frames" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman
        val fragment1 = headerBlock.take(8) // must be grouped by octets
        val fragment2 = headerBlock.drop(8).take(8)
        val fragment3 = headerBlock.drop(16)

        network.sendHEADERS(1, endStream = true, endHeaders = false, fragment1)
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)
        network.sendCONTINUATION(1, endHeaders = false, fragment2)
        network.sendCONTINUATION(1, endHeaders = true, fragment3)

        val request = user.expectRequestRaw()

        request.method shouldBe HttpMethods.GET
        request.uri shouldBe Uri("http://www.example.com/")

        val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
        user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
        val headerPayload = network.expectHeaderBlock(1)
        headerPayload shouldBe HPackSpecExamples.C61FirstResponseWithHuffman
      }

      "fail if Http2StreamIdHeader missing" in pending
      "automatically add `Date` header" in pending

      "support custom methods" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        lazy val customMethod = HttpMethod.custom("BANANA")
        override def settings = {
          val default = super.settings
          default.withParserSettings(default.parserSettings.withCustomMethods(customMethod))
        }

        val request = HttpRequest(
          method = customMethod,
          uri = "http://www.example.com/",
          headers = Vector(),
          protocol = HttpProtocols.`HTTP/2.0`)
        val streamId = 1
        val requestHeaderBlock = network.encodeRequestHeaders(request)
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
        user.expectRequest().method shouldBe customMethod
      }

      "parse headers to modeled headers" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        import CacheDirectives._
        import headers._
        val expectedRequest = HttpRequest(
          method = HttpMethods.GET,
          uri = "http://www.example.com/",
          headers = Vector(`Cache-Control`(`no-cache`), `Cache-Control`(`max-age`(1000)), `Access-Control-Allow-Origin`.`*`),
          protocol = HttpProtocols.`HTTP/2.0`)
        val streamId = 1
        val requestHeaderBlock = network.encodeRequestHeaders(HttpRequest(
          method = HttpMethods.GET,
          uri = "http://www.example.com/",
          headers = Vector(
            RawHeader("cache-control", "no-cache"),
            RawHeader("cache-control", "max-age=1000"),
            RawHeader("access-control-allow-origin", "*")),
          protocol = HttpProtocols.`HTTP/2.0`))
        network.sendHEADERS(streamId, endStream = true, endHeaders = true, requestHeaderBlock)
        user.expectRequest().headers shouldBe expectedRequest.headers
      }

      "allow trailing headers on strict responses" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val streamId = 1
        network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
        user.expectRequest()
        val response =
          HttpResponse(StatusCodes.OK, entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello")))
            .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("Status", "grpc-status 10")))
        user.emitResponse(streamId, response)

        network.expectHeaderBlock(streamId, endStream = false)
        network.expectDATA(streamId, endStream = false, ByteString("Hello"))
        val trailingResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId)
        trailingResponseHeaders.size should be(1)
        trailingResponseHeaders.head should be(("status", "grpc-status 10"))
      }
      "not send connection-specific fields in the headers of a response" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val streamId = 1
        network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
        user.expectRequest()
        user.emitResponse(streamId, HttpResponse(headers = List(
          RawHeader("Keep-Alive", "timeout=5"),
          RawHeader("Proxy-Connection", "keep-alive"),
          RawHeader("Upgrade", "h2c"),
          RawHeader("X-Other", "1"))))

        val names = network.expectDecodedResponseHEADERSPairs(streamId).map(_._1)
        names should contain("x-other")
        names.intersect(Seq("keep-alive", "proxy-connection", "upgrade", "connection", "transfer-encoding")) shouldBe empty
      }
      "not send connection-specific fields in the trailing headers of a response" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val streamId = 1
        network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
        user.expectRequest()
        val response =
          HttpResponse(StatusCodes.OK, entity = HttpEntity.Strict(ContentTypes.`application/octet-stream`, ByteString("Hello")))
            .addAttribute(AttributeKeys.trailer, new Trailer(List(
              "Connection" -> "close",
              "Transfer-Encoding" -> "chunked",
              "Keep-Alive" -> "timeout=5",
              "Proxy-Connection" -> "keep-alive",
              "Upgrade" -> "h2c",
              "TE" -> "gzip",
              "TE" -> "trailers",
              "grpc-status" -> "0")))
        user.emitResponse(streamId, response)

        network.expectHeaderBlock(streamId, endStream = false)
        network.expectDATA(streamId, endStream = false, ByteString("Hello"))
        network.expectDecodedResponseHEADERSPairs(streamId) should ===(Seq("te" -> "trailers", "grpc-status" -> "0"))
      }
      "consider stream as closed after sending out strict response > WINDOW_SIZE" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          // allow only single stream to be able to probe whether main stream is closed
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1))

        network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, 1000)
        network.expectSettingsAck()

        val streamId = 1
        network.sendHEADERS(streamId, endStream = true, network.headersForRequest(Get("/")))
        user.expectRequest()
        val response =
          HttpResponse(StatusCodes.OK, entity = HttpEntity.Strict(
            ContentTypes.`application/octet-stream`,
            ByteString("a" * 2000))) // > default INITIAL_WINDOW_SIZE
            .addAttribute(AttributeKeys.trailer, Trailer(RawHeader("Status", "grpc-status 10")))

        // single configured stream is ongoing, so extra streams will be refused
        network.sendRequest(3, HttpRequest())
        network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

        user.emitResponse(streamId, response)

        network.expectHeaderBlock(streamId, endStream = false)
        network.expectDATA(streamId, endStream = false, ByteString("a" * 1000))
        network.toNet.request(5)
        network.sendWINDOW_UPDATE(streamId, 1000)
        network.expectDATA(streamId, endStream = false, ByteString("a" * 1000))
        val trailingResponseHeaders = network.expectDecodedResponseHEADERSPairs(streamId)
        trailingResponseHeaders.size should be(1)
        trailingResponseHeaders.head should be(("status", "grpc-status 10"))

        network.sendRequest(5, HttpRequest())
        user.expectRequest()
      }

      "acknowledge change to SETTINGS_HEADER_TABLE_SIZE in next HEADER frame" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, 8192)
        network.expectSettingsAck()

        val headerBlock = HPackSpecExamples.C41FirstRequestWithHuffman

        network.sendHEADERS(1, endStream = true, endHeaders = true, headerBlock)
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)

        val request = user.expectRequestRaw()

        request.method shouldBe HttpMethods.GET
        request.uri shouldBe Uri("http://www.example.com/")

        val streamId = request.attribute(Http2.streamId).getOrElse(Http2Compliance.missingHttpIdHeaderException)
        user.emitResponse(streamId, HPackSpecExamples.FirstResponse)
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
        headerPayload shouldBe dynamicTableUpdateTo8192 ++ HPackSpecExamples.C61FirstResponseWithHuffman
      }
    }

    def requestTests(minCollectStrictEntityBytes: Int) = {
      abstract class RequestEntityTestSetup extends TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))

        val TheStreamId = 1
        protected def sendRequest(): Unit

        sendRequest()

        lazy val (receivedRequest, entityDataIn) = {
          val receivedRequest = user.expectRequest()
          val entityDataIn = ByteStringSinkProbe()
          receivedRequest.entity.dataBytes.runWith(entityDataIn.sink)
          entityDataIn.ensureSubscription()
          (receivedRequest, entityDataIn)
        }

        // a PING is answered and a request on a new stream reaches the route
        def expectConnectionKeepsWorking(newStreamId: Int): Vector[FrameEvent] = {
          val frames = network.collectFramesUntilPingAck()
          network.sendRequest(newStreamId, HttpRequest(uri = "https://example.com/next", protocol = HttpProtocols.`HTTP/2.0`))
          Iterator.continually(user.expectRequest()).find(_.uri.path.toString == "/next") shouldBe defined
          frames
        }
      }

      abstract class WaitingForRequest(request: HttpRequest) extends RequestEntityTestSetup {
        protected def sendRequest(): Unit = network.sendRequest(TheStreamId, request)
      }
      abstract class WaitingForRequestData extends RequestEntityTestSetup {
        lazy val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)

        protected def sendRequest(): Unit =
          network.sendRequestHEADERS(TheStreamId, request, endStream = false)
      }
      abstract class ResponseBodySetup extends WaitingForRequestData {
        // request data that is released while the response waits for window must credit the peer at once
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

        // large frames are not supported by `expect`, so skip over HEADERS and WINDOW_UPDATE frames
        def nextData(): (Boolean, Int) = {
          var header = network.expectFrameHeader()
          while (header.frameType != FrameType.DATA) {
            assert(header.frameType == FrameType.HEADERS || header.frameType == FrameType.WINDOW_UPDATE, s"unexpected ${header.frameType}")
            network.expectBytes(header.payloadLength)
            header = network.expectFrameHeader()
          }
          (Flags.END_STREAM.isSet(header.flags), network.expectBytes(header.payloadLength).length)
        }

        // reads response DATA up to the stream window, then the sender has to wait for a WINDOW_UPDATE
        def readResponseUpToStreamWindow(): Int = {
          var received = 0
          while (received < Http2Protocol.InitialWindowSize) received += nextData()._2
          network.expectNoBytes(100.millis.dilated)
          received
        }

        // reads the response up to the stream window, then grants more window so that the rest of the body is sent
        def expectResponseBody(length: Int): Unit = {
          var received = readResponseUpToStreamWindow()
          network.sendWINDOW_UPDATE(TheStreamId, length)
          network.sendWINDOW_UPDATE(0, length)
          var last = false
          while (!last) {
            val (endStream, size) = nextData()
            received += size
            last = endStream
          }
          received should ===(length)
          network.expectNoFramesExceptWindowUpdates()
        }
      }
      s"support stream for request entity data (min-collect-strict-entity-bytes = $minCollectStrictEntityBytes)" should {
        "send data frames to entity stream" inAssertAllStagesStopped new WaitingForRequestData {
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
        "handle content-length and content-type of incoming request" inAssertAllStagesStopped new WaitingForRequest(
          HttpRequest(
            method = HttpMethods.POST,
            uri = "https://example.com/upload",
            entity = HttpEntity(ContentTypes.`application/json`, 1337, Source.repeat("x").take(1337).map(ByteString(_))),
            protocol = HttpProtocols.`HTTP/2.0`)) {

          receivedRequest.entity.contentType should ===(ContentTypes.`application/json`)
          // FIXME: contentLength is not reported in all cases with HTTP/2
          // see https://github.com/akka/akka-http/issues/3843
          // receivedRequest.entity.isIndefiniteLength should ===(false)
          // receivedRequest.entity.contentLengthOption should ===(Some(1337L))
          entityDataIn.expectBytes(ByteString("x" * 1337))
          entityDataIn.expectComplete()
        }
        def declaredLength(length: Long) =
          HttpRequest(
            method = HttpMethods.POST,
            uri = "https://example.com/upload",
            entity = HttpEntity(ContentTypes.`application/json`, length, Source.repeat("x").take(length).map(ByteString(_))),
            protocol = HttpProtocols.`HTTP/2.0`)
        def withMaxContentLength(settings: ServerSettings, max: Long = 10) = settings.mapParserSettings(_.withMaxContentLength(max))

        "fail entity stream when declared content-length exceeds max-content-length" inAssertAllStagesStopped new WaitingForRequest(declaredLength(100)) {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          entityDataIn.expectError() shouldBe an[EntityStreamSizeException]
        }
        "fail toStrict when declared content-length exceeds max-content-length" inAssertAllStagesStopped new WaitingForRequest(declaredLength(100)) {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          val failure = user.expectRequest().entity.toStrict(3.seconds).failed.futureValue
          failure shouldBe an[EntityStreamSizeException]
        }
        "fail entity when a single DATA frame exceeds the declared max-content-length" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          override lazy val request = declaredLength(100)
          override protected def sendRequest(): Unit = network.sendRequestHEADERS(TheStreamId, request, endStream = false)
          network.sendDATA(TheStreamId, endStream = true, ByteString("x" * 100))
          user.expectRequest().entity.toStrict(3.seconds).failed.futureValue shouldBe an[EntityStreamSizeException]
        }
        "respond with 413 and then reset the stream with NO_ERROR when the entity is cancelled before the body has fully arrived" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          override lazy val request = declaredLength(200000)
          override protected def sendRequest(): Unit = network.sendRequestHEADERS(TheStreamId, request, endStream = false)
          network.sendDATA(TheStreamId, endStream = false, ByteString("x".repeat(100)))
          entityDataIn.expectError() shouldBe an[EntityStreamSizeException]
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))

          val frames = network.collectFramesUntilRstStream()
          network.statusOf(frames) should ===(Some("413"))
          frames.last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))
        }
        "reset the stream with NO_ERROR after a response with a body when the entity was cancelled" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.cancel()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge, entity = HttpEntity("too large")))

          val frames = network.collectFramesUntilRstStream()
          network.statusOf(frames) should ===(Some("413"))
          frames should contain(DataFrame(TheStreamId, endStream = true, ByteString("too large")))
          frames.last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))
        }
        "reset the stream with NO_ERROR when an entity that is being read is cancelled after the response was sent" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity("done")))
          network.collectFramesUntil(_ == DataFrame(TheStreamId, endStream = true, ByteString("done")))

          entityDataIn.cancel()
          network.expectRST_STREAM(TheStreamId, ErrorCode.NO_ERROR)
        }
        "not reset the stream after the response when the request was fully received" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.cancel()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.ContentTooLarge))

          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.statusOf(frames) should ===(Some("413"))
          network.expectNoBytes(100.millis)
        }
        "discard request data that arrives after the entity was cancelled and return its credit" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.cancel()
          network.sendDATAInFrames(TheStreamId, 60000)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2

          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          val frames = network.collectFramesUntilRstStream()
          network.statusOf(frames) should ===(Some("200"))
          frames.last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))
        }
        "discard padded request data that arrives after the entity was cancelled and return its credit" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.cancel()
          (1 to 250).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize - 6 - 250 * 256
        }
        "not give the peer stream-level credit for request data that is discarded" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          // unread data that the discard gives back credit for, so the credit shows that the cancel was processed
          network.sendDATAInFrames(TheStreamId, 40000)
          entityDataIn.cancel()
          eventually(Timeout(3.seconds.dilated)) {
            network.pollForWindowUpdates(100.millis)
            network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize
          }
          val streamUpdatesBefore = network.streamWindowUpdates.size
          network.sendDATAInFrames(TheStreamId, 60000)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          network.streamWindowUpdates.size should ===(streamUpdatesBefore)
          network.remainingStreamWindowForIncomingData(TheStreamId) should ===(Http2Protocol.InitialWindowSize - 60000)
        }
        "ignore trailing HEADERS that arrive after RST_STREAM was sent" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          // unread data whose credit shows that the cancel was processed before the response completes
          network.sendDATAInFrames(TheStreamId, 40000)
          entityDataIn.cancel()
          eventually(Timeout(3.seconds.dilated)) {
            network.pollForWindowUpdates(100.millis)
            network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
          }
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))

          // trailers that the client sent before it saw the reset
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.expectNoBytes(200.millis)
        }
        "count request data that arrives after RST_STREAM was sent toward the connection window" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          // unread data whose credit shows that the cancel was processed before the response completes
          network.sendDATAInFrames(TheStreamId, 40000)
          entityDataIn.cancel()
          eventually(Timeout(3.seconds.dilated)) {
            network.pollForWindowUpdates(100.millis)
            network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
          }
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))

          // data that was already in flight when the reset was sent
          network.sendDATAInFrames(TheStreamId, 50000)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
        }
        "not reset the stream when a strict response completes while the request entity is unread" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))

          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.statusOf(frames) should ===(Some("200"))
          network.expectNoFramesExceptWindowUpdates()
        }
        "not reset the stream when a streamed response completes while the request entity is unread" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          val entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.single(ByteString("done")))
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = entity))

          val frames = network.collectFramesUntil { case d: DataFrame => d.endStream; case _ => false }
          frames.collect { case d: DataFrame => d.payload }.reduce(_ ++ _) should ===(ByteString("done"))
          network.expectNoFramesExceptWindowUpdates()
        }
        "not reset the stream after a 500 response of the handler while the request entity is unread" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.InternalServerError))

          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.statusOf(frames) should ===(Some("500"))
          network.expectNoFramesExceptWindowUpdates()
        }
        "fail the request entity of a request that nothing read before the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          val received = user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          val entityProbe = ByteStringSinkProbe()
          received.entity.dataBytes.runWith(entityProbe.sink)
          entityProbe.request(1)
          entityProbe.expectError() should ===(Http2StreamHandling.RequestEntityAbandonedException)
          network.collectFramesUntilPingAck().filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)
        }
        "keep delivering the request entity to a consumer that started reading before the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity("done")))
          network.collectFramesUntil(_ == DataFrame(TheStreamId, endStream = true, ByteString("done")))

          // data that arrives after the response completed, more than the credit threshold of the windows
          network.sendDATAInFrames(TheStreamId, 40000)
          entityDataIn.expectBytes(ByteString(new Array[Byte](40000)))
          network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
          entityDataIn.expectBytes(ByteString("ghi"))
          entityDataIn.expectComplete()

          // the stream is not reset, its windows are credited and its slot is free again
          network.collectFramesUntilPingAck().collect { case r: RstStreamFrame => r } should ===(Vector.empty)
          network.remainingStreamWindowForIncomingData(TheStreamId) should be > Http2Protocol.InitialWindowSize / 2
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          network.sendRequestHEADERS(3, request, endStream = true)
          user.expectRequest()
        }
        "keep delivering the request entity to a consumer that started reading when it is in the buffer while the response completes" inAssertAllStagesStopped new ResponseBodySetup {
          network.sendDATAInFrames(TheStreamId, 60000)
          entityDataIn.expectBytes(ByteString(0, 0, 0)) // the read started, most of the data is still buffered
          network.expectNoFramesExceptWindowUpdates()
          val body = ByteString(new Array[Byte](70000))
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(body))))
          expectResponseBody(body.length)

          entityDataIn.expectBytes(ByteString(new Array[Byte](60000 - 3)))
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
          entityDataIn.expectComplete()
          network.collectFramesUntilPingAck().collect { case r: RstStreamFrame => r } should ===(Vector.empty)
        }
        "keep delivering the request entity to a consumer that materialized it before the response completed but did not pull yet" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
          entityDataIn // materialize the request entity without demand
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.Accepted))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendDATA(TheStreamId, endStream = false, ByteString("def"))
          network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
          entityDataIn.expectBytes(ByteString("abcdefghi"))
          entityDataIn.expectComplete()
          network.collectFramesUntilPingAck().collect { case r: RstStreamFrame => r } should ===(Vector.empty)
        }
        "keep the request data of a materialized entity that never pulls and credit it when the response completes" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000))

          network.sendDATA(TheStreamId, endStream = false, ByteString("a"))
          entityDataIn // materialize the request entity without demand
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.sendDATAInFrames(TheStreamId, 30000)

          network.sendDATA(TheStreamId, endStream = true, ByteString("end"))
          network.collectFramesUntilPingAck().collect { case r: RstStreamFrame => r } should ===(Vector.empty)
          // the entity was not abandoned, so a later read gets all data
          entityDataIn.expectBytes(30004).length should ===(30004)
          entityDataIn.expectComplete()
        }
        "return credit for buffered request data and free the stream slot when the response completes while the entity is unread" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1))

          (0 until 5).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATAInFrames(streamId, 60000)
            user.expectRequest() // the entity is never read
            user.emitResponse(streamId, HttpResponse(StatusCodes.OK))
            network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
            network.pollForWindowUpdates(300.millis)
            network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          }
          network.expectNoFramesExceptWindowUpdates()
        }
        "credit the rest of the request that the peer sends after the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          // the peer keeps within the windows, so it can only finish when both are credited
          var sent = 0
          while (sent < 300000) {
            val length = network.remainingWindowForIncomingData(TheStreamId) min Http2Protocol.InitialMaxFrameSize
            if (length == 0) network.expectWindowUpdate()
            else {
              network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](length)))
              sent += length
            }
          }
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
          network.streamWindowUpdates should ===(Vector(32774, 49145, 32774, 49145, 32774, 49145))
          network.expectNoFramesExceptWindowUpdates()
          // the stream is finished, so more frames for it are errors again
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
        }
        "ignore trailers that the peer sends after the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.expectNoFramesExceptWindowUpdates()
          // the connection keeps working
          network.sendRequestHEADERS(3, request, endStream = true)
          user.expectRequest()
        }
        "count DATA that arrives after trailers ended the discarded stream only toward the connection window" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.sendDATAInFrames(TheStreamId, 40000) // enough to cross the credit threshold of the stream window
          val frames = network.collectFramesUntilPingAck()
          frames.collect { case w: WindowUpdateFrame => w.streamId }.toSet should ===(Set(0))
          frames.filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)
        }
        "fail the connection when HEADERS without END_STREAM arrive after the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader("grpc-status", "0")))
          network.collectFramesUntil(_.isInstanceOf[GoAwayFrame]).last should matchPattern { case GoAwayFrame(_, ErrorCode.PROTOCOL_ERROR, _) => }
        }
        "ignore WINDOW_UPDATE that arrives after the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendWINDOW_UPDATE(TheStreamId, 100)
          network.collectFramesUntilPingAck().filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)
          network.sendRequestHEADERS(3, request, endStream = true)
          user.expectRequest()
        }
        "credit the discarded stream window only when it fell below half" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          // the window of 65535 bytes has 65529 left, it stays above half for three frames
          (1 to 3).foreach { _ =>
            network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](10000)))
            network.collectFramesUntilPingAck()
            network.streamWindowUpdates should ===(Vector.empty)
          }
          // the fourth frame crosses the threshold, the credit restores the whole window
          network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](10000)))
          network.collectFramesUntilPingAck()
          network.streamWindowUpdates should ===(Vector(40006))
          network.remainingStreamWindowForIncomingData(TheStreamId) should ===(Http2Protocol.InitialWindowSize)
        }
        "not drop a request entity that was fully received but is unread when the response completes" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          val received = user.expectRequest()
          network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
          network.collectFramesUntilPingAck()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.collectFramesUntilPingAck().filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)

          val entityProbe = ByteStringSinkProbe()
          received.entity.dataBytes.runWith(entityProbe.sink)
          entityProbe.expectBytes(ByteString("abcdefghi"))
          entityProbe.expectComplete()
        }
        "not reset the stream when the response completes after the entity was cancelled and the peer ended the request" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.cancel()
          network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
          network.collectFramesUntilPingAck()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.collectFramesUntilPingAck().filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)
        }
        "reset the stream when the peer exceeds the stream window after the response completed" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(600000).withIncomingStreamLevelBufferSize(10000))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          // the first frames fit, the last one exceeds the window of 65535 bytes by one byte
          val chunk = ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize))
          (1 to 4).foreach { _ =>
            network.updateWindowForIncomingDataOnConnection(_ - chunk.length)
            network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk))
          }
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))
        }
        "stop crediting a discarded stream when the peer resets it" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          network.sendDATAInFrames(TheStreamId, 40000) // data that was in flight, only counted toward the connection window
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          network.streamWindowUpdates should be(empty)
        }
        "reset the oldest discarded stream when too many are waiting for the end of their request" inAssertAllStagesStopped new WaitingForRequestData {
          // large stream ids are not supported by `expect`
          def expectFrameType(frameType: FrameType): Http2FrameProbe.FrameHeader = {
            var header = network.expectFrameHeader()
            while (header.frameType != frameType) {
              network.expectBytes(header.payloadLength)
              header = network.expectFrameHeader()
            }
            header
          }
          (0 to 1000).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATA(streamId, endStream = false, ByteString("abcdef"))
            user.expectRequest()
            user.emitResponse(streamId, HttpResponse(StatusCodes.OK))
            network.expectBytes(expectFrameType(FrameType.HEADERS).payloadLength)
          }
          val reset = expectFrameType(FrameType.RST_STREAM)
          reset.streamId should ===(1)
          network.expectBytes(reset.payloadLength) should ===(ByteString(0, 0, 0, 0))
        }
        "complete a response that is larger than the stream window when the request entity is unread" inAssertAllStagesStopped new ResponseBodySetup {
          network.sendDATAInFrames(TheStreamId, 60000)
          user.expectRequest()
          network.expectNoFramesExceptWindowUpdates() // the request data was processed
          val body = ByteString(new Array[Byte](70000)) // the part above the window fits into one frame
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(body))))
          expectResponseBody(body.length)
        }
        "send the connection and stream credit for dropped request data in order, once, after the last frame of the response" inAssertAllStagesStopped new ResponseBodySetup {
          network.sendDATAInFrames(TheStreamId, 60000)
          user.expectRequest()
          network.expectNoFramesExceptWindowUpdates() // the request data was processed
          val body = ByteString(new Array[Byte](70000))
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(body))))
          readResponseUpToStreamWindow()
          network.sendWINDOW_UPDATE(TheStreamId, body.length)
          network.sendWINDOW_UPDATE(0, body.length)

          val data = network.expectFrameHeader()
          data.frameType should ===(FrameType.DATA)
          Flags.END_STREAM.isSet(data.flags) should ===(true)
          network.expectBytes(data.payloadLength)
          val credit = network.expectFrameHeader()
          credit.frameType should ===(FrameType.WINDOW_UPDATE)
          credit.streamId should ===(0)
          network.expectBytes(credit.payloadLength) should ===(ByteString(0, 0, 0xEA.toByte, 0x60)) // 60000
          val streamCredit = network.expectFrameHeader()
          streamCredit.frameType should ===(FrameType.WINDOW_UPDATE)
          streamCredit.streamId should ===(TheStreamId)
          network.expectBytes(streamCredit.payloadLength) should ===(ByteString(0, 0, 0xEA.toByte, 0x60))
          network.collectFramesUntilPingAck() should ===(Vector.empty)

          // the next pull does not repeat the frames
          network.sendRequestHEADERS(3, request, endStream = true)
          user.expectRequest()
          user.emitResponse(3, HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(ByteString("done")))))
          val frames = network.collectFramesUntil { case d: DataFrame => d.endStream; case _ => false }
          frames.collect { case f @ (_: WindowUpdateFrame | _: RstStreamFrame) => f } should ===(Vector.empty)
          network.collectFramesUntilPingAck() should ===(Vector.empty)
        }
        "send the credits and the reset of the oldest discarded stream in order after the last frame of the response" inAssertAllStagesStopped new ResponseBodySetup {
          // large stream ids are not supported by `expect`
          def expectFrameType(frameType: FrameType): Http2FrameProbe.FrameHeader = {
            var header = network.expectFrameHeader()
            while (header.frameType != frameType) {
              network.expectBytes(header.payloadLength)
              header = network.expectFrameHeader()
            }
            header
          }
          (0 until 1000).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATA(streamId, endStream = false, ByteString("abcdef"))
            user.expectRequest()
            user.emitResponse(streamId, HttpResponse(StatusCodes.OK))
            network.expectBytes(expectFrameType(FrameType.HEADERS).payloadLength)
          }

          val lastStreamId = 2001
          network.sendRequestHEADERS(lastStreamId, request, endStream = false)
          network.sendDATAInFrames(lastStreamId, 40000)
          user.expectRequest()
          network.expectNoFramesExceptWindowUpdates() // the request data was processed
          val body = ByteString(new Array[Byte](70000))
          user.emitResponse(lastStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(body))))
          readResponseUpToStreamWindow()
          network.sendWINDOW_UPDATE(lastStreamId, body.length)
          network.sendWINDOW_UPDATE(0, body.length)

          val data = expectFrameType(FrameType.DATA)
          Flags.END_STREAM.isSet(data.flags) should ===(true)
          network.expectBytes(data.payloadLength)
          val credit = network.expectFrameHeader()
          credit.frameType should ===(FrameType.WINDOW_UPDATE)
          credit.streamId should ===(0)
          network.expectBytes(credit.payloadLength)
          val streamCredit = network.expectFrameHeader()
          streamCredit.frameType should ===(FrameType.WINDOW_UPDATE)
          streamCredit.streamId should ===(lastStreamId)
          network.expectBytes(streamCredit.payloadLength)
          val reset = network.expectFrameHeader()
          reset.frameType should ===(FrameType.RST_STREAM)
          reset.streamId should ===(1)
          network.expectBytes(reset.payloadLength) should ===(ByteString(0, 0, 0, 0))
        }
        "complete a strict response that is larger than the stream window when the request entity is unread" inAssertAllStagesStopped new ResponseBodySetup {
          network.sendDATAInFrames(TheStreamId, 60000)
          user.expectRequest()
          network.expectNoFramesExceptWindowUpdates() // the request data was processed
          val body = ByteString(new Array[Byte](70000)) // the part above the window fits into one frame
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK, entity = HttpEntity(body)))
          expectResponseBody(body.length)
        }
        "not reset the stream and keep the request entity when the response completes after the request was fully received" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
          val received = user.expectRequest() // the entity is not materialized, so the data stays unread
          network.expectNoFramesExceptWindowUpdates() // the request was processed
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))

          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.statusOf(frames) should ===(Some("200"))
          network.collectFramesUntilPingAck() should ===(Vector.empty)
          val entityProbe = ByteStringSinkProbe()
          received.entity.dataBytes.runWith(entityProbe.sink)
          entityProbe.expectBytes(ByteString("abcdef"))
          entityProbe.expectComplete()
        }
        "not reset the stream when the response completes after the request entity was consumed" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          network.sendDATA(TheStreamId, endStream = true, ByteString("ghi"))
          entityDataIn.expectBytes(ByteString("ghi"))
          entityDataIn.expectComplete()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))

          val frames = network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.statusOf(frames) should ===(Some("200"))
          network.collectFramesUntilPingAck() should ===(Vector.empty)
        }
        "return credit for buffered request data when the peer resets the stream" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          // each stream buffers nearly a full connection window that the route never reads
          (0 until 5).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATAInFrames(streamId, 60000)
            user.expectRequest()
            network.sendRST_STREAM(streamId, ErrorCode.CANCEL)
            network.pollForWindowUpdates(300.millis)
            network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          }
        }
        "return credit for buffered request data when the entity is cancelled" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          // each stream buffers nearly a full connection window that the route never reads
          (0 until 5).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATAInFrames(streamId, 60000)
            val entity = user.expectRequest().entity
            entity.dataBytes.runWith(Sink.cancelled)
            network.pollForWindowUpdates(300.millis)
            network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          }
        }
        "return credit for buffered request data when the response fails while the request is still streaming" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          (0 until 5).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATAInFrames(streamId, 60000)
            user.expectRequest()
            val failingEntity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.failed[ByteString](new RuntimeException("response failed") with scala.util.control.NoStackTrace))
            EventFilter.warning(pattern = s"HTTP/2 Response stream for \\[stream $streamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
              user.emitResponse(streamId, HttpResponse(entity = failingEntity))
              network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.INTERNAL_ERROR))
            }
            network.pollForWindowUpdates(300.millis)
            network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
          }
        }
        "return credit for buffered request data when the stream-level window is exceeded" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(600000))

          // read only the first chunk so that the rest stays buffered
          network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
          val entityProbe = user.expectRequest().entity.dataBytes.runWith(akka.stream.testkit.scaladsl.TestSink[ByteString]())
          entityProbe.request(1)
          entityProbe.expectNext()
          network.pollForWindowUpdates(500.millis)

          // more than the default `incoming-stream-level-buffer-size = 512kB`
          ByteString(new Array[Byte](512001)).grouped(Http2Protocol.InitialMaxFrameSize).foreach { chunk =>
            network.updateWindowForIncomingDataOnConnection(_ - chunk.length)
            network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk))
          }
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(600000)
          entityProbe.cancel()
        }
        "return credit for buffered request data when a WINDOW_UPDATE overflows the stream window" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          (0 until 5).foreach { i =>
            val streamId = 1 + i * 2
            if (i > 0) network.sendRequestHEADERS(streamId, request, endStream = false)
            network.sendDATAInFrames(streamId, 60000)
            user.expectRequest()
            network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))
            network.sendFrame(WindowUpdateFrame(streamId, 1))
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
            network.pollForWindowUpdates(300.millis)
            network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
          }
        }
        "fail the request entity with a stream-level exception that carries the cause and return credit when the response fails while the request is incomplete" inAssertAllStagesStopped new WaitingForRequestData {
          // a small chunk size keeps most of the data buffered and unread after the entity was materialized
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000))

          network.sendDATAInFrames(TheStreamId, 60000)
          entityDataIn // materialize the request entity without demand, so the data stays buffered
          val cause = new RuntimeException("response failed") with scala.util.control.NoStackTrace
          EventFilter.warning(pattern = s"HTTP/2 Response stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
            user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.failed[ByteString](cause))))
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
          }
          val failure = entityDataIn.expectError()
          failure shouldBe a[Http2StreamHandling.OutgoingFailedException]
          failure.getCause should ===(cause)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
        "fail the request entity and return credit when the response cannot be rendered while the request is incomplete" inAssertAllStagesStopped new WaitingForRequestData {
          // a small chunk size keeps most of the data buffered and unread after the entity was materialized
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000))

          network.sendDATAInFrames(TheStreamId, 60000)
          entityDataIn // materialize the request entity without demand, so the data stays buffered
          val contentType = ContentType(MediaType.customWithOpenCharset("text", "x\r\ny"), HttpCharsets.`UTF-8`)
          EventFilter.warning(pattern = s"HTTP/2 Response for \\[stream $TheStreamId\\] .*content-type.*", occurrences = 1).intercept {
            user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(contentType, ByteString("abc"))))
            network.collectFramesUntilRstStream().filterNot(_.isInstanceOf[WindowUpdateFrame]) shouldEqual Seq(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
          }
          val failure = entityDataIn.expectError()
          failure shouldBe a[Http2StreamHandling.OutgoingFailedException]
          failure.getCause should ===(HttpMessageRendering.InvalidContentTypeException)
          // the credit does not depend on further DATA from the peer
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)

          // DATA that was in flight when the stream was reset is credited as well
          network.sendDataInFlight(TheStreamId, 100000)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2

          network.sendRequestHEADERS(3, request, endStream = true)
          user.expectRequest()
          user.emitResponse(3, HttpResponse())
          network.expectDecodedHEADERS(3).status should ===(StatusCodes.OK)
        }
        "keep an unread complete request entity readable when the response fails" inAssertAllStagesStopped new WaitingForRequestData {
          // requestEntityChunkSize = 10000: a small chunk size keeps most of the data buffered after the first chunk was prefetched
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000))

          network.sendDATAInFrames(TheStreamId, 59000)
          network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
          entityDataIn
          EventFilter.warning(pattern = s"HTTP/2 Response stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
            user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.failed[ByteString](new RuntimeException("response failed") with scala.util.control.NoStackTrace))))
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
          }
          entityDataIn.expectBytes(60000).length should ===(60000)
          entityDataIn.expectComplete()
          network.pollForWindowUpdates(300.millis)
          // credited once while the data was read: the flow controller credits when less than half of the window is reserved
          network.remainingWindowForIncomingDataOnConnection should ===(45535)
        }
        abstract class KeptCompleteRequest extends WaitingForRequestData {
          // requestEntityChunkSize = 10000: keeps most of the data buffered after the first chunk was prefetched
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withRequestEntityChunkSize(10000).withMaxConcurrentStreams(1))

          network.sendDATAInFrames(TheStreamId, 59000)
          network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
          entityDataIn
          EventFilter.warning(pattern = s"HTTP/2 Response stream for \\[stream $TheStreamId\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
            user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.failed[ByteString](new RuntimeException("response failed") with scala.util.control.NoStackTrace))))
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.INTERNAL_ERROR))
          }

          def expectEntityReadToCompletion(): Unit = {
            entityDataIn.expectBytes(60000).length should ===(60000)
            entityDataIn.expectComplete()
          }
        }
        "ignore a stream WINDOW_UPDATE for a kept complete request entity" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendWINDOW_UPDATE(TheStreamId, 1000)
          network.expectNoFramesExceptWindowUpdates()
          expectEntityReadToCompletion()
        }
        "ignore DATA after the end of a kept complete request entity and return its credit" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](1000)))
          network.expectNoFramesExceptWindowUpdates()
          expectEntityReadToCompletion()
          network.pollForWindowUpdates(300.millis)
          // the same as without the ignored DATA, so its 1000 bytes were credited
          network.remainingWindowForIncomingDataOnConnection should ===(45535)
          expectConnectionKeepsWorking(3) should ===(Vector.empty)
        }
        "ignore trailing HEADERS after the end of a kept complete request entity" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.expectNoFramesExceptWindowUpdates()
          expectEntityReadToCompletion()
          expectConnectionKeepsWorking(3).filterNot(_.isInstanceOf[WindowUpdateFrame]) should ===(Vector.empty)
        }
        "reset the stream with STREAM_CLOSED for DATA after the end of a request that the route has not answered" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          network.sendDATA(TheStreamId, endStream = false, ByteString("x"))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.STREAM_CLOSED))
          expectConnectionKeepsWorking(3) should not contain a[GoAwayFrame]
          // the response of the reset stream is dropped
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.expectNoFramesExceptWindowUpdates()
        }
        "reset the stream with STREAM_CLOSED for trailing HEADERS after the end of a request that the route has not answered" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.STREAM_CLOSED))
          expectConnectionKeepsWorking(3) should not contain a[GoAwayFrame]
        }
        "reset the stream with STREAM_CLOSED for DATA after the end of a request while the response is being sent" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          val responseData = TestPublisher.probe[ByteString]()
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseData))))
          network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = false)
          network.sendDATA(TheStreamId, endStream = false, ByteString("x"))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.STREAM_CLOSED))
          responseData.expectCancellation()
          expectConnectionKeepsWorking(3) should not contain a[GoAwayFrame]
        }
        "ignore DATA and trailing HEADERS for a stream that is closed" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.expectDecodedResponseHEADERSPairs(TheStreamId)
          network.sendDATA(TheStreamId, endStream = false, ByteString("x"))
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          expectConnectionKeepsWorking(3) should not contain a[RstStreamFrame]
        }
        "ignore DATA for a stream that the peer reset" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          network.sendDATA(TheStreamId, endStream = false, ByteString("x"))
          val frames = expectConnectionKeepsWorking(3)
          frames.collect { case r: RstStreamFrame => r } should ===(Vector.empty)
          frames.collect { case g: GoAwayFrame => g } should ===(Vector.empty)
        }
        "keep the connection working after a WINDOW_UPDATE with zero increment for a stream that waits for request data" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          expectConnectionKeepsWorking(3) should contain(RstStreamFrame(TheStreamId, ErrorCode.PROTOCOL_ERROR))
        }
        "ignore a WINDOW_UPDATE with zero increment for a kept complete request entity" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          network.expectNoFramesExceptWindowUpdates()
          expectEntityReadToCompletion()
        }
        "ignore a WINDOW_UPDATE with zero increment for a complete unread request entity after the response is complete" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withRequestEntityChunkSize(10000))

          network.sendDATAInFrames(TheStreamId, 29000)
          network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
          entityDataIn
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

          network.sendWINDOW_UPDATE(TheStreamId, 0)
          network.expectNoFramesExceptWindowUpdates()
          entityDataIn.expectBytes(30000).length should ===(30000)
          entityDataIn.expectComplete()
        }
        "keep the connection working after a WINDOW_UPDATE with zero increment for a request that the route has not answered" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          expectConnectionKeepsWorking(3) should contain(RstStreamFrame(TheStreamId, ErrorCode.PROTOCOL_ERROR))
        }
        "keep the connection working after a WINDOW_UPDATE with zero increment while the response is being sent" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          val responseData = TestPublisher.probe[ByteString]()
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseData))))
          network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = false)
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          responseData.expectCancellation()
          expectConnectionKeepsWorking(3) should contain(RstStreamFrame(TheStreamId, ErrorCode.PROTOCOL_ERROR))
        }
        "ignore WINDOW_UPDATE frames with zero increment for a stream that is closed" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.expectDecodedResponseHEADERSPairs(TheStreamId)
          (1 to 3).foreach(_ => network.sendWINDOW_UPDATE(TheStreamId, 0))
          expectConnectionKeepsWorking(3) should ===(Vector.empty)
        }
        "ignore a WINDOW_UPDATE with zero increment for a stream that the server reset" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.PROTOCOL_ERROR))
          network.sendWINDOW_UPDATE(TheStreamId, 0)
          network.expectNoFramesExceptWindowUpdates()
        }
        "answer PUSH_PROMISE after the end of a request that the route has not answered with GOAWAY" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          network.sendFrame(PushPromiseFrame(TheStreamId, endHeaders = true, 2, ByteString.empty))
          network.expectGOAWAY(TheStreamId)._2 should ===(ErrorCode.PROTOCOL_ERROR)
        }
        "answer PUSH_PROMISE after the end of a request while the response is being sent with GOAWAY" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(uri = "https://example.com/get", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest()
          val responseData = TestPublisher.probe[ByteString]()
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseData))))
          network.expectDecodedResponseHEADERSPairs(TheStreamId, endStream = false)
          network.sendFrame(PushPromiseFrame(TheStreamId, endHeaders = true, 2, ByteString.empty))
          network.expectGOAWAY(TheStreamId)._2 should ===(ErrorCode.PROTOCOL_ERROR)
          responseData.expectCancellation()
        }
        "ignore RST_STREAM for a kept complete request entity" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          network.expectNoFramesExceptWindowUpdates()
          expectEntityReadToCompletion()
        }
        "return credit and free the stream when a kept complete request entity is cancelled" inAssertAllStagesStopped new KeptCompleteRequest {
          entityDataIn.cancel()
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
          network.expectNoFramesExceptWindowUpdates() // the stream was reset already

          network.sendRequestHEADERS(3, request, endStream = false)
          network.sendDATA(3, endStream = false, ByteString("abc")) // dispatches the request also when data is collected first
          user.expectRequest()
        }
        "hold the stream slot of a kept complete request entity until it is read" inAssertAllStagesStopped new KeptCompleteRequest {
          network.sendRequestHEADERS(3, request, endStream = false)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(3, ErrorCode.REFUSED_STREAM))

          expectEntityReadToCompletion()
          network.sendRequestHEADERS(5, request, endStream = false)
          network.sendDATA(5, endStream = false, ByteString("abc")) // dispatches the request also when data is collected first
          user.expectRequest()
        }
        "return credit when the extra initial window overflows once the response stream is created" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATAInFrames(TheStreamId, 60000)
          user.expectRequest() // the entity is not read, so the data stays buffered
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue - 1000))
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.never[ByteString])))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
        "return credit when a WINDOW_UPDATE overflows the window of a stream that is sending the response" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATAInFrames(TheStreamId, 60000)
          user.expectRequest() // the entity is not read, so the data stays buffered
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.never[ByteString])))
          network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
          network.sendFrame(WindowUpdateFrame(TheStreamId, Int.MaxValue))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
        "allow lifting the default limit with withSizeLimit" inAssertAllStagesStopped new WaitingForRequest(declaredLength(26)) {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          val in = ByteStringSinkProbe()
          user.expectRequest().entity.withSizeLimit(100).dataBytes.runWith(in.sink)
          in.ensureSubscription()
          in.expectBytes(ByteString("x" * 26))
          in.expectComplete()
        }
        "not fail a request with content-length 0" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings = withMaxContentLength(super.settings, 0)
          override protected def sendRequest(): Unit =
            network.sendHEADERS(TheStreamId, endStream = true, network.headersForRequest(request) :+ RawHeader("content-length", "0"))
          user.expectRequest().entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
        }
        "accept data within max-content-length with declared content-length" inAssertAllStagesStopped new WaitingForRequest(declaredLength(10)) {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          entityDataIn.expectBytes(ByteString("x" * 10))
          entityDataIn.expectComplete()
        }
        "not limit entities without declared content-length by default" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          val chunk = ByteString("abcdefgh")
          (1 to 3).foreach { _ =>
            network.sendDATA(TheStreamId, endStream = false, chunk)
            entityDataIn.expectBytes(chunk)
          }
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
          entityDataIn.expectComplete()
        }
        "fail entities without declared content-length when limit-undeclared-length-entities is enabled" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            withMaxContentLength(super.settings).mapHttp2Settings(_.withLimitUndeclaredLengthEntities(true))
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcdefgh"))
          entityDataIn.expectBytes(ByteString("abcdefgh"))
          network.sendDATA(TheStreamId, endStream = false, ByteString("ijklmnop"))
          entityDataIn.expectError() shouldBe an[EntityStreamSizeException]
        }
        "accept entities without declared content-length within limit when limit-undeclared-length-entities is enabled" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            withMaxContentLength(super.settings).mapHttp2Settings(_.withLimitUndeclaredLengthEntities(true))
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcdefghij"))
          entityDataIn.expectBytes(ByteString("abcdefghij"))
          entityDataIn.expectComplete()
        }
        "not limit request data with withoutSizeLimit" inAssertAllStagesStopped new WaitingForRequest(declaredLength(26)) {
          override def settings: ServerSettings = withMaxContentLength(super.settings)
          val in = ByteStringSinkProbe()
          user.expectRequest().entity.withoutSizeLimit.dataBytes.runWith(in.sink)
          in.ensureSubscription()
          in.expectBytes(ByteString("x" * 26))
          in.expectComplete()
        }
        "fail entity stream if peer sends RST_STREAM frame" inAssertAllStagesStopped new WaitingForRequestData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
          val error = entityDataIn.expectError()
          error.getMessage shouldBe "Stream with ID [1] was closed by peer with code INTERNAL_ERROR(0x02)"
        }
        Seq(ErrorCode.NO_ERROR, ErrorCode.CANCEL).foreach { errorCode =>
          abstract class CompleteRequest extends WaitingForRequestData {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1))

            network.sendDATAInFrames(TheStreamId, 59000)
            network.sendDATA(TheStreamId, endStream = true, ByteString(new Array[Byte](1000)))
            val heldRequest = user.expectRequest()
            val body = TestPublisher.probe[ByteString]()
            val response = HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(body)))

            def expectEntityFailedAndStreamFreed(): Unit = {
              ByteStringSinkProbe(heldRequest.entity.dataBytes).expectError() shouldBe a[akka.http.scaladsl.model.http2.PeerClosedStreamException]
              network.pollForWindowUpdates(300.millis)
              network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)

              network.sendRequestHEADERS(3, request, endStream = false)
              network.sendDATA(3, endStream = false, ByteString("abc")) // dispatches the request also when data is collected first
              user.expectRequest()
            }
          }
          s"fail a complete unread request entity and free the stream when the peer sends RST_STREAM($errorCode) before the route answers" inAssertAllStagesStopped new CompleteRequest {
            network.sendRST_STREAM(TheStreamId, errorCode)
            expectEntityFailedAndStreamFreed()

            user.emitResponse(TheStreamId, response)
            body.expectCancellation()
            network.expectNoFramesExceptWindowUpdates()
          }
          s"fail a complete unread request entity, cancel the response body and free the stream when the peer sends RST_STREAM($errorCode)" inAssertAllStagesStopped new CompleteRequest {
            user.emitResponse(TheStreamId, response)
            body.expectRequest()
            network.sendRST_STREAM(TheStreamId, errorCode)
            body.expectCancellation()
            network.collectFramesUntil(_.isInstanceOf[HeadersFrame])
            expectEntityFailedAndStreamFreed()
            network.expectNoFramesExceptWindowUpdates()
          }
        }
        abstract class WaitingForRequestWithContentLength(contentLength: Long) extends RequestEntityTestSetup {
          protected def sendRequest(): Unit =
            network.sendHEADERS(TheStreamId, endStream = false, Seq(
              RawHeader(":method", "POST"),
              RawHeader(":scheme", "https"),
              RawHeader(":path", "/upload"),
              RawHeader(":authority", "example.com"),
              RawHeader("content-length", contentLength.toString)))

          // with streaming dispatch the request already exists, otherwise it is not dispatched at all
          def expectEntityFailureOrNoRequest(): Unit =
            if (minCollectStrictEntityBytes == 0) entityDataIn.expectError().getMessage should include("content-length")
            else {
              user.requestIn.ensureSubscription()
              user.requestIn.expectNoMessage(100.millis)
            }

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
        "reset the stream if less data than the content-length is received" inAssertAllStagesStopped new WaitingForRequestWithContentLength(5) {
          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = true, ByteString("abc"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
          expectEntityFailureOrNoRequest()
        }
        "reset the stream if less data than the content-length is received before trailing headers" inAssertAllStagesStopped new WaitingForRequestWithContentLength(5) {
          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = false, ByteString("abc"))
          network.sendHEADERS(TheStreamId, endStream = true, Seq(headers.`Cache-Control`(CacheDirectives.`no-cache`)))
          expectResetSkippingWindowUpdates()
        }
        "reset the stream if more data than the content-length is received" inAssertAllStagesStopped new WaitingForRequestWithContentLength(3) {
          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcde"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
          expectEntityFailureOrNoRequest()
        }
        "reset the stream as soon as the data exceeds the content-length" inAssertAllStagesStopped new WaitingForRequestWithContentLength(3) {
          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = false, ByteString("ab"))
          network.sendDATA(TheStreamId, endStream = false, ByteString("cd"))
          expectResetSkippingWindowUpdates()
        }
        "count DATA that arrives after a content-length mismatch reset toward the connection window" inAssertAllStagesStopped new WaitingForRequestWithContentLength(3) {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcd"))
          expectResetSkippingWindowUpdates()

          // data that was already in flight when the reset was sent
          network.sendDATAInFrames(TheStreamId, 50000)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
        }
        "count padding of DATA that arrives after a content-length mismatch reset toward the connection window" inAssertAllStagesStopped new WaitingForRequestWithContentLength(3) {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          if (minCollectStrictEntityBytes == 0) entityDataIn.ensureSubscription()
          network.sendDATA(TheStreamId, endStream = false, ByteString("abcd"))
          expectResetSkippingWindowUpdates()

          (1 to 250).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
          network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize - 4 - 250 * 256
        }
        "reset the stream if content-length is 0 but DATA is received" inAssertAllStagesStopped new WaitingForRequestWithContentLength(0) {
          network.sendDATA(TheStreamId, endStream = true, ByteString("a"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.PROTOCOL_ERROR)
        }
        "reset the stream if content-length is positive but the request has no body" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(minCollectStrictEntityBytes))
          network.sendHEADERS(1, endStream = true, Seq(
            RawHeader(":method", "POST"),
            RawHeader(":scheme", "https"),
            RawHeader(":path", "/upload"),
            RawHeader(":authority", "example.com"),
            RawHeader("content-length", "5")))
          network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis)
        }
        "accept data matching the content-length" inAssertAllStagesStopped new WaitingForRequestWithContentLength(5) {
          network.sendDATA(TheStreamId, endStream = false, ByteString("ab"))
          network.sendDATA(TheStreamId, endStream = true, ByteString("cde"))
          user.expectRequest().entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "abcde"
        }
        "accept padded data matching the content-length without counting the padding" inAssertAllStagesStopped new WaitingForRequestWithContentLength(3) {
          network.sendFrame(FrameType.DATA, new ByteFlag(0x8), TheStreamId, ByteString(4, 'a'.toInt, 'b'.toInt, 'c'.toInt, 0, 0, 0, 0))
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty)
          user.expectRequest().entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "abc"
        }
        "send WINDOW_UPDATE frames for padding-only DATA frames" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          // 129 frames of 256 bytes take the windows below half of their size, the last frame is credited later when collecting
          (1 to 129).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
          val expectedStreamWindow = if (minCollectStrictEntityBytes == 0) Http2Protocol.InitialWindowSize else Http2Protocol.InitialWindowSize - 256
          eventually(Timeout(3.seconds.dilated)) {
            network.pollForWindowUpdates(100.millis)
            network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
            network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual expectedStreamWindow
          }
        }
        "restore the windows after padded DATA frames were consumed" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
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
        if (minCollectStrictEntityBytes != 0) {
          abstract class CollectingWithPadding extends WaitingForRequestData {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(100).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))
          }
          "keep a strict entity when padding-only DATA frames precede a small DATA frame that ends the stream" inAssertAllStagesStopped new CollectingWithPadding {
            (1 to 5).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis)
            network.sendDATA(TheStreamId, endStream = true, ByteString("abc"))
            val entity = user.expectRequest().entity
            entity shouldBe a[HttpEntity.Strict]
            entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abc"
          }
          "credit padding that is collected before the request is dispatched in batches" inAssertAllStagesStopped new CollectingWithPadding {
            // 300 frames of 256 bytes are more than the stream window of 65535 bytes
            (1 to 10).foreach { _ =>
              (1 to 30).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
              network.pollForWindowUpdates(100.millis)
            }
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis)

            // credit goes out once more than half of the window is held back, after 128 and 256 frames
            network.streamWindowUpdates shouldEqual Vector(128 * 256, 128 * 256)
            network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize - 44 * 256

            network.sendDATA(TheStreamId, endStream = true, ByteString("abc"))
            user.expectRequest().entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abc"
          }
          "send far fewer WINDOW_UPDATE frames than there are padding-only DATA frames while collecting" inAssertAllStagesStopped new CollectingWithPadding {
            (1 to 4).foreach { _ =>
              (1 to 1000).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 9))
              network.pollForWindowUpdates(100.millis)
            }
            // 4000 frames of 10 bytes, the held back padding passes half of the window with frame 3277
            network.streamWindowUpdates shouldEqual Vector(3277 * 10)
            network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize - 723 * 10
          }
          "keep enough stream window to reach a large strict entity threshold when padding is collected" inAssertAllStagesStopped new CollectingWithPadding {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(16 * 1024 * 1024).withMinCollectStrictEntitySize(60000))

            // holding back more than 65535 - 60000 = 5535 bytes of padding would leave less than the data that is still needed
            (1 to 2).foreach { _ =>
              network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](16384)))
              (1 to 11).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
            }
            eventually(Timeout(3.seconds.dilated)) {
              network.pollForWindowUpdates(100.millis)
              network.remainingStreamWindowForIncomingData(TheStreamId) should be >= (60000 - 32768)
            }
            network.sendDATAInFrames(TheStreamId, 60000 - 32768)
            val entity = user.expectRequest().entity
            entity should not be a[HttpEntity.Strict]
            val dataIn = ByteStringSinkProbe()
            entity.dataBytes.runWith(dataIn.sink)
            dataIn.expectBytes(60000)
          }
          "credit padding more often when the threshold leaves little stream window headroom" inAssertAllStagesStopped new CollectingWithPadding {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(16 * 1024 * 1024).withMinCollectStrictEntitySize(65000))

            // 535 bytes of headroom, so the padding of 3 frames of 256 bytes goes out in one update
            (1 to 9).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
            eventually(Timeout(3.seconds.dilated)) {
              network.pollForWindowUpdates(100.millis)
              network.streamWindowUpdates shouldEqual Vector.fill(3)(3 * 256)
            }
          }
          "credit the padding that was held back when the request is dispatched" inAssertAllStagesStopped new CollectingWithPadding {
            (1 to 100).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString.empty, 255))
            network.pollForWindowUpdates(100.millis)
            network.streamWindowUpdates shouldBe empty
            network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize - 100 * 256

            network.sendDATA(TheStreamId, endStream = false, ByteString(new Array[Byte](100)))
            val entity = user.expectRequest().entity
            entity should not be a[HttpEntity.Strict]
            val dataIn = ByteStringSinkProbe()
            entity.dataBytes.runWith(dataIn.sink)
            dataIn.expectBytes(100)

            // the peer window is 39835 bytes, consuming 16384 more takes it below half, so that it is topped up to exactly 65535
            network.sendDATAInFrames(TheStreamId, Http2Protocol.InitialMaxFrameSize)
            dataIn.expectBytes(Http2Protocol.InitialMaxFrameSize)
            eventually(Timeout(3.seconds.dilated)) {
              network.pollForWindowUpdates(100.millis)
              network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
              network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize
            }
          }
          "keep the windows consistent when padded DATA that crosses the strict entity threshold is dispatched as stream" inAssertAllStagesStopped new CollectingWithPadding {
            (1 to 60).foreach(_ => network.sendPaddedDATA(TheStreamId, ByteString("ab"), 200))
            val entity = user.expectRequest().entity
            entity should not be a[HttpEntity.Strict]
            val dataIn = ByteStringSinkProbe()
            entity.dataBytes.runWith(dataIn.sink)
            dataIn.expectBytes(ByteString("ab" * 60))

            // consuming more data takes the windows below half of their size, the peer then tops up both to the configured size
            network.sendDATAInFrames(TheStreamId, 3 * Http2Protocol.InitialMaxFrameSize)
            dataIn.expectBytes(3 * Http2Protocol.InitialMaxFrameSize)
            eventually(Timeout(3.seconds.dilated)) {
              network.pollForWindowUpdates(100.millis)
              network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
              network.remainingStreamWindowForIncomingData(TheStreamId) shouldEqual Http2Protocol.InitialWindowSize
            }
          }
        }
        "accept a request without content-length and with data" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = true, ByteString("abcdef"))
          entityDataIn.expectBytes(ByteString("abcdef"))
          entityDataIn.expectComplete()
        }
        "accept a request with content-length 0 and no body" inAssertAllStagesStopped new WaitingForRequest(HttpRequest(HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)) {
          user.expectRequest().entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
        }
        if (minCollectStrictEntityBytes != 0)
          "not dispatch request at all if RST is received before any data" inAssertAllStagesStopped new WaitingForRequestData {
            network.sendRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
            user.requestIn.ensureSubscription()
            user.requestIn.expectNoMessage(100.millis)

            // error is not surfaced anywhere
          }

        // Reproducing https://github.com/akka/akka-http/issues/2957
        "close the stream when we receive a RST after we have half-closed ourselves as well" inAssertAllStagesStopped new WaitingForRequestData {
          // Client sends the request, but doesn't close the stream yet. This is a bit weird, but it's what grpcurl does ;)
          network.sendDATA(streamId = TheStreamId, endStream = false, ByteString(0, 0, 0, 0, 0x10, 0x22, 0x0e) ++ ByteString.fromString("GreeterService"))

          // We emit a 404 response, half-closing the stream.
          user.emitResponse(streamId = TheStreamId, HttpResponse(StatusCodes.NotFound))

          // The client closes the stream with a protocol error. This is somewhat questionable but it's what grpc-go does
          network.sendRST_STREAM(streamId = TheStreamId, ErrorCode.PROTOCOL_ERROR)
          entityDataIn.expectError()
          // Wait to give the warning (that we hope not to see) time to pop up.
          Thread.sleep(100)
        }
        if (minCollectStrictEntityBytes == 0)
          "not fail the whole connection when one stream is RST twice" inAssertAllStagesStopped new WaitingForRequestData {
            network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)
            val error = entityDataIn.expectError()
            error.getMessage shouldBe "Stream with ID [1] was closed by peer with code STREAM_CLOSED(0x05)"
            network.expectNoBytes(100.millis)

            // https://http2.github.io/http2-spec/#StreamStates
            // Endpoints MUST ignore WINDOW_UPDATE or RST_STREAM frames received in this state,
            network.sendRST_STREAM(TheStreamId, ErrorCode.STREAM_CLOSED)
            network.expectNoBytes(100.millis)
          }

        "not fail the whole connection when data frames are received after stream was cancelled" inAssertAllStagesStopped new WaitingForRequestData {
          // send some initial data
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)
          network.pollForWindowUpdates(10.millis)

          // cancel stream
          entityDataIn.cancel()

          network.sendDATA(TheStreamId, endStream = false, ByteString("test"))
          // should just be ignored, especially no GOAWAY frame should be sent in response
          network.pollForWindowUpdates(100.millis)

          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          val frames = network.collectFramesUntilRstStream()
          frames.collect { case g: GoAwayFrame => g } should be(empty)
          frames.last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))

          network.sendDATA(TheStreamId, endStream = false, ByteString("test"))
          network.expectNoBytes(100.millis)
        }
        "keep the stream open for the response and then send RST_STREAM if entity stream is canceled" inAssertAllStagesStopped new WaitingForRequestData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          network.pollForWindowUpdates(10.millis)

          entityDataIn.cancel()
          network.pollForWindowUpdates(100.millis)

          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.NO_ERROR))
        }
        "send out WINDOW_UPDATE frames when request data is read so that the stream doesn't stall" inAssertAllStagesStopped new WaitingForRequestData {
          (1 to 10).foreach { _ =>
            val bytesSent = network.sendWindowFullOfData(TheStreamId)
            bytesSent should be > 0
            entityDataIn.expectBytes(bytesSent)
            network.pollForWindowUpdates(10.millis)
            network.remainingWindowForIncomingData(TheStreamId) should be > 0
          }
        }
        "backpressure until request entity stream is read (don't send out unlimited WINDOW_UPDATE before)" inAssertAllStagesStopped new WaitingForRequestData {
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
        "send data frames to entity stream and ignore trailing headers" inAssertAllStagesStopped new WaitingForRequestData {
          val data1 = ByteString("abcdef")
          network.sendDATA(TheStreamId, endStream = false, data1)
          entityDataIn.expectBytes(data1)

          network.sendHEADERS(TheStreamId, endStream = true, Seq(headers.`Cache-Control`(CacheDirectives.`no-cache`)))
          entityDataIn.expectComplete()
        }

        "fail if more data is received than connection window allows" inAssertAllStagesStopped new WaitingForRequestData {
          // connection window stays at the initial size, so it overflows before the stream window can
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))

          ByteString(new Array[Byte](100000)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(chunk => network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk)))
          // stream-level WINDOW_UPDATEs for the accepted frames can arrive before the GOAWAY
          var header = network.expectFrameHeader()
          while (header.frameType == Http2Protocol.FrameType.WINDOW_UPDATE) {
            network.expectBytes(header.payloadLength)
            header = network.expectFrameHeader()
          }
          header.frameType shouldEqual Http2Protocol.FrameType.GOAWAY
          val errorCode = ErrorCode.byId(network.expectBytes(header.payloadLength).drop(4).iterator.getInt(java.nio.ByteOrder.BIG_ENDIAN))
          errorCode shouldEqual ErrorCode.FLOW_CONTROL_ERROR
        }
        "fail if more data is received than stream-level window allows" inAssertAllStagesStopped new WaitingForRequestData {
          // trigger a connection-level WINDOW_UPDATE
          network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
          entityDataIn.expectUtf8EncodedString("0000")
          network.pollForWindowUpdates(500.millis) // window resize/update triggered

          ByteString(new Array[Byte](512001)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(chunk => network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk))) // more than default `incoming-stream-level-buffer-size = 512kB`
          network.expectRST_STREAM(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR)
        }
        // The route got the request and has not answered, then the peer sends more than the stream window allows.
        abstract class OverrunWhileRouteHoldsRequest extends WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 4).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          val chunks = ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)).grouped(Http2Protocol.InitialMaxFrameSize).toList
          network.sendFrame(DataFrame(TheStreamId, endStream = false, chunks.head))
          val heldRequest = user.expectRequest() // the route reads nothing and does not answer
          chunks.tail.foreach(chunk => network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk)))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))
          network.pollForWindowUpdates(100.millis.dilated)

          def expectSlotHeld(streamId: Int): Unit = {
            user.requestIn.request(1)
            network.sendRequestHEADERS(streamId, request, endStream = true)
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.REFUSED_STREAM))
            user.requestIn.expectNoMessage(100.millis.dilated)
          }
          def expectSlotReleased(streamId: Int): Unit = {
            network.sendRequestHEADERS(streamId, request, endStream = true)
            user.expectRequest()
            user.emitResponse(streamId, HttpResponse(StatusCodes.OK))
            network.expectDecodedResponseHEADERSPairs(streamId)
          }
        }
        "keep the slot of a stream that was reset after the stream-level window was exceeded until the route answers, and not send that response" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          expectSlotHeld(3)

          val entityDataOut = TestPublisher.probe[ByteString]()
          user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
          entityDataOut.expectCancellation()
          network.expectNoFramesExceptWindowUpdates()

          expectSlotReleased(5)
        }
        "not send a strict response for a stream that was reset after the stream-level window was exceeded and free its slot" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          expectSlotHeld(3)

          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.expectNoFramesExceptWindowUpdates()

          expectSlotReleased(5)
        }
        "fail the request entity read after the stream-level window was exceeded, without disturbing the connection" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          val entityIn = ByteStringSinkProbe()
          heldRequest.entity.dataBytes.runWith(entityIn.sink)
          entityIn.request(1)
          entityIn.expectError() should be theSameInstanceAs Http2StreamHandling.FlowControlViolatedException
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)

          user.emitResponse(TheStreamId, HttpResponse(StatusCodes.OK))
          network.expectNoFramesExceptWindowUpdates()
          expectSlotReleased(5)
        }
        "keep the slots of several streams that were reset after the stream-level window was exceeded until the route answers each, and credit their data" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(8).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 4).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          val streamIds = (0 until 8).map(1 + _ * 2)
          streamIds.foreach { streamId =>
            if (streamId != TheStreamId) network.sendRequestHEADERS(streamId, request, endStream = false)
            def send(chunk: ByteString): Unit = network.sendFrame(DataFrame(streamId, endStream = false, chunk))
            val chunks = ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)).grouped(Http2Protocol.InitialMaxFrameSize).toList
            send(chunks.head)
            user.expectRequest() // the route holds all requests
            chunks.tail.foreach(send)
            network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
            network.pollForWindowUpdates(100.millis.dilated)
          }

          user.requestIn.request(1)
          network.sendRequestHEADERS(17, request, endStream = true)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(17, ErrorCode.REFUSED_STREAM))

          streamIds.foreach(user.emitResponse(_, HttpResponse(StatusCodes.OK)))
          network.expectNoFramesExceptWindowUpdates()
          network.sendRequestHEADERS(19, request, endStream = true)
          user.expectRequest()
        }
        "credit further DATA of a stream that was reset after the stream-level window was exceeded on the connection window" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          // more than the connection window can hold, so the data has to be credited
          network.sendDataInFlight(TheStreamId, 3 * Http2Protocol.InitialWindowSize * 4)
          network.pollForWindowUpdates(300.millis.dilated)
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "ignore DATA with END_STREAM on a stream that was reset after the stream-level window was exceeded" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          network.updateWindowForIncomingDataOnConnection(_ - 10)
          network.sendFrame(DataFrame(TheStreamId, endStream = true, ByteString(new Array[Byte](10))))
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "ignore trailers with END_STREAM on a stream that was reset after the stream-level window was exceeded" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          network.sendHEADERS(TheStreamId, endStream = true, Seq(RawHeader("grpc-status", "0")))
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "ignore HEADERS without END_STREAM on a stream that was reset after the stream-level window was exceeded" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          network.sendHEADERS(TheStreamId, endStream = false, Seq(RawHeader("grpc-status", "0")))
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "ignore WINDOW_UPDATE on a stream that was reset after the stream-level window was exceeded and keep its slot" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          network.sendWINDOW_UPDATE(TheStreamId, 1000)
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "ignore RST_STREAM on a stream that was reset after the stream-level window was exceeded and keep its slot" inAssertAllStagesStopped new OverrunWhileRouteHoldsRequest {
          network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
          network.expectNoFramesExceptWindowUpdates()
          expectSlotHeld(3)
        }
        "not send response data on a bidirectional stream that was reset after the stream-level window was exceeded" inAssertAllStagesStopped new WaitingForRequestData {
          override def settings: ServerSettings =
            super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 4).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))

          network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
          entityDataIn.expectUtf8EncodedString("0000")
          network.pollForWindowUpdates(500.millis.dilated)

          val entityDataOut = TestPublisher.probe[ByteString]()
          val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
          user.emitResponse(TheStreamId, response)
          network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)

          // the only slot is in use while the stream is open
          network.sendRequestHEADERS(3, request, endStream = true)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(3, ErrorCode.REFUSED_STREAM))

          ByteString(new Array[Byte](network.remainingStreamWindowForIncomingData(TheStreamId) + 1)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(chunk => network.sendFrame(DataFrame(TheStreamId, endStream = false, chunk)))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.FLOW_CONTROL_ERROR))

          entityDataOut.expectCancellation()
          network.expectNoFramesExceptWindowUpdates()

          // the response was cancelled, so the slot is free
          network.sendRequestHEADERS(5, request, endStream = true)
          user.expectRequest()
        }
        "fail stream if request entity is not fully pulled when connection dies" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
          entityDataIn.expectUtf8EncodedString("0000")
          network.pollForWindowUpdates(500.millis)

          val bigData = ByteString("1" * 100000) // more than configured request-entity-chunk-size, so that something is left in buffer
          network.sendDATA(TheStreamId, endStream = false, bigData)
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty)

          // DATA is left in IncomingStreamBuffer because we never pulled
          network.toNet.cancel()
          network.fromNet.sendError(new RuntimeException("connection crashed"))

          // we have received all data for the stream, but the substream cannot push it any more because the owning stage is gone
          entityDataIn.expectError().getMessage shouldBe "The HTTP/2 connection was shut down while the request was still ongoing"
        }
        "reset the stream if DATA frame arrives after incoming stream has already been closed (before response was sent)" inAssertAllStagesStopped new WaitingForRequestData {
          network.sendDATA(TheStreamId, endStream = false, ByteString("0000"))
          entityDataIn.expectUtf8EncodedString("0000")
          network.pollForWindowUpdates(500.millis)

          val bigData = ByteString("1" * 100000) // more than configured request-entity-chunk-size, so that something is left in buffer
          network.sendDATA(TheStreamId, endStream = false, bigData)
          network.sendDATA(TheStreamId, endStream = true, ByteString.empty) // close stream

          // now send more DATA: checks that we have moved into a state where DATA is not expected any more
          network.sendDATA(TheStreamId, endStream = false, ByteString("more data"))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(TheStreamId, ErrorCode.STREAM_CLOSED))

          entityDataIn.expectError()
          expectConnectionKeepsWorking(3) should not contain a[GoAwayFrame]
        }
        "collect Strict entity for single DATA frame" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(1))
          network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcde")), endStream = false)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = true, ByteString("abcde")) // send final frame
          val receivedRequest = user.expectRequest()

          receivedRequest.entity shouldBe Symbol("strict")
          receivedRequest.entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abcde"
        }
        "collect Strict entity for multiple DATA frames if min-collect-strict-entity-size is set accordingly" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
          network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcdefghij")), endStream = false)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = false, ByteString("abcde")) // send final frame
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = true, ByteString("fghij")) // send fi
          val receivedRequest = user.expectRequest()

          receivedRequest.entity shouldBe Symbol("strict")
          receivedRequest.entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "abcdefghij"
        }
        "dispatch the request if trailing headers end it while still collecting data" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
          network.sendHEADERS(1, endStream = false, Seq(
            RawHeader(":method", "POST"),
            RawHeader(":scheme", "https"),
            RawHeader(":path", "/upload"),
            RawHeader(":authority", "example.com"),
            RawHeader("content-length", "3")))
          network.sendDATA(1, endStream = false, ByteString("abc"))
          network.sendHEADERS(1, endStream = true, Seq(headers.`Cache-Control`(CacheDirectives.`no-cache`)))
          user.expectRequest().entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "abc"
        }
        "reset the stream if trailing headers end a request that is shorter than its content-length while still collecting data" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
          network.sendHEADERS(1, endStream = false, Seq(
            RawHeader(":method", "POST"),
            RawHeader(":scheme", "https"),
            RawHeader(":path", "/upload"),
            RawHeader(":authority", "example.com"),
            RawHeader("content-length", "5")))
          network.sendDATA(1, endStream = false, ByteString("abc"))
          network.sendHEADERS(1, endStream = true, Seq(headers.`Cache-Control`(CacheDirectives.`no-cache`)))
          var header = network.expectFrameHeader()
          while (header.frameType == FrameType.WINDOW_UPDATE) {
            network.expectBytes(header.payloadLength)
            header = network.expectFrameHeader()
          }
          header.frameType shouldEqual FrameType.RST_STREAM
          network.expectBytes(header.payloadLength)
        }
        "create streamed entity for multiple DATA frames if min-collect-strict-entity-size is too low" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
          override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMinCollectStrictEntitySize(10))
          network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abcdefghijklmnop")), endStream = false)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = false, ByteString("abcde")) // send final frame
          user.requestIn.expectNoMessage(100.millis) // don't expect request yet
          network.sendDATA(1, endStream = false, ByteString("fghij")) // send fi
          val receivedRequest = user.expectRequest()

          receivedRequest.entity shouldNot be(Symbol("strict"))
          val entityDataIn = ByteStringSinkProbe()
          receivedRequest.entity.dataBytes.runWith(entityDataIn.sink)
          entityDataIn.ensureSubscription()
          entityDataIn.expectUtf8EncodedString("abcdefghij")

          network.sendDATA(1, endStream = false, ByteString("klmnop")) // send fi
          entityDataIn.expectUtf8EncodedString("klmnop")
          network.sendDATA(1, endStream = true, ByteString.empty) // send fi
          entityDataIn.expectComplete()
        }
        def sendOutConnectionLevelWindowUpdate(singleDataFrame: Boolean) =
          s"eventually send out WINDOW_UPDATE for dispatched data (singleDataFrame = $singleDataFrame)" inAssertAllStagesStopped new WaitingForRequestData {
            override def settings: ServerSettings =
              super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize)) // set to initial size

            val data = ByteString("x" * Http2Protocol.InitialWindowSize) // exactly fills window
            network.sendDATA(TheStreamId, endStream = singleDataFrame, data)
            if (!singleDataFrame) network.sendDATA(TheStreamId, endStream = true, ByteString.empty)

            entityDataIn.expectBytes(data)
            network.remainingWindowForIncomingDataOnConnection shouldEqual 0
            network.expectWindowUpdate()
            network.remainingWindowForIncomingDataOnConnection shouldEqual Http2Protocol.InitialWindowSize
          }
        sendOutConnectionLevelWindowUpdate(singleDataFrame = true) // to examine strict entity handling when minCollectStrictEntityBytes != 0
        sendOutConnectionLevelWindowUpdate(singleDataFrame = false) // to examine what happens when entity is collected but then converted to stream

        /* These cases are different when minCollectStrictEntityBytes = 1 because either a strict or a streamed request entity are then created  */
        def handleEarlyWindowUpdateCorrectly(endStreamSeen: Boolean) =
          s"handle WINDOW_UPDATE correctly when received before started sending out response and while receiving request data (seen endStream = $endStreamSeen)" inAssertAllStagesStopped new WaitingForRequestData {
            val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
            val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
            require(missingWindow >= 0)
            // add missing window space immediately to both connection- and stream-level window
            network.sendWINDOW_UPDATE(0, missingWindow)
            network.sendWINDOW_UPDATE(TheStreamId, missingWindow)

            // this will create a streaming entity even when `minCollectStrictEntityBytes = 1` because endStream = false
            val data1 = ByteString("abcdef")
            network.sendDATA(TheStreamId, endStream = endStreamSeen, data1)
            entityDataIn.expectBytes(data1)
            if (endStreamSeen) entityDataIn.expectComplete()
            network.pollForWindowUpdates(100.millis)

            val entityDataOut = TestPublisher.probe[ByteString]()

            val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
            user.emitResponse(TheStreamId, response)
            network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
            entityDataOut.sendNext(bytes(bytesToSend, 0x23))

            network.expectDATA(TheStreamId, false, bytesToSend)

            entityDataOut.sendComplete()
            network.expectDATA(TheStreamId, true, 0)
          }

        handleEarlyWindowUpdateCorrectly(endStreamSeen = false)
        handleEarlyWindowUpdateCorrectly(endStreamSeen = true)
      }
    }

    "collecting request data for a strict entity" should {
      "return credit for the collected data when the peer resets the stream" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1).withMinCollectStrictEntitySize(50000))

        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        // the data stays below min-collect-strict-entity-size, so the request is never dispatched
        (0 until 5).foreach { i =>
          val streamId = 1 + i * 2
          network.sendRequestHEADERS(streamId, request, endStream = false)
          network.sendDATAInFrames(streamId, 40000)
          network.sendRST_STREAM(streamId, ErrorCode.CANCEL)
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should be > Http2Protocol.InitialWindowSize / 2
        }
      }
      "return credit for the collected data when a WINDOW_UPDATE overflows the stream window" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1).withMinCollectStrictEntitySize(50000))

        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        (0 until 5).foreach { i =>
          val streamId = 1 + i * 2
          network.sendRequestHEADERS(streamId, request, endStream = false)
          network.sendDATAInFrames(streamId, 40000)
          network.sendFrame(WindowUpdateFrame(streamId, Int.MaxValue))
          network.sendFrame(WindowUpdateFrame(streamId, 1))
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.FLOW_CONTROL_ERROR))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
      }
      "return credit for the collected data after a WINDOW_UPDATE with zero increment" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize).withMaxConcurrentStreams(1).withMinCollectStrictEntitySize(50000))

        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        (0 until 5).foreach { i =>
          val streamId = 1 + i * 2
          network.sendRequestHEADERS(streamId, request, endStream = false)
          network.sendDATAInFrames(streamId, 40000)
          network.sendWINDOW_UPDATE(streamId, 0)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.PROTOCOL_ERROR))
          network.pollForWindowUpdates(300.millis)
          network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
        }
      }
    }

    "collecting request data above the initial stream window" should {
      val StreamBufferSize = ServerSettings(system).http2Settings.incomingStreamLevelBufferSize
      def collectingSettings(threshold: Int, maxStreams: Int = 10): ServerSettings =
        ServerSettings(system).mapHttp2Settings(_.withMaxConcurrentStreams(maxStreams).withMinCollectStrictEntitySize(threshold))
      def collectingSettingsWithBuffer(threshold: Int, maxStreams: Int, connectionBufferSize: Int): ServerSettings =
        collectingSettings(threshold, maxStreams).mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(connectionBufferSize))

      abstract class CollectingSetup(threshold: Int) extends TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = collectingSettings(threshold)
        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)

        /** Sends one DATA frame of at most `max` bytes, or fails if the peer's real windows block the sender. */
        def sendChunkWithinWindows(streamId: Int, max: Int, endStream: Boolean): Int = {
          if (network.remainingWindowForIncomingData(streamId) == 0) network.pollForWindowUpdates(200.millis.dilated)
          val window = network.remainingWindowForIncomingData(streamId)
          if (window == 0) fail(s"The sender is blocked by the stream or connection window with $max bytes left to send")
          val chunk = max min window min Http2Protocol.InitialMaxFrameSize
          network.sendDATA(streamId, endStream = endStream && chunk == max, ByteString(new Array[Byte](chunk)))
          chunk
        }

        /** Sends padding-only DATA frames of 256 bytes each. */
        def sendPaddingFrames(streamId: Int, frames: Int): Unit =
          (1 to frames).foreach(_ => network.sendPaddedDATA(streamId, ByteString.empty, 255))

        /** Responds to the request so that the stream slot is free again. */
        def answerRequest(streamId: Int): Unit = {
          settle()
          user.emitResponse(streamId, HttpResponse())
          network.expectDecodedResponseHEADERSPairs(streamId)
        }

        /** Reads the WINDOW_UPDATE frames that the server has sent so far. */
        def settle(): Unit = network.pollForWindowUpdates(100.millis.dilated)

        /** Sends `length` bytes in DATA frames and fails if the peer's real windows block the sender. */
        def sendWithinWindows(streamId: Int, length: Int, endStream: Boolean): Unit = {
          var sent = 0
          while (sent < length) sent += sendChunkWithinWindows(streamId, length - sent, endStream)
        }
      }

      def dispatchedAsStream(threshold: Int, length: Int) =
        s"dispatch a stream when $length bytes arrive and the threshold is $threshold" inAssertAllStagesStopped new CollectingSetup(threshold) {
          network.sendRequestHEADERS(1, request, endStream = false)
          sendWithinWindows(1, length, endStream = false)
          val entity = user.expectRequest().entity
          entity should not be a[HttpEntity.Strict]
          val dataIn = ByteStringSinkProbe()
          entity.dataBytes.runWith(dataIn.sink)
          dataIn.expectBytes(length)
          // the window that the server grants once the data is consumed never exceeds what its buffer can take
          eventually(Timeout(3.seconds.dilated)) {
            network.pollForWindowUpdates(100.millis)
            network.remainingStreamWindowForIncomingData(1) should be > 0
          }
          network.remainingStreamWindowForIncomingData(1) should be <= StreamBufferSize

          sendWithinWindows(1, 3 * Http2Protocol.InitialMaxFrameSize, endStream = true)
          dataIn.expectBytes(3 * Http2Protocol.InitialMaxFrameSize)
          dataIn.expectComplete()
        }
      def dispatchedAsStrict(threshold: Int, length: Int) =
        s"dispatch a strict entity when $length bytes end the stream and the threshold is $threshold" inAssertAllStagesStopped new CollectingSetup(threshold) {
          network.sendRequestHEADERS(1, request, endStream = false)
          sendWithinWindows(1, length, endStream = true)
          val entity = user.expectRequest().entity
          entity shouldBe a[HttpEntity.Strict]
          entity.asInstanceOf[HttpEntity.Strict].data.length shouldBe length
        }

      dispatchedAsStream(threshold = Http2Protocol.InitialWindowSize, length = Http2Protocol.InitialWindowSize)
      dispatchedAsStream(threshold = Http2Protocol.InitialWindowSize + 1, length = Http2Protocol.InitialWindowSize + 1)
      dispatchedAsStream(threshold = 100000, length = 100000)
      dispatchedAsStream(threshold = StreamBufferSize, length = StreamBufferSize)
      dispatchedAsStrict(threshold = Http2Protocol.InitialWindowSize + 1, length = Http2Protocol.InitialWindowSize + 1)
      dispatchedAsStrict(threshold = 100000, length = 100000)
      dispatchedAsStrict(threshold = 100000, length = 80000)

      "not let the stream window of the peer exceed what the server buffers" inAssertAllStagesStopped new CollectingSetup(100000) {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withIncomingStreamLevelBufferSize(100000))

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 100000, endStream = false)
        val dataIn = ByteStringSinkProbe()
        user.expectRequest().entity.dataBytes.runWith(dataIn.sink)
        dataIn.expectBytes(100000)
        // everything was consumed, so the window the server granted now equals what the buffer can take
        eventually(Timeout(3.seconds.dilated)) {
          network.pollForWindowUpdates(100.millis)
          network.remainingStreamWindowForIncomingData(1) should be > 0
        }
        network.remainingStreamWindowForIncomingData(1) should be <= 100000
      }

      "return credit for the collected data when the peer resets the stream above the initial window" inAssertAllStagesStopped new CollectingSetup(140000) {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1).withIncomingConnectionLevelBufferSize(150000))

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 130000, endStream = false)
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)
        network.sendRST_STREAM(1, ErrorCode.CANCEL)
        eventually(Timeout(3.seconds.dilated)) {
          network.pollForWindowUpdates(100.millis)
          network.remainingWindowForIncomingDataOnConnection shouldEqual 150000
        }

        // the collected data does not count against the next request
        network.sendRequestHEADERS(3, request, endStream = false)
        sendWithinWindows(3, 140000, endStream = false)
        user.expectRequest()
      }

      "not dispatch the request when the collected data exceeds the stream window, and credit further DATA of the stream" inAssertAllStagesStopped new CollectingSetup(100000) {
        def collectingBufferSize = 150000
        override def settings: ServerSettings = collectingSettingsWithBuffer(100000, maxStreams = 1, collectingBufferSize)

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 99999, endStream = false)
        user.requestIn.request(1)
        user.requestIn.expectNoMessage(100.millis.dilated)
        settle()
        // one byte more than the stream window allows
        network.updateWindowForIncomingDataOnConnection(_ - 2)
        network.sendFrame(DataFrame(1, endStream = false, ByteString(new Array[Byte](2))))
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, ErrorCode.FLOW_CONTROL_ERROR))
        user.requestIn.expectNoMessage(200.millis.dilated)
        settle()
        // the collected data was released exactly once: the credit stays within the buffer and the window is not leaked
        network.remainingWindowForIncomingDataOnConnection should (be <= collectingBufferSize and be >= collectingBufferSize / 2)

        // DATA that the peer sent before it saw the RST_STREAM is credited and ignored
        network.sendDataInFlight(1, network.remainingWindowForIncomingDataOnConnection)
        settle()
        network.remainingWindowForIncomingDataOnConnection should (be <= collectingBufferSize and be >= collectingBufferSize / 2)
        network.sendDataInFlight(1, 3 * collectingBufferSize)
        network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
        network.expectNoFramesExceptWindowUpdates()
        user.requestIn.expectNoMessage(100.millis)

        // the request was never dispatched, so the slot is free
        network.sendRequestHEADERS(3, request, endStream = true)
        user.expectRequest()
      }

      "dispatch the request when trailers arrive after more than the initial stream window was collected" inAssertAllStagesStopped new CollectingSetup(100000) {
        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 70000, endStream = false)
        user.requestIn.ensureSubscription()
        user.requestIn.expectNoMessage(100.millis)
        network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
        val entity = user.expectRequest().entity
        entity should not be a[HttpEntity.Strict]
        val dataIn = ByteStringSinkProbe()
        entity.dataBytes.runWith(dataIn.sink)
        dataIn.expectBytes(70000)
        dataIn.expectComplete()
      }

      def connectionWindowCoversThreshold(threshold: Int, connectionBufferSize: Int, length: Int, endStream: Boolean) =
        s"keep the connection window and the collected data within the buffer of $connectionBufferSize while the peer sends $length bytes with threshold $threshold" inAssertAllStagesStopped new CollectingSetup(threshold) {
          override def settings: ServerSettings = collectingSettingsWithBuffer(threshold, maxStreams = 1, connectionBufferSize)

          network.sendRequestHEADERS(1, request, endStream = false)
          var sent = 0
          while (sent < length) {
            sent += sendChunkWithinWindows(1, length - sent, endStream)
            // the data is still collected, so the window and the data together stay within the buffer
            if (sent < length) network.remainingWindowForIncomingDataOnConnection + sent should be <= connectionBufferSize
          }
          val entity = user.expectRequest().entity
          if (endStream) entity shouldBe a[HttpEntity.Strict]
          else entity should not be a[HttpEntity.Strict]
        }

      connectionWindowCoversThreshold(threshold = 100000, connectionBufferSize = 100000, length = 100000, endStream = false)
      connectionWindowCoversThreshold(threshold = 100000, connectionBufferSize = 100000, length = 90000, endStream = true)
      connectionWindowCoversThreshold(threshold = 140000, connectionBufferSize = 140000, length = 140000, endStream = false)

      def paddingIsCreditedInBatches(threshold: Int, connectionBufferSize: Int, streamBufferSize: Int, paddingLength: Int, frames: Int) =
        s"credit the connection window in batches for $frames padding-only frames of ${paddingLength + 1} bytes with threshold $threshold" inAssertAllStagesStopped new CollectingSetup(threshold) {
          override def settings: ServerSettings =
            collectingSettingsWithBuffer(threshold, maxStreams = 1, connectionBufferSize).mapHttp2Settings(_.withIncomingStreamLevelBufferSize(streamBufferSize))

          network.sendRequestHEADERS(1, request, endStream = false)
          (1 to frames).foreach { i =>
            network.sendPaddedDATA(1, ByteString.empty, paddingLength)
            if (i % 50 == 0) network.pollForWindowUpdates(100.millis.dilated)
          }
          network.pollForWindowUpdates(100.millis.dilated)
          user.requestIn.ensureSubscription()
          user.requestIn.expectNoMessage(100.millis.dilated)

          // one update per frame would be `frames` updates
          network.connectionWindowUpdates.size should be <= 5
          network.remainingWindowForIncomingDataOnConnection should be <= connectionBufferSize

          // the window still lets the peer reach the threshold
          sendWithinWindows(1, threshold, endStream = false)
          val entity = user.expectRequest().entity
          entity should not be a[HttpEntity.Strict]
        }

      paddingIsCreditedInBatches(threshold = 100000, connectionBufferSize = 100000, streamBufferSize = 100000, paddingLength = 9, frames = 1000)
      paddingIsCreditedInBatches(threshold = 60000, connectionBufferSize = 100000, streamBufferSize = 100000, paddingLength = 255, frames = 250)

      def fullBufferSettings(threshold: Int, maxStreams: Int, connectionBufferSize: Int, streamBufferSize: Int): ServerSettings =
        collectingSettingsWithBuffer(threshold, maxStreams, connectionBufferSize)
          .mapHttp2Settings(_.withIncomingStreamLevelBufferSize(streamBufferSize).withRequestEntityChunkSize(50000))

      "grant the connection window up to the buffer when collecting starts" inAssertAllStagesStopped new CollectingSetup(140000) {
        override def settings: ServerSettings = fullBufferSettings(140000, maxStreams = 1, connectionBufferSize = 150000, streamBufferSize = 150000)

        network.sendRequestHEADERS(1, request, endStream = false)
        eventually(Timeout(3.seconds.dilated)) {
          settle()
          network.remainingWindowForIncomingDataOnConnection shouldEqual 150000
        }
      }

      "credit the connection window when padding takes it below half of the bytes that are still needed" inAssertAllStagesStopped new CollectingSetup(100000) {
        override def settings: ServerSettings = fullBufferSettings(100000, maxStreams = 1, connectionBufferSize = 100000, streamBufferSize = 100000)

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 40000, endStream = false)
        settle()
        // 60000 bytes are still needed and the buffer has room for them, the data and the window stay below the buffer
        sendPaddingFrames(1, 140)
        settle()
        network.remainingWindowForIncomingDataOnConnection should be >= 30000
        network.remainingWindowForIncomingDataOnConnection + 40000 should be <= 100000

        sendWithinWindows(1, 60000, endStream = false)
        user.expectRequest()
      }

      "not credit more connection window than the buffer has room for when another stream holds unread data" inAssertAllStagesStopped new CollectingSetup(100000) {
        override def settings: ServerSettings = fullBufferSettings(100000, maxStreams = 2, connectionBufferSize = 240000, streamBufferSize = 400000)

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 100000, endStream = false)
        val dataIn = ByteStringSinkProbe()
        user.expectRequest().entity.dataBytes.runWith(dataIn.sink)
        dataIn.expectBytes(100000)
        settle()
        // stream 1 keeps at least 83616 bytes unread (the entity stream takes one frame ahead) and uses up the connection window
        sendWithinWindows(1, 100000, endStream = false)
        settle()
        network.remainingWindowForIncomingDataOnConnection shouldEqual 40000

        network.sendRequestHEADERS(3, request, endStream = false)
        eventually(Timeout(3.seconds.dilated)) {
          settle()
          network.remainingWindowForIncomingDataOnConnection should be > 40000
        }
        network.remainingWindowForIncomingDataOnConnection should be <= 240000 - 83616
      }

      "keep crediting a collecting stream while another stream consumes the data that blocks it" inAssertAllStagesStopped new CollectingSetup(100000) {
        override def settings: ServerSettings = fullBufferSettings(100000, maxStreams = 3, connectionBufferSize = 300000, streamBufferSize = 500000)

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 100000, endStream = false)
        val dataIn = ByteStringSinkProbe()
        user.expectRequest().entity.dataBytes.runWith(dataIn.sink)
        dataIn.expectBytes(100000)
        settle()
        // stream 1 fills the buffer with data that is not read
        sendWithinWindows(1, 200000, endStream = false)
        dataIn.expectBytes(50000)
        settle()
        while (network.remainingWindowForIncomingData(1) > 0) sendChunkWithinWindows(1, Int.MaxValue, endStream = false)
        settle()

        // stream 3 can only be sent what fits into the buffer, reading stream 1 makes room for more
        network.sendRequestHEADERS(3, request, endStream = false)
        var sent = 0
        while (sent < 100000) {
          settle()
          if (network.remainingWindowForIncomingData(3) == 0) {
            dataIn.expectBytes(50000)
            eventually(Timeout(3.seconds.dilated)) {
              settle()
              network.remainingWindowForIncomingData(3) should be > 0
            }
          }
          sent += sendChunkWithinWindows(3, 100000 - sent, endStream = false)
        }
        user.expectRequest()
      }

      "credit the connection window back to the buffer when the stream is reset because of a window overflow" inAssertAllStagesStopped new CollectingSetup(100000) {
        override def settings: ServerSettings = fullBufferSettings(100000, maxStreams = 1, connectionBufferSize = 120000, streamBufferSize = 150000)

        network.sendRequestHEADERS(1, request, endStream = false)
        sendWithinWindows(1, 70000, endStream = false)
        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue))
        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue))
        network.collectFramesUntilRstStream().last shouldEqual RstStreamFrame(1, ErrorCode.FLOW_CONTROL_ERROR)
        eventually(Timeout(3.seconds.dilated)) {
          settle()
          network.remainingWindowForIncomingDataOnConnection shouldEqual 120000
        }
      }

      def noCreditForReleasedStream(name: String)(releaseStream: CollectingSetup => Unit) =
        s"not credit the connection window for bytes that a stream that $name no longer needs" inAssertAllStagesStopped new CollectingSetup(100000) {
          override def settings: ServerSettings = fullBufferSettings(100000, maxStreams = 1, connectionBufferSize = 150000, streamBufferSize = 150000)

          network.sendRequestHEADERS(1, request, endStream = false)
          sendWithinWindows(1, 40000, endStream = name == "ends")
          releaseStream(this)
          settle()
          network.remainingWindowForIncomingDataOnConnection shouldEqual 110000

          // the next stream needs 60000 more bytes and the window leaves 20000 more than that after the padding
          network.sendRequestHEADERS(3, request, endStream = false)
          sendWithinWindows(3, 40000, endStream = false)
          sendPaddingFrames(3, 78)
          settle()
          network.remainingWindowForIncomingDataOnConnection shouldEqual 110000 - 40000 - 78 * 256
        }

      noCreditForReleasedStream("is reset") { setup =>
        setup.network.sendRST_STREAM(1, ErrorCode.CANCEL)
      }
      noCreditForReleasedStream("ends") { setup =>
        setup.user.expectRequest().entity shouldBe a[HttpEntity.Strict]
        setup.answerRequest(1)
      }
      noCreditForReleasedStream("receives trailers") { setup =>
        setup.network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))
        val dataIn = ByteStringSinkProbe()
        setup.user.expectRequest().entity.dataBytes.runWith(dataIn.sink)
        dataIn.expectBytes(40000)
        dataIn.expectComplete()
        setup.answerRequest(1)
      }

      def paddingStreamCredit(threshold: Int, frames: Int, expectedUpdates: Vector[Int]) =
        s"credit the stream window for $frames padding-only frames of 256 bytes with threshold $threshold as ${expectedUpdates.size} updates" inAssertAllStagesStopped new CollectingSetup(threshold) {
          override def settings: ServerSettings = fullBufferSettings(threshold, maxStreams = 1, connectionBufferSize = 16 * 1024 * 1024, streamBufferSize = 150000)

          network.sendRequestHEADERS(1, request, endStream = false)
          sendPaddingFrames(1, frames)
          eventually(Timeout(3.seconds.dilated)) {
            settle()
            network.streamWindowUpdates.drop(if (threshold > Http2Protocol.InitialWindowSize) 1 else 0) shouldEqual expectedUpdates
          }

          sendWithinWindows(1, threshold, endStream = false)
          user.expectRequest()
        }

      // no stream window headroom above the threshold, so that every frame is credited
      paddingStreamCredit(threshold = 100000, frames = 20, expectedUpdates = Vector.fill(20)(256))
      // 65535 - 60000 = 5535 bytes of headroom, so that the padding of 22 frames goes out in one update
      paddingStreamCredit(threshold = 60000, frames = 44, expectedUpdates = Vector.fill(2)(22 * 256))

      "let interleaved streams reach the threshold when together they exceed the initial connection window" inAssertAllStagesStopped new CollectingSetup(60000) {
        override def settings: ServerSettings = collectingSettingsWithBuffer(60000, maxStreams = 2, connectionBufferSize = 120000)

        network.sendRequestHEADERS(1, request, endStream = false)
        network.sendRequestHEADERS(3, request, endStream = false)
        val sent = scala.collection.mutable.Map(1 -> 0, 3 -> 0)
        while (sent.valuesIterator.exists(_ < 60000)) {
          for (streamId <- sent.keys.toSeq.sorted if sent(streamId) < 60000) {
            sent(streamId) += sendChunkWithinWindows(streamId, 15000 min (60000 - sent(streamId)), endStream = false)
            // the collected data is still buffered, so the window and the data together stay within the buffer
            network.remainingWindowForIncomingDataOnConnection + sent.valuesIterator.sum should be <= 120000
          }
        }
        (1 to 2).foreach { _ =>
          val entity = user.expectRequest().entity
          entity should not be a[HttpEntity.Strict]
          val dataIn = ByteStringSinkProbe()
          entity.dataBytes.runWith(dataIn.sink)
          dataIn.expectBytes(60000)
        }
      }
    }

    requestTests(minCollectStrictEntityBytes = 0)
    requestTests(minCollectStrictEntityBytes = 1)

    "support streaming for sending response entity data" should {
      abstract class WaitingForResponseSetup extends TestSetup with RequestResponseProbes {
        val TheStreamId = 1
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(TheStreamId, theRequest)
        user.expectRequest() shouldBe theRequest
      }
      abstract class WaitingForResponseDataSetup extends WaitingForResponseSetup {
        val entityDataOut = TestPublisher.probe[ByteString]()

        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
        user.emitResponse(TheStreamId, response)
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
      }

      "encode Content-Length and Content-Type headers" inAssertAllStagesStopped new WaitingForResponseSetup {
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, ByteString("abcde")))
        user.emitResponse(TheStreamId, response)
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = TheStreamId, endStream = false).toMap
        pairs should contain(":status" -> "200")
        pairs should contain("content-length" -> "5")
        pairs should contain("content-type" -> "application/octet-stream")
      }

      "send entity data as data frames" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        val data2 = ByteString("efghij")
        entityDataOut.sendNext(data2)
        network.expectDATA(TheStreamId, endStream = false, data2)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }
      "keep sending entity data when WINDOW_UPDATE is received intermediately" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)

        network.sendWINDOW_UPDATE(TheStreamId, 100)

        val data2 = ByteString("efghij")
        entityDataOut.sendNext(data2)

        val (false, data) = network.expectDATAFrame(TheStreamId)
        data shouldEqual data1 ++ data2

        // now don't fail if there's demand on the line
        network.plainDataProbe.request(1)
        network.expectNoBytes(100.millis)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }
      "keep sending entity data when data is chunked into small bits" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("a")
        val numChunks = 10000 // on my machine it crashed at ~1700
        (1 to numChunks).foreach(_ => entityDataOut.sendNext(data1))

        val (false, data) = network.expectDATAFrame(TheStreamId)
        data shouldEqual ByteString("a" * numChunks)

        // now don't fail if there's demand on the line
        network.plainDataProbe.request(1)
        network.expectNoBytes(100.millis)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }

      "parse priority frames" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        network.sendPRIORITY(TheStreamId, true, 0, 5)
        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, endStream = true, ByteString.empty)
      }

      "cancel entity data source when peer sends RST_STREAM" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)
        entityDataOut.expectCancellation()
      }

      "cancel the streaming response and send nothing after RST_STREAM if the request does not match its content-length" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val TheStreamId = 1
        network.sendHEADERS(TheStreamId, endStream = false, Seq(
          RawHeader(":method", "POST"),
          RawHeader(":scheme", "https"),
          RawHeader(":path", "/upload"),
          RawHeader(":authority", "example.com"),
          RawHeader("content-length", "3")))
        user.expectRequest()
        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitResponse(TheStreamId, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        entityDataOut.sendNext(ByteString("abcd"))
        network.expectDATA(TheStreamId, endStream = false, ByteString("abcd"))

        network.sendDATA(TheStreamId, endStream = false, ByteString("abcde"))
        var header = network.expectFrameHeader()
        while (header.frameType == FrameType.WINDOW_UPDATE) {
          network.expectBytes(header.payloadLength)
          header = network.expectFrameHeader()
        }
        header.frameType shouldEqual FrameType.RST_STREAM
        network.expectBytes(header.payloadLength)
        entityDataOut.expectCancellation()

        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        network.sendWINDOW_UPDATE(0, 1000)
        // the server may still credit windows after the reset, but must send no DATA; the PING ack marks the end
        val pingData = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
        network.sendFrame(PingFrame(ack = false, pingData))
        header = network.expectFrameHeader()
        while (header.frameType == FrameType.WINDOW_UPDATE) {
          network.expectBytes(header.payloadLength)
          header = network.expectFrameHeader()
        }
        header.frameType shouldEqual FrameType.PING
        network.expectBytes(header.payloadLength) shouldEqual pingData
        network.expectNoBytes(100.millis)
      }

      "handle RST_STREAM while data is waiting in outgoing stream buffer" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)

        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

        entityDataOut.expectCancellation()
        network.toNet.expectNoBytes(100.millis) // the whole stage failed with bug #2236
      }

      "handle WINDOW_UPDATE correctly when received before started sending out response" inAssertAllStagesStopped new WaitingForResponseSetup {
        val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
        val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
        require(missingWindow >= 0)
        // add missing window space immediately to both connection- and stream-level window
        network.sendWINDOW_UPDATE(0, missingWindow)
        network.sendWINDOW_UPDATE(TheStreamId, missingWindow)

        val entityDataOut = TestPublisher.probe[ByteString]()

        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
        user.emitResponse(TheStreamId, response)
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false) shouldBe response.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
        entityDataOut.sendNext(bytes(bytesToSend, 0x23))

        network.expectDATA(TheStreamId, false, bytesToSend)

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, true, 0)
      }

      "distribute increases to SETTINGS_INITIAL_WINDOW_SIZE to streams correctly while sending out response" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        // changes to SETTINGS_INITIAL_WINDOW_SIZE need to be distributed to active streams: https://httpwg.org/specs/rfc7540.html#InitialWindowSize
        val bytesToSend = 70000 // > Http2Protocol.InitialWindowSize
        val missingWindow = bytesToSend - Http2Protocol.InitialWindowSize
        require(missingWindow >= 0)
        // SETTINGS_INITIAL_WINDOW_SIZE only has ab effect on stream-level window, so we give the connection-level
        // window enough room immediately
        network.sendWINDOW_UPDATE(0, missingWindow)

        entityDataOut.sendNext(bytes(bytesToSend, 0x23))
        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)
        network.expectNoBytes(100.millis)

        // now increase SETTINGS_INITIAL_WINDOW_SIZE so that all data fits into WINDOW
        network.sendSETTING(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, bytesToSend)
        network.updateFromServerWindows(TheStreamId, _ + missingWindow) // test probe doesn't automatically update window
        network.expectDATA(TheStreamId, false, missingWindow)
        network.expectSettingsAck() // FIXME: bug: we must send ACK before making use of the new setting, see https://github.com/akka/akka-http/issues/3553

        entityDataOut.sendComplete()
        network.expectDATA(TheStreamId, true, 0)
      }

      "handle RST_STREAM while waiting for a window update" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        entityDataOut.sendNext(bytes(70000, 0x23)) // 70000 > Http2Protocol.InitialWindowSize
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the window

        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // enough stream-level WINDOW, but too little connection-level WINDOW
        network.expectNoBytes(100.millis)

        // now the demuxer is in the WaitingForConnectionWindow state, cancel the connection
        network.sendRST_STREAM(TheStreamId, ErrorCode.CANCEL)

        entityDataOut.expectCancellation()
        network.expectNoBytes(100.millis)

        // now increase connection-level window again and see if everything still works
        network.sendWINDOW_UPDATE(0, 10000)
        network.expectNoBytes(100.millis) // don't expect anything, stream has been cancelled in the meantime
      }

      "cancel entity data source when peer sends RST_STREAM before entity is subscribed" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        network.sendRST_STREAM(1, ErrorCode.CANCEL)

        val entityDataOut = TestPublisher.probe[ByteString]()
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
        user.emitResponse(1, response)
        network.expectNoBytes(100.millis) // don't expect response on closed connection
        entityDataOut.expectCancellation()
      }

      "send RST_STREAM when entity data stream fails" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val data1 = ByteString("abcd")
        entityDataOut.sendNext(data1)
        network.expectDATA(TheStreamId, endStream = false, data1)

        class MyProblem extends RuntimeException

        EventFilter.warning(pattern = "HTTP/2 Response stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new MyProblem)
          network.expectRST_STREAM(1, ErrorCode.INTERNAL_ERROR)
        }
      }
      "keep serving other streams when entity data stream fails while its data waits for the connection window" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        network.sendWINDOW_UPDATE(TheStreamId, 10000) // enough window for the stream but not for the connection
        entityDataOut.sendNext(bytes(70000, 0x23))
        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        // the data of a second response waits behind the first one
        network.sendRequest(3, theRequest)
        user.expectRequest() shouldBe theRequest
        val otherEntityDataOut = TestPublisher.probe[ByteString]()
        user.emitResponse(3, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(otherEntityDataOut))))
        network.expectDecodedHEADERS(streamId = 3, endStream = false)
        otherEntityDataOut.sendNext(ByteString("abc"))
        network.expectNoBytes(100.millis)

        EventFilter.warning(pattern = "HTTP/2 Response stream for \\[stream 1\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
          entityDataOut.sendError(new RuntimeException("boom"))
          network.expectRST_STREAM(TheStreamId, ErrorCode.INTERNAL_ERROR)
        }

        network.sendWINDOW_UPDATE(0, 10000)
        network.expectDATA(3, endStream = false, ByteString("abc"))
        otherEntityDataOut.sendNext(ByteString("def"))
        network.expectDATA(3, endStream = false, ByteString("def"))
        otherEntityDataOut.sendComplete()
        network.expectDATA(3, endStream = true, ByteString.empty)
      }
      "fail if advertised content-length doesn't match" in pending

      "send data frame with exactly the number of remaining connection-level window bytes even when chunk is bigger than that" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        // otherwise, the stream may stall if the client doesn't send another window update (which it isn't required to do
        // unless a window falls to 0)

        entityDataOut.sendNext(bytes(70000, 0x23)) // 70000 > Http2Protocol.InitialWindowSize
        network.expectDATA(TheStreamId, false, Http2Protocol.InitialWindowSize)

        network.expectNoBytes(100.millis)

        network.sendWINDOW_UPDATE(TheStreamId, 10000) // > than the remaining bytes (70000 - InitialWindowSize)
        network.sendWINDOW_UPDATE(0, 10000)

        network.expectDATA(TheStreamId, false, 70000 - Http2Protocol.InitialWindowSize)
      }

      "backpressure response entity stream until WINDOW_UPDATE was received" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        var totalSentBytes = 0
        var totalReceivedBytes = 0

        entityDataOut.ensureSubscription()

        def receiveData(maxBytes: Int = Int.MaxValue): Unit = {
          val (false, data) = network.expectDATAFrame(TheStreamId)
          totalReceivedBytes += data.size
        }

        def sendAWindow(): Unit = {
          val window = network.remainingFromServerWindowFor(TheStreamId)
          val dataToSend = window max 60000 // send at least 10 bytes
          entityDataOut.sendNext(bytes(dataToSend, 0x42))
          totalSentBytes += dataToSend

          if (window > 0) receiveData(window)
        }

        /**
         * Loop that checks for a while that publisherProbe has outstanding demand and runs body to fulfill it
         * Will fail if there's still demand after the timeout.
         */
        def fulfillDemandWithin(publisherProbe: TestPublisher.Probe[_], timeout: FiniteDuration)(body: => Unit): Unit = {
          // HACK to support `expectRequest` with a timeout
          def within[T](publisherProbe: TestPublisher.Probe[_], dur: FiniteDuration)(t: => T): T = {
            val field = classOf[ManualProbe[_]].getDeclaredField("probe")
            field.setAccessible(true)
            field.get(publisherProbe).asInstanceOf[TestProbe].within(dur)(t)
          }
          def expectRequest(timeout: FiniteDuration): Long =
            within(publisherProbe, timeout)(publisherProbe.expectRequest())

          eventually(Timeout(timeout)) {
            while (publisherProbe.pending > 0) body

            try expectRequest(10.millis.dilated)
            catch {
              case ex: Throwable => // ignore error here
            }
            publisherProbe.pending shouldBe 0 // fail here if there's still demand after the timeout
          }
        }

        fulfillDemandWithin(entityDataOut, 3.seconds.dilated)(sendAWindow())

        network.sendWINDOW_UPDATE(TheStreamId, totalSentBytes)
        network.sendWINDOW_UPDATE(0, totalSentBytes)

        while (totalReceivedBytes < totalSentBytes)
          receiveData()

        // we must get at least a bit of demand
        entityDataOut.sendNext(bytes(1000, 0x23))
      }
      "give control frames priority over pending data frames" inAssertAllStagesStopped new WaitingForResponseDataSetup {
        val responseDataChunk = bytes(1000, 0x42)

        // send data first but expect it to be queued because of missing demand
        entityDataOut.sendNext(responseDataChunk)

        // no receive a PING frame which should be answered with a PING(ack = true) frame
        val pingData = bytes(8, 0x23)
        network.sendFrame(PingFrame(ack = false, pingData))

        // now expect PING ack frame to "overtake" the data frame
        network.expectFrame(FrameType.PING, Flags.ACK, 0, pingData)
        network.expectDATA(TheStreamId, endStream = false, responseDataChunk)
      }
      "support trailing headers for chunked responses" inAssertAllStagesStopped new WaitingForResponseSetup {
        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source(List(
            HttpEntity.Chunk("foo"),
            HttpEntity.Chunk("bar"),
            HttpEntity.LastChunk(trailer = immutable.Seq[HttpHeader](RawHeader("Status", "grpc-status 10")))
          ))
        ))
        user.emitResponse(TheStreamId, response)
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        network.expectDATA(TheStreamId, endStream = false, ByteString("foobar"))
        network.expectDecodedHEADERS(streamId = TheStreamId).headers should be(immutable.Seq(RawHeader("status", "grpc-status 10")))
      }
      "include the trailing headers even when the buffer is emptied before sending the last chunk" inAssertAllStagesStopped new WaitingForResponseSetup {
        val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
            .mapMaterializedValue(queuePromise.success(_))
        ))
        user.emitResponse(TheStreamId, response)
        val chunkQueue = Await.result(queuePromise.future, 10.seconds)

        chunkQueue.offer(HttpEntity.Chunk("foo"))
        chunkQueue.offer(HttpEntity.Chunk("bar"))

        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        network.expectDATA(TheStreamId, endStream = false, ByteString("foobar"))

        chunkQueue.offer(HttpEntity.LastChunk(trailer = immutable.Seq[HttpHeader](RawHeader("Status", "grpc-status 10"))))
        chunkQueue.complete()
        network.expectDecodedHEADERS(streamId = TheStreamId).headers should be(immutable.Seq(RawHeader("status", "grpc-status 10")))
      }
      "not send connection-specific fields in the trailing headers of a streamed response" inAssertAllStagesStopped new WaitingForResponseSetup {
        val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
            .mapMaterializedValue(queuePromise.success(_))
        ))
        user.emitResponse(TheStreamId, response)
        val chunkQueue = Await.result(queuePromise.future, 10.seconds)

        chunkQueue.offer(HttpEntity.Chunk("foo"))
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        network.expectDATA(TheStreamId, endStream = false, ByteString("foo"))

        chunkQueue.offer(HttpEntity.LastChunk(trailer = immutable.Seq[HttpHeader](
          RawHeader("Connection", "close"),
          RawHeader("Keep-Alive", "timeout=5"),
          RawHeader("TE", "gzip"),
          RawHeader("TE", "trailers"),
          RawHeader("grpc-status", "0"))))
        chunkQueue.complete()
        network.expectDecodedResponseHEADERSPairs(TheStreamId) should ===(Seq("te" -> "trailers", "grpc-status" -> "0"))
      }
      "send the trailing headers immediately, even when the stream window is depleted" inAssertAllStagesStopped new WaitingForResponseSetup {
        val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
            .mapMaterializedValue(queuePromise.success(_))
        ))
        user.emitResponse(TheStreamId, response)

        val chunkQueue = Await.result(queuePromise.future, 10.seconds)

        def depleteWindow(): Unit = {
          val toSend: Int = network.remainingFromServerWindowFor(TheStreamId) min 1000
          if (toSend != 0) {
            val data = "x" * toSend
            Await.result(chunkQueue.offer(HttpEntity.Chunk(data)), 3.seconds)
            network.expectDATA(TheStreamId, endStream = false, ByteString(data))
            depleteWindow()
          }
        }

        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        depleteWindow()

        chunkQueue.offer(HttpEntity.LastChunk(trailer = immutable.Seq[HttpHeader](RawHeader("grpc-status", "10"))))
        chunkQueue.complete()
        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = true).headers should be(immutable.Seq(RawHeader("grpc-status", "10")))
      }
      "send the trailing headers even when last data chunk was delayed by window depletion" inAssertAllStagesStopped new WaitingForResponseSetup {
        val queuePromise = Promise[SourceQueueWithComplete[HttpEntity.ChunkStreamPart]]()

        val response = HttpResponse(entity = HttpEntity.Chunked(
          ContentTypes.`application/octet-stream`,
          Source.queue[HttpEntity.ChunkStreamPart](100, OverflowStrategy.fail)
            .mapMaterializedValue(queuePromise.success(_))
        ))
        user.emitResponse(TheStreamId, response)

        val chunkQueue = Await.result(queuePromise.future, 10.seconds)

        def depleteWindow(): Unit = {
          val toSend: Int = network.remainingFromServerWindowFor(TheStreamId) min 1000
          if (toSend != 0) {
            val data = "x" * toSend
            Await.result(chunkQueue.offer(HttpEntity.Chunk(data)), 3.seconds)
            network.expectDATA(TheStreamId, endStream = false, ByteString(data))
            depleteWindow()
          }
        }

        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = false)
        depleteWindow()

        val lastData = ByteString("y" * 500)
        chunkQueue.offer(HttpEntity.Chunk(lastData)) // even out of connection window try to send one last chunk that will be buffered
        chunkQueue.offer(HttpEntity.LastChunk(trailer = immutable.Seq[HttpHeader](RawHeader("grpc-status", "10"))))
        chunkQueue.complete()

        network.toNet.request(1)
        // now increase windows somewhat but not over the buffered amount
        network.sendWINDOW_UPDATE(TheStreamId, 100)
        network.sendWINDOW_UPDATE(0, 100)
        network.expectDATA(TheStreamId, endStream = false, lastData.take(100))

        // now send the remaining data
        network.sendWINDOW_UPDATE(TheStreamId, 1000)
        network.sendWINDOW_UPDATE(0, 1000)
        network.expectDATA(TheStreamId, endStream = false, lastData.drop(100))

        network.expectDecodedHEADERS(streamId = TheStreamId, endStream = true).headers should be(immutable.Seq(RawHeader("grpc-status", "10")))
      }
    }

    "support multiple concurrent substreams" should {
      "receive two requests concurrently" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val request1 =
          HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`,
            entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, ""))

        network.sendRequestHEADERS(1, request1, endStream = false)

        val gotRequest1 = user.expectRequest()
        gotRequest1.withEntity(HttpEntity.Empty) shouldBe request1.withEntity(HttpEntity.Empty)
        val request1EntityProbe = ByteStringSinkProbe()
        gotRequest1.entity.dataBytes.runWith(request1EntityProbe.sink)

        val request2 =
          HttpRequest(
            protocol = HttpProtocols.`HTTP/2.0`,
            entity = HttpEntity(ContentTypes.`text/plain(UTF-8)`, ""))

        network.sendRequestHEADERS(3, request2, endStream = false)

        val gotRequest2 = user.expectRequest()
        gotRequest2.withEntity(HttpEntity.Empty) shouldBe request2.withEntity(HttpEntity.Empty)
        val request2EntityProbe = ByteStringSinkProbe()
        gotRequest2.entity.dataBytes.runWith(request2EntityProbe.sink)

        network.sendDATA(3, endStream = false, ByteString("abc"))
        request2EntityProbe.expectUtf8EncodedString("abc")

        network.sendDATA(1, endStream = false, ByteString("def"))
        request1EntityProbe.expectUtf8EncodedString("def")

        // now fail stream 2
        //sendRST_STREAM(3, ErrorCode.INTERNAL_ERROR)
        //request2EntityProbe.expectError()

        // make sure that other stream is not affected
        network.sendDATA(1, endStream = true, ByteString("ghi"))
        request1EntityProbe.expectUtf8EncodedString("ghi")
        request1EntityProbe.expectComplete()
      }
      "send two responses concurrently" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity1DataOut = TestPublisher.probe[ByteString]()
        val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entity1DataOut)))
        user.emitResponse(1, response1)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        def sendDataAndExpectOnNet(outStream: TestPublisher.Probe[ByteString], streamId: Int, dataString: String, endStream: Boolean = false): Unit = {
          val data = ByteString(dataString)
          if (dataString.nonEmpty) outStream.sendNext(data)
          if (endStream) outStream.sendComplete()
          if (data.nonEmpty || endStream) network.expectDATA(streamId, endStream = endStream, data)
        }

        sendDataAndExpectOnNet(entity1DataOut, 1, "abc")

        // send second request
        network.sendRequest(3, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity2DataOut = TestPublisher.probe[ByteString]()
        val response2 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entity2DataOut)))
        user.emitResponse(3, response2)
        network.expectDecodedHEADERS(streamId = 3, endStream = false) shouldBe response2.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        // send again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "zyx")

        // now send on stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "mnopq")

        // now again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "jklm")

        // send two data bits first but only pull and expect later
        entity1DataOut.sendNext(ByteString("hihihi"))
        entity2DataOut.sendNext(ByteString("hohoho"))
        network.expectDATA(1, endStream = false, ByteString("hihihi"))
        network.expectDATA(3, endStream = false, ByteString("hohoho"))

        // last data of stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "uvwx", endStream = true)

        // also complete stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "", endStream = true)
      }
      "receiving RST_STREAM for one of two sendable streams" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity1DataOut = TestPublisher.probe[ByteString]()
        val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entity1DataOut)))
        user.emitResponse(1, response1)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        def sendDataAndExpectOnNet(outStream: TestPublisher.Probe[ByteString], streamId: Int, dataString: String, endStream: Boolean = false): Unit = {
          val data = ByteString(dataString)
          if (dataString.nonEmpty) outStream.sendNext(data)
          if (endStream) outStream.sendComplete()
          if (data.nonEmpty || endStream) network.expectDATA(streamId, endStream = endStream, data)
        }

        sendDataAndExpectOnNet(entity1DataOut, 1, "abc")

        // send second request
        network.sendRequest(3, theRequest)
        user.expectRequest() shouldBe theRequest

        val entity2DataOut = TestPublisher.probe[ByteString]()
        val response2 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entity2DataOut)))
        user.emitResponse(3, response2)
        network.expectDecodedHEADERS(streamId = 3, endStream = false) shouldBe response2.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        // send again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "zyx")

        // now send on stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "mnopq")

        // now again on stream 1
        sendDataAndExpectOnNet(entity1DataOut, 1, "jklm")

        // send two data bits first but only pull and expect later
        entity1DataOut.sendNext(ByteString("hihihi"))
        entity2DataOut.sendNext(ByteString("hohoho"))

        network.sendRST_STREAM(1, ErrorCode.CANCEL)

        network.expectDATA(3, endStream = false, ByteString("hohoho"))

        // last data of stream 2
        sendDataAndExpectOnNet(entity2DataOut, 3, "uvwx", endStream = true)
      }
      "close substreams when connection is shutting down" inAssertAllStagesStopped StreamTestKit.assertAllStagesStopped(new TestSetup with RequestResponseProbes {
        val requestEntity = HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`)
        val request = HttpRequest(entity = requestEntity)

        network.sendRequestHEADERS(1, request, false)
        val req = user.expectRequest()
        val reqProbe = ByteStringSinkProbe()
        req.entity.dataBytes.runWith(reqProbe.sink)

        val responseEntityProbe = TestPublisher.probe[ByteString]()
        val responseEntity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseEntityProbe))
        val response = HttpResponse(200, entity = responseEntity)

        user.emitResponse(1, response)
        network.expectDecodedHEADERS(1, false)

        // check data flow for request entity
        network.sendDATA(1, false, ByteString("ping"))
        reqProbe.expectUtf8EncodedString("ping")

        // default settings will schedule a connection and a stream-level window update
        network.expectWindowUpdate()
        network.expectWindowUpdate()

        // check data flow for response entity
        responseEntityProbe.sendNext(ByteString("pong"))
        network.expectDATA(1, false, ByteString("pong"))

        network.fromNet.sendError(new RuntimeException("Connection broke"))

        // now all stream stages should be closed
        reqProbe.expectError().getMessage shouldBe "The HTTP/2 connection was shut down while the request was still ongoing"
        responseEntityProbe.expectCancellation()
      })
    }

    "respect flow-control" should {
      "not exceed connection-level window while sending" in pending
      "not exceed stream-level window while sending" in pending
      "not exceed stream-level window while sending after SETTINGS_INITIAL_WINDOW_SIZE changed" in pending
      "not exceed stream-level window while sending after SETTINGS_INITIAL_WINDOW_SIZE changed when window became negative through setting" in pending

      "reject WINDOW_UPDATE for connection with zero increment with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendWINDOW_UPDATE(0, 0) // illegal
        val (_, errorCode) = network.expectGOAWAY()

        errorCode should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "reject WINDOW_UPDATE for stream with zero increment with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // making sure we don't handle stream 0 and others differently here
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendWINDOW_UPDATE(1, 0) // illegal

        network.expectRST_STREAM(1, ErrorCode.PROTOCOL_ERROR)
      }
      "reject WINDOW_UPDATE for an idle stream with zero increment with connection-level PROTOCOL_ERROR (5.1)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendWINDOW_UPDATE(5, 0)

        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
      }

      "reject WINDOW_UPDATE for connection that would overflow the window with FLOW_CONTROL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // RFC 7540 6.9.1: a sender MUST NOT allow a flow-control window to exceed 2^31-1 octets
        // sent as a raw frame (bypassing network.sendWINDOW_UPDATE) since that helper's own window
        // bookkeeping isn't overflow-safe and isn't what's under test here
        network.sendFrame(WindowUpdateFrame(0, Int.MaxValue)) // connection window starts at InitialWindowSize (65535), this overflows it

        val (_, errorCode) = network.expectGOAWAY()
        errorCode should ===(ErrorCode.FLOW_CONTROL_ERROR)
      }
      "reject WINDOW_UPDATE for stream that would overflow the window with FLOW_CONTROL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // the stream must be in a `Sending` state (i.e. response streaming has started) for the
        // stream-level WINDOW_UPDATE overflow check to be exercised
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        val entityDataOut = TestPublisher.probe[ByteString]()
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
        user.emitResponse(1, response)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        // RFC 7540 6.9.1: a sender MUST NOT allow a flow-control window to exceed 2^31-1 octets
        // sent as a raw frame (bypassing network.sendWINDOW_UPDATE) since that helper's own window
        // bookkeeping isn't overflow-safe and isn't what's under test here
        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue)) // stream window starts at InitialWindowSize (65535), this overflows it

        network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)

        entityDataOut.sendComplete()
      }
      "reject WINDOW_UPDATE for stream that would overflow the window with FLOW_CONTROL_ERROR when received before the response was created" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // the request is fully received (endStream = true) but no response has been emitted yet, so the
        // stream is in `HalfClosedRemoteWaitingForOutgoingStream`, which has no OutStream yet and instead
        // accumulates window increments into `extraInitialWindow` until the response is created
        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        // RFC 7540 6.9.1: a sender MUST NOT allow a flow-control window to exceed 2^31-1 octets.
        // Before the response is created, increments are accumulated into `extraInitialWindow` (starting
        // at 0), so a single Int.MaxValue increment is legal on its own; a second increment on top of it
        // is what overflows the accumulated window.
        // sent as raw frames (bypassing network.sendWINDOW_UPDATE) since that helper's own window
        // bookkeeping isn't overflow-safe and isn't what's under test here
        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue))
        network.sendFrame(WindowUpdateFrame(1, 1))

        network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)
      }
      "reject WINDOW_UPDATE for stream that would overflow the window with FLOW_CONTROL_ERROR while bidirectionally open" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // a response created before the request was fully received puts the stream in `Open` (bidirectional),
        // which has its own `incrementWindow` override distinct from the `Sending` states covered above
        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequestHEADERS(1, request, endStream = false)
        val receivedRequest = user.expectRequest()
        val entityDataIn = ByteStringSinkProbe()
        receivedRequest.entity.dataBytes.runWith(entityDataIn.sink)
        entityDataIn.ensureSubscription()

        val entityDataOut = TestPublisher.probe[ByteString]()
        val response = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
        user.emitResponse(1, response)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))

        // RFC 7540 6.9.1: a sender MUST NOT allow a flow-control window to exceed 2^31-1 octets
        // sent as a raw frame (bypassing network.sendWINDOW_UPDATE) since that helper's own window
        // bookkeeping isn't overflow-safe and isn't what's under test here
        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue)) // stream window starts at InitialWindowSize (65535), this overflows it

        network.expectRST_STREAM(1, ErrorCode.FLOW_CONTROL_ERROR)
        entityDataIn.expectError()
        entityDataOut.sendComplete()
      }
      "fail a complete but unread request entity and cancel the response when a WINDOW_UPDATE overflows the stream window" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val request = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequestHEADERS(1, request, endStream = false)
        val receivedRequest = user.expectRequest()
        network.sendDATA(1, endStream = true, ByteString("abc"))

        val entityDataOut = TestPublisher.probe[ByteString]()
        user.emitResponse(1, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
        network.collectFramesUntil(_.isInstanceOf[HeadersFrame])

        network.sendFrame(WindowUpdateFrame(1, Int.MaxValue))
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, ErrorCode.FLOW_CONTROL_ERROR))
        entityDataOut.expectCancellation()
        ByteStringSinkProbe(receivedRequest.entity.dataBytes).expectError()
      }

      "backpressure incoming frames when outgoing control frame buffer fills" inAssertAllStagesStopped new TestSetup with HandlerFunctionSupport {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withOutgoingControlFrameBufferSize(1))

        network.sendFrame(PingFrame(false, ByteString("abcdefgh")))
        // now one PING ack buffered
        // this one fills the input buffer between the probe and the server
        network.sendFrame(PingFrame(false, ByteString("abcdefgh")))

        // now there should be no new demand
        network.fromNet.pending shouldEqual 0
        network.fromNet.expectNoMessage(100.millis)
      }
    }

    "respect settings" should {
      "initial MAX_FRAME_SIZE" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // no SETTINGS_MAX_FRAME_SIZE above the initial one is advertised, so a larger frame is a connection error
        network.sendFrame(FrameType.DATA, ByteFlag.Zero, 1, ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize + 1)))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.FRAME_SIZE_ERROR)
      }
      "received DATA frame on stream 0 (invalid 6.1)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.DATA, ByteFlag.Zero, 0, ByteString("a"))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "received WINDOW_UPDATE frame with a payload shorter than 4 octets (invalid 6_9)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.WINDOW_UPDATE, ByteFlag.Zero, 0, ByteString.empty)

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.FRAME_SIZE_ERROR)
      }

      "received non-zero length payload Settings with ACK flag (invalid 6.5)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        /*
         Receipt of a SETTINGS frame with the ACK flag set and a length field value other than 0
         MUST be treated as a connection error (Section 5.4.1) of type FRAME_SIZE_ERROR.
         */
        // we ACK the settings with an incorrect ACK (it must not have a payload)
        val ackFlag = new ByteFlag(0x1)
        val illegalPayload = hex"cafe babe"
        network.sendFrame(FrameType.SETTINGS, ackFlag, 0, illegalPayload)

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.FRAME_SIZE_ERROR)
      }
      "received SETTINGS frame with a length other than a multiple of 6 octets (invalid 6_5)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val data = hex"00 00 02 04 00 00 00 00 00"

        network.sendFrame(FrameType.SETTINGS, ByteFlag.Zero, 0, data)

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.FRAME_SIZE_ERROR)
      }

      "reject SETTINGS_MAX_FRAME_SIZE below the allowed minimum with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MinFrameSize - 1)
        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
        network.expectNoBytes(100.millis) // rejected SETTINGS must not be acknowledged
      }
      "reject SETTINGS_MAX_FRAME_SIZE above the allowed maximum with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, Http2Protocol.MaxFrameSize + 1)
        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
        network.expectNoBytes(100.millis) // rejected SETTINGS must not be acknowledged
      }
      "reject SETTINGS_MAX_FRAME_SIZE of 0xFFFFFFFF with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // 0xFFFFFFFF is -1 as a signed Int; it must not reach the send path
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, -1)
        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
        network.expectNoBytes(100.millis) // rejected SETTINGS must not be acknowledged
      }
      "reject SETTINGS_ENABLE_PUSH with a value other than 0 or 1 with PROTOCOL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_ENABLE_PUSH, 2)
        network.expectGOAWAY()._2 should ===(ErrorCode.PROTOCOL_ERROR)
        network.expectNoBytes(100.millis) // rejected SETTINGS must not be acknowledged
      }
      "accept SETTINGS_ENABLE_PUSH of 1 from a client" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_ENABLE_PUSH, 1)
        network.expectSettingsAck()
      }
      "received SETTINGS_MAX_FRAME_SIZE should cause outgoing DATA to be chunked up into at-most-that-size parts " inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val maxSize = Math.pow(2, 15).toInt // 32768, valid value (between 2^14 and 2^24 - 1)
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, maxSize)

        network.expectSettingsAck()

        network.sendWINDOW_UPDATE(0, maxSize * 10) // make sure we can receive such large response, on connection

        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendWINDOW_UPDATE(1, maxSize * 5) // make sure we can receive such large response, on this stream

        val theTooLargeByteString = ByteString("x" * (maxSize * 2))
        val tooLargeEntity = Source.single(theTooLargeByteString)
        val tooLargeResponse = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, tooLargeEntity))
        user.emitResponse(1, tooLargeResponse)

        network.expectHeaderBlock(1, endStream = false)
        // we receive the DATA in 2 parts, since the ByteString does not fit in a single frame
        val d1 = network.expectDATA(1, endStream = false, numBytes = maxSize)
        val d2 = network.expectDATA(1, endStream = true, numBytes = maxSize)
        d1.toList should have length maxSize
        d2.toList should have length maxSize
        (d1 ++ d2) should ===(theTooLargeByteString) // makes sure we received the parts in the right order
      }

      "received SETTINGS_MAX_CONCURRENT_STREAMS should limit the number of streams" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
        network.expectSettingsAck()

        // TODO actually apply the limiting and verify it works
        // This test is not required until supporting PUSH_PROMISE.
      }

      "close the connection with PROTOCOL_ERROR for padded DATA with padding longer than payload" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendFrame(FrameType.DATA, new ByteFlag(0x8), 1, ByteString(10, 1, 2))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "close the connection with PROTOCOL_ERROR for padded HEADERS with padding longer than payload" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.HEADERS, new ByteFlag(0x8), 1, ByteString(10, 1, 2))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }

      "accept padded DATA with padding filling the rest of the payload" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST), endStream = false)
        network.sendFrame(FrameType.DATA, new ByteFlag(0x9), 1, ByteString(2, 0, 0))

        user.expectRequest().entity.toStrict(3.seconds).futureValue.data shouldBe ByteString.empty
      }
      "accept padded DATA with zero padding" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequestHEADERS(1, HttpRequest(HttpMethods.POST, entity = HttpEntity("abc")), endStream = false)
        network.sendFrame(FrameType.DATA, new ByteFlag(0x9), 1, ByteString(0, 'a'.toInt, 'b'.toInt, 'c'.toInt))

        user.expectRequest().entity.toStrict(3.seconds).futureValue.data.utf8String shouldBe "abc"
      }
      "close the connection with PROTOCOL_ERROR for padded DATA with padding one byte longer than the content" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendFrame(FrameType.DATA, new ByteFlag(0x8), 1, ByteString(3, 0, 0))

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "accept padded HEADERS with PRIORITY" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val priority = ByteString(0, 0, 0, 0, 16)
        val padding = ByteString(0, 0, 0)
        // END_STREAM | END_HEADERS | PADDED | PRIORITY
        network.sendFrame(FrameType.HEADERS, new ByteFlag(0x2d), 1, ByteString(padding.size) ++ priority ++ HPackSpecExamples.C41FirstRequestWithHuffman ++ padding)

        user.expectRequest().uri.path.toString shouldBe "/"
      }
      "close the connection with PROTOCOL_ERROR for padded HEADERS with PRIORITY and padding one byte longer than the header block" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val priority = ByteString(0, 0, 0, 0, 16)
        val block = HPackSpecExamples.C41FirstRequestWithHuffman
        network.sendFrame(FrameType.HEADERS, new ByteFlag(0x2d), 1, ByteString(block.size + 1) ++ priority ++ block)

        val (_, error) = network.expectGOAWAY()
        error should ===(ErrorCode.PROTOCOL_ERROR)
      }

      "not limit response streams even when the client send a SETTINGS_MAX_CONCURRENT_STREAMS" inAssertAllStagesStopped new TestSetup(
        Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)
      ) with RequestResponseProbes {
        def openStream(streamId: Int) = network.sendHEADERS(streamId, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        def closeStream(streamId: Int) = user.emitResponse(streamId, HPackSpecExamples.FirstResponse)

        // client set SETTINGS_MAX_CONCURRENT_STREAMS to 1 so an attempt from the server to open more streams
        // should fail. But as long as the outgoing streams are a result of client-initiated communication
        // they should succeed.
        openStream(1)
        openStream(3)
        openStream(5)
        openStream(7)

        user.expectRequest()
        user.expectRequest()
        user.expectRequest()
        user.expectRequest()
        // there are 4 in-flight requests
        network.expectNoBytes(100.millis)

        closeStream(1)
        closeStream(3)
        closeStream(5)
        closeStream(7)
        network.expect[HeadersFrame]().streamId shouldBe (1)
        network.expect[HeadersFrame]().streamId shouldBe (3)
        network.expect[HeadersFrame]().streamId shouldBe (5)
        network.expect[HeadersFrame]().streamId shouldBe (7)
        // the request bodies are still open, the server completes the streams without resetting them
        network.expectNoBytes(100.millis.dilated)
      }

      "received SETTINGS_HEADER_TABLE_SIZE" in new TestSetup with RequestResponseProbes {
        network.sendSETTING(SettingIdentifier.SETTINGS_HEADER_TABLE_SIZE, Math.pow(2, 15).toInt) // 32768, valid value (between 2^14 and 2^24 - 1)

        network.expectSettingsAck() // TODO check that the setting was indeed applied
      }

      "react on invalid SETTINGS_INITIAL_WINDOW_SIZE with FLOW_CONTROL_ERROR" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // valid values are below 2^31 - 1 for int, which actually just means positive
        network.sendSETTING(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, -1)

        val (_, code) = network.expectGOAWAY()
        code should ===(ErrorCode.FLOW_CONTROL_ERROR)
      }
    }

    "enforce settings" should {

      // Bounds on header block processing, see `max-header-block-size`, `max-continuation-frames`
      // and `max-header-list-size`.
      "reject a header block split over more than max-continuation-frames CONTINUATION frames" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxContinuationFrames(2))

        val fragment = ByteString(Array.fill(10)(0.toByte))
        network.sendHEADERS(1, endStream = true, endHeaders = false, fragment)
        network.sendCONTINUATION(1, endHeaders = false, fragment)
        network.sendCONTINUATION(1, endHeaders = false, fragment)
        network.sendCONTINUATION(1, endHeaders = false, fragment) // 3rd CONTINUATION exceeds the limit of 2

        val (_, errorCode) = network.expectGOAWAY(0) // no stream was successfully processed
        errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
      }

      "reject a header block accumulated over CONTINUATION frames that exceeds max-header-block-size" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderBlockSize(50))

        val fragment = ByteString(Array.fill(40)(0.toByte))
        network.sendHEADERS(1, endStream = true, endHeaders = false, fragment)
        network.sendCONTINUATION(1, endHeaders = false, fragment) // 80 bytes accumulated, exceeds the limit of 50

        val (_, errorCode) = network.expectGOAWAY(0) // no stream was successfully processed
        errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
      }

      "reject a single HEADERS frame that exceeds max-header-block-size" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderBlockSize(50))

        network.sendHEADERS(1, endStream = true, endHeaders = true, ByteString(Array.fill(51)(0.toByte)))

        val (_, errorCode) = network.expectGOAWAY(0) // no stream was successfully processed
        errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
      }

      // The HPACK decoder silently skips header fields once the limit is exceeded, so the risk here is
      // that a request is passed on to the application with arbitrary headers missing.
      "reject a header block whose decoded header list exceeds max-header-list-size" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(100))

        network.sendRequestHEADERS(1, HttpRequest(uri = "http://www.example.com/", headers = Vector(RawHeader("x-big", "a" * 100))), endStream = true)

        val (_, errorCode) = network.expectGOAWAY(0) // no stream was successfully processed
        errorCode should ===(ErrorCode.ENHANCE_YOUR_CALM)
      }

      "accept a :path of exactly max-uri-length characters" in new TestSetup with RequestResponseProbes {
        val path = "/" + "a".repeat(maxUriLength - 1)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders(path)))

        user.expectRequest().uri.path.toString should ===(path)
      }

      "respond with 414 to a :path longer than max-uri-length and keep the connection" in new TestSetup with RequestResponseProbes {
        val path = "/" + "a".repeat(maxUriLength)
        network.sendHEADERS(1, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders(path)))

        user.requestIn.request(1) // rejected requests are only processed with downstream demand
        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = false).toMap
        pairs should contain(":status" -> "414")
        network.expectDATA(1, endStream = true, ByteString(s"URI length exceeds the configured limit of $maxUriLength characters"))

        network.sendHEADERS(3, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders("/ok")))
        user.expectRequest().uri.path.toString should ===("/ok")
      }

      "respond with 414 to a rejected :path again when it is referenced from the HPACK dynamic table" in new TestSetup with RequestResponseProbes {
        val path = "/" + "a".repeat(maxUriLength + 1000)
        def expect414(streamId: Int): Unit = {
          val pairs = network.expectDecodedResponseHEADERSPairs(streamId, endStream = false).toMap
          pairs should contain(":status" -> "414")
          network.expectDATA(streamId, endStream = true, ByteString(s"URI length exceeds the configured limit of $maxUriLength characters"))
        }
        user.requestIn.request(2) // rejected requests are only processed with downstream demand

        val first = network.encodeHeaderPairs(requestPseudoHeaders(path))
        network.sendHEADERS(1, endStream = true, endHeaders = true, first)
        expect414(1)

        val second = network.encodeHeaderPairs(requestPseudoHeaders(path))
        second.length should be < 100 // :path is sent as an index into the dynamic table
        network.sendHEADERS(3, endStream = true, endHeaders = true, second)
        expect414(3)

        network.sendHEADERS(5, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders("/ok")))
        user.expectRequest().uri.path.toString should ===("/ok")
      }

      "respond with 414 to a :path longer than max-uri-length split over HEADERS and CONTINUATION frames" in new TestSetup with RequestResponseProbes {
        val path = "/" + "a".repeat(maxUriLength + 1000)
        val block = network.encodeHeaderPairs(requestPseudoHeaders(path))
        block.length should be < settings.http2Settings.maxHeaderBlockSize
        user.requestIn.request(1)

        network.sendHEADERS(1, endStream = true, endHeaders = false, block.take(100))
        network.sendCONTINUATION(1, endHeaders = false, block.slice(100, 700))
        network.sendCONTINUATION(1, endHeaders = true, block.drop(700))

        val pairs = network.expectDecodedResponseHEADERSPairs(streamId = 1, endStream = false).toMap
        pairs should contain(":status" -> "414")
        network.expectDATA(1, endStream = true, ByteString(s"URI length exceeds the configured limit of $maxUriLength characters"))

        network.sendHEADERS(3, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders("/ok")))
        user.expectRequest().uri.path.toString should ===("/ok")
      }

      "reset a rejected request stream with NO_ERROR after the response and return credit for its request data" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
        val path = "/" + "a".repeat(maxUriLength)

        network.sendHEADERS(1, endStream = false, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders(path)))
        network.sendDATAInFrames(1, 60000)
        user.requestIn.request(1) // rejected requests are only processed with downstream demand

        val frames = network.collectFramesUntilRstStream()
        network.statusOf(frames) should ===(Some("414"))
        frames.last should ===(RstStreamFrame(1, ErrorCode.NO_ERROR))
        frames.collect { case WindowUpdateFrame(0, increment) => increment }.sum should be > 0
      }

      "free the stream slot of rejected requests that did not finish sending their body" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(2))
        val path = "/" + "a".repeat(maxUriLength)
        user.requestIn.request(10)

        (0 until 6).foreach { i =>
          val streamId = 1 + i * 2
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders(path)))
          network.sendDATA(streamId, endStream = false, ByteString("abcdef"))
          val frames = network.collectFramesUntilRstStream()
          network.statusOf(frames) should ===(Some("414"))
          frames.last should ===(RstStreamFrame(streamId, ErrorCode.NO_ERROR))
        }

        network.sendHEADERS(13, endStream = true, endHeaders = true, network.encodeHeaderPairs(requestPseudoHeaders("/ok")))
        user.expectRequest().uri.path.toString should ===("/ok")
      }

      "advertise max-header-list-size to the peer" in new TestSetupWithoutHandshake with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxHeaderListSize(4711))

        network.sendBytes(Http2Protocol.ClientConnectionPreface)
        network.expectSETTINGS().settings should contain(Setting(SettingIdentifier.SETTINGS_MAX_HEADER_LIST_SIZE, 4711))
      }

      "reject new substreams when exceeding SETTINGS_MAX_CONCURRENT_STREAMS" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        def maxStreams: Int = 16
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(maxStreams))
        val requestHeaderBlock: ByteString = HPackSpecExamples.C41FirstRequestWithHuffman

        // start as many streams as max concurrent...
        private val streamIds: IndexedSeq[Int] = (0 until maxStreams).map(id => 1 + id * 2)
        streamIds.foreach(streamId =>
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, requestHeaderBlock)
        )

        // while we don't exceed the limit, there's silence on the line
        network.expectNoBytes(100.millis)

        // When we exceed the limit, though...
        val lastValidStreamId = streamIds.max
        val firstInvalidStreamId = lastValidStreamId + 2
        network.sendHEADERS(firstInvalidStreamId, endStream = false, endHeaders = true, requestHeaderBlock)
        network.expectRST_STREAM(firstInvalidStreamId, ErrorCode.REFUSED_STREAM)
      }

      "reject new substreams when exceeding SETTINGS_MAX_CONCURRENT_STREAMS (with closed streams in between)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        def maxStreams: Int = 32
        val requestHeaderBlock: ByteString = HPackSpecExamples.C41FirstRequestWithHuffman
        override def settings = super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(maxStreams))

        // the Seq of stream ids has gaps
        // the skipped values should be represented as automatically-closed streams
        private val streamIds: IndexedSeq[Int] = (0 until maxStreams).map(id => 1 + id * 4)
        streamIds.foreach { streamId =>
          network.sendHEADERS(streamId, endStream = false, endHeaders = true, requestHeaderBlock)
        }

        // while we don't exceed the limit, there's silence on the line
        network.expectNoBytes(100.millis)

        // When we exceed the limit, though...
        val lastValidStreamId = streamIds.max
        val firstInvalidStreamId = lastValidStreamId + 2
        network.sendHEADERS(firstInvalidStreamId, endStream = false, endHeaders = true, requestHeaderBlock)
        network.expectRST_STREAM(firstInvalidStreamId, ErrorCode.REFUSED_STREAM)
      }

    }

    "limit the requests that the route holds when the server resets the stream" should {
      // max-concurrent-streams = 1 and a route that never answers: each stream that frees its slot lets one more request in
      val Streams = 5
      abstract class HeldRouteSetup extends TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(1))
        val upload = HttpRequest(method = HttpMethods.POST, uri = "https://example.com/upload", protocol = HttpProtocols.`HTTP/2.0`)
        def streamId(i: Int): Int = 1 + i * 2
        def uploadHeaders(streamId: Int, contentLength: Option[Long] = None): Unit =
          network.sendHEADERS(streamId, endStream = false, network.headersForRequest(upload) ++ contentLength.map(l => RawHeader("content-length", l.toString)))

        /** Runs `violate` on `Streams` streams one after the other and returns the error code of each server RST_STREAM and how many requests the route got. */
        def runStreams(open: Int => Unit)(violate: Int => Unit): (Seq[ErrorCode], Int) = {
          user.requestIn.request(1000)
          val codes = (0 until Streams).map { i =>
            open(streamId(i))
            violate(streamId(i))
            network.collectFramesUntilRstStream().last match {
              case RstStreamFrame(id, code) =>
                id should ===(streamId(i))
                code
              case other => fail(s"unexpected $other")
            }
          }
          (codes, user.requestIn.receiveWithin(200.millis.dilated).size)
        }
        def overflowWindow(id: Int): Unit = {
          network.sendFrame(WindowUpdateFrame(id, Int.MaxValue))
          network.sendFrame(WindowUpdateFrame(id, 1))
        }
      }

      "refuse new streams while the route holds the request of a stream that WINDOW_UPDATE overflowed" inAssertAllStagesStopped new HeldRouteSetup {
        val (codes, reached) = runStreams(uploadHeaders(_))(overflowWindow)
        codes.head should ===(ErrorCode.FLOW_CONTROL_ERROR)
        codes.tail should ===(Seq.fill(Streams - 1)(ErrorCode.REFUSED_STREAM))
        reached should ===(1)
      }
      "refuse new streams while the route holds a complete request of a stream that WINDOW_UPDATE overflowed" inAssertAllStagesStopped new HeldRouteSetup {
        val (codes, reached) = runStreams(id => network.sendRequestHEADERS(id, upload, endStream = true))(overflowWindow)
        codes.tail should ===(Seq.fill(Streams - 1)(ErrorCode.REFUSED_STREAM))
        reached should ===(1)
      }
      "refuse new streams while the route holds the request of a stream with more DATA than the content-length" inAssertAllStagesStopped new HeldRouteSetup {
        val (codes, reached) = runStreams(uploadHeaders(_, Some(3)))(id => network.sendDATA(id, endStream = false, ByteString("abcd")))
        codes.tail should ===(Seq.fill(Streams - 1)(ErrorCode.REFUSED_STREAM))
        reached should ===(1)
      }
      "refuse new streams while the route holds the request of a stream with more DATA than the stream window" inAssertAllStagesStopped new HeldRouteSetup {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize * 16).withIncomingStreamLevelBufferSize(Http2Protocol.InitialWindowSize))
        val (codes, reached) = runStreams(uploadHeaders(_)) { id =>
          ByteString(new Array[Byte](Http2Protocol.InitialWindowSize + 1)).grouped(Http2Protocol.InitialMaxFrameSize).foreach(c => network.sendFrame(DataFrame(id, endStream = false, c)))
        }
        codes should ===(ErrorCode.FLOW_CONTROL_ERROR +: Seq.fill(Streams - 1)(ErrorCode.REFUSED_STREAM))
        reached should ===(1)
      }

      // One stream whose request the route holds without answering, reset by the server for the given reason.
      abstract class ResetHeldRequest(val errorCode: ErrorCode, val bufferedBytes: Int = 0) extends HeldRouteSetup {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
        val Id = 1
        user.requestIn.request(1000)
        open()
        val heldRequest = user.expectRequest()
        violate()
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(Id, errorCode))
        network.pollForWindowUpdates(100.millis.dilated)

        def open(): Unit
        def violate(): Unit
        def expectEntityCause(): Unit

        def expectSlotHeld(streamId: Int): Unit = {
          network.sendRequestHEADERS(streamId, upload, endStream = true)
          network.collectFramesUntilRstStream().last should ===(RstStreamFrame(streamId, ErrorCode.REFUSED_STREAM))
          user.requestIn.expectNoMessage(100.millis.dilated)
        }
        def expectSlotReleased(streamId: Int): Unit = {
          network.sendRequestHEADERS(streamId, upload, endStream = true)
          user.expectRequest()
          user.emitResponse(streamId, HttpResponse(StatusCodes.OK))
          network.expectDecodedResponseHEADERSPairs(streamId)
        }
        def failedEntityCause(): Throwable = {
          val entityIn = ByteStringSinkProbe()
          heldRequest.entity.dataBytes.runWith(entityIn.sink)
          entityIn.request(1)
          entityIn.expectError()
        }
      }
      class OverflowWithOpenBody extends ResetHeldRequest(ErrorCode.FLOW_CONTROL_ERROR, bufferedBytes = 60000) {
        def open(): Unit = { uploadHeaders(Id); network.sendDATAInFrames(Id, bufferedBytes) }
        def violate(): Unit = overflowWindow(Id)
        def expectEntityCause(): Unit = failedEntityCause() should be theSameInstanceAs Http2StreamHandling.WindowOverflowException
      }
      class LengthMismatch extends ResetHeldRequest(ErrorCode.PROTOCOL_ERROR, bufferedBytes = 60000) {
        def open(): Unit = { uploadHeaders(Id, Some(bufferedBytes.toLong)); network.sendDATAInFrames(Id, bufferedBytes) }
        def violate(): Unit = network.sendDATA(Id, endStream = false, ByteString("x"))
        def expectEntityCause(): Unit = {
          val error = failedEntityCause()
          error.getMessage should include(s"more than the content-length of $bufferedBytes bytes")
          error shouldBe a[Http2Compliance.Http2ProtocolStreamException]
        }
      }
      class ShortLength extends ResetHeldRequest(ErrorCode.PROTOCOL_ERROR, bufferedBytes = 60000) {
        def open(): Unit = { uploadHeaders(Id, Some(bufferedBytes + 10L)); network.sendDATAInFrames(Id, bufferedBytes) }
        def violate(): Unit = network.sendDATA(Id, endStream = true, ByteString("x"))
        def expectEntityCause(): Unit = {
          val error = failedEntityCause()
          error.getMessage should include(s"fewer than the content-length of ${bufferedBytes + 10} bytes")
          error shouldBe a[Http2Compliance.Http2ProtocolStreamException]
        }
      }
      class OverflowWithCompleteRequest extends ResetHeldRequest(ErrorCode.FLOW_CONTROL_ERROR) {
        def open(): Unit = network.sendRequestHEADERS(Id, upload, endStream = true)
        def violate(): Unit = overflowWindow(Id)
        def expectEntityCause(): Unit = ()
      }
      class ZeroIncrementWithOpenBody extends ResetHeldRequest(ErrorCode.PROTOCOL_ERROR, bufferedBytes = 60000) {
        def open(): Unit = { uploadHeaders(Id); network.sendDATAInFrames(Id, bufferedBytes) }
        def violate(): Unit = network.sendWINDOW_UPDATE(Id, 0)
        def expectEntityCause(): Unit = failedEntityCause() should be theSameInstanceAs Http2StreamHandling.InvalidWindowUpdateException
      }
      class DataAfterBufferedBody extends ResetHeldRequest(ErrorCode.STREAM_CLOSED, bufferedBytes = 60000) {
        def open(): Unit = {
          uploadHeaders(Id)
          network.sendDATAInFrames(Id, bufferedBytes)
          network.sendDATA(Id, endStream = true, ByteString.empty)
        }
        def violate(): Unit = network.sendDATA(Id, endStream = false, ByteString("x"))
        def expectEntityCause(): Unit = failedEntityCause() should be theSameInstanceAs Http2StreamHandling.StreamClosedException
      }
      class ZeroIncrementWithCompleteRequest extends ResetHeldRequest(ErrorCode.PROTOCOL_ERROR) {
        def open(): Unit = network.sendRequestHEADERS(Id, upload, endStream = true)
        def violate(): Unit = network.sendWINDOW_UPDATE(Id, 0)
        def expectEntityCause(): Unit = ()
      }
      class DataAfterCompleteRequest extends ResetHeldRequest(ErrorCode.STREAM_CLOSED) {
        def open(): Unit = network.sendRequestHEADERS(Id, upload, endStream = true)
        def violate(): Unit = network.sendDATA(Id, endStream = false, ByteString("x"))
        def expectEntityCause(): Unit = ()
      }
      class HeadersAfterCompleteRequest extends ResetHeldRequest(ErrorCode.STREAM_CLOSED) {
        def open(): Unit = network.sendRequestHEADERS(Id, upload, endStream = true)
        def violate(): Unit = network.sendHEADERS(Id, endStream = true, Seq(RawHeader("grpc-status", "0")))
        def expectEntityCause(): Unit = ()
      }
      val resetCases: Seq[(String, () => ResetHeldRequest)] = Seq(
        "WINDOW_UPDATE overflowed a stream with an open request body" -> (() => new OverflowWithOpenBody),
        "the DATA exceeded the content-length" -> (() => new LengthMismatch),
        "the request ended with less DATA than the content-length" -> (() => new ShortLength),
        "WINDOW_UPDATE overflowed a stream with a complete request" -> (() => new OverflowWithCompleteRequest),
        "a zero WINDOW_UPDATE on a stream with an open request body" -> (() => new ZeroIncrementWithOpenBody),
        "a zero WINDOW_UPDATE on a stream with a complete request" -> (() => new ZeroIncrementWithCompleteRequest),
        "DATA after the end of a buffered request body" -> (() => new DataAfterBufferedBody),
        "DATA after the end of a complete request" -> (() => new DataAfterCompleteRequest),
        "HEADERS after the end of a complete request" -> (() => new HeadersAfterCompleteRequest))
      resetCases.foreach {
        case (reason, setup) =>
          s"drop the response and free the slot when the route answers after $reason" inAssertAllStagesStopped {
            val t = setup()
            import t._
            expectSlotHeld(3)
            user.emitResponse(Id, HttpResponse(StatusCodes.OK))
            network.expectNoFramesExceptWindowUpdates()
            expectSlotReleased(5)
            t
          }
          s"cancel a streamed response and free the slot when the route answers after $reason" inAssertAllStagesStopped {
            val t = setup()
            import t._
            val entityDataOut = TestPublisher.probe[ByteString]()
            user.emitResponse(Id, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut))))
            entityDataOut.expectCancellation()
            network.expectNoFramesExceptWindowUpdates()
            expectSlotReleased(5)
            t
          }
          s"complete a graceful shutdown only after the route answers following $reason" inAssertAllStagesStopped {
            val t = setup()
            import t._
            val terminated = serverTerminator.terminate(1.minute)
            network.expectGOAWAY(Int.MaxValue)
            network.expectGOAWAY(1)
            network.expectNoFramesExceptWindowUpdates()
            terminated.isCompleted should ===(false)
            user.emitResponse(Id, HttpResponse(StatusCodes.OK))
            network.expectComplete()
            terminated.futureValue
            t
          }
          s"ignore DATA, WINDOW_UPDATE, HEADERS and RST_STREAM and keep the slot after $reason" inAssertAllStagesStopped {
            val t = setup()
            import t._
            network.sendDataInFlight(Id, 3 * Http2Protocol.InitialWindowSize) // needs the connection window to be credited
            network.sendWINDOW_UPDATE(Id, 1000)
            network.sendHEADERS(Id, endStream = false, Seq(RawHeader("grpc-status", "0")))
            network.sendHEADERS(Id, endStream = true, Seq(RawHeader("grpc-status", "0")))
            network.sendRST_STREAM(Id, ErrorCode.CANCEL)
            network.expectNoFramesExceptWindowUpdates()
            expectSlotHeld(3)
            t
          }
      }
      "fail the request entity with the window overflow cause" inAssertAllStagesStopped new OverflowWithOpenBody {
        expectEntityCause()
        network.expectNoFramesExceptWindowUpdates()
        expectSlotHeld(3)
      }
      "fail the request entity with the zero WINDOW_UPDATE cause" inAssertAllStagesStopped new ZeroIncrementWithOpenBody {
        expectEntityCause()
        network.expectNoFramesExceptWindowUpdates()
        expectSlotHeld(3)
      }
      "fail the request entity with the cause of DATA after the end of the body" inAssertAllStagesStopped new DataAfterBufferedBody {
        expectEntityCause()
        network.expectNoFramesExceptWindowUpdates()
        expectSlotHeld(3)
      }
      "fail the request entity with the content-length cause" inAssertAllStagesStopped new LengthMismatch {
        expectEntityCause()
        network.expectNoFramesExceptWindowUpdates()
        expectSlotHeld(3)
      }
      "fail the request entity with the short content-length cause" inAssertAllStagesStopped new ShortLength {
        expectEntityCause()
        network.expectNoFramesExceptWindowUpdates()
        expectSlotHeld(3)
      }
      Seq[(String, Throwable => Boolean, ErrorCode)](
        ("WINDOW_UPDATE overflow", _ eq Http2StreamHandling.WindowOverflowException, ErrorCode.FLOW_CONTROL_ERROR),
        ("content-length mismatch", _.isInstanceOf[Http2Compliance.Http2ProtocolStreamException], ErrorCode.PROTOCOL_ERROR)).foreach {
          case (reason, isExpected, code) =>
            s"fail the entity of a reader that already subscribed on a $reason" inAssertAllStagesStopped new HeldRouteSetup {
              user.requestIn.request(1000)
              uploadHeaders(1, if (code == ErrorCode.PROTOCOL_ERROR) Some(3L) else None)
              val req = user.expectRequest()
              val entityIn = ByteStringSinkProbe(req.entity.dataBytes)
              network.sendDATA(1, endStream = false, ByteString("abc"))
              entityIn.expectUtf8EncodedString("abc")
              entityIn.request(1)
              if (code == ErrorCode.PROTOCOL_ERROR) network.sendDATA(1, endStream = false, ByteString("d")) else overflowWindow(1)
              network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, code))
              isExpected(entityIn.expectError()) should ===(true)
              user.emitResponse(1, HttpResponse(StatusCodes.OK))
              network.expectNoFramesExceptWindowUpdates()
            }
        }
      "answer DATA that overruns the connection window after the reset with GOAWAY" inAssertAllStagesStopped new HeldRouteSetup {
        override def settings: ServerSettings =
          super.settings.mapHttp2Settings(_.withMaxConcurrentStreams(2).withIncomingConnectionLevelBufferSize(Http2Protocol.InitialWindowSize))
        user.requestIn.request(1000)
        network.sendRequestHEADERS(1, upload, endStream = true)
        user.expectRequest()
        // stream 3 keeps data buffered, so the connection window of the server is not credited back
        uploadHeaders(3)
        user.expectRequest()
        network.sendDATAInFrames(3, 40000)
        overflowWindow(1)
        network.collectFramesUntilRstStream().last should ===(RstStreamFrame(1, ErrorCode.FLOW_CONTROL_ERROR))
        (1 to 2).foreach(_ => network.sendFrame(DataFrame(1, endStream = false, ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize)))))
        network.expectGOAWAY()._2 should ===(ErrorCode.FLOW_CONTROL_ERROR)
      }
      Seq[(String, () => ResetHeldRequest)](
        "WINDOW_UPDATE overflowed the stream window" -> (() => new OverflowWithOpenBody),
        "the DATA exceeded the content-length" -> (() => new LengthMismatch),
        "a zero WINDOW_UPDATE arrived" -> (() => new ZeroIncrementWithOpenBody),
        "DATA arrived after the end of the body" -> (() => new DataAfterBufferedBody)).foreach {
          case (reason, setup) =>
            s"return the credit of the buffered request data once when $reason" inAssertAllStagesStopped {
              val t = setup()
              import t._
              network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
              user.emitResponse(Id, HttpResponse(StatusCodes.OK))
              network.expectNoFramesExceptWindowUpdates()
              network.remainingWindowForIncomingDataOnConnection should ===(Http2Protocol.InitialWindowSize)
              expectSlotReleased(3)
              t
            }
        }
    }

    "support low-level features" should {
      "respond to PING frames (spec 6_7)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.PING, new ByteFlag(0x0), 0, ByteString("data1234")) // ping frame data must be of size 8

        val (flag, payload) = network.expectFrameFlagsAndPayload(FrameType.PING, 0) // must be on stream 0
        flag should ===(new ByteFlag(0x1)) // a PING response
        payload should ===(ByteString("data1234"))
      }
      "NOT respond to PING ACK frames (spec 6_7)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val AckFlag = new ByteFlag(0x1)
        network.sendFrame(FrameType.PING, AckFlag, 0, ConfigurablePing.Ping.data) // other ack payload than this causes GOAWAY

        network.expectNoBytes(100.millis)
      }
      "respond to invalid (not 0x0 streamId) PING with GOAWAY PROTOCOL_ERROR (spec 6_7)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val invalidIdForPing = 1
        network.sendFrame(FrameType.PING, ByteFlag.Zero, invalidIdForPing, ByteString("abcd1234"))

        val (_, errorCode) = network.expectGOAWAY()
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)
      }
      "respond to invalid (length smaller than 8) with GOAWAY FRAME_SIZE_ERROR (spec 6_7)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.PING, ByteFlag.Zero, 0x0, ByteString("abcd123"))

        val (_, errorCode) = network.expectGOAWAY()
        errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
      }
      "respond to invalid (length larger than 8) with GOAWAY FRAME_SIZE_ERROR (spec 6_7)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendFrame(FrameType.PING, ByteFlag.Zero, 0x0, ByteString("abcd12345"))

        val (_, errorCode) = network.expectGOAWAY()
        errorCode should ===(ErrorCode.FRAME_SIZE_ERROR)
      }
      "respond to PING frames giving precedence over any other kind pending frame" in pending
      "acknowledge SETTINGS frames" in pending
    }

    "respect the substream state machine" should {
      abstract class SimpleRequestResponseRoundtripSetup extends TestSetup with RequestResponseProbes

      "reject other frame than HEADERS/PUSH_PROMISE in idle state with connection-level PROTOCOL_ERROR (5.1)" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        network.sendDATA(9, endStream = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectGOAWAY()
      }
      "reject incoming frames on already half-closed substream" in pending

      "reject even-numbered client-initiated substreams" in pending /* new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(2, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectGOAWAY()
        // after GOAWAY we expect graceful completion after x amount of time
        // TODO: completion logic, wait?!
        expectGracefulCompletion()
      }
      */

      "reject all other frames while waiting for CONTINUATION frames" in pending

      "accept trailing request HEADERS" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = true, Seq(RawHeader("grpc-status", "0")))

        // On the server side we read the entity as bytes, so the trailing headers are not available.
        user.expectRequest()
      }

      "reject HEADERS for already closed streams" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectRST_STREAM(1, ErrorCode.STREAM_CLOSED)
      }

      "reject mid-stream HEADERS with endStream = false" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = false, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectGOAWAY()
      }

      "reject substream creation for streams invalidated by skipped substream IDs" inAssertAllStagesStopped new SimpleRequestResponseRoundtripSetup {
        network.sendHEADERS(9, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.sendHEADERS(1, endStream = true, endHeaders = true, HPackSpecExamples.C41FirstRequestWithHuffman)
        network.expectGOAWAY()
      }
    }

    "expose synthetic headers" should {
      "expose Remote-Address" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {

        lazy val theAddress = "127.0.0.1"
        lazy val thePort = 1337
        override def modifyServer(server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
          BidiFlow.fromGraph(server.withAttributes(
            HttpAttributes.remoteAddress(new InetSocketAddress(theAddress, thePort))
          ))

        val target = Uri("http://www.example.com/")
        network.sendRequest(1, HttpRequest(uri = target))
        user.requestIn.ensureSubscription()

        val request = user.expectRequestRaw()
        @nowarn("msg=deprecated")
        val remoteAddressHeader = request.header[headers.`Remote-Address`].get
        remoteAddressHeader.address.getAddress.get().toString shouldBe ("/" + theAddress)
        remoteAddressHeader.address.getPort shouldBe thePort
      }

      "expose Tls-Session-Info" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings =
          super.settings.withParserSettings(super.settings.parserSettings.withIncludeTlsSessionInfoHeader(true))

        lazy val expectedSession = SSLContext.getDefault.createSSLEngine.getSession
        override def modifyServer(server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) =
          BidiFlow.fromGraph(server.withAttributes(
            HttpAttributes.tlsSessionInfo(expectedSession)
          ))

        val target = Uri("http://www.example.com/")
        network.sendRequest(1, HttpRequest(uri = target))
        user.requestIn.ensureSubscription()

        val request = user.expectRequestRaw()
        val tlsSessionInfoHeader = request.header[headers.`Tls-Session-Info`].get
        tlsSessionInfoHeader.session shouldBe expectedSession
      }
    }

    "must not swallow errors / warnings" in pending

    "support for configurable pings" should {
      "send pings when there is an active but slow stream to server" in StreamTestKit.assertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
        }

        network.sendRequestHEADERS(1, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`), endStream = false)
        user.expectRequest()

        network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but client counts from emitting last frame, so it's not really 500ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)

        network.toNet.cancel()
      })

      "send pings when there is an active but slow stream from server" in StreamTestKit.assertAllStagesStopped(new TestSetup with RequestResponseProbes {

        override def settings: ServerSettings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(500.millis))
        }

        val theRequest = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`)
        network.sendRequest(1, theRequest)
        user.expectRequest() shouldBe theRequest

        val responseStream = TestPublisher.probe[ByteString]()
        val response1 = HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(responseStream)))
        user.emitResponse(1, response1)
        network.expectDecodedHEADERS(streamId = 1, endStream = false) shouldBe response1.withEntity(HttpEntity.Empty.withContentType(ContentTypes.`application/octet-stream`))
        network.expectNoBytes(250.millis) // no data for 500ms interval should trigger ping (but client counts from emitting last frame, so it's not really 500ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)

        network.toNet.cancel()
      })

      "send GOAWAY when ping times out" in StreamTestKit.assertAllStagesStopped(new TestSetup with RequestResponseProbes {
        override def settings: ServerSettings = {
          val default = super.settings
          default.withHttp2Settings(default.http2Settings.withPingInterval(800.millis).withPingTimeout(400.millis))
        }

        network.sendRequestHEADERS(1, HttpRequest(protocol = HttpProtocols.`HTTP/2.0`), endStream = false)
        user.expectRequest()

        network.expectNoBytes(400.millis) // no data for 800ms interval should trigger ping (but client counts from emitting last frame, so it's not really 800ms here)
        network.expectFrame(FrameType.PING, ByteFlag.Zero, 0, ConfigurablePing.Ping.data)
        network.expectNoBytes(200.millis) // timeout is 400ms from client emitting ping, (so not really 400ms here)
        val (_, errorCode) = network.expectGOAWAY(1)
        errorCode should ===(ErrorCode.PROTOCOL_ERROR)

        // FIXME should also verify close of connection, but it isn't implemented yet
        network.toNet.cancel()
      })

    }
    "support graceful shutdown" should {
      "immediately shutdown when no requests are pending" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: signal shutdown intent (RFC 7540 §6.8)
        network.expectGOAWAY() // second GOAWAY: confirm last stream ID (0 — no streams processed)
        network.expectComplete()
        terminated.futureValue
      }
      "close after current requests have been processed (while request data was outstanding)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
        val req = user.expectRequest()
        val p = ByteStringSinkProbe(req.entity.dataBytes)
        network.sendDATA(1, endStream = false, ByteString("abc"))
        p.expectUtf8EncodedString("abc")

        // now terminate
        val terminated = serverTerminator.terminate(1.minute)
        network.expectWindowUpdate()
        network.expectWindowUpdate()
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: signal shutdown intent
        network.sendDATA(1, endStream = true, ByteString("def"))
        p.expectUtf8EncodedString("def")
        p.expectComplete()

        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        network.expectGOAWAY(1) // second GOAWAY: confirm last stream ID after grace period
        network.expectComplete()
        terminated.futureValue
      }
      "close after current requests have been processed (when response was outstanding)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()
        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: signal shutdown intent
        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        network.expectGOAWAY(1) // second GOAWAY: confirm last stream ID after grace period
        network.expectComplete()
        terminated.futureValue
      }
      "close after current requests have been processed (while response data was outstanding)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        val dataStream = TestPublisher.probe[ByteString]()
        user.emitResponse(1, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(dataStream))))
        network.expectDecodedHEADERS(1, endStream = false)
        dataStream.sendNext(ByteString("abc"))
        network.expectDATA(1, endStream = false, ByteString("abc"))

        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: signal shutdown intent
        dataStream.sendNext(ByteString("def"))
        network.expectDATA(1, endStream = false, ByteString("def"))
        dataStream.sendComplete()
        network.expectDATA(1, endStream = true, ByteString.empty)

        network.expectGOAWAY(1) // second GOAWAY: confirm last stream ID after grace period
        network.expectComplete()
        terminated.futureValue
      }
      "refuse streams arriving after the second GOAWAY" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // Stream 1 is started before terminate() so it keeps the connection alive past the
        // second GOAWAY, giving us a window to test that a later stream is refused.
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: lastIdBeforeTermination = Int.MaxValue

        // Wait for the grace period (10ms class default) to elapse.  Stream 1 is still active
        // so the stage stays open: completeIfDone is gated by noMoreOutgoingStreams.
        network.expectGOAWAY(1) // second GOAWAY: lastIdBeforeTermination = 1

        // Stream 3 arrives after the second GOAWAY: id 3 > lastIdBeforeTermination 1 → refused.
        network.sendRequest(3, HttpRequest())
        network.expectRST_STREAM(3, ErrorCode.REFUSED_STREAM)

        // Finish stream 1 to allow the connection to close gracefully.
        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        network.expectComplete()
        terminated.futureValue
      }
      "not answer RST_STREAM above the last stream id with RST_STREAM" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue)
        network.expectGOAWAY(1)

        network.sendRST_STREAM(3, ErrorCode.CANCEL)
        network.expectNoBytes(100.millis.dilated)

        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        network.expectComplete()
        terminated.futureValue
      }
      "finally close after deadline" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        // Deadline (5ms) fires before the grace period (10ms class default), so CompletionTimeout
        // cancels the GoAwayGracePeriod timer — only the first GOAWAY is sent.
        val terminated = serverTerminator.terminate(5.millis)
        network.expectGOAWAY() // only first GOAWAY (Int.MaxValue); no second GOAWAY

        network.expectComplete()
        terminated.futureValue
      }
      "finally close after deadline (while closing request stream)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequestHEADERS(1, HttpRequest(), endStream = false)
        val req = user.expectRequest()
        val p = ByteStringSinkProbe(req.entity.dataBytes)
        network.sendDATA(1, endStream = false, ByteString("abc"))
        p.expectUtf8EncodedString("abc")

        // Deadline (5ms) fires before the grace period — only the first GOAWAY is sent.
        val terminated = serverTerminator.terminate(5.millis)
        network.expectWindowUpdate()
        network.expectWindowUpdate()
        network.expectGOAWAY() // only first GOAWAY (Int.MaxValue); no second GOAWAY

        network.expectComplete()
        p.expectError()
        terminated.futureValue
      }
      "finally close after deadline (while cancelling response stream)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        val dataStream = TestPublisher.probe[ByteString]()
        user.emitResponse(1, HttpResponse(entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(dataStream))))
        network.expectDecodedHEADERS(1, endStream = false)
        dataStream.sendNext(ByteString("abc"))
        network.expectDATA(1, endStream = false, ByteString("abc"))

        // Deadline (5ms) fires before the grace period — only the first GOAWAY is sent.
        val terminated = serverTerminator.terminate(5.millis)
        network.expectGOAWAY() // only first GOAWAY (Int.MaxValue); no second GOAWAY

        network.expectComplete()
        dataStream.expectCancellation()
        terminated.futureValue
      }

      // -----------------------------------------------------------------------
      // Double-GOAWAY grace period tests (RFC 7540 §6.8)
      // -----------------------------------------------------------------------

      "send first GOAWAY with Int.MaxValue then a second with the actual last stream ID" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        // Stream 1 is processed before terminate() so the second GOAWAY must lock in lastStreamId = 1.
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        val terminated = serverTerminator.terminate(1.minute)

        // First GOAWAY: per RFC 7540 §6.8 the sender uses last-stream-id = 2^31-1 to signal
        // graceful-shutdown intent while still accepting streams already in flight.
        val (firstLastId, firstCode) = network.expectGOAWAY(Int.MaxValue)
        firstLastId shouldBe Int.MaxValue
        firstCode shouldBe ErrorCode.NO_ERROR

        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)

        // Second GOAWAY: after the grace period the server confirms the highest stream it
        // actually processed, allowing the client to safely retry anything above that.
        val (secondLastId, secondCode) = network.expectGOAWAY(1)
        secondLastId shouldBe 1
        secondCode shouldBe ErrorCode.NO_ERROR

        network.expectComplete()
        terminated.futureValue
      }

      "accept streams arriving during the grace period (before second GOAWAY)" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        val terminated = serverTerminator.terminate(1.minute)
        network.expectGOAWAY(Int.MaxValue) // first GOAWAY: lastIdBeforeTermination = Int.MaxValue

        // Stream 3 arrives while the grace period is still in progress.  Because
        // lastIdBeforeTermination == Int.MaxValue the server must dispatch it, not refuse it.
        network.sendRequest(1, HttpRequest())
        user.expectRequest()
        network.sendRequest(3, HttpRequest())
        user.expectRequest()

        user.emitResponse(1, HttpResponse())
        network.expectDecodedHEADERS(1)
        user.emitResponse(3, HttpResponse())
        network.expectDecodedHEADERS(3)

        // After the grace period the second GOAWAY locks in lastStreamId = 3.
        network.expectGOAWAY(3)
        network.expectComplete()
        terminated.futureValue
      }

      "skip second GOAWAY when the connection is already closed before the grace period fires" inAssertAllStagesStopped new TestSetup with RequestResponseProbes {
        network.sendRequest(1, HttpRequest())
        user.expectRequest()

        // Deadline (5ms) is shorter than the class-level grace period (10ms), so
        // CompletionTimeout fires first and closes the stage.  The GoAwayGracePeriod timer is
        // cancelled along with the stage, so no second GOAWAY is produced.
        val terminated = serverTerminator.terminate(5.millis)
        network.expectGOAWAY() // only the first GOAWAY (Int.MaxValue)

        // Connection is closed by the deadline — no second GOAWAY frame arrives.
        network.expectComplete()
        terminated.futureValue
      }
    }

    "not allow high a frequency of resets for one connection" in StreamTestKit.assertAllStagesStopped(new TestSetup {

      override def settings: ServerSettings = super.settings.withHttp2Settings(super.settings.http2Settings.withMaxResets(100).withMaxResetsInterval(2.seconds))

      // covers CVE-2024-44487 with a rapid sequence of RSTs
      override def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed] = Flow[HttpRequest].buffer(1000, OverflowStrategy.backpressure).mapAsync(300) { req =>
        // never actually reached since rst is in headers
        req.entity.discardBytes()
        Future.successful(HttpResponse(entity = "Ok").withAttributes(req.attributes))
      }

      network.toNet.request(100000L)
      val request = HttpRequest(protocol = HttpProtocols.`HTTP/2.0`, uri = "/foo")
      val error = intercept[AssertionError] {
        for (streamId <- 1 to 300 by 2) {
          network.sendBytes(
            FrameRenderer.render(HeadersFrame(streamId, true, true, network.encodeRequestHeaders(request), None))
              ++ FrameRenderer.render(RstStreamFrame(streamId, ErrorCode.CANCEL))
          )
        }
      }
      error.getMessage should include("Too many RST frames per second for this connection.")
      network.toNet.cancel()
    })
  }

  implicit class InWithStoppedStages(name: String) {
    def inAssertAllStagesStopped(runTest: => TestSetup) =
      name in StreamTestKit.assertAllStagesStopped {
        val setup = runTest

        // force connection to shutdown (in case it is an invalid state)
        setup.network.fromNet.sendError(new RuntimeException)
        setup.network.toNet.cancel()

        // and then assert that all stages, substreams in particular, are stopped
      }
  }

  protected /* To make ByteFlag warnings go away */ abstract class TestSetupWithoutHandshake {
    implicit def ec: ExecutionContext = system.dispatcher

    private val framesOut: Http2FrameProbe = Http2FrameProbe()
    private val toNet = framesOut.plainDataProbe
    private val fromNet = TestPublisher.probe[ByteString]()

    def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed]

    def maxUriLength: Int = settings.parserSettings.maxUriLength

    // hook to modify server, for example add attributes
    def modifyServer(server: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator]) = server

    // hook to modify server settings
    def settings: ServerSettings = ServerSettings(system).withServerHeader(None)

    final def theServer: BidiFlow[HttpResponse, ByteString, ByteString, HttpRequest, ServerTerminator] =
      modifyServer(Http2Blueprint.serverStack(settings, system.log, telemetry = NoOpTelemetry, dateHeaderRendering = Http().dateHeaderRendering))
        .atop(LogByteStringTools.logByteStringBidi("network-plain-text").addAttributes(Attributes(LogLevels(Logging.DebugLevel, Logging.DebugLevel, Logging.DebugLevel))))

    val serverTerminator =
      handlerFlow
        .joinMat(theServer)(Keep.right)
        .join(Flow.fromSinkAndSource(toNet.sink, Source.fromPublisher(fromNet)))
        .withAttributes(Attributes.inputBuffer(1, 1))
        .run()

    val network = new NetworkSide(fromNet, toNet, framesOut)
  }

  def requestPseudoHeaders(path: String): Seq[(String, String)] =
    Seq(":method" -> "GET", ":scheme" -> "https", ":authority" -> "localhost:8000", ":path" -> path)

  class NetworkSide(val fromNet: Probe[ByteString], val toNet: ByteStringSinkProbe, val framesOut: Http2FrameProbe) extends WindowTracking with Http2FrameHpackSupport {
    override def frameProbeDelegate = framesOut

    private[http2] def statusOf(frames: Seq[FrameEvent]): Option[String] =
      frames.collectFirst { case h: HeadersFrame => decodeHeaders(h.headerBlockFragment).toMap.get(":status") }.flatten

    def sendBytes(bytes: ByteString): Unit = fromNet.sendNext(bytes)

    /** Sends DATA of a stream that the server has reset already: not counted against the stream window, but against the connection window. */
    def sendDataInFlight(streamId: Int, length: Int): Unit = {
      var sent = 0
      while (sent < length) {
        if (remainingWindowForIncomingDataOnConnection < Http2Protocol.InitialMaxFrameSize) pollForWindowUpdates(200.millis)
        val chunk = (length - sent) min Http2Protocol.InitialMaxFrameSize min remainingWindowForIncomingDataOnConnection
        assert(chunk > 0, "The connection window was not credited")
        updateWindowForIncomingDataOnConnection(_ - chunk)
        sendFrame(DataFrame(streamId, endStream = false, ByteString(new Array[Byte](chunk))))
        sent += chunk
      }
    }
  }

  /** Basic TestSetup that has already passed the exchange of the connection preface */
  abstract class TestSetup(initialClientSettings: Setting*) extends TestSetupWithoutHandshake {
    network.sendBytes(Http2Protocol.ClientConnectionPreface)
    network.expectSETTINGS()

    network.sendFrame(SettingsFrame(immutable.Seq.empty ++ initialClientSettings))
    network.expectSettingsAck()
  }

  /** Provides the user handler flow as `requestIn` and `responseOut` probes for manual stream interaction */
  trait RequestResponseProbes extends TestSetupWithoutHandshake {
    private lazy val requestIn = TestSubscriber.probe[HttpRequest]()
    private lazy val responseOut = TestPublisher.probe[HttpResponse]()

    def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed] =
      Flow.fromSinkAndSource(Sink.fromSubscriber(requestIn), Source.fromPublisher(responseOut))

    lazy val user = new UserSide(requestIn, responseOut)

    def expectGracefulCompletion(): Unit = {
      network.toNet.expectComplete()
      user.requestIn.expectComplete()
    }
  }

  class UserSide(val requestIn: TestSubscriber.Probe[HttpRequest], val responseOut: TestPublisher.Probe[HttpResponse]) {
    def expectRequest(): HttpRequest = requestIn.requestNext().removeAttribute(Http2.streamId)
    def expectRequestRaw(): HttpRequest = requestIn.requestNext() // TODO, make it so that internal headers are not listed in `headers` etc?
    def emitResponse(streamId: Int, response: HttpResponse): Unit =
      responseOut.sendNext(response.addAttribute(Http2.streamId, streamId))

  }

  /** Provides the user handler flow as a handler function */
  trait HandlerFunctionSupport extends TestSetupWithoutHandshake {
    def parallelism: Int = 2
    def handler: HttpRequest => Future[HttpResponse] =
      _ => Future.successful(HttpResponse())

    def handlerFlow: Flow[HttpRequest, HttpResponse, NotUsed] =
      Http2Blueprint.handleWithStreamIdHeader(parallelism)(handler)
  }

  /** For tests where it is not relevant when window updates are sent */
  final def nextFrameTypeAfterWindowUpdates(network: Http2FrameProbe): FrameType = {
    val header = network.expectFrameHeader()
    network.expectBytes(header.payloadLength)
    if (header.frameType == FrameType.WINDOW_UPDATE) nextFrameTypeAfterWindowUpdates(network) else header.frameType
  }

  def bytes(num: Int, byte: Byte): ByteString = ByteString(Array.fill[Byte](num)(byte))
}
