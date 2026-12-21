/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.server.directives

import akka.http.scaladsl.model._
import akka.http.scaladsl.server.{ Route, RoutingSpec }
import akka.http.scaladsl.unmarshalling.{ FromEntityUnmarshaller, Unmarshaller }
import akka.stream.scaladsl.Source
import akka.util.ByteString

class EntitySizeLimitDirectivesSpec extends RoutingSpec {
  // a small default keeps the test cheap; the production default is 8m
  override def testConfigSource: String = super.testConfigSource + """
    akka.http.parsing.max-to-strict-bytes = 100
  """

  // streamed entities without a size limit of their own, like an HTTP/2 request without content-length
  def chunked(size: Int, contentType: ContentType = ContentTypes.`text/plain(UTF-8)`): RequestEntity =
    HttpEntity.Chunked.fromData(contentType, Source(List.fill(size / 10)(ByteString("0123456789"))))
  def form(fields: Int): RequestEntity =
    HttpEntity.Chunked.fromData(
      ContentTypes.`application/x-www-form-urlencoded`,
      Source(List.tabulate(fields)(i => ByteString(f"${if (i == 0) "" else "&"}f$i%04d=1"))))

  val echoLength: Route = entity(as[String]) { s => complete(s"${s.length}") }

  "entity(as[String])" should {
    "reject an entity without a size limit that is larger than max-to-strict-bytes" in {
      Post("/", chunked(200)) ~> Route.seal(echoLength) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
    "accept an entity with a withSizeLimit above max-to-strict-bytes" in {
      Post("/", chunked(200)) ~> withSizeLimit(1000) { echoLength } ~> check {
        responseAs[String] shouldEqual "200"
      }
    }
    "reject an entity over a withSizeLimit below max-to-strict-bytes" in {
      Post("/", chunked(60)) ~> Route.seal(withSizeLimit(50) { echoLength }) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
    "accept an entity with withoutSizeLimit" in {
      Post("/", chunked(200)) ~> withoutSizeLimit { echoLength } ~> check {
        responseAs[String] shouldEqual "200"
      }
    }
  }

  "an unmarshaller with an explicit maxBytes" should {
    "apply when passed explicitly to entity" in {
      val route = entity(Unmarshaller.messageUnmarshallerFromEntityUnmarshaller(Unmarshaller.limitedStringUnmarshaller(1000))) { s => complete(s"${s.length}") }
      Post("/", chunked(200)) ~> route ~> check {
        responseAs[String] shouldEqual "200"
      }
      Post("/", chunked(1010)) ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
    "apply to entity(as[String]) with a local implicit" in {
      val route = {
        implicit val um: FromEntityUnmarshaller[String] = Unmarshaller.limitedStringUnmarshaller(1000)
        entity(as[String]) { s => complete(s"${s.length}") }
      }
      val routeWithLowerLimit = {
        implicit val um: FromEntityUnmarshaller[String] = Unmarshaller.limitedStringUnmarshaller(50)
        entity(as[String]) { s => complete(s"${s.length}") }
      }
      Post("/", chunked(200)) ~> route ~> check {
        responseAs[String] shouldEqual "200"
      }
      Post("/", chunked(60)) ~> Route.seal(routeWithLowerLimit) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
    "apply to entity(as[FormData]) with a local implicit" in {
      val route = {
        implicit val um: FromEntityUnmarshaller[FormData] = Unmarshaller.limitedUrlEncodedFormDataUnmarshaller(1000)
        entity(as[FormData]) { form => complete(s"${form.fields.size}") }
      }
      // 20 fields, 159 bytes
      Post("/", form(20)) ~> route ~> check {
        responseAs[String] shouldEqual "20"
      }
      Post("/", form(20)) ~> Route.seal(entity(as[FormData]) { form => complete(s"${form.fields.size}") }) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
    "not loosen a lower withSizeLimit" in {
      val route = withSizeLimit(50) {
        entity(Unmarshaller.messageUnmarshallerFromEntityUnmarshaller(Unmarshaller.limitedStringUnmarshaller(1000))) { s => complete(s"${s.length}") }
      }
      Post("/", chunked(60)) ~> Route.seal(route) ~> check {
        status shouldEqual StatusCodes.ContentTooLarge
      }
    }
  }
}
