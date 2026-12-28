/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.Done
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ AttributeKey, AttributeKeys, ContentTypes, HttpEntity, HttpMethods, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCode, StatusCodes }
import akka.http.scaladsl.settings.{ ClientConnectionSettings, Http2ClientSettings }
import akka.stream.{ KillSwitches, UniqueKillSwitch }
import akka.stream.scaladsl.{ Flow, Keep, Sink, Source }
import akka.stream.testkit.scaladsl.{ StreamTestKit, TestSink, TestSource }
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.testkit.{ EventFilter, TestDuration, TestProbe }
import akka.util.ByteString
import org.reactivestreams.Publisher
import org.scalatest.concurrent.ScalaFutures

import java.net.InetSocketAddress
import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

/** Persistent connection tests against a stubbed connection flow, independent of any transport */
class Http2PersistentConnectionStubSpec extends AkkaSpecWithMaterializer with ScalaFutures {
  override def failOnSevereMessages: Boolean = true

  private val established = Http.OutgoingConnection(
    InetSocketAddress.createUnresolved("localhost", 0),
    InetSocketAddress.createUnresolved("localhost", 0))

  "The persistent connection" when {
    "the connection is closed before it is reported as established" should {
      class Setup(settings: Http2ClientSettings = ClientConnectionSettings(system).http2Settings) {
        val connections = TestProbe()
        val connectionRequests = TestProbe()
        val connectionFlow = Flow.fromSinkAndSourceMat(
          Flow[HttpRequest].viaMat(KillSwitches.single)(Keep.right).to(Sink.foreach(connectionRequests.ref ! _)),
          TestSource[HttpResponse]()) { (requests, responses) =>
            val connected = Promise[Http.OutgoingConnection]()
            connections.ref ! ((requests, responses, connected))
            connected.future
          }
        val requestsOut = TestPublisher.probe[HttpRequest]()
        val responsesIn = TestSubscriber.probe[HttpResponse]()
        Source.fromPublisher(requestsOut)
          .via(PersistentConnection.managedConnection(connectionFlow, settings))
          .runWith(Sink.fromSubscriber(responsesIn))

        responsesIn.request(1)
        requestsOut.sendNext(HttpRequest())

        def expectConnection(): (UniqueKillSwitch, TestPublisher.Probe[HttpResponse], Promise[Http.OutgoingConnection]) =
          connections.expectMsgType[(UniqueKillSwitch, TestPublisher.Probe[HttpResponse], Promise[Http.OutgoingConnection])]

        def closeThenEstablish(close: (UniqueKillSwitch, TestPublisher.Probe[HttpResponse]) => Unit): Unit = {
          val (requests, responses, connected) = expectConnection()
          responses.expectRequest() // make sure the stream is running
          close(requests, responses)
          connectionRequests.expectNoMessage(100.millis) // let the stage see the close first
          connected.success(established)
        }

        def expectDeliveredOnNewConnection(): Unit = {
          val (_, responses, connected) = expectConnection()
          connected.success(established)
          val request = connectionRequests.expectMsgType[HttpRequest]
          responses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(request.attributes))
          responsesIn.expectNext().status shouldBe StatusCodes.Accepted

          requestsOut.sendComplete()
          responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "reconnect when the connection failed" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          closeThenEstablish((_, responses) => responses.sendError(new RuntimeException("boom")))
          expectDeliveredOnNewConnection()
        }
      }

      "reconnect when the connection completed" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          closeThenEstablish((_, responses) => responses.sendComplete())
          expectDeliveredOnNewConnection()
        }
      }

      "reconnect when the connection cancelled the requests" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          var cancelled: TestPublisher.Probe[HttpResponse] = null
          closeThenEstablish { (requests, responses) => cancelled = responses; requests.shutdown() }
          cancelled.expectCancellation()
          expectDeliveredOnNewConnection()
        }
      }

      "fail the pending request and then the stream when all attempts are used" in StreamTestKit.assertAllStagesStopped {
        new Setup(ClientConnectionSettings(system).http2Settings.withMaxPersistentAttempts(2)) {
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            closeThenEstablish((_, responses) => responses.sendComplete())
            val cause = new RuntimeException("boom")
            closeThenEstablish((_, responses) => responses.sendError(cause))
            responsesIn.expectNext().status shouldBe StatusCodes.ServiceUnavailable
            val failure = responsesIn.expectError()
            failure.getMessage should startWith("Connection failed after")
            failure.getCause shouldBe cause
          }
          connections.expectNoMessage(100.millis)
        }
      }

      def expectGiveUpCause(close: (UniqueKillSwitch, TestPublisher.Probe[HttpResponse]) => Unit): Throwable = {
        var cause: Throwable = null
        new Setup(ClientConnectionSettings(system).http2Settings.withMaxPersistentAttempts(1)) {
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            closeThenEstablish(close)
            responsesIn.expectNext().status shouldBe StatusCodes.ServiceUnavailable
            cause = responsesIn.expectError().getCause
          }
        }
        cause
      }

      "report that the connection was closed when there is no failure" in StreamTestKit.assertAllStagesStopped {
        expectGiveUpCause((_, responses) => responses.sendComplete()).getMessage shouldBe
          "connection closed before it was established"
      }

      "report that the connection was closed when the requests are cancelled without a failure" in StreamTestKit.assertAllStagesStopped {
        expectGiveUpCause((requests, _) => requests.shutdown()).getMessage shouldBe
          "connection closed before it was established"
      }

      "prefer the failure of the response side over that of the request side" in StreamTestKit.assertAllStagesStopped {
        val failure = new RuntimeException("responses failed")
        expectGiveUpCause { (requests, responses) =>
          requests.abort(new RuntimeException("requests failed"))
          responses.sendError(failure)
        } shouldBe failure
      }

      "keep the failure of the response side when the request side fails after it" in StreamTestKit.assertAllStagesStopped {
        val failure = new RuntimeException("responses failed")
        expectGiveUpCause { (requests, responses) =>
          responses.sendError(failure)
          Thread.sleep(100) // let the stage see the response side first
          requests.abort(new RuntimeException("requests failed"))
        } shouldBe failure
      }

      "report the failure of the request side" in StreamTestKit.assertAllStagesStopped {
        val failure = new RuntimeException("requests failed")
        expectGiveUpCause((requests, _) => requests.abort(failure)) shouldBe failure
      }

      "back off before the next attempt" in StreamTestKit.assertAllStagesStopped {
        new Setup(ClientConnectionSettings(system).http2Settings.withBaseConnectionBackoff(500.millis).withMaxConnectionBackoff(2.seconds)) {
          closeThenEstablish((_, responses) => responses.sendComplete())
          connections.expectNoMessage(400.millis)
          expectDeliveredOnNewConnection()
        }
      }
    }

    "requests are waiting while the connection is lost" should {
      case class Id(n: Int) extends RequestResponseAssociation
      val idKey = AttributeKey[Id]("id")
      val signalsKey = AttributeKey[Seq[PersistentConnection.GoAwaySignal]]("signals")

      class Connection(
        val requests:  TestSubscriber.Probe[HttpRequest],
        val responses: TestPublisher.Probe[HttpResponse],
        val connected: Promise[Http.OutgoingConnection],
        val managed:   PersistentConnection.Managed) {
        def goAway(receivedRequests: Int): Unit =
          managed.report(PersistentConnection.GoAwayReceived(receivedRequests))
      }

      class Setup(changeSettings: Http2ClientSettings => Http2ClientSettings = identity) {
        val connections = TestProbe()
        // responses carry the attributes of the request, which include the tag the stage correlates them by
        var sent = Map.empty[Int, HttpRequest]
        val connectionFlow = Flow.fromMaterializer { (_, attributes) =>
          Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]()) { (requests, responses) =>
            val connected = Promise[Http.OutgoingConnection]()
            connections.ref ! new Connection(requests, responses, connected, attributes.get[PersistentConnection.Managed].get)
            connected.future
          }
            // reports from the thread of the stage, as the demux does, so they are handled together
            .via(Flow[HttpResponse].mapConcat(response =>
              response.attribute(signalsKey).fold(List(response)) { signals =>
                signals.foreach(attributes.get[PersistentConnection.Managed].get.report)
                Nil
              }))
        }.mapMaterializedValue(_.flatten)
        val requestsOut = TestPublisher.probe[HttpRequest]()
        val responsesIn = TestSubscriber.probe[HttpResponse]()
        Source.fromPublisher(requestsOut)
          .via(PersistentConnection.managedConnection(connectionFlow, changeSettings(ClientConnectionSettings(system).http2Settings)))
          .runWith(Sink.fromSubscriber(responsesIn))

        def send(n: Int): Unit = requestsOut.sendNext(HttpRequest().addAttribute(idKey, Id(n)))
        def expectConnection(): Connection = connections.expectMsgType[Connection]
        def establish(): Connection = {
          val connection = expectConnection()
          connection.connected.success(established)
          connection
        }
        def takeAndRemember(connection: Connection, n: Int): Unit = {
          val request = connection.requests.requestNext()
          request.attribute(idKey) shouldBe Some(Id(n))
          sent += n -> request
        }
        def respondTo(connection: Connection, n: Int): Unit =
          connection.responses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(sent(n).attributes))
        def expectResponse(n: Int, status: StatusCode): Unit = {
          val response = responsesIn.expectNext()
          response.attribute(idKey) shouldBe Some(Id(n))
          response.status shouldBe status
        }
        def reportTogether(connection: Connection, signals: PersistentConnection.GoAwaySignal*): Unit =
          connection.responses.sendNext(HttpResponse().addAttribute(signalsKey, signals))
        def completeAfter(connection: Connection): Unit = {
          requestsOut.sendComplete()
          connection.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "keep the pending 502 responses when a new request arrives" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          first.requests.request(1)
          first.responses.sendComplete()
          expectResponse(1, StatusCodes.BadGateway)

          send(3)
          val second = establish()
          takeAndRemember(second, 3)
          responsesIn.request(1)
          expectResponse(2, StatusCodes.BadGateway)

          responsesIn.request(1)
          respondTo(second, 3)
          expectResponse(3, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "reconnect without downstream demand and deliver the response once there is demand" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.requests.request(1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()

          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          respondTo(second, 2)
          responsesIn.expectNoMessage(100.millis)
          responsesIn.request(1)
          expectResponse(2, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "send the request over a new connection when the connection closed before taking it" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          establish().responses.sendComplete()

          val second = establish()
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "count a connection that closed before taking a request as a failed attempt" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(2)) {
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            responsesIn.request(1)
            send(1)
            establish().responses.sendComplete()
            establish().responses.sendComplete()
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectError().getMessage shouldBe "Connection failed after 2 attempts"
          }
        }
      }

      "send the request when the request stream completes while connecting" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val connection = expectConnection()
          requestsOut.sendComplete()
          responsesIn.expectNoMessage(100.millis)
          connection.connected.success(established)
          takeAndRemember(connection, 1)
          respondTo(connection, 1)
          expectResponse(1, StatusCodes.Accepted)
          connection.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "send the request when the request stream completes during backoff" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withBaseConnectionBackoff(500.millis).withMaxConnectionBackoff(2.seconds)) {
          responsesIn.request(1)
          send(1)
          expectConnection().connected.failure(new RuntimeException("boom"))
          requestsOut.sendComplete()

          val connection = establish()
          takeAndRemember(connection, 1)
          respondTo(connection, 1)
          expectResponse(1, StatusCodes.Accepted)
          connection.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "send the request when the request stream completes before the connection takes it" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val connection = establish()
          requestsOut.sendComplete()
          responsesIn.expectNoMessage(100.millis)
          takeAndRemember(connection, 1)
          connection.requests.request(1).expectComplete()
          respondTo(connection, 1)
          expectResponse(1, StatusCodes.Accepted)
          connection.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "deliver all 502 responses when the request stream has completed" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          send(3)
          takeAndRemember(first, 3)
          requestsOut.sendComplete()
          first.requests.request(1).expectComplete()
          first.responses.sendComplete()

          expectResponse(1, StatusCodes.BadGateway)
          responsesIn.request(2)
          expectResponse(2, StatusCodes.BadGateway)
          expectResponse(3, StatusCodes.BadGateway)
          responsesIn.expectComplete()
        }
      }

      "not use an attempt when an idle connection is closed" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)

          responsesIn.request(1)
          first.responses.sendComplete()
          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "give up after five attempts and complete when the request stream has completed and there is no limit" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = expectConnection()
          requestsOut.sendComplete()
          responsesIn.expectNoMessage(100.millis)

          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            first.connected.failure(new RuntimeException("boom"))
            for (_ <- 2 to 4) expectConnection().connected.failure(new RuntimeException("boom"))
            val fifth = expectConnection()
            responsesIn.expectNoMessage(100.millis)
            fifth.connected.failure(new RuntimeException("boom"))
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectComplete()
          }
          connections.expectNoMessage(100.millis)
        }
      }

      "count the attempts made before the request stream completed when there is no limit" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withBaseConnectionBackoff(Duration.Zero)) {
          responsesIn.request(1)
          send(1)
          for (_ <- 1 to 2) expectConnection().connected.failure(new RuntimeException("boom"))
          val third = expectConnection()
          requestsOut.sendComplete()
          responsesIn.expectNoMessage(100.millis)

          EventFilter.warning(message = "HTTP/2 persistent connection failed after 7 attempts, giving up", occurrences = 1).intercept {
            third.connected.failure(new RuntimeException("boom"))
            for (_ <- 1 to 4) expectConnection().connected.failure(new RuntimeException("boom"))
            val response = responsesIn.expectNext()
            response.status shouldBe StatusCodes.ServiceUnavailable
            response.entity.asInstanceOf[HttpEntity.Strict].data.utf8String shouldBe "Connection failed after 7 attempts"
            responsesIn.expectComplete()
          }
          connections.expectNoMessage(100.millis)
        }
      }

      "count the attempts again after a connection served a request" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(3).withBaseConnectionBackoff(Duration.Zero)) {
          responsesIn.request(1)
          send(1)
          expectConnection().connected.failure(new RuntimeException("boom"))
          val first = establish()
          takeAndRemember(first, 1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()

          EventFilter.warning(message = "HTTP/2 persistent connection failed after 3 attempts, giving up", occurrences = 1).intercept {
            responsesIn.request(1)
            send(2)
            for (_ <- 1 to 3) expectConnection().connected.failure(new RuntimeException("boom"))
            expectResponse(2, StatusCodes.ServiceUnavailable)
            responsesIn.expectError().getMessage shouldBe "Connection failed after 3 attempts"
          }
        }
      }

      "restart the backoff when the attempt limit starts" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withBaseConnectionBackoff(100.millis).withMaxConnectionBackoff(10.seconds)) {
          responsesIn.request(1)
          send(1)
          for (_ <- 1 to 3) expectConnection().connected.failure(new RuntimeException("boom"))
          requestsOut.sendComplete()
          expectConnection().connected.failure(new RuntimeException("boom"))

          // 100 to 200ms from the base again, at least 800ms if the backoff continued
          val connection = connections.expectMsgType[Connection](600.millis)
          connection.connected.success(established)
          takeAndRemember(connection, 1)
          respondTo(connection, 1)
          expectResponse(1, StatusCodes.Accepted)
          connection.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "keep the attempt limit after the connection was recycled" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(2).withPersistentConnectionMaxAge(1.second)) {
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            responsesIn.request(1)
            send(1)
            val first = establish() // never takes the request, and reaches the max age
            val second = expectConnection()
            first.responses.sendComplete() // the demux closes a recycled connection
            second.connected.failure(new RuntimeException("boom"))
            val last = expectConnection()
            responsesIn.expectNoMessage(100.millis)
            last.connected.failure(new RuntimeException("boom"))
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectError()
          }
        }
      }

      "report the failure of a connection that fails before taking the request" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          val cause = new RuntimeException("boom")
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            responsesIn.request(1)
            send(1)
            establish().responses.sendError(cause)
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectError().getCause shouldBe cause
          }
        }
      }

      "report the failure of the request side of a connection that cancels before taking the request" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          val cause = new RuntimeException("requests failed")
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            responsesIn.request(1)
            send(1)
            val connection = establish()
            connection.requests.ensureSubscription()
            connection.requests.cancel(cause)
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectError().getCause shouldBe cause
          }
        }
      }

      "keep the attempt limit when the request stream has completed" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(2)) {
          responsesIn.request(1)
          send(1)
          val first = expectConnection()
          requestsOut.sendComplete()
          first.connected.failure(new RuntimeException("boom"))

          val second = establish()
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "answer with 503 and complete when the request stream has completed and the attempt limit is used up" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(2)) {
          responsesIn.request(1)
          send(1)
          val first = expectConnection()
          requestsOut.sendComplete()
          EventFilter.warning(message = "HTTP/2 persistent connection failed after 2 attempts, giving up", occurrences = 1).intercept {
            first.connected.failure(new RuntimeException("boom"))
            establish().responses.sendComplete()
            expectResponse(1, StatusCodes.ServiceUnavailable)
            responsesIn.expectComplete()
          }
          connections.expectNoMessage(100.millis)
        }
      }

      "complete after the 503 when the request stream completes while the 503 waits for demand" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          responsesIn.request(1)
          send(1)
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            val first = establish()
            takeAndRemember(first, 1)
            first.requests.request(1)
            // the 502 takes the demand, so the 503 has to wait
            first.responses.sendComplete()
            expectResponse(1, StatusCodes.BadGateway)
            send(2)
            establish().responses.sendComplete()
            requestsOut.sendComplete()
            responsesIn.expectNoMessage(100.millis)
          }
          responsesIn.request(1)
          expectResponse(2, StatusCodes.ServiceUnavailable)
          responsesIn.expectComplete()
        }
      }

      "not use an attempt when the max age is reached before the request is taken" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1).withPersistentConnectionMaxAge(1.second)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          val second = establish()
          first.responses.sendComplete() // the demux closes a recycled connection
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "keep the max age of the new connection when the old one ends" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionMaxAge(1.second)) {
          responsesIn.request(2)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)

          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)

          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()

          second.managed.recycle.future.futureValue // recycled by age
          second.responses.sendComplete() // the demux closes a recycled connection
          requestsOut.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "increase the backoff for connections that close before taking the request" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withBaseConnectionBackoff(300.millis).withMaxConnectionBackoff(5.seconds)) {
          responsesIn.request(1)
          send(1)
          establish().responses.sendComplete()
          establish().responses.sendComplete()
          establish().responses.sendComplete()
          connections.expectNoMessage(900.millis) // at least 1.2s with growth, at most 600ms without
          val fourth = establish()
          takeAndRemember(fourth, 1)
          respondTo(fourth, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(fourth)
        }
      }

      "answer each request once when a timeout closes the connection without demand" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionRequestTimeout(2.seconds)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)

          EventFilter.warning(start = "HTTP/2 persistent connection request timed out", occurrences = 1).intercept {
            send(2)
            takeAndRemember(first, 2)
            Thread.sleep(1000)
            send(3)
            takeAndRemember(first, 3)
            Thread.sleep(1400) // request 2 has timed out, request 3 has not
          }
          first.responses.sendComplete()
          Thread.sleep(200) // nothing is emitted without demand, so there is nothing to wait for
          responsesIn.request(5)
          expectResponse(2, StatusCodes.GatewayTimeout)
          expectResponse(3, StatusCodes.BadGateway)
          responsesIn.expectNoMessage(100.millis)

          requestsOut.sendComplete()
          responsesIn.expectComplete()
        }
      }

      def sendStreamed(setup: Setup): TestPublisher.Probe[ByteString] = {
        val entity = TestPublisher.probe[ByteString]()
        setup.requestsOut.sendNext(HttpRequest(
          method = HttpMethods.POST,
          entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.fromPublisher(entity))).addAttribute(idKey, Id(1)))
        entity
      }

      "resend each request once when two GOAWAYs arrive together" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(0)
          first.goAway(1) // the request reached the connection between the two
          first.responses.sendComplete()
          val second = establish()
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "handle a GOAWAY that arrives before the connection is established" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = expectConnection()
          first.requests.ensureSubscription().request(1) // takes the request as soon as the connection is established
          first.goAway(0)
          Thread.sleep(100.millis.dilated.toMillis) // let the stage see the signal first
          first.connected.success(established)
          takeAndRemember(first, 1)
          val second = establish()
          takeAndRemember(second, 1)
          first.responses.sendComplete()
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "send requests again in the order it sent them before" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          (2 to 6).foreach { n => send(n); takeAndRemember(first, n) }
          first.goAway(0)
          val second = establish()
          (1 to 6).foreach(takeAndRemember(second, _))
          first.responses.sendComplete()
          (1 to 6).foreach { n =>
            respondTo(second, n)
            if (n > 1) responsesIn.request(1)
            expectResponse(n, StatusCodes.Accepted)
          }
          completeAfter(second)
        }
      }

      "cancel the entity of a request that it did not send and no longer sends again" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          val entity = sendStreamed(this)
          (1 to 4).foreach { _ =>
            val connection = establish()
            connection.requests.requestNext()
            connection.goAway(0)
            connection.responses.sendComplete()
          }
          entity.expectSubscription().expectCancellation()
          val response = responsesIn.expectNext()
          response.status shouldBe StatusCodes.BadGateway
          response.attribute(AttributeKeys.peerClosedStream).get.streamId shouldBe 1
          requestsOut.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "send a request again although the connection completes right after its GOAWAY" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.responses.sendComplete()
          first.goAway(0)
          val second = establish()
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
        }
      }

      "keep the request side open until every request that is sent again is sent" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(2)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          requestsOut.sendComplete()
          Thread.sleep(100.millis.dilated.toMillis)
          first.goAway(0)
          first.responses.sendComplete()
          val second = establish()
          takeAndRemember(second, 1)
          takeAndRemember(second, 2)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "send a request again before a new one" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(2)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.requests.request(1) // the stage asks for the next request
          Thread.sleep(100.millis.dilated.toMillis)
          first.goAway(0)
          Thread.sleep(100.millis.dilated.toMillis)
          send(2)
          Thread.sleep(100.millis.dilated.toMillis) // the new request now waits next to the one to send again
          val second = establish()
          takeAndRemember(second, 1)
          takeAndRemember(second, 2)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          first.responses.sendComplete()
          completeAfter(second)
        }
      }

      "send a refused request again before one that the server did not receive" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(2)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          reportTogether(first, PersistentConnection.GoAwayReceived(1), PersistentConnection.Refused(1, sent(1).attributes))
          val second = establish()
          takeAndRemember(second, 1)
          takeAndRemember(second, 2)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          first.responses.sendComplete()
          completeAfter(second)
        }
      }

      "take no more than the maximum number of requests when one of them is sent again" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionMaxRequests(2)) {
          responsesIn.request(3)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          second.requests.request(2) // demand is left after the request that is sent again
          Thread.sleep(100.millis.dilated.toMillis)
          first.managed.report(PersistentConnection.Refused(1, sent(1).attributes))
          takeAndRemember(second, 1)
          send(3)
          second.requests.expectNoMessage(100.millis)

          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          second.responses.sendComplete() // the demux closes a recycled connection
          val third = establish()
          takeAndRemember(third, 3)
          respondTo(third, 3)
          expectResponse(3, StatusCodes.Accepted)
          first.responses.sendComplete()
          completeAfter(third)
        }
      }

      "keep a new request waiting when a request that is sent again took the demand" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.requests.request(1)
          Thread.sleep(100.millis.dilated.toMillis) // let the stage see the demand first
          first.managed.report(PersistentConnection.Refused(1, sent(1).attributes))
          first.requests.expectNext().attribute(idKey) shouldBe Some(Id(1))
          send(2)
          takeAndRemember(first, 2)
          respondTo(first, 1)
          respondTo(first, 2)
          expectResponse(1, StatusCodes.Accepted)
          responsesIn.request(1)
          expectResponse(2, StatusCodes.Accepted)
          completeAfter(first)
        }
      }

      "report the stream id of each request that it gives up" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          first.goAway(0)
          first.responses.sendComplete()
          (1 to 3).foreach { _ =>
            val connection = establish()
            takeAndRemember(connection, 1)
            takeAndRemember(connection, 2)
            connection.goAway(0)
            connection.responses.sendComplete()
          }
          responsesIn.expectNext().attribute(AttributeKeys.peerClosedStream).get.streamId shouldBe 1
          responsesIn.request(1)
          responsesIn.expectNext().attribute(AttributeKeys.peerClosedStream).get.streamId shouldBe 3
          requestsOut.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "wait for an old connection when the request stream completes while connecting" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionRequestTimeout(500.millis)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.goAway(1)
          val second = expectConnection()
          responsesIn.request(1)
          expectResponse(2, StatusCodes.GatewayTimeout)
          requestsOut.sendComplete()
          responsesIn.request(1)
          responsesIn.expectNoMessage(100.millis)
          second.connected.success(established)
          first.responses.sendComplete()
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "complete after the old connection when it gives up and the request stream has completed" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          send(2)
          requestsOut.sendComplete()
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            expectConnection().connected.failure(new RuntimeException("refused"))
            expectResponse(2, StatusCodes.ServiceUnavailable)
          }

          responsesIn.request(2)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          responsesIn.expectNoMessage(100.millis)
          first.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "cancel the entity of a waiting request when it gives up" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          responsesIn.request(1)
          val entity = sendStreamed(this)
          val first = establish()
          first.requests.requestNext()
          first.goAway(0)
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            expectConnection().connected.failure(new RuntimeException("refused"))
            entity.expectSubscription().expectCancellation()
          }
          responsesIn.expectNext().status shouldBe StatusCodes.ServiceUnavailable
          first.responses.sendComplete()
          responsesIn.expectError()
        }
      }

      "cancel the entity of a waiting request when the response stream is cancelled" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          val entity = sendStreamed(this)
          val first = establish()
          first.requests.requestNext()
          first.goAway(0)
          val second = expectConnection()
          responsesIn.cancel()
          entity.expectSubscription().expectCancellation()
          second.connected.success(established)
        }
      }

      "complete once a waiting request has timed out, without waiting for the backoff" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionRequestTimeout(500.millis)
          .withBaseConnectionBackoff(10.seconds).withMaxConnectionBackoff(30.seconds)) {
          responsesIn.request(1)
          val entity = sendStreamed(this)
          val first = establish()
          first.requests.requestNext()
          requestsOut.sendComplete()
          first.goAway(0)
          first.responses.sendComplete()
          expectConnection().connected.failure(new RuntimeException("refused"))
          expectResponse(1, StatusCodes.GatewayTimeout)
          entity.expectSubscription().expectCancellation()
          responsesIn.expectComplete()
        }
      }

      "complete the request side when a waiting request times out and the connection takes none" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionRequestTimeout(500.millis)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          requestsOut.sendComplete()
          first.goAway(0)
          first.responses.sendComplete()
          val second = establish() // never asks for a request
          second.requests.expectSubscription()
          expectResponse(1, StatusCodes.GatewayTimeout)
          second.requests.expectComplete()
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "answer a request refused after it gave up, and take no more requests" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withMaxPersistentAttempts(1)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          send(2)
          takeAndRemember(first, 2)
          first.goAway(2)
          send(3)
          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            expectConnection().connected.failure(new RuntimeException("refused"))
            expectResponse(3, StatusCodes.ServiceUnavailable)
          }
          requestsOut.expectCancellation()

          first.managed.report(PersistentConnection.Refused(3, sent(2).attributes))
          responsesIn.request(1)
          expectResponse(2, StatusCodes.BadGateway)

          responsesIn.request(1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()
          responsesIn.request(1)
          responsesIn.expectError()
        }
      }

      "complete the request side of an old connection when the request stream completes" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          Thread.sleep(100.millis.dilated.toMillis) // let the stage see the GOAWAY first
          requestsOut.sendComplete()
          first.requests.expectComplete()
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "complete the request side of a connection that drains after the request stream completed" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          requestsOut.sendComplete()
          second.goAway(1)
          second.requests.expectComplete()
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.responses.sendComplete()
          responsesIn.request(1)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      def expectCompletedOnceOldIsDone(oldIsDone: (Setup, Connection) => Unit): Unit =
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          send(2)
          val second = establish()
          takeAndRemember(second, 2)
          respondTo(second, 2)
          expectResponse(2, StatusCodes.Accepted)
          requestsOut.sendComplete()
          second.requests.expectNoMessage(100.millis) // the old connection may still refuse a request
          responsesIn.request(1)
          oldIsDone(this, first)
          second.requests.expectComplete()
          first.responses.sendComplete()
          second.responses.sendComplete()
          responsesIn.expectComplete()
        }

      "complete the request side once the old connection has delivered its responses" in StreamTestKit.assertAllStagesStopped {
        expectCompletedOnceOldIsDone { (setup, first) =>
          setup.respondTo(first, 1)
          setup.expectResponse(1, StatusCodes.Accepted)
        }
      }

      "complete the request side once the old connection has ended" in StreamTestKit.assertAllStagesStopped {
        expectCompletedOnceOldIsDone { (setup, first) =>
          first.responses.sendComplete()
          setup.expectResponse(1, StatusCodes.BadGateway)
        }
      }

      def drainingWithRequestInFlight(check: (Setup, Connection) => Unit): Unit =
        new Setup {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          Thread.sleep(100.millis.dilated.toMillis) // let the stage see the GOAWAY first
          check(this, first)
        }

      "fail an old connection when the request stream fails" in StreamTestKit.assertAllStagesStopped {
        drainingWithRequestInFlight { (setup, first) =>
          val failure = new RuntimeException("requests failed")
          setup.requestsOut.sendError(failure)
          first.requests.expectError(failure)
          setup.responsesIn.expectError(failure)
        }
      }

      "close an old connection when the response stream is cancelled" in StreamTestKit.assertAllStagesStopped {
        drainingWithRequestInFlight { (setup, first) =>
          setup.responsesIn.cancel()
          first.requests.expectComplete()
          first.responses.expectCancellation()
        }
      }

      "not recycle a connection that already got a GOAWAY" in StreamTestKit.assertAllStagesStopped {
        new Setup(_.withPersistentConnectionMaxRequests(1)) {
          responsesIn.request(1)
          send(1)
          val first = establish()
          takeAndRemember(first, 1)
          first.goAway(1)
          respondTo(first, 1)
          expectResponse(1, StatusCodes.Accepted)
          first.requests.expectNoMessage(100.millis) // its responses may still have entities
          requestsOut.sendComplete()
          first.requests.expectComplete()
          first.responses.sendComplete()
          responsesIn.expectComplete()
        }
      }
    }

    "the connection is drained after a GOAWAY without having received a request" should {
      class Setup(settings: Http2ClientSettings = ClientConnectionSettings(system).http2Settings) {
        val connections = TestProbe()
        @volatile var connected: Future[Http.OutgoingConnection] = Future.successful(established)
        val connectionFlow = Flow.fromMaterializer { (_, attributes) =>
          Flow.fromSinkAndSourceMat(Sink.asPublisher[HttpRequest](false), TestSource[HttpResponse]()) { (requests, responses) =>
            connections.ref ! ((requests, responses, attributes.get[PersistentConnection.Managed].get))
            connected
          }
        }.mapMaterializedValue(_.flatten)
        val requestsOut = TestPublisher.probe[HttpRequest]()
        val responsesIn = TestSubscriber.probe[HttpResponse]()
        Source.fromPublisher(requestsOut)
          .via(PersistentConnection.managedConnection(connectionFlow, settings))
          .runWith(Sink.fromSubscriber(responsesIn))

        responsesIn.request(1)
        requestsOut.sendNext(HttpRequest())

        /** The first request on the next connection and the responses of that connection, which `drain` uses */
        def expectRequest(): (HttpRequest, TestPublisher.Probe[HttpResponse]) = {
          val (requests, responses, managed) =
            connections.expectMsgType[(Publisher[HttpRequest], TestPublisher.Probe[HttpResponse], PersistentConnection.Managed)]
          val received = TestSubscriber.probe[HttpRequest]()
          requests.subscribe(received)
          signals += responses -> managed
          requestsOf += responses -> received
          (received.requestNext(), responses)
        }
        var signals = Map.empty[TestPublisher.Probe[HttpResponse], PersistentConnection.Managed]
        var requestsOf = Map.empty[TestPublisher.Probe[HttpResponse], TestSubscriber.Probe[HttpRequest]]

        /** A GOAWAY of a server that did not receive any request */
        def drain(responses: TestPublisher.Probe[HttpResponse]): Unit = {
          signals(responses).report(PersistentConnection.GoAwayReceived(receivedRequests = 0))
          responses.sendComplete()
        }
      }

      "send it again over a new connection" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          drain(expectRequest()._2)

          val (request, responses) = expectRequest()
          responses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(request.attributes))
          responsesIn.expectNext().status shouldBe StatusCodes.Accepted

          requestsOut.sendComplete()
          responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "send a streamed entity again that the server did not receive" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          val entity = HttpEntity(ContentTypes.`application/octet-stream`, Source.single(ByteString("ping")))
          drain(expectRequest()._2) // the first request has a strict entity
          val (first, firstResponses) = expectRequest()
          firstResponses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(first.attributes))
          responsesIn.expectNext()

          responsesIn.request(1)
          requestsOut.sendNext(HttpRequest(method = HttpMethods.POST, entity = entity))
          requestsOf(firstResponses).requestNext().entity shouldBe entity // sent on the connection that then drains
          signals(firstResponses).report(PersistentConnection.GoAwayReceived(receivedRequests = 1))

          val (request, responses) = expectRequest()
          request.entity shouldBe entity
          responses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(request.attributes))
          responsesIn.expectNext().status shouldBe StatusCodes.Accepted

          requestsOut.sendComplete()
          firstResponses.sendComplete()
          responses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "answer it with a 502 that carries REFUSED_STREAM after it was sent four times" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          (1 to 4).foreach(_ => drain(expectRequest()._2))

          val response = responsesIn.expectNext()
          response.status shouldBe StatusCodes.BadGateway
          response.attribute(AttributeKeys.peerClosedStream).get.errorCode shouldBe "REFUSED_STREAM"
          connections.expectNoMessage(100.millis)

          requestsOut.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "answer it with a 503 and complete when no connection can be made after the request stream completed" in StreamTestKit.assertAllStagesStopped {
        new Setup(ClientConnectionSettings(system).http2Settings.withBaseConnectionBackoff(Duration.Zero)) {
          val (_, responses) = expectRequest()
          connected = Future.failed(new RuntimeException("refused"))
          requestsOut.sendComplete()

          EventFilter.warning(start = "HTTP/2 persistent connection failed after", occurrences = 1).intercept {
            drain(responses)
            responsesIn.expectNext().status shouldBe StatusCodes.ServiceUnavailable
            responsesIn.expectComplete()
          }
          (1 to 5).foreach(_ => connections.expectMsgType[Any])
          connections.expectNoMessage(100.millis)
        }
      }
    }

    "the connection emits a response that matches no pending request" should {
      class Setup {
        val connectionRequests = TestProbe()
        val connectionResponses = TestPublisher.probe[HttpResponse]()
        val connectionFlow = Flow.fromSinkAndSourceMat(
          Sink.foreach[HttpRequest](connectionRequests.ref ! _),
          Source.fromPublisher(connectionResponses))((_, _) => Future.successful(established))
        val requestsOut = TestPublisher.probe[HttpRequest]()
        val responsesIn = TestSubscriber.probe[HttpResponse]()
        Source.fromPublisher(requestsOut)
          .via(PersistentConnection.managedConnection(connectionFlow, ClientConnectionSettings(system).http2Settings))
          .runWith(Sink.fromSubscriber(responsesIn))

        requestsOut.sendNext(HttpRequest())
        responsesIn.request(1)
        val request = connectionRequests.expectMsgType[HttpRequest]

        def sendUnmatched(entity: HttpEntity.Chunked): Unit =
          EventFilter.warning(start = "Dropping HTTP/2 response", occurrences = 1).intercept {
            connectionResponses.sendNext(HttpResponse(entity = entity))
          }

        def expectStillDelivering(): Unit = {
          responsesIn.expectNoMessage(100.millis)
          connectionResponses.sendNext(HttpResponse(StatusCodes.Accepted).withAttributes(request.attributes))
          responsesIn.expectNext().status shouldBe StatusCodes.Accepted

          requestsOut.sendComplete()
          connectionResponses.sendComplete()
          responsesIn.expectComplete()
        }
      }

      "cancel its entity, log a warning and keep delivering responses" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          val unmatchedEntity = TestPublisher.probe[ByteString]()
          sendUnmatched(HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, Source.fromPublisher(unmatchedEntity)))
          unmatchedEntity.expectCancellation()

          expectStillDelivering()
        }
      }

      "cancel an endless entity" in StreamTestKit.assertAllStagesStopped {
        new Setup {
          val cancelled = Promise[Done]()
          val endless = Source.repeat(ByteString("x")).watchTermination() { (_, done) => cancelled.completeWith(done); () }
          sendUnmatched(HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, endless))
          cancelled.future.futureValue shouldBe Done

          expectStillDelivering()
        }
      }
    }
  }
}
