/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ HttpRequest, StatusCode, StatusCodes, Uri }
import akka.http.scaladsl.server.Directives._
import akka.http.scaladsl.server.Route
import akka.stream.scaladsl.{ Sink, Source }

class Http2DeepPathSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    akka.jvm-exit-on-fatal-error = off
    akka.http.server.http2.max-header-list-size = 1m
    akka.http.server.http2.max-header-block-size = 1m
  """) {

  val route: Route =
    concat(
      path("x")(complete("x")),
      pathPrefix("a") {
        pathEnd(complete("end")) ~ pathPrefix("a")(complete("deep"))
      },
      pathSuffix("zzz")(complete("suffix")),
      complete("fallback"))

  val binding = Http().newServerAt("127.0.0.1", 0).bind(route).futureValue
  val connection = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge()

  def get(path: String): (StatusCode, String) = {
    val response = Source.single(HttpRequest(uri = Uri.Empty.withPath(Uri.Path(path))))
      .via(connection).runWith(Sink.head).futureValue
    val body = response.entity.toStrict(patience.timeout).futureValue.data.utf8String
    (response.status, body)
  }

  val depth = 100000

  "An HTTP/2 server" should {
    "handle a very deep :path with pathPrefix" in {
      get("/a".repeat(depth)) should ===((StatusCodes.OK, "deep"))
    }
    "handle a very deep :path with a trailing slash" in {
      get("/a".repeat(depth) + "/") should ===((StatusCodes.OK, "deep"))
    }
    "handle a very deep :path with dot segments" in {
      get("/." + "/a".repeat(depth)) should ===((StatusCodes.OK, "deep"))
    }
    "handle a very deep :path with pathSuffix" in {
      get("/b".repeat(depth) + "/zzz") should ===((StatusCodes.OK, "suffix"))
    }
    "still serve requests afterwards" in {
      get("/x") should ===((StatusCodes.OK, "x"))
    }
  }
}
