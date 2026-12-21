/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.Done
import akka.http.impl.engine.http2.client.PersistentConnection
import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ ContentTypes, HttpEntity, HttpRequest, HttpResponse, StatusCodes }
import akka.http.scaladsl.settings.ClientConnectionSettings
import akka.stream.scaladsl.{ Flow, Sink, Source }
import akka.stream.testkit.scaladsl.StreamTestKit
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

  "The persistent connection" when {
    "the connection emits a response that matches no pending request" should {
      class Setup {
        val connectionRequests = TestProbe()
        val connectionResponses = TestPublisher.probe[HttpResponse]()
        val connectionFlow = Flow.fromSinkAndSourceMat(
          Sink.foreach[HttpRequest](connectionRequests.ref ! _),
          Source.fromPublisher(connectionResponses))((_, _) =>
            Future.successful(Http.OutgoingConnection(
              InetSocketAddress.createUnresolved("localhost", 0),
              InetSocketAddress.createUnresolved("localhost", 0))))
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
