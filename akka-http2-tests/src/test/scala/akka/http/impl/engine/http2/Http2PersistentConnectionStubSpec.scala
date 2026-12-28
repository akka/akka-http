/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.Done
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ AttributeKey, ContentTypes, HttpEntity, HttpRequest, HttpResponse, RequestResponseAssociation, StatusCode, StatusCodes }
import akka.http.scaladsl.settings.{ ClientConnectionSettings, Http2ClientSettings }
import akka.stream.{ KillSwitches, UniqueKillSwitch }
import akka.stream.scaladsl.{ Flow, Keep, Sink, Source }
import akka.stream.testkit.scaladsl.{ StreamTestKit, TestSink, TestSource }
import akka.stream.testkit.{ TestPublisher, TestSubscriber }
import akka.testkit.{ EventFilter, TestProbe }
import akka.util.ByteString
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

      class Connection(
        val requests:  TestSubscriber.Probe[HttpRequest],
        val responses: TestPublisher.Probe[HttpResponse],
        val connected: Promise[Http.OutgoingConnection])

      class Setup(changeSettings: Http2ClientSettings => Http2ClientSettings = identity) {
        val connections = TestProbe()
        // responses carry the attributes of the request, which include the tag the stage correlates them by
        var sent = Map.empty[Int, HttpRequest]
        val connectionFlow = Flow.fromSinkAndSourceMat(TestSink[HttpRequest](), TestSource[HttpResponse]()) { (requests, responses) =>
          val connected = Promise[Http.OutgoingConnection]()
          connections.ref ! new Connection(requests, responses, connected)
          connected.future
        }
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
            establish() // never takes the request, and reaches the max age
            expectConnection().connected.failure(new RuntimeException("boom"))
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
          establish()
          val second = establish()
          takeAndRemember(second, 1)
          respondTo(second, 1)
          expectResponse(1, StatusCodes.Accepted)
          completeAfter(second)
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
