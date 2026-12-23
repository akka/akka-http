/*
 * Copyright (C) 2019-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier
import akka.http.impl.engine.http2.Http2Protocol.SettingIdentifier._
import akka.http.impl.util._
import akka.http.scaladsl.model.{ HttpResponse, StatusCodes }
import akka.http.scaladsl.settings.ServerSettings
import akka.http.scaladsl.{ Http, HttpConnectionContext }
import akka.stream.scaladsl.{ Source, Tcp }
import akka.util.ByteString

import scala.annotation.tailrec
import scala.concurrent.Future
import scala.concurrent.duration._

class H2cUpgradeSpec extends AkkaSpecWithMaterializer("""
    akka.http.server.enable-http2 = on
    akka.http.server.http2.log-frames = on
  """) {

  override implicit val patience = PatienceConfig(5.seconds, 5.seconds)

  "An HTTP/1.1 server without TLS that allows upgrading to cleartext HTTP/2" should {
    val binding = Http2().bindAndHandleAsync(
      _ => Future.successful(HttpResponse(status = StatusCodes.ImATeapot)),
      "127.0.0.1",
      port = 0,
      HttpConnectionContext()
    ).futureValue

    // https://tools.ietf.org/html/rfc7540#section-3.2
    "respond with HTTP 101 and no initial settings" in {
      val settings = encode(Nil)
      // Settings are placed directly in the HTTP header, without any framing,
      // so 'no settings' just yields the empty string:
      settings shouldBe ""
      testWith(settings)
    }

    "respond with HTTP 101 and some initial settings" in {
      // real-world settings example as used by curl
      val settings = encode(Seq(
        (SETTINGS_MAX_CONCURRENT_STREAMS, 100),
        (SETTINGS_INITIAL_WINDOW_SIZE, 33554432),
        (SETTINGS_ENABLE_PUSH, 0)
      ))
      settings shouldBe "AAMAAABkAAQCAAAAAAIAAAAA"
      testWith(settings)
    }

    "continue with HTTP/1.1 when HTTP2-Settings has SETTINGS_MAX_FRAME_SIZE of 0xFFFFFFFF" in {
      testDeclined(encode(Seq((SETTINGS_MAX_FRAME_SIZE, -1))))
    }
    "continue with HTTP/1.1 when HTTP2-Settings has SETTINGS_MAX_FRAME_SIZE below the minimum" in {
      testDeclined(encode(Seq((SETTINGS_MAX_FRAME_SIZE, 100))))
    }
    "continue with HTTP/1.1 when HTTP2-Settings has SETTINGS_ENABLE_PUSH of 2" in {
      testDeclined(encode(Seq((SETTINGS_ENABLE_PUSH, 2))))
    }
    "continue with HTTP/1.1 when HTTP2-Settings has an invalid SETTINGS_INITIAL_WINDOW_SIZE" in {
      testDeclined(encode(Seq((SETTINGS_INITIAL_WINDOW_SIZE, -1))))
    }

    "respond to an upgraded HEAD request with the headers only, and to a GET with the entity" in {
      Seq(false, true).foreach { transparentHead =>
        val serverSettings = ServerSettings(system).withTransparentHeadRequests(transparentHead)
        val binding = Http2().bindAndHandleAsync(
          _ => Future.successful(HttpResponse(entity = "hello")),
          "127.0.0.1",
          port = 0,
          HttpConnectionContext(),
          serverSettings
        ).futureValue
        try withClue(s"transparent-head-requests = $transparentHead: ") {
          val frameProbe = upgrade(binding, "HEAD", encode(Nil))
          frameProbe.expectFrameFlagsStreamIdAndPayload(Http2Protocol.FrameType.SETTINGS)
          frameProbe.expectHeaderBlock(1, endStream = true)

          val getProbe = upgrade(binding, "GET", encode(Nil))
          getProbe.expectFrameFlagsStreamIdAndPayload(Http2Protocol.FrameType.SETTINGS)
          getProbe.expectHeaderBlock(1, endStream = false)
          getProbe.expectDATA(1, endStream = true, ByteString("hello"))
        } finally binding.unbind().futureValue
      }
    }

    def testDeclined(settings: String): Unit = {
      val upgradeRequest = s"GET / HTTP/1.1\r\nHost: localhost\r\nUpgrade: h2c\r\nHTTP2-Settings: $settings\r\n\r\n"
      val frameProbe = Http2FrameProbe()

      Source.single(ByteString(upgradeRequest)).concat(Source.maybe)
        .via(Tcp(system).outgoingConnection(binding.localAddress.getHostName, binding.localAddress.getPort))
        .runWith(frameProbe.sink)

      val expected = "HTTP/1.1 418 I'm a teapot"
      frameProbe.plainDataProbe.expectBytes(expected.length).utf8String shouldBe expected
    }

    def testWith(settings: String): Unit = {
      val frameProbe = upgrade(binding, "GET", settings)
      frameProbe.expectFrameFlagsStreamIdAndPayload(Http2Protocol.FrameType.SETTINGS)
      frameProbe.expectHeaderBlock(1, true)
    }
  }

  /** Sends an h2c upgrade request and reads the HTTP/1.1 response to it. */
  def upgrade(binding: Http.ServerBinding, method: String, settings: String): Http2FrameProbe = {
    val upgradeRequest = s"$method / HTTP/1.1\r\nHost: localhost\r\nUpgrade: h2c\r\nHTTP2-Settings: $settings\r\n\r\n"
    val frameProbe = Http2FrameProbe()

    Source.single(ByteString(upgradeRequest)).concat(Source.maybe)
      .via(Tcp(system).outgoingConnection(binding.localAddress.getHostName, binding.localAddress.getPort))
      .runWith(frameProbe.sink)

    @tailrec def readToEndOfHeader(currentlyRead: String = ""): String =
      if (currentlyRead.endsWith("\r\n\r\n")) currentlyRead
      else readToEndOfHeader(currentlyRead + frameProbe.plainDataProbe.expectBytes(1).utf8String)

    val headers = readToEndOfHeader()

    headers should include("HTTP/1.1 101 Switching Protocols")
    headers should include("Upgrade: h2c")
    headers should include("Connection: upgrade")
    frameProbe
  }

  def encode(settings: Seq[(SettingIdentifier, Int)]): String = {
    val bytes = settings.flatMap {
      case (id, value) => Seq(
        0.toByte,
        id.id.toByte,
        (value >> 24).toByte,
        (value >> 16).toByte,
        (value >> 8).toByte,
        value.toByte)
    }
    ByteString.fromArrayUnsafe(bytes.toArray).encodeBase64.utf8String.replace('+', '-').replace('/', '_')
  }
}
