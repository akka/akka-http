/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.Done
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse, StatusCodes }
import akka.http.scaladsl.settings.{ ClientConnectionSettings, Http2ClientSettings }
import akka.stream.{ KillSwitches, UniqueKillSwitch }
import akka.stream.scaladsl.{ Flow, Keep, Sink, Source }
import akka.stream.testkit.scaladsl.{ StreamTestKit, TestSource }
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
          closeThenEstablish((requests, _) => requests.shutdown())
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
