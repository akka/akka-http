/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model._
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.OverflowStrategy
import akka.stream.scaladsl.{ Keep, Sink, Source }

import scala.concurrent.Future
import scala.concurrent.duration._

class Http2HandlerDispatcherSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    handler-dispatcher {
      type = Dispatcher
      executor = "thread-pool-executor"
      thread-pool-executor.fixed-pool-size = 2
    }
  """) {

  private def threadName = Thread.currentThread.getName

  private def handlerThread(settings: ServerSettings, http2: Boolean): String = {
    val binding = Http().newServerAt("127.0.0.1", 0).withSettings(settings)
      .bind(_ => Future.successful(HttpResponse(entity = threadName))).futureValue
    try {
      val port = binding.localAddress.getPort
      val response =
        if (http2) {
          val connection = Http().connectionTo("127.0.0.1").toPort(port).http2WithPriorKnowledge()
          val (queue, response) = Source.queue[HttpRequest](10, OverflowStrategy.fail).via(connection).toMat(Sink.head)(Keep.both).run()
          try {
            queue.offer(HttpRequest(uri = "/"))
            response.futureValue
          } finally queue.complete()
        } else Http().singleRequest(HttpRequest(uri = s"http://127.0.0.1:$port/")).futureValue
      response.entity.toStrict(3.seconds).futureValue.data.utf8String
    } finally binding.terminate(1.second).futureValue
  }

  private val configured = ServerSettings(system).withHandlerDispatcher(Some("handler-dispatcher"))

  "An HTTP/2 enabled server with a handler dispatcher" should {
    "run the handler on that dispatcher for HTTP/2 requests" in {
      handlerThread(configured, http2 = true) should include("handler-dispatcher")
    }
    "run the handler on that dispatcher for HTTP/1.1 requests" in {
      handlerThread(configured, http2 = false) should include("handler-dispatcher")
    }
    "not use the handler dispatcher by default" in {
      handlerThread(ServerSettings(system), http2 = true) should not include "handler-dispatcher"
    }
  }
}
