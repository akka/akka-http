/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import java.io.{ ByteArrayInputStream, ByteArrayOutputStream }
import java.time.format.DateTimeFormatter
import akka.http.shaded.com.twitter.hpack.{ Decoder, Encoder, HeaderListener }
import akka.event.{ LoggingAdapter, NoLogging }
import akka.http.impl.engine.rendering.DateHeaderRendering
import akka.http.scaladsl.model.headers._
import akka.util.ByteString
import akka.http.scaladsl.model.{ ContentType, ContentTypes, DateTime, HttpCharsets, HttpEntity, HttpHeader, MediaType, TransferEncodings }

import scala.collection.immutable.Seq
import scala.collection.immutable.VectorBuilder
import scala.util.Try
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.immutable

object MyCustomHeader extends ModeledCustomHeaderCompanion[MyCustomHeader] {
  override def name: String = "custom-header"
  override def parse(value: String): Try[MyCustomHeader] = ???
}
class MyCustomHeader(val value: String, val renderInResponses: Boolean) extends ModeledCustomHeader[MyCustomHeader] {
  override def companion = MyCustomHeader
  override def renderInRequests(): Boolean = false
}

class NamedCustomHeader(override val name: String, val value: String) extends CustomHeader {
  override def renderInRequests(): Boolean = true
  override def renderInResponses(): Boolean = true
}

class HttpMessageRenderingSpec extends AnyWordSpec with Matchers {

  "The request/response common header logic" should {

    "output headers" in {
      val builder = new VectorBuilder[(String, String)]
      val headers = Seq(
        ETag("tagetitag"),
        RawHeader("raw", "whatever"),
        new MyCustomHeader("whatever", renderInResponses = true)
      )
      renderServerHeaders(headers, builder)
      val out = builder.result()
      out.exists(_._1 == "etag") shouldBe true
      out.exists(_._1 == "raw") shouldBe true
      out.exists(_._1 == "custom-header") shouldBe true
    }

    "add a date header when none is present" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq.empty, builder)
      val date = builder.result().collectFirst {
        case ("date", str) => str
      }

      date.isDefined shouldBe true

