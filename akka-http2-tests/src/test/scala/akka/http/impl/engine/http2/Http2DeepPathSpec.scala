/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.util.AkkaSpecWithMaterializer
import akka.http.scaladsl.Http
import akka.http.scaladsl.model.{ HttpRequest, StatusCode, StatusCodes, Uri }
import akka.http.scaladsl.model.headers.Location
import akka.http.scaladsl.server.Directives._
import akka.http.scaladsl.server.Route
import akka.stream.scaladsl.{ Sink, Source }

class Http2DeepPathSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    akka.http.server.parsing.max-uri-length = 1m
    akka.jvm-exit-on-fatal-error = off
  """) {

  val route: Route =
    concat(
      path("x")(complete("x")),
      pathPrefix("a") {
        pathEnd(complete("end")) ~ pathPrefix("a")(complete("deep"))
      },
      pathSuffix("zzz")(complete("suffix")),
      pathPrefix("missing") {
        // The Location header would repeat the deep path, so only the status is checked.
        mapResponseHeaders(_.filterNot(_.isInstanceOf[Location])) {
          redirectToTrailingSlashIfMissing(StatusCodes.Found)(complete("slash present"))
        }
      },
      pathPrefix("present") {
        mapResponseHeaders(_.filterNot(_.isInstanceOf[Location])) {
          redirectToNoTrailingSlashIfPresent(StatusCodes.Found)(complete("slash missing"))
        }
      },
      pathPrefix("needslash") {
        ignoreTrailingSlash {
          extractUnmatchedPath(p => if (p.endsWithSlash) complete("had slash") else reject)
        }
      },
      pathPrefix("noslash") {
        ignoreTrailingSlash {
          extractUnmatchedPath(p => if (p.endsWithSlash) reject else complete("had no slash"))
        }
      },
      complete("fallback"))

  val binding = Http().newServerAt("127.0.0.1", 0).bind(route).futureValue
  val connection = Http().connectionTo("127.0.0.1").toPort(binding.localAddress.getPort).http2WithPriorKnowledge()

  def get(path: String): (StatusCode, String) = {
    val response = Source.single(HttpRequest(uri = Uri.Empty.withPath(Uri.Path(path))))
      .via(connection).runWith(Sink.head).futureValue
    val body = response.entity.toStrict(patience.timeout).futureValue.data.utf8String
    (response.status, body)
  }

  val depth = 90000

  "An HTTP/2 server" should {
    "handle a very deep :path with pathPrefix" in {
      get("/a".repeat(depth)) should ===((StatusCodes.OK, "deep"))
    }
    "handle a very deep :path with a trailing slash" in {
      get("/a".repeat(depth) + "/") should ===((StatusCodes.OK, "deep"))
    }
    "redirect a very deep :path without trailing slash" in {
      get("/missing" + "/a".repeat(depth))._1 should ===(StatusCodes.Found)
      get("/missing" + "/a".repeat(depth) + "/") should ===((StatusCodes.OK, "slash present"))
    }
    "redirect a very deep :path with trailing slash" in {
      get("/present" + "/a".repeat(depth) + "/")._1 should ===(StatusCodes.Found)
      get("/present" + "/a".repeat(depth)) should ===((StatusCodes.OK, "slash missing"))
    }
    "ignore the trailing slash of a very deep :path" in {
      get("/needslash" + "/a".repeat(depth)) should ===((StatusCodes.OK, "had slash"))
      get("/noslash" + "/a".repeat(depth) + "/") should ===((StatusCodes.OK, "had no slash"))
    }
    "handle a very deep :path with dot segments" in {
      get("/." + "/a".repeat(depth)) should ===((StatusCodes.OK, "deep"))
    }
    "handle a very deep :path with pathSuffix" in {
      get("/c".repeat(depth) + "/zzz") should ===((StatusCodes.OK, "suffix"))
    }
    "still serve requests afterwards" in {
      get("/x") should ===((StatusCodes.OK, "x"))
    }
  }
}
