/*
 * Copyright (C) 2026-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl

import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.model._
import akka.http.scaladsl.settings.ServerSettings
import akka.stream.{ ActorAttributes, Attributes }
import akka.stream.scaladsl.{ Flow, Sink, Source }

import com.typesafe.config.ConfigFactory

import scala.concurrent.Future
import scala.concurrent.duration._

class HandlerDispatcherSpec extends AkkaSpecWithMaterializer("""
    handler-dispatcher {
      type = Dispatcher
      executor = "thread-pool-executor"
      thread-pool-executor.fixed-pool-size = 2
    }
  """) {

  private def threadName = Thread.currentThread.getName

  private def requestThreadName(settings: ServerSettings)(bind: ServerBuilder => Future[Http.ServerBinding]): String = {
    val binding = bind(Http().newServerAt("127.0.0.1", 0).withSettings(settings)).futureValue
    try {
      val response = Http().singleRequest(HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")).futureValue
      response.entity.toStrict(3.seconds).futureValue.data.utf8String
    } finally binding.terminate(1.second).futureValue
  }

  private def handlerIsolatedInOwnIsland(inheritedDispatcher: String): Boolean = {
    val handler = Flow.fromMaterializer { (_, attributes) =>
      Flow[HttpRequest].map(_ => HttpResponse(entity = attributes.attributeList.contains(Attributes.AsyncBoundary).toString))
    }
    val response = Source.single(HttpRequest())
      .via(Http().handlerOnDispatcher(handler, ServerSettings(system).withHandlerDispatcher(Some("handler-dispatcher"))))
      .addAttributes(ActorAttributes.dispatcher(inheritedDispatcher))
      .runWith(Sink.head).futureValue
    response.entity.toStrict(3.seconds).futureValue.data.utf8String.toBoolean
  }

  private val configured = ServerSettings(system).withHandlerDispatcher(Some("handler-dispatcher"))

  "A server with a handler dispatcher" should {
    "run an async handler on that dispatcher" in {
      requestThreadName(configured)(_.bind(_ => Future.successful(HttpResponse(entity = threadName)))) should include("handler-dispatcher")
    }
    "run a sync handler on that dispatcher" in {
      requestThreadName(configured)(_.bindSync(_ => HttpResponse(entity = threadName))) should include("handler-dispatcher")
    }
    "run a handler flow on that dispatcher" in {
      requestThreadName(configured)(_.bindFlow(Flow[HttpRequest].map(_ => HttpResponse(entity = threadName)))) should include("handler-dispatcher")
    }
    "not add an async boundary if the stream already runs on the dispatcher" in {
      handlerIsolatedInOwnIsland(inheritedDispatcher = "handler-dispatcher") should ===(false)
    }
    "add an async boundary if the stream runs on another dispatcher" in {
      handlerIsolatedInOwnIsland(inheritedDispatcher = "akka.actor.default-dispatcher") should ===(true)
    }
    "fail binding if the dispatcher does not exist" in {
      val bad = ServerSettings(system).withHandlerDispatcher(Some("no-such-dispatcher"))
      val ex = Http().newServerAt("127.0.0.1", 0).withSettings(bad).bind(_ => Future.successful(HttpResponse())).failed.futureValue
      ex shouldBe an[IllegalArgumentException]
      ex.getMessage should include("no-such-dispatcher")
    }
    "clear the dispatcher with None or an empty value" in {
      configured.withHandlerDispatcher(None).handlerDispatcher should ===(None)
      configured.withHandlerDispatcher(Some("")).handlerDispatcher should ===(None)
    }
    "have no dispatcher by default" in {
      ServerSettings(system).handlerDispatcher should ===(None)
    }
    "pick up the dispatcher from config" in {
      val settings = ServerSettings(ConfigFactory.parseString("akka.http.server.handler-dispatcher = handler-dispatcher")
        .withFallback(system.settings.config))
      settings.handlerDispatcher should ===(Some("handler-dispatcher"))
    }
  }

  "A server without a handler dispatcher" should {
    "not run the handler on the handler dispatcher" in {
      requestThreadName(ServerSettings(system))(_.bind(_ => Future.successful(HttpResponse(entity = threadName)))) should not include "handler-dispatcher"
    }
  }
}

class HandlerDispatcherMaterializerSpec extends AkkaSpecWithMaterializer("""
    akka.stream.materializer.dispatcher = handler-dispatcher
    handler-dispatcher {
      type = Dispatcher
      executor = "thread-pool-executor"
      thread-pool-executor.fixed-pool-size = 2
    }
  """) {

  "A server on a materializer that uses the handler dispatcher" should {
    "not add an async boundary around the handler" in {
      val settings = ServerSettings(system).withHandlerDispatcher(Some("handler-dispatcher"))
      val handler = Flow.fromMaterializer { (_, attributes) =>
        Flow[HttpRequest].map(_ => HttpResponse(entity = attributes.attributeList.contains(Attributes.AsyncBoundary).toString))
      }
      val binding = Http().newServerAt("127.0.0.1", 0).withSettings(settings).bindFlow(handler).futureValue
      try {
        val response = Http().singleRequest(HttpRequest(uri = s"http://127.0.0.1:${binding.localAddress.getPort}/")).futureValue
        response.entity.toStrict(3.seconds).futureValue.data.utf8String should ===("false")
      } finally binding.terminate(1.second).futureValue
    }
  }
}