      // just make sure it parses
      DateTimeFormatter.RFC_1123_DATE_TIME.parse(date.get)
    }

    "keep the date header if it already is present" in {
      val builder = new VectorBuilder[(String, String)]
      val originalDateTime = DateTime(1981, 3, 6, 20, 30, 24)
      renderServerHeaders(Seq(Date(originalDateTime)), builder)
      val date = builder.result().collectFirst {
        case ("date", str) => str
      }

      date shouldEqual Some(originalDateTime.toRfc1123DateTimeString)
    }

    "add server header if default provided (in server mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq.empty, builder, Some(("server", "default server")))
      val result = builder.result().find(_._1 == "server").map(_._2)
      result shouldEqual Some("default server")
    }

    "keep server header if explicitly provided (in server mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Server("explicit server")), builder, Some(("server", "default server")))
      val result = builder.result().find(_._1 == "server").map(_._2)
      result shouldEqual Some("explicit server")
    }

    "exclude explicit headers that is not valid for HTTP/2" in {
      val builder = new VectorBuilder[(String, String)]
      val invalidExplicitHeaders = Seq(
        Connection("whatever"),
        `Content-Length`(42L),
        `Content-Type`(ContentTypes.`application/json`),
        `Transfer-Encoding`(TransferEncodings.gzip)
      )
      renderServerHeaders(invalidExplicitHeaders, builder)
      builder.result().exists(_._1 != "date") shouldBe false
    }

    "exclude headers that should not be rendered in responses" in {
      val builder = new VectorBuilder[(String, String)]
      val shouldNotBeRendered = Seq(
        Host("example.com", 80),
        new MyCustomHeader("whatever", renderInResponses = false)
      )
      renderServerHeaders(shouldNotBeRendered, builder)
      val value1 = builder.result()
      value1.exists(_._1 != "date") shouldBe false
    }

    "exclude explicit raw headers that is not valid for HTTP/2 or should not be provided as raw headers" in {
      val builder = new VectorBuilder[(String, String)]
      val invalidRawHeaders = Seq(
        "connection", "content-length", "content-type", "transfer-encoding", "date", "server"
      ).map(name => RawHeader(name, "whatever"))
      renderServerHeaders(invalidRawHeaders, builder)
      builder.result().exists(_._1 != "date") shouldBe false
    }

    // Client-specific tests
    "add user-agent header if default provided (in client mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`("fancy browser")), builder)
      val result = builder.result().find(_._1 == "user-agent").map(_._2)
      result shouldEqual Some("fancy browser")
    }

    "keep user-agent header if explicitly provided (in client mode)" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`("fancier client")), builder, Some(("user-agent", "fancy browser")))
      val result = builder.result().find(_._1 == "user-agent").map(_._2)
      result shouldEqual Some("fancier client")
    }

    "drop an empty host header from a request, but keep other empty headers" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(RawHeader("Host", ""), RawHeader("x-empty", "")), builder)
      builder.result() shouldBe Seq("x-empty" -> "")
    }

    "keep an empty host header in a response" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader("Host", "")), builder)
      builder.result() should contain("host" -> "")
    }

    "exclude headers that should not be rendered in requests" in {
      val builder = new VectorBuilder[(String, String)]
      val shouldNotBeRendered = Seq(
        Host("example.com", 80),
        new MyCustomHeader("whatever", renderInResponses = false)
      )
      renderClientHeaders(shouldNotBeRendered, builder)
      val value1 = builder.result()
      value1.exists(_._1 == "date") shouldBe false
    }

    "drop a response header whose value contains CR, LF or NUL" in {
      Seq("v\r\nset-cookie: admin=1", "v\nset-cookie: admin=1", "v\rx", "v\u0000w").foreach { value =>
        val builder = new VectorBuilder[(String, String)]
        renderServerHeaders(Seq(RawHeader("x-a", value)), builder)
        builder.result().exists(_._1 == "x-a") shouldBe false
      }
    }

    "drop a request header whose value contains CR, LF or NUL" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(RawHeader("x-a", "v\r\nx-injected: 1")), builder)
      builder.result().exists(_._1 == "x-a") shouldBe false
    }

    "drop a header with an illegal field name" in {
      val builder = new VectorBuilder[(String, String)]
      val illegalNames = Seq(
        RawHeader("x-a\r\nset-cookie", "admin=1"),
        RawHeader("x a", "v"),
        RawHeader("x-a: b", "v")
      )
      renderServerHeaders(illegalNames, builder)
      builder.result().exists(_._1 != "date") shouldBe false
    }

    "drop an application-supplied pseudo-header" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader(":status", "404"), RawHeader(":path", "/x")), builder)
      val out = builder.result()
      out.exists(_._1 == ":status") shouldBe false
      out.exists(_._1 == ":path") shouldBe false
    }

    "drop a custom header that collides with an engine-managed field" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(
        Seq(new NamedCustomHeader("content-length", "123"), new NamedCustomHeader("content-type", "text/plain")), builder)
      val out = builder.result()
      out.exists(_._1 == "content-length") shouldBe false
      out.exists(_._1 == "content-type") shouldBe false
    }

    "render exactly one date and server field when custom headers of those names are set" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(
        Seq(new NamedCustomHeader("date", "custom"), new NamedCustomHeader("server", "custom")),
        builder,
        Some("server" -> "engine"))
      val out = builder.result()
      out.filter(_._1 == "date") should have size 1
      out.filter(_._1 == "date").head._2 should not be "custom"
      out.filter(_._1 == "server") shouldEqual Seq("server" -> "engine")
    }

    "render exactly one user-agent field when a custom header of that name is set" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(new NamedCustomHeader("user-agent", "custom")), builder, Some("user-agent" -> "engine"))
      builder.result().filter(_._1 == "user-agent") shouldEqual Seq("user-agent" -> "engine")
    }

    "drop custom te, connection and transfer-encoding headers" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(
        Seq(
          new NamedCustomHeader("te", "gzip"),
          new NamedCustomHeader("connection", "close"),
          new NamedCustomHeader("transfer-encoding", "chunked")),
        builder)
      builder.result().map(_._1) shouldEqual Seq("date")
    }

    "keep a custom te: trailers header" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(new NamedCustomHeader("te", "trailers")), builder)
      builder.result() should contain("te" -> "trailers")
    }

    "drop te, connection and transfer-encoding from trailers" in {
      HttpMessageRendering.trailerPairs(Seq(
        "te" -> "gzip", "Connection" -> "close", "Transfer-Encoding" -> "chunked", "x-ok" -> "fine"), NoLogging).map(_._1) shouldEqual Seq("x-ok")
    }

    "still add the engine server and date fields when the model headers are dropped as invalid" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Server(ProductVersion("bad\rvalue"))), builder, Some("server" -> "engine"))
      builder.result().filter(_._1 == "server") shouldEqual Seq("server" -> "engine")

      val clientBuilder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`(ProductVersion("bad\rvalue"))), clientBuilder, Some("user-agent" -> "engine"))
      clientBuilder.result().filter(_._1 == "user-agent") shouldEqual Seq("user-agent" -> "engine")
    }

    "drop injected and reserved fields from trailers" in {
      val rendered = HttpMessageRendering.trailerPairs(Seq(
        "x-ok" -> "fine",
        "x-a" -> "v\r\nset-cookie: admin=1",
        ":status" -> "500",
        "content-length" -> "5",
        "x bad" -> "v"
      ), NoLogging)
      rendered.map(_._1) should contain only "x-ok"
    }

    "log a dropped header value escaped and without raw CR or LF" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("x-a", "v\r\nset-cookie: admin=1")), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.debugs should have size 1
      log.debugs.head should (include("x-a") and include("\\r\\n") and not include "\r" and not include "\n")
    }

    "log a dropped header with an invalid name escaped" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("x\r\nbad", "v")), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.debugs should have size 1
      log.debugs.head should (not include "\r" and not include "\n")
    }

    "truncate a long dropped header value in the log" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      val secret = "s" * 200 + "\n"
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("x-a", secret)), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.debugs should have size 1
      log.debugs.head should not include ("s" * 100)
    }

    "log an invalid attribute trailer at debug level" in {
      val log = new RecordingLog
      val rendered = HttpMessageRendering.trailerPairs(Seq("x-ok" -> "fine", "x-a" -> "v\r\nbad"), log)
      rendered.map(_._1) should contain only "x-ok"
      log.debugs should have size 1
      log.warnings shouldBe empty
      log.debugs.head should (include("x-a") and not include "\r" and not include "\n")
    }

    "log an invalid LastChunk trailer field at debug level" in {
      val log = new RecordingLog
      val rendered = HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("x-a", "v\r\nbad")), log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      rendered shouldBe empty
      log.debugs should have size 1
      log.warnings shouldBe empty
    }

    "log a forwarded te header that is not trailers at debug level" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("te", "gzip")), builder, None, log, isServer = false, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      builder.result() shouldBe empty
      log.debugs should have size 1
      log.warnings shouldBe empty
    }

    "keep logging an explicit Content-Length header at warning level" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(`Content-Length`(5)), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.warnings should have size 1
      log.debugs shouldBe empty
    }

  }

  private class RecordingLog extends LoggingAdapter {
    val warnings = scala.collection.mutable.ArrayBuffer.empty[String]
    val debugs = scala.collection.mutable.ArrayBuffer.empty[String]
    def isErrorEnabled = true
    def isWarningEnabled = true
    def isInfoEnabled = true
    def isDebugEnabled = true
    protected def notifyError(message: String): Unit = ()
    protected def notifyError(cause: Throwable, message: String): Unit = ()
    protected def notifyWarning(message: String): Unit = synchronized { warnings += message }
    protected def notifyInfo(message: String): Unit = ()
    protected def notifyDebug(message: String): Unit = synchronized { debugs += message }
  }

  "Rendered values on the wire" should {
    // chars above 0xFF are truncated to their low byte by HPACK: U+010D -> CR, U+010A -> LF, U+0100 -> NUL
    val sneaky = Seq("v\u010D\u010Aset-cookie: admin=1", "a\u0100b", "a\u4F60", "\u010A", "a\u0101\u010D")

    def decode(pairs: Seq[(String, String)], huffman: Boolean): Seq[(String, String)] = {
      val ctor = classOf[Encoder].getDeclaredConstructor(classOf[Int], classOf[Boolean], classOf[Boolean], classOf[Boolean])
      ctor.setAccessible(true)
      val encoder = ctor.newInstance(Int.box(4096), Boolean.box(false), Boolean.box(huffman), Boolean.box(!huffman))
      val bos = new ByteArrayOutputStream()
      pairs.foreach { case (n, v) => encoder.encodeHeader(bos, n, v, false) }
      val out = Vector.newBuilder[(String, String)]
      val decoder = new Decoder(8192, 4096)
      decoder.decode(new ByteArrayInputStream(bos.toByteArray), new HeaderListener {
        def addHeader(name: String, value: String, parsed: AnyRef, sensitive: Boolean): AnyRef = { out += (name -> value); parsed }
      })
      out.result()
    }

    def noControlBytes(pairs: Seq[(String, String)]) =
      Seq(true, false).foreach { huffman =>
        decode(pairs, huffman).foreach {
          case (_, value) => value.filter(c => c == 0 || c == '\r' || c == '\n') shouldBe empty
        }
      }

    "not carry CR, LF or NUL for values with characters above 0xFF in headers" in {
      sneaky.foreach { value =>
        val builder = new VectorBuilder[(String, String)]
        renderServerHeaders(Seq(RawHeader("x-a", value)), builder)
        builder.result().exists(_._1 == "x-a") shouldBe false
        noControlBytes(builder.result())
      }
    }

    "not carry CR, LF or NUL for values with characters above 0xFF in trailers" in {
      val pairs = HttpMessageRendering.trailerPairs(sneaky.map("x-a" -> _) :+ ("x-ok" -> "fine"), NoLogging)
      pairs.map(_._1) should contain only "x-ok"
      noControlBytes(pairs)
    }

    "keep a value with characters up to 0xFF" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader("x-a", "caf\u00E9")), builder)
      builder.result().filter(_._1 == "x-a") shouldEqual Seq("x-a" -> "caf\u00E9")
    }
  }

  "Rendered values with surrounding whitespace" should {
    "be trimmed in headers" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader("x-ws", " v "), RawHeader("x-tab", "\t v w\t"), RawHeader("x-empty", " \t "), RawHeader("x-inner", "v\tw")), builder)
      val out = builder.result().toMap
      out("x-ws") shouldEqual "v"
      out("x-tab") shouldEqual "v w"
      out("x-empty") shouldEqual ""
      out("x-inner") shouldEqual "v\tw"
    }

    "be trimmed in trailers" in {
      HttpMessageRendering.trailerPairs(Seq("x-ws" -> " v ", "x-tab" -> "\tv\t", "x-in" -> "a b"), NoLogging) shouldEqual
        Seq("x-ws" -> "v", "x-tab" -> "v", "x-in" -> "a b")
    }

    "be trimmed in headers with whitespace on one side only" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader("x-lead", " v"), RawHeader("x-lead-tab", "\tv"), RawHeader("x-trail", "v "), RawHeader("x-trail-tab", "v\t")), builder)
      val out = builder.result().toMap
      out("x-lead") shouldEqual "v"
      out("x-lead-tab") shouldEqual "v"
      out("x-trail") shouldEqual "v"
      out("x-trail-tab") shouldEqual "v"
    }

    "be trimmed in trailers with whitespace on one side only" in {
      HttpMessageRendering.trailerPairs(Seq("x-lead" -> " v", "x-lead-tab" -> "\tv", "x-trail" -> "v ", "x-trail-tab" -> "v\t"), NoLogging) shouldEqual
        Seq("x-lead" -> "v", "x-lead-tab" -> "v", "x-trail" -> "v", "x-trail-tab" -> "v")
    }

    "keep an empty value" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(RawHeader("x-empty", "")), builder)
      builder.result().filter(_._1 == "x-empty") shouldEqual Seq("x-empty" -> "")
      HttpMessageRendering.trailerPairs(Seq("x-empty" -> ""), NoLogging) shouldEqual Seq("x-empty" -> "")
    }
  }

  "The rendered entity content type" should {
    // None if the content type cannot be rendered
    def contentTypeFields(entity: HttpEntity): Option[Seq[(String, String)]] = {
      val builder = new VectorBuilder[(String, String)]
      if (HttpMessageRendering.addContentHeaders(builder, entity)) Some(builder.result()) else None
    }
    def withParam(value: String) =
      ContentType(MediaType.customWithOpenCharset("text", "x", params = Map("a" -> value)), HttpCharsets.`UTF-8`)

    "be unchanged when valid" in {
      contentTypeFields(HttpEntity(ContentTypes.`application/json`, "{}")) shouldEqual
        Some(Seq("content-type" -> "application/json", "content-length" -> "2"))
      contentTypeFields(HttpEntity(ContentTypes.`text/plain(UTF-8)`, "a")).get.head shouldEqual ("content-type" -> "text/plain; charset=UTF-8")
    }

    "be rejected when a parameter value contains CR or LF" in {
      contentTypeFields(HttpEntity(withParam("x\r\ny: z"), "a")) shouldEqual None
    }

    "be rejected when a parameter value contains characters above 0xFF" in {
      contentTypeFields(HttpEntity(withParam("x\u010D\u010Ay: z"), "a")) shouldEqual None
    }

    "be rejected when the media type contains CR or LF" in {
      val ct = MediaType.customWithOpenCharset("text", "x\r\ny").toContentType(HttpCharsets.`UTF-8`)
      contentTypeFields(HttpEntity(ct, "a")) shouldEqual None
    }

    "be trimmed when the media type has trailing whitespace" in {
      val ct = ContentType(MediaType.customBinary("application", "x \t", MediaType.Compressible))
      contentTypeFields(HttpEntity(ct, ByteString("a"))).get.find(_._1 == "content-type").get._2 shouldEqual "application/x"
    }

    "be trimmed when the media type has leading whitespace" in {
      val ct = ContentType(MediaType.customBinary(" \tapplication", "x", MediaType.Compressible))
      contentTypeFields(HttpEntity(ct, ByteString("a"))).get.find(_._1 == "content-type").get._2 shouldEqual "application/x"
    }

    "not be rendered when the entity has no content type" in {
      contentTypeFields(HttpEntity.Empty) shouldEqual Some(Seq("content-length" -> "0"))
    }
  }

  "The peer id field" should {
    "be dropped when invalid, without breaking the message" in {
      Seq("bad\rvalue", "bad\nvalue", "bad\u0000value", "bad\u010D\u010Avalue").foreach { v =>
        val builder = new VectorBuilder[(String, String)]
        renderServerHeaders(Seq.empty, builder, Some("server" -> v))
        builder.result().exists(_._1 == "server") shouldBe false
        builder.result().exists(_._1 == "date") shouldBe true
        val cb = new VectorBuilder[(String, String)]
        renderClientHeaders(Seq.empty, cb, Some("user-agent" -> v))
        cb.result().exists(_._1 == "user-agent") shouldBe false
      }
    }

    "be trimmed" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq.empty, builder, Some("server" -> " engine/1 "))
      builder.result().filter(_._1 == "server") shouldEqual Seq("server" -> "engine/1")
    }
  }

  "Duplicate typed date, server and user-agent headers" should {
    "render one date field" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Date(DateTime(1981, 3, 6, 20, 30, 24)), Date(DateTime(1982, 3, 6, 20, 30, 24))), builder)
      builder.result().filter(_._1 == "date") shouldEqual Seq("date" -> DateTime(1981, 3, 6, 20, 30, 24).toRfc1123DateTimeString)
    }

    "render one date field in a request" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(Date(DateTime(1981, 3, 6, 20, 30, 24)), Date(DateTime(1982, 3, 6, 20, 30, 24))), builder)
      builder.result().filter(_._1 == "date") shouldEqual Seq("date" -> DateTime(1981, 3, 6, 20, 30, 24).toRfc1123DateTimeString)
    }

    "render the first server field" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Server("one"), Server("two")), builder, Some("server" -> "engine"))
      builder.result().filter(_._1 == "server") shouldEqual Seq("server" -> "one")
    }

    "render the first user-agent field" in {
      val builder = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(`User-Agent`("one"), `User-Agent`("two")), builder, Some("user-agent" -> "engine"))
      builder.result().filter(_._1 == "user-agent") shouldEqual Seq("user-agent" -> "one")
    }

    "render no user-agent field on a server and no server field on a client" in {
      val serverSide = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(`User-Agent`("one"), `User-Agent`("two")), serverSide)
      serverSide.result().filter(_._1 == "user-agent") shouldBe empty
      val clientSide = new VectorBuilder[(String, String)]
      renderClientHeaders(Seq(Server("one"), Server("two")), clientSide)
      clientSide.result().filter(_._1 == "server") shouldBe empty
    }

    "keep a later valid field when the first is invalid" in {
      val builder = new VectorBuilder[(String, String)]
      renderServerHeaders(Seq(Server(ProductVersion("bad\rvalue")), Server("two")), builder)
      builder.result().filter(_._1 == "server") shouldEqual Seq("server" -> "two")
    }
  }

  "Logging of dropped fields" should {
    "escape U+2028 and U+2029" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("x-a", "v\u2028fake\u2029line\r\n")), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.debugs should have size 1
      log.debugs.head should (not include "\u2028" and not include "\u2029" and include("\\u2028") and include("\\u2029"))
    }

    "truncate a long header name" in {
      val log = new RecordingLog
      val builder = new VectorBuilder[(String, String)]
      HttpMessageRendering.renderHeaders(Seq(new NamedCustomHeader("n" * 200, "v\r\n")), builder, None, log, isServer = true, shouldRenderAutoHeaders = false, dateHeaderRendering = DateHeaderRendering.Unavailable)
      log.debugs should have size 1
      log.debugs.head should not include ("n" * 100)
    }
  }

  private def noControlBytesIn(pairs: Seq[(String, String)]): Unit =
    pairs.foreach {
      case (_, value) => value.filter(c => c == 0 || c == '\r' || c == '\n' || c > 0xFF) shouldBe empty
    }

  private def renderClientHeaders(headers: immutable.Seq[HttpHeader], builder: VectorBuilder[(String, String)], peerIdHeader: Option[(String, String)] = None): Unit =
    HttpMessageRendering.renderHeaders(headers, builder, peerIdHeader, NoLogging, isServer = false, shouldRenderAutoHeaders = true, dateHeaderRendering = DateHeaderRendering.Unavailable)

  private def renderServerHeaders(headers: immutable.Seq[HttpHeader], builder: VectorBuilder[(String, String)], peerIdHeader: Option[(String, String)] = None): Unit =
    HttpMessageRendering.renderHeaders(headers, builder, peerIdHeader, NoLogging, isServer = true, shouldRenderAutoHeaders = true, dateHeaderRendering = new DateHeaderRendering {
      // fake date rendering
      override def renderHeaderPair(): (String, String) = "date" -> DateTime.now.toRfc1123DateTimeString
      override def renderHeaderBytes(): Array[Byte] = ???
      override def renderHeaderValue(): String = ???
    })
}
