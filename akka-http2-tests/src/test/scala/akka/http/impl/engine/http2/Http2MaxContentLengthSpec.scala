/*
 * Copyright (C) 2026 Lightbend Inc. <https://akka.io>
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

class Http2MaxContentLengthSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    akka.http.server.parsing.max-content-length = 10
  """) {

  val route: Route = post {
    entity(as[String]) { body => complete(s"got ${body.length}") }
  }

  def bindServer(limitUndeclared: Boolean) =
    Http().newServerAt("127.0.0.1", 0)
      .withSettings(ServerSettings(system).mapHttp2Settings(_.withLimitUndeclaredLengthEntities(limitUndeclared)))
      .bind(route).futureValue

  def sendPost(binding: Http.ServerBinding, entity: RequestEntity): HttpResponse = {
    val connection = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge()
    val (queue, response) = Source.queue[HttpRequest](10, OverflowStrategy.fail)
      .via(connection)
      .toMat(Sink.head)(Keep.both)
      .run()
    queue.offer(HttpRequest(HttpMethods.POST, "/", entity = entity))
    val result = response.futureValue
    val strict = result.entity.toStrict(patience.timeout).futureValue
    queue.complete()
    result.withEntity(strict)
  }

  def declared(length: Int): RequestEntity =
    HttpEntity(ContentTypes.`text/plain(UTF-8)`, length.toLong, Source.single(ByteString("x".repeat(length))))

  def undeclared(length: Int): RequestEntity =
    HttpEntity.Chunked.fromData(ContentTypes.`text/plain(UTF-8)`, Source(List.fill(length / 5)(ByteString("x".repeat(5)))))

  "An HTTP/2 server with max-content-length" should {
    "respond with 413 for an entity with an oversized declared content-length" in {
      val binding = bindServer(limitUndeclared = false)
      sendPost(binding, declared(100)).status should ===(StatusCodes.ContentTooLarge)
    }
    "accept an entity with a declared content-length within the limit" in {
      val binding = bindServer(limitUndeclared = false)
      val response = sendPost(binding, declared(10))
      response.status should ===(StatusCodes.OK)
      response.entity should ===(HttpEntity("got 10"))
    }
    "not limit an entity without declared content-length by default" in {
      val binding = bindServer(limitUndeclared = false)
      sendPost(binding, undeclared(100)).status should ===(StatusCodes.OK)
    }
    "respond with 413 for an oversized entity without declared content-length if enabled" in {
      val binding = bindServer(limitUndeclared = true)
      sendPost(binding, undeclared(100)).status should ===(StatusCodes.ContentTooLarge)
    }
  }
}
