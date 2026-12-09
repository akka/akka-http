/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.rendering

import akka.actor.ActorSystem
import akka.event.NoLogging
import akka.http.impl.util._
import akka.http.scaladsl.model.HttpEntity._
import akka.http.scaladsl.model.HttpMethods._
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.headers._
import akka.stream.scaladsl._
import akka.testkit._
import akka.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Try

class HeaderInjectionRenderingSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  implicit val system: ActorSystem = ActorSystem(getClass.getSimpleName)
  override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

  private val requestRenderer = new HttpRequestRendererFactory(None, 64, NoLogging)
  private val responseRenderer = new HttpResponseRendererFactory(None, 64, NoLogging, new DateHeaderRendering {
    override def renderHeaderPair(): (String, String) = ???
    override def renderHeaderBytes(): Array[Byte] = "Date: x\r\n".asciiBytes
    override def renderHeaderValue(): String = ???
  })

  private def await[T](f: scala.concurrent.Future[T]): Try[T] = Try(Await.result(f, 3.seconds.dilated))

  def renderResponse(response: => HttpResponse): Try[String] =
    Try(response).flatMap { r =>
      await(Source.single(ResponseRenderingContext(r)).via(responseRenderer.renderer).runWith(Sink.seq)
        .map(_.map { case ResponseRenderingOutput.HttpData(b) => b; case _ => ByteString.empty }.reduceLeft(_ ++ _).utf8String)(system.dispatcher))
    }

  def renderRequest(request: => HttpRequest): Try[String] =
    Try(request).flatMap { r =>
      await(requestRenderer.renderToSource(RequestRenderingContext(r, Host(new InetSocketAddress("test.com", 8080))))
        .runWith(Sink.seq).map(_.reduceLeft(_ ++ _).utf8String)(system.dispatcher))
    }

  private def chunked(parts: ChunkStreamPart*) = Chunked(ContentTypes.`text/plain(UTF-8)`, Source(parts.toList))

  private def rejected(rendered: Try[String]) =
    withClue(s"rendered: $rendered") {
      rendered.isFailure shouldBe true
      rendered.failed.get shouldBe an[IllegalArgumentException]
    }

  // the server answers a response that cannot be rendered with a 500 response instead
  private def replacedBy500(rendered: Try[String]) =
    withClue(s"rendered: $rendered") {
      rendered.get should startWith("HTTP/1.1 500 Internal Server Error\r\n")
      rendered.get should not include "Injected"
    }

  // the renderer writes each char as its low byte, so U+010D U+010A become CR LF
  private val wide = "x\u010D\u010AInjected: yes\u010D\u010AX: y"

  "Rendering should reject CR/LF" - {
    "in chunk trailer header value (response)" in {
      rejected(renderResponse(HttpResponse(entity = chunked(Chunk("a"), LastChunk(trailer = List(RawHeader("X-Trailer", "a\r\nInjected: yes")))))))
    }
    "in chunk trailer header name (response)" in {
      rejected(renderResponse(HttpResponse(entity = chunked(Chunk("a"), LastChunk(trailer = List(RawHeader("X-T\r\nInjected", "a")))))))
    }
    "in chunk trailer header (request)" in {
      rejected(renderRequest(HttpRequest(POST, "/", entity = chunked(Chunk("a"), LastChunk(trailer = List(RawHeader("X-Trailer", "a\r\nInjected: yes")))))))
    }
    "in chunk extension of a chunk (response)" in {
      rejected(renderResponse(HttpResponse(entity = chunked(Chunk(ByteString("a"), "x=1\r\nInjected: yes"), LastChunk))))
    }
    "in chunk extension of the last chunk (response)" in {
      rejected(renderResponse(HttpResponse(entity = chunked(Chunk("a"), LastChunk("x=1\r\nInjected: yes")))))
    }
    "in chunk extension (request)" in {
      rejected(renderRequest(HttpRequest(POST, "/", entity = chunked(Chunk(ByteString("a"), "x=1\nInjected: yes"), LastChunk))))
    }
    "in status reason phrase" in {
      replacedBy500(renderResponse(HttpResponse(StatusCodes.custom(299, "Fine\r\nInjected: yes"))))
    }
    "in status reason phrase (HTTP/1.0)" in {
      replacedBy500(renderResponse(HttpResponse(StatusCodes.custom(299, "Fine\r\nInjected: yes"), protocol = HttpProtocols.`HTTP/1.0`)))
    }
    "in media type subtype of the entity content type (response)" in {
      replacedBy500(renderResponse(HttpResponse(entity = HttpEntity(
        MediaType.customWithOpenCharset("text", "x\r\nInjected: yes").toContentType(HttpCharsets.`UTF-8`), "a"))))
    }
    "in media type parameter of the entity content type (response)" in {
      replacedBy500(renderResponse(HttpResponse(entity = HttpEntity(
        MediaType.customWithOpenCharset("text", "x", params = Map("p" -> "v\r\nInjected: yes")).toContentType(HttpCharsets.`UTF-8`), "a"))))
    }
    "in binary media type of the entity content type (response)" in {
      replacedBy500(renderResponse(HttpResponse(entity = HttpEntity(
        ContentType(MediaType.customBinary("application", "x\nInjected: yes", MediaType.Compressible)), ByteString("a")))))
    }
    "in custom charset of the entity content type (response)" in {
      replacedBy500(renderResponse(HttpResponse(entity = HttpEntity(
        ContentType(MediaTypes.`text/plain`, HttpCharset.custom("utf-8\r\nInjected: yes")), ByteString("a")))))
    }
    "in entity content type (request)" in {
      rejected(renderRequest(HttpRequest(POST, "/", entity = HttpEntity(
        MediaType.customWithOpenCharset("text", "x\r\nInjected: yes").toContentType(HttpCharsets.`UTF-8`), "a"))))
    }
    "in status reason phrase written as chars with CR or LF as low byte" in {
      replacedBy500(renderResponse(HttpResponse(StatusCodes.custom(299, wide))))
      replacedBy500(renderResponse(HttpResponse(StatusCodes.custom(299, wide), protocol = HttpProtocols.`HTTP/1.0`)))
    }
    "in entity content type written as chars with CR or LF as low byte" in {
      replacedBy500(renderResponse(HttpResponse(entity = HttpEntity(
        MediaType.customWithOpenCharset("text", wide).toContentType(HttpCharsets.`UTF-8`), "a"))))
    }
    "in raw request URI written as chars with CR or LF as low byte" in {
      rejected(renderRequest(HttpRequest(GET, "/", headers = List(`Raw-Request-URI`("/a HTTP/1.1" + wide)))))
    }
    "in raw request URI" in {
      rejected(renderRequest(HttpRequest(GET, "/", headers = List(`Raw-Request-URI`("/a HTTP/1.1\r\nInjected: yes\r\nX: ")))))
    }
    "without echoing the rejected value in the message" in {
      val r = renderRequest(HttpRequest(GET, "/", headers = List(`Raw-Request-URI`("/a\r\nSecret-Value"))))
      r.failed.get.getMessage should not include "Secret-Value"
    }
  }

  "Rendering should keep valid values" - {
    "custom reason, extension, trailer and content type" in {
      val ct = MediaType.customWithOpenCharset("text", "x", params = Map("p" -> "a b")).toContentType(HttpCharsets.`UTF-8`)
      val out = renderResponse(HttpResponse(
        StatusCodes.custom(299, "Fine thing"),
        entity = Chunked(ct, Source(List(Chunk(ByteString("a"), "x=1"), LastChunk("y=2", List(RawHeader("X-T", "v"))))))))
      out.get should include("HTTP/1.1 299 Fine thing\r\n")
      out.get should include("Content-Type: text/x; p=\"a b\"; charset=UTF-8\r\n")
      out.get should include("1;x=1\r\na\r\n0;y=2\r\nX-T: v\r\n\r\n")
    }
  }
}
