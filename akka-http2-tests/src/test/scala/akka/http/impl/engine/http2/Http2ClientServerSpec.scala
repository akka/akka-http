/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.engine.HttpIdleTimeoutException
import akka.http.impl.engine.ws.ByteStringSinkProbe
import akka.http.impl.util.{ AkkaSpecWithMaterializer, ExampleHttpContexts }
import akka.http.scaladsl.model.{ AttributeKey, AttributeKeys, ContentTypes, HttpEntity, HttpHeader, HttpMethod, HttpMethods, HttpProtocols, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCode, StatusCodes, Trailer, Uri, headers }
import akka.http.scaladsl.model.headers.HttpEncodings
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.http.scaladsl.unmarshalling.Unmarshal
import akka.http.scaladsl.Http
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.StreamTcpException
import akka.stream.scaladsl.{ Sink, Source }
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.testkit.TestProbe
import akka.util.ByteString
import org.scalatest.concurrent.ScalaFutures

import scala.collection.immutable
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }

class Http2ClientServerSpec extends AkkaSpecWithMaterializer(
  """akka.http.server.remote-address-header = on
     akka.http.server.http2.log-frames = on
     akka.http.server.log-unencrypted-network-bytes = 100
     akka.http.server.enable-http2 = on
     akka.http.client.http2.log-frames = on
     akka.http.client.log-unencrypted-network-bytes = 100
     akka.actor.serialize-messages = false
  """) with ScalaFutures {
  override protected def failOnSevereMessages: Boolean = true

  case class RequestId(id: String) extends RequestResponseAssociation
  val requestIdAttr = AttributeKey[RequestId]("requestId")

  "HTTP 2 implementation" should {
    "support simple round-trips" in new TestSetup {
      sendClientRequest(
        HttpRequest(
          method = HttpMethods.POST,
          entity = "ping",
          headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
        )
          .addAttribute(requestIdAttr, RequestId("request-1"))
      )

      val serverRequest = expectServerRequest()
      serverRequest.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
      serverRequest.request.method shouldBe HttpMethods.POST
      serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
      Unmarshal(serverRequest.request.entity).to[String].futureValue shouldBe "ping"
      serverRequest.sendResponse(HttpResponse(entity = "pong"))

      val response = expectClientResponse()
      Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
      response.attribute(requestIdAttr).get.id shouldBe "request-1"
    }
    "support multiple interleaved concurrent streams" in new TestSetup {
      val reqPub1 = sendClientRequestWithEntityStream("request-1")

      val serverRequest1 = expectServerRequest()
      serverRequest1.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
      serverRequest1.request.method shouldBe HttpMethods.POST

      val reqSub1 = serverRequest1.expectRequestEntityStream()
      reqPub1.sendNext(ByteString("ping"))
      reqSub1.expectUtf8EncodedString("ping")

      val reqPub2 = sendClientRequestWithEntityStream("request-2")
      val serverRequest2 = expectServerRequest()
      serverRequest2.request.attribute(Http2.streamId) shouldBe Symbol("nonEmpty")
      serverRequest2.request.method shouldBe HttpMethods.POST
      val reqSub2 = serverRequest2.expectRequestEntityStream()
      reqPub2.sendNext(ByteString("blub"))
      reqSub2.expectUtf8EncodedString("blub")

      // send and receive response to second request first

      val resPub2 = serverRequest2.sendResponseWithEntityStream()

      val (response2, resSub2) = expectClientResponseWithStream()
      response2.attribute(requestIdAttr).get.id shouldBe "request-2"
      resPub2.sendNext(ByteString("blip blup"))
      resSub2.expectUtf8EncodedString("blip blup")

      serverRequest1.sendResponse(HttpResponse(entity = "pong"))
      val response1 = expectClientResponse()
      response1.attribute(requestIdAttr).get.id shouldBe "request-1"
      Unmarshal(response1.entity).to[String].futureValue shouldBe "pong"
    }
    "support server-side idle-timeout" in new TestSetup {
      override def serverSettings: ServerSettings = super.serverSettings.mapTimeouts(_.withIdleTimeout(100.millis))

      clientResponsesIn.ensureSubscription()
      Thread.sleep(500)
      clientRequestsOut.expectCancellation()
      // expect idle timeout connection abort exception to propagate to user
      clientResponsesIn.expectError() shouldBe a[StreamTcpException]
    }
    "support client-side idle-timeout" in new TestSetup {
      override def clientSettings: ClientConnectionSettings = super.clientSettings.withIdleTimeout(100.millis)

      clientResponsesIn.ensureSubscription()
      Thread.sleep(500)
      clientRequestsOut.expectCancellation()
      // expect idle timeout exception to propagate to user
      clientResponsesIn.expectError() shouldBe a[HttpIdleTimeoutException]
    }

    "return bad request response when header parsing fails" in new TestSetup {
      val badRequest = HttpRequest(
        // easiest valid way to cause parsing to fail - unknown method
        method = HttpMethod.custom("UNKNOWN_TO_SERVER"),
        uri = "http://www.example.com/test"
      )
      sendClientRequest(badRequest)
      val response = expectClientResponse()
      response.status should be(StatusCodes.BadRequest)
    }

    "deliver a response whose server set connection-specific header fields without them and keep the connection usable" in new TestSetup {
      sendClientRequest(HttpRequest(uri = "http://www.example.com/test").addAttribute(requestIdAttr, RequestId("first")))
      expectServerRequest().sendResponse(HttpResponse(headers = List(
        headers.RawHeader("Keep-Alive", "timeout=5"),
        headers.RawHeader("Proxy-Connection", "keep-alive"),
        headers.RawHeader("Upgrade", "h2,h2c"),
        headers.RawHeader("X-Other", "1")), entity = "pong"))

      val response = expectClientResponse()
      Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
      response.headers.map(_.lowercaseName).filter(n => n == "keep-alive" || n == "proxy-connection" || n == "upgrade") shouldBe empty
      response.headers.exists(_.lowercaseName == "x-other") shouldBe true
    }

    "not send connection-specific header fields in a request" in new TestSetup {
      sendClientRequest(HttpRequest(uri = "http://www.example.com/test", headers = List(headers.RawHeader("Keep-Alive", "timeout=5"), headers.RawHeader("X-Other", "1"))))
      val serverRequest = expectServerRequest()
      serverRequest.request.headers.map(_.lowercaseName) should contain("x-other")
      serverRequest.request.headers.map(_.lowercaseName) should not contain "keep-alive"
      serverRequest.sendResponse(HttpResponse())
      expectClientResponse().status should be(StatusCodes.OK)
    }

    "deliver trailers with mixed-case names in lowercase" in new TestSetup {
      sendClientRequest(HttpRequest(uri = "http://www.example.com/test"))
      expectServerRequest().sendResponse(
        HttpResponse(entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.single(ByteString("body"))))
          .addAttribute(AttributeKeys.trailer, new Trailer(List("grpc-status" -> "0", "X-Trace" -> "1"))))

      val chunks = expectClientResponse().entity.asInstanceOf[HttpEntity.Chunked].chunks.runWith(Sink.seq).futureValue
      chunks.last.asInstanceOf[HttpEntity.LastChunk].trailer.map(h => h.name -> h.value) should ===(List("grpc-status" -> "0", "x-trace" -> "1"))
    }

    "keep the connection usable after a bad request response" in new TestSetup {
      // Parsing fails on the ':method' pseudo header, but the headers after it still entered the client's
      // HPACK dynamic table. Unless the server decodes them too, the tables drift apart and every later
      // request on the connection resolves its indices against the wrong entries.
      sendClientRequest(HttpRequest(
        method = HttpMethod.custom("UNKNOWN_TO_SERVER"),
        uri = "http://www.example.com/test",
        headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
      ).addAttribute(requestIdAttr, RequestId("bad")))
      expectClientResponse().status should be(StatusCodes.BadRequest)

      // encoded largely as references into the dynamic table built up by the request above
      sendClientRequest(HttpRequest(
        uri = "http://www.example.com/test",
        headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
      ).addAttribute(requestIdAttr, RequestId("good")))

      val serverRequest = expectServerRequest()
      serverRequest.request.uri.path.toString shouldBe "/test"
      serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
      serverRequest.sendResponse(HttpResponse(entity = "pong"))

      val ok = expectClientResponse()
      ok.attribute(requestIdAttr).get.id shouldBe "good"
      Unmarshal(ok.entity).to[String].futureValue shouldBe "pong"
    }

    "fail the response entity if less data than the content-length arrives" in new TestSetup {
      sendClientRequest(HttpRequest())
      expectServerRequest().sendResponse(HttpResponse(entity = HttpEntity.Default(ContentTypes.`text/plain(UTF-8)`, 10, Source.single(ByteString("abc")))))

      val response = expectClientResponse()
      response.entity.dataBytes.runWith(Sink.ignore).failed.futureValue.getMessage should include("content-length")
    }

    "deliver the request entity to a route that started reading it before it completed the response" in new TestSetup {
      (1 to 10).foreach { i =>
        val requestPub = sendClientRequestWithEntityStream(s"request-$i")
        val serverRequest = expectServerRequest()
        // the response completes right after the entity was materialized, before the first data arrives
        val stored = serverRequest.request.entity.dataBytes.runFold(ByteString.empty)(_ ++ _)
        serverRequest.sendResponse(HttpResponse(StatusCodes.Accepted))
        expectClientResponse().status shouldBe StatusCodes.Accepted

        requestPub.sendNext(ByteString("abc"))
        requestPub.sendNext(ByteString("def"))
        requestPub.sendComplete()
        stored.futureValue shouldBe ByteString("abcdef")
      }
    }
    "accept a response to a HEAD request that has a content-length" in new TestSetup {
      sendClientRequest(HttpRequest(HttpMethods.HEAD))
      expectServerRequest().sendResponse(HttpResponse(entity = "pong"))

      val response = expectClientResponse()
      response.status should be(StatusCodes.OK)
      response.entity.dataBytes.runWith(Sink.ignore).futureValue
    }
  }

  case class ServerRequest(request: HttpRequest, promise: Promise[HttpResponse]) {
    def sendResponse(response: HttpResponse): Unit =
      promise.success(response.addAttribute(Http2.streamId, request.attribute(Http2.streamId).get))

    def sendResponseWithEntityStream(
      status:  StatusCode                = StatusCodes.OK,
      headers: immutable.Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
      val probe = TestPublisher.probe[ByteString]()
      sendResponse(HttpResponse(status, headers, HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe))))
      probe
    }

    def expectRequestEntityStream(): ByteStringSinkProbe = {
      val probe = ByteStringSinkProbe()
      request.entity.dataBytes.runWith(probe.sink)
      probe
    }
  }
  class TestSetup {
    def serverSettings: ServerSettings = ServerSettings(system)
    def clientSettings: ClientConnectionSettings = ClientConnectionSettings(system)
    private lazy val serverRequestProbe = TestProbe()
    private lazy val handler: HttpRequest => Future[HttpResponse] = { req =>
      val p = Promise[HttpResponse]()
      serverRequestProbe.ref ! ServerRequest(req, p)
      p.future
    }
    lazy val binding =
      Http().newServerAt("localhost", 0)
        .enableHttps(ExampleHttpContexts.exampleServerContext)
        .withSettings(serverSettings)
        .bind(handler).futureValue
    lazy val clientFlow =
      Http().connectionTo("akka.example.org")
        .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
        .withClientConnectionSettings(clientSettings.withTransport(ExampleHttpContexts.proxyTransport(binding.localAddress)))
        .http2()
    lazy val clientRequestsOut = TestPublisher.probe[HttpRequest]()
    lazy val clientResponsesIn = TestSubscriber.probe[HttpResponse]()
    Source.fromPublisher(clientRequestsOut)
      .via(clientFlow)
      .runWith(Sink.fromSubscriber(clientResponsesIn))

    // client-side
    def sendClientRequestWithEntityStream(
      requestId: String,
      method:    HttpMethod                = HttpMethods.POST,
      uri:       Uri                       = Uri./,
      headers:   immutable.Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
      val probe = TestPublisher.probe[ByteString]()
      sendClientRequest(
        HttpRequest(method, uri, headers, HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe)))
          .addAttribute(requestIdAttr, RequestId(requestId))
      )
      probe
    }
    def sendClientRequest(request: HttpRequest = HttpRequest()): Unit = clientRequestsOut.sendNext(request)
    def expectClientResponse(): HttpResponse = clientResponsesIn.requestNext()
    def expectClientResponseWithStream(): (HttpResponse, ByteStringSinkProbe) = {
      val res = expectClientResponse()
      val probe = ByteStringSinkProbe()
      res.entity.dataBytes.runWith(probe.sink)
      res -> probe
    }

    // server-side
    def expectServerRequest(): ServerRequest = serverRequestProbe.expectMsgType[ServerRequest]
  }
}
