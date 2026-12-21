/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model._
import akka.http.scaladsl.server.Directives._
import akka.http.scaladsl.server.Route
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.OverflowStrategy
import akka.stream.scaladsl.Keep
import akka.stream.scaladsl.Sink
import akka.stream.scaladsl.Source
import akka.util.ByteString

import scala.concurrent.duration._

class Http2MaxContentLengthSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    akka.http.server.parsing.max-content-length = 10
    akka.http.parsing.max-to-strict-bytes = 50
  """) {

  val route: Route = post {
    entity(as[String]) { body => complete(s"got ${body.length}") }
  }

  def withServer[T](limitUndeclared: Boolean, maxContentLength: Long = 10)(body: Http.ServerBinding => T): T = {
    val settings = ServerSettings(system)
      .mapHttp2Settings(_.withLimitUndeclaredLengthEntities(limitUndeclared))
    val binding = Http().newServerAt("127.0.0.1", 0)
      .withSettings(settings.withParserSettings(settings.parserSettings.withMaxContentLength(maxContentLength)))
      .bind(route).futureValue
    try body(binding)
    finally binding.terminate(1.second).futureValue
  }

  def sendPost(binding: Http.ServerBinding, entity: RequestEntity): HttpResponse = {
    val connection = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge()
    val (queue, response) = Source.queue[HttpRequest](10, OverflowStrategy.fail)
      .via(connection)
      .toMat(Sink.head)(Keep.both)
      .run()
    try {
      queue.offer(HttpRequest(HttpMethods.POST, "/", entity = entity))
      val result = response.futureValue
      result.withEntity(result.entity.toStrict(patience.timeout, Long.MaxValue).futureValue)
    } finally queue.complete()
  }

  def declared(length: Int): RequestEntity =
    HttpEntity(ContentTypes.`text/plain(UTF-8)`, length.toLong, Source.single(ByteString("x".repeat(length))))

  def undeclared(length: Int): RequestEntity =
    HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source(List.fill(length / 5)(ByteString("x".repeat(5)))))

  "An HTTP/2 server with max-content-length" should {
    "respond with 413 for an entity with an oversized declared content-length" in {
      withServer(limitUndeclared = false) { binding =>
        sendPost(binding, declared(100)).status should ===(StatusCodes.ContentTooLarge)
      }
    }
    "accept an entity with a declared content-length within the limit" in {
      withServer(limitUndeclared = false) { binding =>
        val response = sendPost(binding, declared(10))
        response.status should ===(StatusCodes.OK)
        response.entity should ===(HttpEntity("got 10"))
      }
    }
    "not limit an entity without declared content-length by default" in {
      withServer(limitUndeclared = false) { binding =>
        sendPost(binding, undeclared(40)).status should ===(StatusCodes.OK)
      }
    }
    "accept a request between max-to-strict-bytes and max-content-length" in {
      withServer(limitUndeclared = true, maxContentLength = 200) { binding =>
        sendPost(binding, undeclared(100)).status should ===(StatusCodes.OK)
        sendPost(binding, declared(100)).status should ===(StatusCodes.OK)
      }
    }
    "respond with 413 for a request above max-content-length that is above max-to-strict-bytes" in {
      withServer(limitUndeclared = true, maxContentLength = 200) { binding =>
        sendPost(binding, undeclared(205)).status should ===(StatusCodes.ContentTooLarge)
      }
    }
    "respond with 413 when collecting an entity without declared content-length over max-to-strict-bytes" in {
      withServer(limitUndeclared = false) { binding =>
        sendPost(binding, undeclared(100)).status should ===(StatusCodes.ContentTooLarge)
      }
    }
    "not limit an entity without declared content-length when max-content-length is infinite" in {
      withServer(limitUndeclared = true, maxContentLength = Long.MaxValue) { binding =>
        val response = sendPost(binding, undeclared(100))
        response.status should ===(StatusCodes.OK)
        response.entity should ===(HttpEntity("got 100"))
      }
    }
    "respond with 413 for an oversized entity without declared content-length if enabled" in {
      withServer(limitUndeclared = true) { binding =>
        sendPost(binding, undeclared(100)).status should ===(StatusCodes.ContentTooLarge)
      }
    }
  }
}
