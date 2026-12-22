/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package docs.http.scaladsl

import akka.http.scaladsl.server.RoutingSpec
import spray.json.DefaultJsonProtocol._
import spray.json.RootJsonFormat

object SprayJsonWebSocketExampleSpec {
  final case class Greeting(text: String)
  implicit val greetingFormat: RootJsonFormat[Greeting] = jsonFormat1(Greeting.apply)
}

class SprayJsonWebSocketExampleSpec extends RoutingSpec {
  import SprayJsonWebSocketExampleSpec._

  "spray-json WebSocket message (un)marshalling" in {
    //#websocket-message
    import scala.concurrent.Future

    import akka.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
    import akka.http.scaladsl.marshalling.Marshal
    import akka.http.scaladsl.model.ws.Message
    import akka.http.scaladsl.unmarshalling.Unmarshal

    val outgoing: Future[Message] = Marshal(Greeting("hello")).to[Message]
    //#websocket-message
    val message = outgoing.futureValue
    //#websocket-message
    val incoming: Future[Greeting] = Unmarshal(message).to[Greeting]
    //#websocket-message

    incoming.futureValue shouldEqual Greeting("hello")
  }

  "spray-json WebSocket message unmarshalling with explicit timeout" in {
    import akka.http.scaladsl.marshallers.sprayjson.SprayJsonSupport._
    import akka.http.scaladsl.model.ws.{ Message, TextMessage }
    val message: Message = TextMessage("""{"text":"hello"}""")

    //#websocket-message-explicit-timeout
    import scala.concurrent.Future
    import scala.concurrent.duration._

    val incoming: Future[Greeting] = sprayJsonMessageUnmarshallerWithTimeout[Greeting](10.seconds).apply(message)
    //#websocket-message-explicit-timeout

    incoming.futureValue shouldEqual Greeting("hello")
  }

  "spray-json WebSocket message unmarshalling with custom support object" in {
    import akka.http.scaladsl.model.ws.{ Message, TextMessage }
    import akka.http.scaladsl.unmarshalling.Unmarshal
    val message: Message = TextMessage("""{"text":"hello"}""")

    //#websocket-message-custom-timeout
    import scala.concurrent.duration._

    import akka.http.scaladsl.marshallers.sprayjson.SprayJsonSupport

    object MyJsonSupport extends SprayJsonSupport {
      override protected def sprayJsonMessageStrictTimeout: FiniteDuration = 10.seconds
    }
    import MyJsonSupport._
    //#websocket-message-custom-timeout

    Unmarshal(message).to[Greeting].futureValue shouldEqual Greeting("hello")
  }
}
