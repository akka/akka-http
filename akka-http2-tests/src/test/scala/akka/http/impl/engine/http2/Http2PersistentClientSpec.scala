/*
 * Copyright (C) 2020-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.NotUsed
import akka.actor.ActorSystem
import akka.event.Logging
import akka.http.impl.engine.http2.FrameEvent._
import akka.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.engine.ws.ByteStringSinkProbe
import akka.http.impl.util.{ AkkaSpecWithMaterializer, ExampleHttpContexts }
import akka.http.scaladsl.model.{ AttributeKey, AttributeKeys, ContentType, ContentTypes, HttpCharsets, HttpEntity, HttpHeader, HttpMethod, HttpMethods, HttpRequest, HttpResponse, MediaType, RequestResponseAssociation, StatusCode, StatusCodes, Uri, headers }
import akka.http.scaladsl.model.headers.{ HttpEncodings, RawHeader }
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.http.scaladsl.settings.Http2ClientSettings
import akka.http.scaladsl.unmarshalling.Unmarshal
import akka.http.scaladsl.{ ClientTransport, Http }
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.{ Attributes, KillSwitches, StreamTcpException, UniqueKillSwitch }
import akka.stream.scaladsl.{ Flow, Keep, Sink, Source }
import akka.stream.testkit.scaladsl.{ StreamTestKit, TestSink }
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.testkit.{ EventFilter, TestProbe }
import akka.util.ByteString
import org.scalatest.concurrent.ScalaFutures

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.immutable
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }

class Http2PersistentClientTlsSpec extends Http2PersistentClientSpec(true)
class Http2PersistentClientPlaintextSpec extends Http2PersistentClientSpec(false)

abstract class Http2PersistentClientSpec(tls: Boolean) extends AkkaSpecWithMaterializer(
  """akka.http.server.remote-address-attribute = on
     akka.http.server.enable-http2 = on
     akka.http.client.http2.log-frames = on
     akka.http.client.http2.max-persistent-attempts = 5
     akka.http.client.log-unencrypted-network-bytes = 100
     akka.actor.serialize-messages = false
     akka.http.server.http2.completion-timeout=100ms
     akka.http.client.http2.completion-timeout=100ms
  """) with ScalaFutures {
  override def failOnSevereMessages: Boolean = true
  private val notSevere = Set("ChannelReadable", "WriteAck", "WriteDelayAck",
    // previous test case shutting stuff down race condition
    // https://github.com/akka/akka-http/issues/4244
    "Unexpected termination of TLS actor",
    // Tests intentionally exhaust the connection retry budget; the resulting warning is expected.
    "HTTP/2 persistent connection failed after",
    // Tests intentionally trigger the per-request response timeout; the resulting warning is expected.
    "HTTP/2 persistent connection request timed out"
  )
  override protected def isSevere(event: Logging.LogEvent): Boolean =
    event.level <= Logging.WarningLevel &&
      // fix for https://github.com/akka/akka-http/issues/3732 / https://github.com/akka/akka-core/issues/29330
      !notSevere.exists(cand => event.message.toString.contains(cand))

  case class RequestId(id: String) extends RequestResponseAssociation
  val requestIdAttr = AttributeKey[RequestId]("requestId")

  s"HTTP 2 managed persistent connection (tls = $tls)" should {
    "establish a connection on first request and support simple round-trips" inAssertAllStagesStopped new TestSetup(tls) {
      client.sendRequest(
        HttpRequest(
          method = HttpMethods.POST,
          entity = "ping",
          headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
        )
          .addAttribute(requestIdAttr, RequestId("request-1"))
      )
      // need some demand on response side, otherwise, no requests will be pulled in
      client.responsesIn.request(1)

      val serverRequest = server.expectRequest()
      serverRequest.request.attribute(Http2.streamId) should not be empty
      serverRequest.request.method shouldBe HttpMethods.POST
      serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
      serverRequest.entityAsString shouldBe "ping"

      // now respond
      server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

      val response = client.expectResponse()
      Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
      response.attribute(requestIdAttr).get.id shouldBe "request-1"
    }

    "take the scheme and authority of a relative request URI from the connection" inAssertAllStagesStopped new TestSetup(tls) {
      client.sendRequest(HttpRequest(uri = "/relative").addAttribute(requestIdAttr, RequestId("request-1")))
      client.responsesIn.request(1)

      val serverRequest = server.expectRequest()
      val scheme = if (tls) "https" else "http"
      serverRequest.request.uri shouldBe Uri(s"$scheme://akka.example.org/relative")

      server.sendResponseFor(serverRequest, HttpResponse())
      client.expectResponse().status shouldBe StatusCodes.OK
    }

    "add a non-default connection port to the authority of a relative request URI" inAssertAllStagesStopped new TestSetup(tls) {
      override lazy val connectionFlow = {
        val builder = Http().connectionTo("akka.example.org").toPort(8443)
          .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
          .withClientConnectionSettings(clientSettings)

        (if (tls) builder.http2() else builder.http2WithPriorKnowledge()).mapMaterializedValue(_ => NotUsed)
      }

      client.sendRequest(HttpRequest(uri = "/relative"))
      client.responsesIn.request(1)

      val serverRequest = server.expectRequest()
      val scheme = if (tls) "https" else "http"
      serverRequest.request.uri shouldBe Uri(s"$scheme://akka.example.org:8443/relative")

      server.sendResponseFor(serverRequest, HttpResponse())
      client.expectResponse().status shouldBe StatusCodes.OK
    }

    "when rendering the scheme and authority" should {
      def expectPseudoHeaders(host: String, port: Option[Int], request: HttpRequest, scheme: String, authority: String): TestSetup = {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          val requests = TestPublisher.probe[HttpRequest]()
          val responses = TestSubscriber.probe[HttpResponse]()
          val builder = Http().connectionTo(host).withClientConnectionSettings(clientSettings)
          Source.fromPublisher(requests)
            .via(port.fold(builder)(builder.toPort).http2WithPriorKnowledge())
            .runWith(Sink.fromSubscriber(responses))
          responses.request(1)
          requests.sendNext(request)

          val conn = connectionProbe.expectMsgType[RawHttp2Connection]
          conn.doHandshake()
          val (streamId, pseudoHeaders) = conn.expectRequestHeaders()
          pseudoHeaders.toMap.apply(":scheme") shouldBe scheme
          // an empty `authority` means that the field must be absent
          pseudoHeaders.toMap.get(":authority") shouldBe Some(authority).filter(_.nonEmpty)
          pseudoHeaders.collect { case ("host", hostField) => hostField }.foreach(_ shouldBe authority)

          respondOk(conn, streamId)
          responses.expectNext().status shouldBe StatusCodes.OK
          requests.sendComplete()
          responses.expectComplete()
          conn.close()

          override def shutdown(): Unit = ()
        }
      }

      "leave out the default port" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/"), "http", "akka.example.org")
      }
      "include a port that is only the default for the other scheme" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", Some(443), HttpRequest(uri = "/"), "http", "akka.example.org:443")
      }
      "bracket an IPv6 address" inAssertAllStagesStopped {
        expectPseudoHeaders("::1", Some(8080), HttpRequest(uri = "/"), "http", "[::1]:8080")
      }
      "use an explicit Host header for a relative URI" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/", headers = List(RawHeader("x-first", "value"), headers.Host("other.example.org", 8080))), "http", "other.example.org:8080")
      }
      "ignore an empty Host header for a relative URI" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/", headers = RawHeader("Host", "") :: Nil), "http", "akka.example.org")
      }
      "ignore a Host header that cannot be sent for a relative URI" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/", headers = RawHeader("Host", "other.example.org\r\n") :: Nil), "http", "akka.example.org")
      }
      "trim an explicit Host header for a relative URI" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/", headers = RawHeader("Host", "  other.example.org ") :: Nil), "http", "other.example.org")
      }
      "ignore a Host header that is not rendered in requests for a relative URI" inAssertAllStagesStopped {
        val responseOnlyHost = new headers.CustomHeader {
          def name = "Host"
          def value = "other.example.org"
          def renderInRequests = false
          def renderInResponses = true
        }
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "/", headers = responseOnlyHost :: Nil), "http", "akka.example.org")
      }
      "send an absolute URI when the connection host is not a valid Host value" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org:1234", None, HttpRequest(uri = "http://other.example.org/"), "http", "other.example.org")
      }
      "leave out the authority of a relative URI when the connection host is not a valid Host value" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org:1234", None, HttpRequest(uri = "/"), "http", "")
      }
      "keep the scheme and authority of an absolute URI" inAssertAllStagesStopped {
        expectPseudoHeaders("akka.example.org", None, HttpRequest(uri = "https://other.example.org:8443/"), "https", "other.example.org:8443")
      }
    }

    "be built for a connection host that is not a valid Host value" in {
      val builder = Http().connectionTo("akka.example.org:1234")
      noException should be thrownBy builder.http2()
      noException should be thrownBy builder.http2WithPriorKnowledge()
    }

    def reconnectionTests(withBackoff: Boolean): Unit = {
      val changeSettings: Http2ClientSettings => Http2ClientSettings =
        if (withBackoff) s => s.withBaseConnectionBackoff(300.millis).withMaxConnectionBackoff(800.millis)
        else s => s.withBaseConnectionBackoff(Duration.Zero)

      s"transparently reconnect when connection is closed (with backoff: ${withBackoff})" should {
        "when no requests are running" inAssertAllStagesStopped new TestSetup(tls) {
          override def clientSettings: ClientConnectionSettings = super.clientSettings.mapHttp2Settings(changeSettings)
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping1",
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-1"))
          )
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)

          val serverRequest = server.expectRequest()
          serverRequest.request.attribute(Http2.streamId) should not be empty
          serverRequest.request.method shouldBe HttpMethods.POST
          serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
          serverRequest.entityAsString shouldBe "ping"
          val clientPort = serverRequest.clientPort

          // now respond
          server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

          val response = client.expectResponse()
          Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
          response.attribute(requestIdAttr).get.id shouldBe "request-1"

          // now kill connection from outside
          killConnection()

          // wait a bit to avoid race condition
          Thread.sleep(100)

          // requests should now be handled on new connection
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping2",
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-2"))
          )
          client.responsesIn.request(1)

          val serverRequest2 = server.expectRequest()
          serverRequest2.entityAsString shouldBe "ping2"
          // request should have come in through another connection
          serverRequest2.clientPort should not be (clientPort)

          client.requestsOut.sendComplete()
          server.sendResponseFor(serverRequest2, HttpResponse(entity = "pong2"))
          val clientResponse2 = client.expectResponse()
          Unmarshal(clientResponse2.entity).to[String].futureValue shouldBe "pong2"
        }

        "when some requests are waiting for a response" inAssertAllStagesStopped new TestSetup(tls) {
          override def clientSettings: ClientConnectionSettings = super.clientSettings.mapHttp2Settings(changeSettings)
          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping1",
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-1"))
          )
          client.responsesIn.request(1)

          val serverRequest = server.expectRequest()
          val clientPort = serverRequest.clientPort

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              uri = "/ping2",
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-2"))
          )
          client.responsesIn.request(1)

          server.expectRequest()

          // now kill connection from outside. This will make some demux stages to start a
          // timeout trigger and eventually complete
          killConnection()

          // check that ongoing requests are properly dealt with
          val response = client.expectResponse()
          response.status shouldBe StatusCodes.BadGateway
          response.attribute(requestIdAttr).get.id shouldBe "request-1"
          Unmarshal(response.entity).to[String].futureValue shouldBe "The server closed the connection before delivering a response."

          val response2 = client.expectResponse()
          response2.status shouldBe StatusCodes.BadGateway
          response2.attribute(requestIdAttr).get.id shouldBe "request-2"
          Unmarshal(response2.entity).to[String].futureValue shouldBe "The server closed the connection before delivering a response."

          Thread.sleep(100)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping2",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-2"))
          )
          client.responsesIn.request(1)

          val serverRequest2 = server.expectRequest()
          serverRequest2.entityAsString shouldBe "ping2"
          // request should have come in through another connection
          serverRequest2.clientPort should not be (clientPort)
        }
        "when the first connection fails to materialize" inAssertAllStagesStopped new TestSetup(tls) {
          var first = true
          override def clientSettings: ClientConnectionSettings = super.clientSettings.withTransport(ClientTransport.withCustomResolver((host, port) => {
            if (first) {
              first = false
              // First request returns an address where we are not listening
              Future.successful(new InetSocketAddress("example.invalid", 80))
            } else
              Future.successful(server.binding.localAddress)
          })).mapHttp2Settings(changeSettings)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-1"))
          )
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)
          client.requestsOut.ensureSubscription()

          val serverRequest = server.expectRequest()
          serverRequest.request.attribute(Http2.streamId) should not be empty
          serverRequest.request.method shouldBe HttpMethods.POST
          serverRequest.request.header[headers.`Accept-Encoding`] should not be empty
          serverRequest.entityAsString shouldBe "ping"

          // now respond
          server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

          val response = client.expectResponse()
          Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
          response.attribute(requestIdAttr).get.id shouldBe "request-1"
        }
      }

      s"eventually fail (with backoff: ${withBackoff})" should {
        "when connecting keeps failing" inAssertAllStagesStopped new TestSetup(tls) {
          override def clientSettings = super.clientSettings
            .withTransport(ClientTransport.withCustomResolver((_, _) => {
              Future.successful(new InetSocketAddress("example.invalid", 80))
            })).mapHttp2Settings(changeSettings)

          client.sendRequest(
            HttpRequest(
              method = HttpMethods.POST,
              entity = "ping",
              headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
            )
              .addAttribute(requestIdAttr, RequestId("request-1"))
          )
          // need some demand on response side, otherwise, no requests will be pulled in
          client.responsesIn.request(1)

          def expectFailedResponse(): Unit = {
            val response: HttpResponse = client.expectResponse()
            response.attribute(requestIdAttr) should be(Some(RequestId("request-1")))
            response.status should be(StatusCodes.ServiceUnavailable)
          }

          if (withBackoff) {
            // not immediate when using backoff, 4 retries before failing, backoff is 300-800ms (so at least 1.2s)
            client.responsesIn.expectNoMessage(clientSettings.http2Settings.baseConnectionBackoff * 4)
            // total max backoff for 4 tries with the random factor could actually worst case be something
            // like 600 + 800 + 800 + 800 - those 1200 ms = 1800 ms, but no way to pass a timeout to expectError
            awaitAssert({
              // failed response then failed stream
              expectFailedResponse()
              client.responsesIn.expectError()
            }, 1800.millis)
          } else {
            // directly
            // failed response then failed stream
            expectFailedResponse()
            client.responsesIn.expectError()
          }
          client.requestsOut.expectCancellation()

        }
      }

    }

    reconnectionTests(false)
    reconnectionTests(true)

    "reconnect when server sends GOAWAY" inAssertAllStagesStopped {
      // Custom-transport test only works for plaintext: for TLS the transport
      // would receive TLS-encrypted bytes which we cannot interpret as raw frames.
      assume(!tls, "GOAWAY reconnect test only runs for plaintext connections")

      val connectionProbe = TestProbe()

      new TestSetup(tls) {

        // Store connections so shutdown() can close its transport for clean termination.
        @volatile var connections = Seq.empty[RawHttp2Connection]

        override def clientSettings: ClientConnectionSettings =
          ClientConnectionSettings(system)
            .mapHttp2Settings(_.withMaxPersistentAttempts(5).withBaseConnectionBackoff(Duration.Zero))
            .withTransport(new ClientTransport {
              override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
                Flow.fromMaterializer { (_, _) =>
                  val connection = new RawHttp2Connection()
                  connections :+= connection
                  connectionProbe.ref ! connection
                  connection.toClientFlow
                }.mapMaterializedValue(_.flatten)
              }
            })

        // No real server in this test, so we drive termination explicitly.
        override def shutdown(): Unit = {
          client.requestsOut.sendComplete()
          connections.foreach { conn =>
            conn.close()
          }
        }

        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/req1")
            .addAttribute(requestIdAttr, RequestId("req1"))
        )
        client.responsesIn.request(1)

        val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
        conn1 should not be null
        conn1.doHandshake()

        val streamId1 = conn1.expect[HeadersFrame]().streamId

        // Server sends GOAWAY *before* the response. This means:
        //  - the client must not open any new streams on this connection
        //  - completeIfDone() will fire once stream 1 finishes (not immediately, since it is still active)
        // This ordering is important: it lets us use client.expectResponse() as a synchronization
        // point — by the time the response is delivered to the test, completeIfDone() has already
        // run, bufferedSubStreamOutput.complete() was called, and PersistentConnection.onDisconnected()
        // has fired, putting PersistentConnection in Unconnected state.
        conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
        conn1.sendHEADERS(streamId1, endStream = true, Seq(RawHeader(":status", "200")))
        client.expectResponse()

        // By this point, conn1 is closed and PersistentConnection is in Unconnected state,
        // waiting for the next request to trigger a new connection.

        // Next request must arrive on a NEW connection, not on the GOAWAY'd one.
        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/req2")
            .addAttribute(requestIdAttr, RequestId("req2"))
        )
        client.responsesIn.request(1)

        // leads to a new connection
        val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]

        conn2.doHandshake()
        val streamId2 = conn2.expect[HeadersFrame]().streamId
        conn2.sendHEADERS(streamId2, endStream = true, Seq(RawHeader(":status", "200")))
        val response2 = client.expectResponse()
        response2.attribute(requestIdAttr).get.id shouldBe "req2"

        client.requestsOut.sendComplete()
        conn2.fromServer.expectCancellation()
        conn2.close()
        client.responsesIn.expectComplete()
      }
    }

    class RawSetup extends TestSetup(tls) {
      val connectionProbe = TestProbe()
      @volatile var connections = Seq.empty[RawHttp2Connection]
      /** Connections are reported as established once this completes */
      @volatile var establish: Future[Unit] = Future.successful(())
      private var requestsCompleted = false

      override def clientSettings: ClientConnectionSettings =
        ClientConnectionSettings(system)
          .mapHttp2Settings(_.withMaxPersistentAttempts(5).withBaseConnectionBackoff(Duration.Zero))
          .withTransport(new ClientTransport {
            override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
              Flow.fromMaterializer { (_, _) =>
                val connection = new RawHttp2Connection()
                connections :+= connection
                connectionProbe.ref ! connection
                val gate = establish
                connection.toClientFlow.mapMaterializedValue(connected => gate.flatMap(_ => connected)(system.dispatcher))
              }.mapMaterializedValue(_.flatten)
          })

      override def shutdown(): Unit = {
        completeRequests()
        connections.foreach(_.close())
      }

      def completeRequests(): Unit =
        if (!requestsCompleted) {
          requestsCompleted = true
          client.requestsOut.sendComplete()
        }

      def nextConnection(): RawHttp2Connection = {
        val connection = connectionProbe.expectMsgType[RawHttp2Connection]
        connection.doHandshake()
        connection
      }

      def respondOk(connection: RawHttp2Connection, streamId: Int): Unit =
        connection.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))

      def expectNextOk(id: String): Unit = {
        val response = client.expectResponse()
        response.status shouldBe StatusCodes.OK
        response.attribute(requestIdAttr).get.id shouldBe id
      }

      def sendPost(id: String): TestPublisher.Probe[ByteString] = {
        val entity = client.sendRequestWithEntityStream(id, uri = "/" + id)
        client.responsesIn.request(1)
        entity
      }

      def sendGetWithoutDemand(id: String): Unit =
        client.sendRequest(HttpRequest(method = HttpMethods.GET, uri = "/" + id).addAttribute(requestIdAttr, RequestId(id)))
      def sendGet(id: String): Unit = {
        sendGetWithoutDemand(id)
        client.responsesIn.request(1)
      }
    }

    def expectOk(response: HttpResponse, id: String): Unit = {
      response.status shouldBe StatusCodes.OK
      response.attribute(requestIdAttr).get.id shouldBe id
    }

    def expect502(response: HttpResponse, id: String, text: String = "The server closed the connection before delivering a response."): Unit = {
      response.status shouldBe StatusCodes.BadGateway
      response.attribute(requestIdAttr).get.id shouldBe id
      Unmarshal(response.entity).to[String].futureValue shouldBe text
    }

    def expect502Refused(response: HttpResponse, id: String): Unit =
      expect502WithCause(response, id, ErrorCode.REFUSED_STREAM, text = "The server refused the request and did not process it.")

    def expect502WithCause(
      response: HttpResponse,
      id:       String,
      code:     ErrorCode,
      message:  String       = "was closed by peer with code",
      text:     String       = "The server closed the connection before delivering a response."): Unit = {
      expect502(response, id, text)
      val cause = response.attribute(AttributeKeys.peerClosedStream).get
      cause.numericErrorCode shouldBe code.id
      cause.errorCode shouldBe code.toString
      cause.getMessage should include(message)
    }

    def expect502WithoutCause(response: HttpResponse, id: String, text: String = "The server closed the connection before delivering a response."): Unit = {
      expect502(response, id, text)
      response.attribute(AttributeKeys.peerClosedStream) shouldBe None
    }

    "answer a request that cannot be rendered with a marked 500 and keep the connection" inAssertAllStagesStopped new TestSetup(tls) {
      def get(id: String): HttpRequest =
        HttpRequest(uri = "/" + id).addAttribute(requestIdAttr, RequestId(id))

      client.sendRequest(get("req1"))
      client.responsesIn.request(1)
      val serverRequest1 = server.expectRequest()

      val contentType = ContentType(MediaType.customWithOpenCharset("text", "x\r\ny"), HttpCharsets.`UTF-8`)
      val (response2, entity2) = EventFilter.warning(pattern = "HTTP/2 Request for .* is not sent: .*content-type.*", occurrences = 1).intercept {
        client.sendRequest(get("req2").withMethod(HttpMethods.POST).withEntity(HttpEntity(contentType, "ping")))
        client.expectResponseWithStream()
      }
      response2.status shouldBe StatusCodes.InternalServerError
      response2.attribute(requestIdAttr).get.id shouldBe "req2"
      entity2.ensureSubscription()
      entity2.expectError() shouldBe response2.attribute(AttributeKeys.requestRenderingFailure).get

      // the request in flight and the next request use the same connection
      server.sendResponseFor(serverRequest1, HttpResponse())
      client.expectResponse().attribute(requestIdAttr).get.id shouldBe "req1"
      client.sendRequest(get("req3"))
      client.responsesIn.request(1)
      val serverRequest3 = server.expectRequest()
      serverRequest3.clientPort shouldBe serverRequest1.clientPort
      server.sendResponseFor(serverRequest3, HttpResponse())
      val response3 = client.expectResponse()
      response3.status shouldBe StatusCodes.OK
      response3.attribute(AttributeKeys.requestRenderingFailure) shouldBe None
    }

    "when the server resets a stream before the response headers" should {
      "answer the reset request with a 502 that carries the cause and the other requests in flight without it" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          val streamId2 = conn1.expectHeadersStreamId()

          conn1.sendRST_STREAM(streamId1, ErrorCode.REFUSED_STREAM)

          expect502WithCause(client.expectResponse(), "req1", ErrorCode.REFUSED_STREAM)
          expect502WithoutCause(client.expectResponse(), "req2")

          // the next request uses a new connection
          sendGet("req3")
          val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn2.doHandshake()
          val streamId3 = conn2.expectHeadersStreamId()
          conn2.sendHEADERS(streamId3, endStream = true, Seq(RawHeader(":status", "200")))
          client.expectResponse().status shouldBe StatusCodes.OK
          streamId2 should not be streamId1
        }
      }

      "keep the connection when interim responses precede the response and a 204 does not end the stream in its HEADERS" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          val streamId2 = conn1.expectHeadersStreamId()

          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "103")))
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "103")))
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "204")))
          val response1 = client.expectResponse()
          response1.status shouldBe StatusCodes.NoContent
          response1.attribute(requestIdAttr).get.id shouldBe "req1"
          conn1.sendDATA(streamId1, endStream = true, ByteString.empty)

          conn1.sendHEADERS(streamId2, endStream = true, Seq(RawHeader(":status", "200")))
          val response2 = client.expectResponse()
          response2.status shouldBe StatusCodes.OK
          response2.attribute(requestIdAttr).get.id shouldBe "req2"

          sendGet("req3")
          conn1.sendHEADERS(conn1.expectHeadersStreamId(), endStream = true, Seq(RawHeader(":status", "200")))
          client.expectResponse().attribute(requestIdAttr).get.id shouldBe "req3"
          connections should have size 1
        }
      }

      "answer the request in flight with a 502 and use a new connection when the server sends HEADERS on a stream the client never opened" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          conn1.expectHeadersStreamId()

          conn1.sendHEADERS(2, endStream = true, Seq(RawHeader(":status", "200")))

          conn1.expectGoAwayErrorCode() shouldBe Http2Protocol.ErrorCode.PROTOCOL_ERROR
          expect502WithoutCause(client.expectResponse(), "req1")

          sendGet("req2")
          val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn2.doHandshake()
          val streamId2 = conn2.expectHeadersStreamId()
          conn2.sendHEADERS(streamId2, endStream = true, Seq(RawHeader(":status", "200")))
          val response2 = client.expectResponse()
          response2.status shouldBe StatusCodes.OK
          response2.attribute(requestIdAttr).get.id shouldBe "req2"
        }
      }
      "answer the request with a 502 that says the client reset the stream when a WINDOW_UPDATE overflows the stream window" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn = connectionProbe.expectMsgType[RawHttp2Connection]
          conn.doHandshake()
          conn.expectHeadersStreamId()
          val entityDataOut = TestPublisher.probe[ByteString]()
          client.sendRequest(HttpRequest(HttpMethods.POST, "/req2", entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityDataOut)))
            .addAttribute(requestIdAttr, RequestId("req2")))
          client.responsesIn.request(1)
          val streamId2 = conn.expectHeadersStreamId()

          conn.sendFrame(WindowUpdateFrame(streamId2, Int.MaxValue))

          expect502WithoutCause(client.expectResponse(), "req1")
          expect502WithCause(client.expectResponse(), "req2", ErrorCode.FLOW_CONTROL_ERROR, "was reset by this client with code")
          entityDataOut.expectCancellation()
        }
      }

      "fail a streaming response entity of another request without the cause" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (response1, entity1) = client.expectResponseWithStream()
          response1.status shouldBe StatusCodes.OK
          entity1.ensureSubscription()

          sendGet("req2")
          val streamId2 = conn1.expectHeadersStreamId()
          conn1.sendRST_STREAM(streamId2, ErrorCode.REFUSED_STREAM)

          expect502WithCause(client.expectResponse(), "req2", ErrorCode.REFUSED_STREAM)
          val error = entity1.expectError()
          error should not be a[PeerClosedStreamException]
          error.getMessage should not include "REFUSED_STREAM"
        }
      }
    }

    "when the server closes the connection" should {
      "keep a complete response readable, answer the other request with a 502 and use a new connection for the next request" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          conn1.expectHeadersStreamId()

          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          val response1 = client.expectResponse()
          response1.attribute(requestIdAttr).get.id shouldBe "req1"
          conn1.fromServer.sendComplete()

          val response2 = client.expectResponse()
          response2.status shouldBe StatusCodes.BadGateway
          response2.attribute(requestIdAttr).get.id shouldBe "req2"

          sendGet("req3")
          val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn2.doHandshake()
          conn2.sendHEADERS(conn2.expectHeadersStreamId(), endStream = true, Seq(RawHeader(":status", "200")))
          client.expectResponse().attribute(requestIdAttr).get.id shouldBe "req3"

          Unmarshal(response1.entity).to[String].futureValue shouldBe "hello"
        }
      }

      // The close arrives before the default stream-cancellation-delay has passed since the GOAWAY.
      "deliver a complete response that waits for the caller when the close follows a GOAWAY" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGetWithoutDemand("req2")
          val streamId2 = conn1.expectHeadersStreamId()

          conn1.sendHEADERS(streamId1, endStream = true, Seq(RawHeader(":status", "200")))
          conn1.sendHEADERS(streamId2, endStream = true, Seq(RawHeader(":status", "200")))
          conn1.sendFrame(GoAwayFrame(streamId2, ErrorCode.NO_ERROR))
          conn1.fromServer.sendComplete()

          expectOk(client.expectResponse(), "req1")
          expectOk(client.expectResponse(), "req2")
        }
      }
      "send the refused request again while complete responses wait and the server closes after a GOAWAY" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGetWithoutDemand("req2")
          val streamId2 = conn1.expectHeadersStreamId()
          sendGetWithoutDemand("req3")
          conn1.expectHeadersStreamId()

          conn1.sendHEADERS(streamId1, endStream = true, Seq(RawHeader(":status", "200")))
          conn1.sendHEADERS(streamId2, endStream = true, Seq(RawHeader(":status", "200")))
          conn1.sendFrame(GoAwayFrame(streamId2, ErrorCode.NO_ERROR))
          conn1.fromServer.sendComplete()

          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())

          expectOk(client.expectResponse(), "req1")
          expectOk(client.expectResponse(), "req2")
          expectOk(client.expectResponse(), "req3")
        }
      }
    }

    "when the server closes a plain connection right after a GOAWAY" should {
      def endRequestSide(endConnection: TestPublisher.Probe[ByteString] => Unit): TestSetup = {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          // long enough that the end of the connection arrives before the cancellation takes effect
          override def clientSettings: ClientConnectionSettings = super.clientSettings.withStreamCancellationDelay(1.second)

          val requests = TestPublisher.probe[HttpRequest]()
          val responses = TestSubscriber.probe[HttpResponse]()
          Source.fromPublisher(requests)
            .via(Http().connectionTo("localhost").withClientConnectionSettings(clientSettings).http2WithPriorKnowledge())
            .runWith(Sink.fromSubscriber(responses))
          responses.ensureSubscription()
          requests.sendNext(HttpRequest())
          val conn = connectionProbe.expectMsgType[RawHttp2Connection]
          conn.doHandshake()
          val streamId = conn.expectHeadersStreamId()

          conn.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
          conn.sendFrame(GoAwayFrame(streamId, ErrorCode.NO_ERROR))
          Thread.sleep(200) // a failure would overtake frames that are still buffered
          endConnection(conn.fromServer)

          responses.requestNext().status shouldBe StatusCodes.OK
          responses.expectComplete()
          requests.expectCancellation()
          // read the rest of the output, so that the stages complete instead of being cancelled one delay at a time
          conn.frameProbe.plainDataProbe.request(Long.MaxValue)
        }
      }

      "end the request side and deliver the waiting response" inAssertAllStagesStopped {
        endRequestSide(_.sendComplete())
      }
      "do the same when the connection fails instead" inAssertAllStagesStopped {
        endRequestSide(_.sendError(new StreamTcpException("connection was reset")))
      }
    }

    "when the server sends a GOAWAY" should {
      "send the request above the last stream id again over a new connection" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))

          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")

          // the old connection still delivers its response
          respondOk(conn1, streamId1)
          expectNextOk("req1")

          sendGet("req3")
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req3")
        }
      }

      "fail a response entity above the GOAWAY last stream id and use a new connection for the next request" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val response1 = client.expectResponse()
          response1.status shouldBe StatusCodes.OK

          conn1.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          response1.entity.dataBytes.runWith(Sink.ignore).failed.futureValue shouldBe a[PeerClosedStreamException]
          conn1.fromServer.expectCancellation()

          sendGet("req2")
          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")
        }
      }

      "send every refused request again, including one that arrives after the GOAWAY" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          conn1.expectHeadersStreamId()
          sendGet("req3")
          conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip() // the client handled the GOAWAY before the next request is sent
          sendGet("req4")

          val conn2 = nextConnection()
          (1 to 3).foreach(_ => respondOk(conn2, conn2.expectHeadersStreamId()))
          val responses = (1 to 3).map(_ => client.expectResponse())
          responses.map(_.status).distinct shouldBe Seq(StatusCodes.OK)
          responses.map(_.attribute(requestIdAttr).get.id).sorted shouldBe Seq("req2", "req3", "req4")

          respondOk(conn1, streamId1)
          expectNextOk("req1")
        }
      }

      "deliver the responses of both connections when the caller takes them one at a time" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          def sendWithoutDemand(id: String): Unit =
            client.sendRequest(HttpRequest(method = HttpMethods.GET, uri = "/" + id).addAttribute(requestIdAttr, RequestId(id)))
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          sendWithoutDemand("req2")
          val streamId2 = conn1.expectHeadersStreamId()
          sendWithoutDemand("req3")
          conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(streamId2, ErrorCode.NO_ERROR))
          respondOk(conn1, streamId1)
          respondOk(conn1, streamId2)
          Thread.sleep(1000)

          expectNextOk("req1")
          expectNextOk("req2")
          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req3")
        }
      }

      "send every refused request again although the caller takes no responses and the server closes at once" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          respondOk(conn1, streamId1)
          client.responsesIn.expectNext().status shouldBe StatusCodes.OK // leaves no demand
          val ids = (2 to 6).map("req" + _)
          ids.foreach { id =>
            client.sendRequest(HttpRequest(method = HttpMethods.GET, uri = "/" + id).addAttribute(requestIdAttr, RequestId(id)))
            conn1.expectHeadersStreamId()
          }

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          conn1.close()

          val conn2 = nextConnection()
          ids.foreach(_ => respondOk(conn2, conn2.expectHeadersStreamId()))
          ids.foreach(_ => client.expectResponse().status shouldBe StatusCodes.OK)
        }
      }

      "deliver the responses of the old connection when no new connection can be made" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (_, entity1) = client.expectResponseWithStream()
          sendGet("req2")
          val streamId2 = conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip()
          establish = Future.failed(new RuntimeException("refused"))
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            sendGet("req3")
            val response = client.expectResponse()
            response.status shouldBe StatusCodes.ServiceUnavailable
            response.attribute(requestIdAttr).get.id shouldBe "req3"
          }

          respondOk(conn1, streamId2)
          expectNextOk("req2")
          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          entity1.expectUtf8EncodedString("hello")
          entity1.expectComplete()
          client.responsesIn.request(1)
          client.responsesIn.expectError().getMessage shouldBe "Connection failed after 5 attempts"
        }
      }

      "send a request refused by a second GOAWAY although the request stream completed" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withMaxPersistentAttempts(1).withCompletionTimeout(3.seconds))

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          sendGet("req2")
          conn1.expectHeadersStreamId()
          conn1.sendFrame(GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip()

          sendGet("req3")
          val conn2 = nextConnection()
          val streamId3 = conn2.expectHeadersStreamId()
          completeRequests()
          Thread.sleep(100) // let the client see the completion before the refusal

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")
          respondOk(conn2, streamId3)
          expectNextOk("req3")
          respondOk(conn1, streamId1)
          expectNextOk("req1")
          client.responsesIn.expectComplete()
        }
      }

      "send a later request over a new connection while a response entity is still open" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (_, entity1) = client.expectResponseWithStream()

          // how a server such as Envoy starts to drain
          conn1.sendFrame(GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip()
          sendGet("req2")

          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")

          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          entity1.expectUtf8EncodedString("hello")
          entity1.expectComplete()
        }
      }

      "not keep a request waiting for a stream slot on the old connection" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          val gate = Promise[Unit]()
          establish = gate.future
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)))
          conn1.expectPingRoundTrip() // the client knows the limit before it sends the first request
          gate.success(())
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (_, entity1) = client.expectResponseWithStream()

          client.responsesIn.request(1)
          conn1.sendFrame(GoAwayFrame(Int.MaxValue, ErrorCode.NO_ERROR))
          // the client only takes this request once it no longer waits for a stream on the old connection
          client.sendRequest(HttpRequest(method = HttpMethods.GET, uri = "/req2").addAttribute(requestIdAttr, RequestId("req2")))

          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")

          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          entity1.expectUtf8EncodedString("hello")
          entity1.expectComplete()
        }
      }

      "send a streamed request entity that arrives after the GOAWAY over a new connection" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip()
          val entity = sendPost("req2")

          val conn2 = nextConnection()
          val streamId2 = conn2.expectHeadersStreamId()
          entity.sendNext(ByteString("abc"))
          entity.sendComplete()
          conn2.expectRequestData(streamId2) shouldBe ByteString("abc")
          respondOk(conn2, streamId2)
          expectNextOk("req2")

          respondOk(conn1, streamId1)
          expectNextOk("req1")
        }
      }

      "answer a refused request whose streamed entity was already sent with a 502 that carries REFUSED_STREAM" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          val entity = sendPost("req2")
          val streamId2 = conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))

          val response = client.expectResponse()
          expect502Refused(response, "req2")
          response.attribute(AttributeKeys.peerClosedStream).get.streamId shouldBe streamId2
          entity.expectCancellation()
          connectionProbe.expectNoMessage(100.millis)

          respondOk(conn1, streamId1)
          expectNextOk("req1")
        }
      }

      "not send a request again that the server reset after the GOAWAY" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          conn1.expectPingRoundTrip()
          // the server may have processed the request
          conn1.sendRST_STREAM(streamId1, ErrorCode.INTERNAL_ERROR)

          client.expectResponse().status shouldBe StatusCodes.BadGateway
          connectionProbe.expectNoMessage(100.millis)
        }
      }

      "answer a request that is refused four times with a 502 that carries REFUSED_STREAM" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          (1 to 4).foreach { _ =>
            val connection = nextConnection()
            connection.expectHeadersStreamId()
            connection.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          }

          expect502Refused(client.expectResponse(), "req1")
          connectionProbe.expectNoMessage(100.millis)
        }
      }

      "send the entity of a request that reaches the old connection after the GOAWAY over a new one" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          // hold the second request back on each connection, to control when the demux of that connection gets it
          val gates = Vector.fill(2)(Promise[Unit]())
          val held = new AtomicInteger
          override lazy val connectionFlow = {
            val connectionSettings = clientSettings
            val flow = Flow[HttpRequest]
              .mapAsync(1)(request =>
                if (request.uri.path.toString == "/req2") gates(held.getAndIncrement()).future.map(_ => request)(system.dispatcher)
                else Future.successful(request))
              .viaMat(Http().connectionTo("akka.example.org").withClientConnectionSettings(connectionSettings).http2WithPriorKnowledge())(Keep.right)
            PersistentConnection.managedConnection(flow, connectionSettings.http2Settings)
          }

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          val entity = sendPost("req2")
          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          val conn2 = nextConnection()

          gates(0).success(())
          Thread.sleep(100) // the old connection gets the request first
          gates(1).success(())

          val streamId2 = conn2.expectHeadersStreamId()
          entity.sendNext(ByteString("abc"))
          entity.sendComplete()
          conn2.expectRequestData(streamId2) shouldBe ByteString("abc")
          respondOk(conn2, streamId2)
          expectNextOk("req2")

          respondOk(conn1, streamId1)
          expectNextOk("req1")
        }
      }

      "answer further requests after a request that was sent again times out and held the only stream" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(2.seconds))

          sendGet("req1")
          val conn1 = nextConnection()
          conn1.expectHeadersStreamId()
          val gate = Promise[Unit]()
          establish = gate.future
          conn1.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn2.doHandshake(Seq(Setting(SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS, 1)))
          conn2.expectPingRoundTrip() // the client knows the limit before it sends the first request
          gate.success(())
          conn2.expectHeadersStreamId()

          client.expectResponse().status shouldBe StatusCodes.GatewayTimeout
          sendGet("req2")
          val conn3 = nextConnection()
          respondOk(conn3, conn3.expectHeadersStreamId())
          expectNextOk("req2")
        }
      }

      "send a waiting request although the request stream completed" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withCompletionTimeout(3.seconds))

          sendGet("req1")
          val conn1 = nextConnection()
          conn1.expectHeadersStreamId()

          val gate = Promise[Unit]()
          establish = gate.future
          conn1.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          val conn2 = nextConnection()
          completeRequests()
          Thread.sleep(100) // let the client see the completion before the connection is established
          gate.success(())

          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req1")
          client.responsesIn.expectComplete()
        }
      }

      "count the request timeout from the first time the request is sent" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(2.seconds))

          sendGet("req1")
          val conn1 = nextConnection()
          conn1.expectHeadersStreamId()
          Thread.sleep(1500)
          conn1.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          val conn2 = nextConnection()
          conn2.expectHeadersStreamId()

          client.responsesIn.expectNext(1200.millis).status shouldBe StatusCodes.GatewayTimeout
        }
      }

      "apply the request timeout to a request on the old connection" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(500.millis))

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))

          val response = client.expectResponse()
          response.status shouldBe StatusCodes.GatewayTimeout
          response.attribute(requestIdAttr).get.id shouldBe "req1"
        }
      }

      "fail an open response entity when another request on the old connection times out" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(500.millis))

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          conn1.sendDATA(streamId1, endStream = false, ByteString("part"))
          val (_, entity1) = client.expectResponseWithStream()
          entity1.expectUtf8EncodedString("part")
          sendGet("req2")
          val streamId2 = conn1.expectHeadersStreamId()
          conn1.sendFrame(GoAwayFrame(streamId2, ErrorCode.NO_ERROR))

          client.expectResponse().status shouldBe StatusCodes.GatewayTimeout
          entity1.expectError()
        }
      }

      "answer a request that times out while it waits for a new connection with a 504" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(500.millis))

          sendGet("req1")
          val conn1 = nextConnection()
          conn1.expectHeadersStreamId()

          val gate = Promise[Unit]()
          establish = gate.future
          conn1.sendFrame(GoAwayFrame(0, ErrorCode.NO_ERROR))
          val conn2 = nextConnection()

          val response = client.expectResponse()
          response.status shouldBe StatusCodes.GatewayTimeout
          response.attribute(requestIdAttr).get.id shouldBe "req1"
          gate.success(())

          // the timed out request is not sent
          sendGet("req2")
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")
        }
      }
    }

    "when a request entity fails before the response headers" should {
      val entityFailedText = "The request entity failed before the server delivered a response."
      val otherRequestText = "The connection was closed before the server delivered a response."

      "answer only that request with a 502 that names the request entity, retry nothing and use a new connection for the next request" inAssertAllStagesStopped {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          sendGet("req1")
          val conn1 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn1.doHandshake()
          conn1.expectHeadersStreamId()

          val entityOut = TestPublisher.probe[ByteString]()
          client.sendRequest(HttpRequest(
            method = HttpMethods.POST, uri = "/req2",
            entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entityOut))).addAttribute(requestIdAttr, RequestId("req2")))
          client.responsesIn.request(1)
          conn1.expectHeadersStreamId()
          sendGet("req3")
          conn1.expectHeadersStreamId()

          entityOut.sendNext(ByteString("abc"))
          EventFilter.warning(pattern = "HTTP/2 Request stream for \\[stream \\d+\\] failed with '.*'. Resetting stream\\.", occurrences = 1).intercept {
            entityOut.sendError(new RuntimeException("boom"))
            expect502WithoutCause(client.expectResponse(), "req1", otherRequestText)
            expect502WithoutCause(client.expectResponse(), "req2", entityFailedText)
            expect502WithoutCause(client.expectResponse(), "req3", otherRequestText)
          }
          connectionProbe.expectNoMessage(100.millis)

          // the new connection carries only the next requests
          sendGet("req4")
          val conn2 = connectionProbe.expectMsgType[RawHttp2Connection]
          conn2.doHandshake()
          val streamId = conn2.expectHeadersStreamId()
          conn2.sendHEADERS(streamId, endStream = true, Seq(RawHeader(":status", "200")))
          val response = client.expectResponse()
          response.status shouldBe StatusCodes.OK
          response.attribute(requestIdAttr).get.id shouldBe "req4"
          sendGet("req5")
          conn2.expectHeadersStreamId() shouldBe streamId + 2
        }
      }
    }

    "reconnect when the connection is closed before it is reported as established" inAssertAllStagesStopped new TestSetup(tls) {
      val tcpConnected = TestProbe()
      val reportEstablished = Promise[Unit]()
      override def clientSettings: ClientConnectionSettings = {
        val settings = super.clientSettings
        settings.withTransport(new ClientTransport {
          override def connectTo(host: String, port: Int, s: ClientConnectionSettings)(implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
            settings.transport.connectTo(host, port, s).mapMaterializedValue { connected =>
              connected.foreach(tcpConnected.ref ! _)(system.dispatcher)
              reportEstablished.future.flatMap(_ => connected)(system.dispatcher)
            }
        })
      }

      client.sendRequest(HttpRequest(uri = "/ping").addAttribute(requestIdAttr, RequestId("request-1")))
      client.responsesIn.request(1)
      tcpConnected.expectMsgType[Http.OutgoingConnection]

      killConnection()
      Thread.sleep(100) // let the connection stream fail first
      reportEstablished.success(())

      val serverRequest = server.expectRequest()
      server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))
      val response = client.expectResponse()
      Unmarshal(response.entity).to[String].futureValue shouldBe "pong"
      response.attribute(requestIdAttr).get.id shouldBe "request-1"
    }

    "answer a waiting request with 503 and complete when the request stream completes and connecting keeps failing" inAssertAllStagesStopped new TestSetup(tls) {
      override def clientSettings: ClientConnectionSettings = super.clientSettings
        .withTransport(ClientTransport.withCustomResolver((_, _) => Future.successful(new InetSocketAddress("example.invalid", 80))))
        .mapHttp2Settings(_.withMaxPersistentAttempts(0).withBaseConnectionBackoff(Duration.Zero))

      client.sendRequest(HttpRequest().addAttribute(requestIdAttr, RequestId("request-1")))
      client.requestsOut.sendComplete()
      val response = client.expectResponse()
      response.status shouldBe StatusCodes.ServiceUnavailable
      response.attribute(requestIdAttr) shouldBe Some(RequestId("request-1"))
      client.responsesIn.expectComplete()
    }

    "not hammer the service with reconnects when backoff is enabled" in new TestSetup(tls) {
      val probe = TestProbe()
      override def clientSettings: ClientConnectionSettings =
        super.clientSettings.withTransport(ClientTransport.withCustomResolver { (_, _) =>
          probe.ref ! "saw-reconnect"
          Future.successful(new InetSocketAddress("example.invalid", 80))
        }).mapHttp2Settings(_.withBaseConnectionBackoff(300.millis)
          .withMaxConnectionBackoff(1500.millis)
          .withMaxPersistentAttempts(4)
        )

      client.sendRequest(HttpRequest(method = HttpMethods.POST, uri = "/ping1", entity = "ping")
        .addAttribute(requestIdAttr, RequestId("request-1")))

      // need some demand on response side, otherwise, no requests will be pulled in
      client.responsesIn.request(1)

      // first try is immediate
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(250.millis) // 300 ms - 600 ms (using slightly lower values than expected to have some slack when expectation is run a little late)
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(550.millis) // 600 ms - 1200 ms
      probe.expectMsg("saw-reconnect")
      probe.expectNoMessage(700.millis) // 750 ms - 1500 ms // (capped at 750ms (half of 1500 ms) - 1500ms)
      probe.expectMsg("saw-reconnect")

      // max 4 attempts, giving up after that
      val error = client.responsesIn.expectNext() // error response
      error.status should ===(StatusCodes.ServiceUnavailable)
      client.responsesIn.expectError()
      client.requestsOut.expectCancellation()
    }

    "respect persistent-connection-request-timeout" should {
      "fail the request with 504 and tear down the connection when no response arrives in time" inAssertAllStagesStopped new TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(300.millis))

        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/never-responds")
            .addAttribute(requestIdAttr, RequestId("req-1"))
        )
        client.responsesIn.request(1)

        val serverRequest1 = server.expectRequest()
        val firstClientPort = serverRequest1.clientPort
        // deliberately do not respond — wait for the request timeout to fire

        val timedOutResponse = client.expectResponse()
        timedOutResponse.status shouldBe StatusCodes.GatewayTimeout
        timedOutResponse.attribute(requestIdAttr).get.id shouldBe "req-1"

        // Next request should land on a fresh connection because the old one was torn down.
        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/after-timeout")
            .addAttribute(requestIdAttr, RequestId("req-2"))
        )
        client.responsesIn.request(1)

        val serverRequest2 = server.expectRequest()
        serverRequest2.clientPort should not be firstClientPort
        server.sendResponseFor(serverRequest2, HttpResponse(entity = "pong"))

        val response2 = client.expectResponse()
        response2.status shouldBe StatusCodes.OK
        response2.attribute(requestIdAttr).get.id shouldBe "req-2"
      }

      "not fire the timer when a response arrives within the deadline" inAssertAllStagesStopped new TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.mapHttp2Settings(_.withPersistentConnectionRequestTimeout(2.seconds))

        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/responds-quickly")
            .addAttribute(requestIdAttr, RequestId("req-1"))
        )
        client.responsesIn.request(1)

        val serverRequest = server.expectRequest()
        server.sendResponseFor(serverRequest, HttpResponse(entity = "pong"))

        val response = client.expectResponse()
        response.status shouldBe StatusCodes.OK
        // Make sure no spurious 504 arrives later
        client.responsesIn.request(1)
        client.responsesIn.expectNoMessage(2.5.seconds)
      }
    }

    "respect persistent-connection-max-requests" should {
      "recycle the connection after the configured number of requests" inAssertAllStagesStopped new TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.mapHttp2Settings(_.withPersistentConnectionMaxRequests(2))

        def roundTrip(id: String): ServerRequest = {
          client.sendRequest(
            HttpRequest(method = HttpMethods.GET, uri = s"/$id")
              .addAttribute(requestIdAttr, RequestId(id))
          )
          client.responsesIn.request(1)
          val sr = server.expectRequest()
          server.sendResponseFor(sr, HttpResponse(entity = id))
          val resp = client.expectResponse()
          resp.attribute(requestIdAttr).get.id shouldBe id
          sr
        }

        // First two requests are served on the same connection.
        val sr1 = roundTrip("req-1")
        val firstClientPort = sr1.clientPort
        val sr2 = roundTrip("req-2")
        sr2.clientPort shouldBe firstClientPort

        // Third request must land on a fresh connection because the previous one was recycled.
        val sr3 = roundTrip("req-3")
        sr3.clientPort should not be firstClientPort
      }
    }

    "respect persistent-connection-max-age" should {
      "recycle the connection after the configured age" inAssertAllStagesStopped new TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.mapHttp2Settings(_.withPersistentConnectionMaxAge(300.millis))

        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/req-1")
            .addAttribute(requestIdAttr, RequestId("req-1"))
        )
        client.responsesIn.request(1)
        val sr1 = server.expectRequest()
        val firstClientPort = sr1.clientPort
        server.sendResponseFor(sr1, HttpResponse(entity = "pong"))
        val resp1 = client.expectResponse()
        resp1.attribute(requestIdAttr).get.id shouldBe "req-1"

        // Wait past the max-age so the timer fires and the (idle) connection is recycled.
        Thread.sleep(450)

        client.sendRequest(
          HttpRequest(method = HttpMethods.GET, uri = "/req-2")
            .addAttribute(requestIdAttr, RequestId("req-2"))
        )
        client.responsesIn.request(1)
        val sr2 = server.expectRequest()
        sr2.clientPort should not be firstClientPort
        server.sendResponseFor(sr2, HttpResponse(entity = "pong"))
        val resp2 = client.expectResponse()
        resp2.attribute(requestIdAttr).get.id shouldBe "req-2"
      }
    }

    "recycling a connection with a response entity that is still streaming" should {
      class RecycleSetup(changeSettings: Http2ClientSettings => Http2ClientSettings) extends TestSetup(tls) {
        override def clientSettings: ClientConnectionSettings =
          super.clientSettings.mapHttp2Settings(changeSettings)

        def expectWholeEntity(recycleAfterHeaders: () => Unit): Unit = {
          client.sendRequest(HttpRequest(uri = "/stream").addAttribute(requestIdAttr, RequestId("stream")))
          client.responsesIn.request(1)
          val request1 = server.expectRequest()
          val entityOut = request1.sendResponseWithEntityStream()
          val entityIn = client.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]())

          entityOut.sendNext(ByteString("first"))
          entityIn.requestNext(ByteString("first"))
          recycleAfterHeaders()

          client.sendRequest(HttpRequest(uri = "/next").addAttribute(requestIdAttr, RequestId("next")))
          client.responsesIn.request(1)
          val request2 = server.expectRequest()
          request2.clientPort should not be request1.clientPort
          server.sendResponseFor(request2, HttpResponse())
          client.expectResponse().attribute(requestIdAttr).get.id shouldBe "next"

          entityOut.sendNext(ByteString("second"))
          entityIn.requestNext(ByteString("second"))
          entityOut.sendComplete()
          entityIn.expectComplete()
        }
      }

      "keep the entity readable after max-requests" inAssertAllStagesStopped new RecycleSetup(
        _.withPersistentConnectionMaxRequests(1)) {
        expectWholeEntity(() => ())
      }

      "close the recycled connection once its entity has ended after max-requests" in {
        assume(!tls, "raw frames need a plaintext connection")
        expectEntityThenClose(_.withPersistentConnectionMaxRequests(1))
      }

      "keep the entity readable after max-age, and close the connection once it has ended" in {
        assume(!tls, "raw frames need a plaintext connection")
        expectEntityThenClose(_.withPersistentConnectionMaxAge(500.millis))
      }

      "close an idle connection after max-age" in {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionMaxAge(500.millis))

          sendGet("req1")
          val conn1 = nextConnection()
          respondOk(conn1, conn1.expectHeadersStreamId())
          expectNextOk("req1")

          conn1.expectGoAwayErrorCode() shouldBe Http2Protocol.ErrorCode.NO_ERROR
          conn1.fromServer.expectCancellation()
          shutdown()
        }
      }

      // the GOAWAY of the client shows that the connection is recycled
      def expectEntityThenClose(changeSettings: Http2ClientSettings => Http2ClientSettings): Unit =
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(changeSettings)

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (_, entity1) = client.expectResponseWithStream()
          conn1.expectGoAwayErrorCode() shouldBe Http2Protocol.ErrorCode.NO_ERROR

          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          entity1.expectUtf8EncodedString("hello")
          entity1.expectComplete()

          conn1.fromServer.expectCancellation()
          shutdown()
        }

      "keep the entity readable for longer than the completion timeout" in {
        new RecycleSetup(_.withPersistentConnectionMaxRequests(1).withCompletionTimeout(300.millis)) {
          expectWholeEntity(() => Thread.sleep(800))
          shutdown()
        }
      }

      "limit the time for the entity by the completion timeout once the request stream has completed" in {
        assume(!tls, "one variant is enough")
        new RecycleSetup(_.withPersistentConnectionMaxRequests(1).withCompletionTimeout(500.millis)) {
          client.sendRequest(HttpRequest(uri = "/stream").addAttribute(requestIdAttr, RequestId("stream")))
          client.responsesIn.request(1)
          server.expectRequest().sendResponseWithEntityStream()
          val entityIn = client.expectResponse().entity.dataBytes.runWith(TestSink[ByteString]())
          entityIn.request(1)

          client.requestsOut.sendComplete()
          entityIn.expectNoMessage(200.millis)
          entityIn.expectError()
          client.responsesIn.expectComplete()
          server.binding.terminate(100.millis).futureValue
        }
      }

      "close the recycled connection once its entity has ended, also after a GOAWAY from the server" in {
        assume(!tls, "raw frames need a plaintext connection")
        new RawSetup {
          override def clientSettings: ClientConnectionSettings =
            super.clientSettings.mapHttp2Settings(_.withPersistentConnectionMaxRequests(1))

          sendGet("req1")
          val conn1 = nextConnection()
          val streamId1 = conn1.expectHeadersStreamId()
          conn1.sendHEADERS(streamId1, endStream = false, Seq(RawHeader(":status", "200")))
          val (_, entity1) = client.expectResponseWithStream()
          conn1.expectGoAwayErrorCode() shouldBe Http2Protocol.ErrorCode.NO_ERROR

          sendGet("req2")
          val conn2 = nextConnection()
          respondOk(conn2, conn2.expectHeadersStreamId())
          expectNextOk("req2")

          conn1.sendFrame(GoAwayFrame(streamId1, ErrorCode.NO_ERROR))
          conn1.sendDATA(streamId1, endStream = true, ByteString("hello"))
          entity1.expectUtf8EncodedString("hello")
          entity1.expectComplete()

          conn1.fromServer.expectCancellation()
          connectionProbe.expectNoMessage(100.millis)
          shutdown()
        }
      }
    }

    "not leak any stages if completed" should {
      "when waiting for a response" inAssertAllStagesStopped new TestSetup(tls) {
        client.sendRequest(
          HttpRequest(
            method = HttpMethods.POST,
            uri = "/ping1",
            entity = "ping",
            headers = headers.`Accept-Encoding`(HttpEncodings.gzip) :: Nil
          )
            .addAttribute(requestIdAttr, RequestId("ping"))
        )
        client.responsesIn.request(1)

        server.expectRequest()

        client.requestsOut.sendComplete()
        // await for all demux stages to timeout and complete (see completion-timeout on settings)
        Thread.sleep(150)
      }
    }
  }

  /** Minimal raw HTTP/2 server-side connection for custom-transport tests. */
  private class RawHttp2Connection(implicit system: ActorSystem) extends Http2FrameHpackSupport {
    val frameProbe: Http2FrameProbe = Http2FrameProbe()
    val fromServer: TestPublisher.Probe[ByteString] = TestPublisher.probe[ByteString]()

    override def frameProbeDelegate: Http2FrameProbe = frameProbe
    override def sendBytes(bytes: ByteString): Unit = fromServer.sendNext(bytes)

    def toClientFlow: Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] =
      Flow.fromSinkAndSource(frameProbe.sink, Source.fromPublisher(fromServer))
        .mapMaterializedValue(_ => Future.successful(Http.OutgoingConnection(
          InetSocketAddress.createUnresolved("localhost", 0),
          InetSocketAddress.createUnresolved("localhost", 0)
        )))

    def doHandshake(settings: immutable.Seq[Setting] = Nil): Unit = {
      frameProbe.plainDataProbe.expectBytes(Http2Protocol.ClientConnectionPreface)
      expectSETTINGS()
      sendFrame(SettingsFrame(settings))
      // Note: client may send request HEADERS before SETTINGS ACK when a request
      // is already queued at connection time, so we don't assert SETTINGS ACK here.
    }

    /** Stream id of the next HEADERS frame, skipping SETTINGS acks and window updates */
    def expectHeadersStreamId(): Int = {
      var header = frameProbe.expectFrameHeader()
      while (header.frameType != Http2Protocol.FrameType.HEADERS) {
        frameProbe.expectBytes(header.payloadLength)
        header = frameProbe.expectFrameHeader()
      }
      frameProbe.expectBytes(header.payloadLength)
      header.streamId
    }

    /** Stream id and decoded fields of the next HEADERS frame, skipping other frames */
    def expectRequestHeaders(): (Int, Seq[(String, String)]) = {
      var header = frameProbe.expectFrameHeader()
      while (header.frameType != Http2Protocol.FrameType.HEADERS) {
        frameProbe.expectBytes(header.payloadLength)
        header = frameProbe.expectFrameHeader()
      }
      header.streamId -> decodeHeaders(frameProbe.expectBytes(header.payloadLength))
    }

    /** The data of the request on the stream up to its end, skipping other frames */
    def expectRequestData(streamId: Int): ByteString = {
      var data = ByteString.empty
      var done = false
      while (!done) {
        val header = frameProbe.expectFrameHeader()
        val payload = frameProbe.expectBytes(header.payloadLength)
        if (header.frameType == Http2Protocol.FrameType.DATA && header.streamId == streamId) {
          data ++= payload
          done = Http2Protocol.Flags.END_STREAM.isSet(header.flags)
        }
      }
      data
    }

    /** Error code of the next GOAWAY frame, skipping other frames */
    def expectGoAwayErrorCode(): Http2Protocol.ErrorCode = {
      var header = frameProbe.expectFrameHeader()
      while (header.frameType != Http2Protocol.FrameType.GOAWAY) {
        frameProbe.expectBytes(header.payloadLength)
        header = frameProbe.expectFrameHeader()
      }
      val payload = frameProbe.expectBytes(header.payloadLength)
      Http2Protocol.ErrorCode.byId(payload.drop(4).iterator.getInt(java.nio.ByteOrder.BIG_ENDIAN))
    }

    def expectPingRoundTrip(): Unit = {
      val pingData = ByteString(1, 2, 3, 4, 5, 6, 7, 8)
      sendFrame(PingFrame(ack = false, pingData))
      var header = frameProbe.expectFrameHeader()
      // the client may still have to acknowledge the settings or update windows
      while (header.frameType != Http2Protocol.FrameType.PING) {
        frameProbe.expectBytes(header.payloadLength)
        header = frameProbe.expectFrameHeader()
      }
      require(frameProbe.expectBytes(header.payloadLength) == pingData)
    }

    def close(): Unit = {
      fromServer.sendComplete()
      frameProbe.plainDataProbe.cancel()
    }
  }

  case class ServerRequest(request: HttpRequest, promise: Promise[HttpResponse]) {
    lazy val entityAsString = Unmarshal(request.entity).to[String].futureValue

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

    /** Port of tcp connection as determined by remote-address attribute */
    def clientPort: Int = request.attribute(AttributeKeys.remoteAddress).get.getPort
  }

  class TestSetup(tls: Boolean) {
    def serverSettings: ServerSettings = ServerSettings(system)
    def clientSettings: ClientConnectionSettings =
      ClientConnectionSettings(system).withTransport(new ClientTransport {
        override def connectTo(host: String, port: Int, settings: ClientConnectionSettings)(implicit system: ActorSystem): Flow[ByteString, ByteString, Future[Http.OutgoingConnection]] = {
          Flow.fromGraph(KillSwitches.single[ByteString])
            .mapMaterializedValue { killer =>
              killProbe.ref ! killer
            }
            .viaMat(ClientTransport.TCP.connectTo(server.binding.localAddress.getHostString, server.binding.localAddress.getPort, settings)(system))(Keep.right)
            .addAttributes(Attributes.name("CustomTransport"))
        }
      })

    val killProbe = TestProbe()
    def killConnection(): Unit = killProbe.expectMsgType[UniqueKillSwitch].abort(new StreamTcpException("connection was killed"))

    object server {
      private lazy val requestProbe = TestProbe()
      private lazy val handler: HttpRequest => Future[HttpResponse] = { req =>
        val p = Promise[HttpResponse]()
        requestProbe.ref ! ServerRequest(req, p)
        p.future
      }
      lazy val binding = {
        val builder = Http().newServerAt("localhost", 0)
          .withSettings(serverSettings)

        (if (tls)
          builder.enableHttps(ExampleHttpContexts.exampleServerContext)
        else builder).bind(handler).futureValue
      }

      def expectRequest(): ServerRequest = requestProbe.expectMsgType[ServerRequest]
      def sendResponseFor(request: ServerRequest, response: HttpResponse): Unit =
        request.sendResponse(response)
    }
    lazy val connectionFlow = {
      val builder = Http().connectionTo("akka.example.org")
        .withCustomHttpsConnectionContext(ExampleHttpContexts.exampleClientContext)
        .withClientConnectionSettings(clientSettings)

      if (tls) builder.managedPersistentHttp2()
      else builder.managedPersistentHttp2WithPriorKnowledge()
    }

    object client {

      lazy val clientFlow = connectionFlow

      lazy val requestsOut = TestPublisher.probe[HttpRequest]()
      lazy val responsesIn = TestSubscriber.probe[HttpResponse]()
      Source.fromPublisher(requestsOut)
        .via(clientFlow)
        .runWith(Sink.fromSubscriber(responsesIn))

      def sendRequestWithEntityStream(
        requestId: String,
        method:    HttpMethod                = HttpMethods.POST,
        uri:       Uri                       = Uri./,
        headers:   immutable.Seq[HttpHeader] = Nil): TestPublisher.Probe[ByteString] = {
        val probe = TestPublisher.probe[ByteString]()
        sendRequest(
          HttpRequest(method, uri, headers, HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(probe)))
            .addAttribute(requestIdAttr, RequestId(requestId))
        )
        probe
      }
      def sendRequest(request: HttpRequest = HttpRequest()): Unit = requestsOut.sendNext(request)
      def expectResponse(): HttpResponse = responsesIn.requestNext()
      def expectResponseWithStream(): (HttpResponse, ByteStringSinkProbe) = {
        val res = expectResponse()
        val probe = ByteStringSinkProbe()
        res.entity.dataBytes.runWith(probe.sink)
        res -> probe
      }
    }

    def shutdown(): Unit = {
      client.requestsOut.sendComplete()
      // persistent connection should propagate close signal eventually

      server.binding.terminate(100.millis).futureValue
    }
  }

  implicit class InWithStoppedStages(name: String) {
    def inAssertAllStagesStopped(runTest: => TestSetup) =
      name in StreamTestKit.assertAllStagesStopped {
        val setup = runTest
        setup.shutdown()
        // and then assert that all stages, substreams in particular, are stopped
      }
  }
}
