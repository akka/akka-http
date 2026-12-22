/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2
package framing

import akka.event.Logging
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode
import akka.http.impl.engine.ws.BitBuilder
import akka.http.impl.util._
import akka.stream.scaladsl.{ Sink, Source }
import akka.util.ByteString
import akka.testkit._
import org.scalatest.matchers.Matcher

import scala.collection.immutable
import scala.concurrent.duration._

import FrameEvent._

class Http2FramingSpec extends AkkaSpecWithMaterializer {
  import BitBuilder._
  import akka.http.impl.engine.http2._

  "The HTTP/2 parser/renderer round-trip should work for" should {
    "DATA frames" should {
      "without padding" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=5   # length
            00000000     # type = 0x0 = DATA
            00000001     # flags = END_STREAM
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=234223ab # stream ID
            xxxxxxxx=61  # data
            xxxxxxxx=62
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
         """ should parseTo(DataFrame(0x234223ab, endStream = true, ByteString("abcde")))
      }
      "with padding" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=c   # length = 11 = 1 byte padding size + 5 bytes padding + 6 bytes data
            00000000     # type = 0x0 = DATA
            00001000     # flags = PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=234223ab # stream ID
            xxxxxxxx=5
            xxxxxxxx=62  # data
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            xxxxxxxx=67
            00000000     # padding
            00000000
            00000000
            00000000
            00000000
         """ should parseTo(DataFrame(0x234223ab, endStream = false, ByteString("bcdefg"), padding = 6))
      }
    }
    "HEADER frames" should {
      "without padding + priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=5   # length
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00000100     # flags = END_HEADERS
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            xxxxxxxx=61  # data
            xxxxxxxx=62
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = true, ByteString("abcde"), None))
      }
      "with padding but without priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=a   # length = 10 = 1 byte padding size + 3 bytes padding + 6 bytes payload
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00001000     # flags = PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            xxxxxxxx=3   # amount of padding
            xxxxxxxx=62  # data
            xxxxxxxx=63
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            xxxxxxxx=67
            00000000     # padding
            00000000
            00000000
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = false, ByteString("bcdefg"), None), checkRendering = false)
      }
      "without padding but with priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=9   # length = 9 = 4 bytes stream dependency + 1 byte weight + 4 bytes payload
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00100000     # flags = PRIORITY
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=3546 # stream ID
            0            # E flag unset
             xxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=abdef0 # stream dependency
            xxxxxxxx=bd  # weight
            xxxxxxxx=63  # data
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
         """ should parseTo(HeadersFrame(0x3546, endStream = false, endHeaders = false, ByteString("cdef"), Some(PriorityFrame(0x3546, false, 0xabdef0, 0xbd))))
      }
      "PUSH_PROMISE frame" should {
        "without padding" in {
          b"""xxxxxxxx
              xxxxxxxx
              xxxxxxxx=9   # length
              xxxxxxxx=5   # type = 0x5 = PUSH_PROMISE
              00000100     # flags = END_HEADERS
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=12345 # stream ID
              0xxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=12 # promised stream ID
              xxxxxxxx=61 # payload
              xxxxxxxx=62
              xxxxxxxx=63
              xxxxxxxx=64
              xxxxxxxx=65
         """ should parseTo(PushPromiseFrame(0x12345, endHeaders = true, 0x12, ByteString("abcde")))
        }
        "with padding" in {
          b"""xxxxxxxx
              xxxxxxxx
              xxxxxxxx=c  # length
              xxxxxxxx=5  # type = 0x5 = PUSH_PROMISE
              00001100    # flags = END_HEADERS | PADDED
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=54321 # stream ID
              xxxxxxxx=2
              0xxxxxxx
              xxxxxxxx
              xxxxxxxx
              xxxxxxxx=4242 # promised stream ID
              xxxxxxxx=61 # payload
              xxxxxxxx=62
              xxxxxxxx=63
              xxxxxxxx=64
              xxxxxxxx=65
              00000000    # padding
              00000000
         """ should parseTo(PushPromiseFrame(0x54321, endHeaders = true, 0x4242, ByteString("abcde")), checkRendering = false)
        }
      }
      "with padding and priority settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=f   # length = 15 = 1 byte padding length + 4 bytes stream dependency + 1 byte weight + 4 bytes payload + 5 bytes padding
            xxxxxxxx=1   # type = 0x1 = HEADERS
            00101000     # flags = PRIORITY | PADDED
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=348 # stream ID
            xxxxxxxx=5   # amount of padding
            0            # E flag unset
             xxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=abd # stream dependency
            xxxxxxxx=ef  # weight
            xxxxxxxx=63  # data
            xxxxxxxx=64
            xxxxxxxx=65
            xxxxxxxx=66
            00000000     # padding
            00000000
            00000000
            00000000
            00000000
         """ should parseTo(HeadersFrame(0x348, endStream = false, endHeaders = false, ByteString("cdef"), Some(PriorityFrame(0x348, false, 0xabd, 0xef))), checkRendering = false)
      }
    }
    "SETTINGS frame" should {
      "empty" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
         """ should parseTo(SettingsFrame(Nil))
      }
      "with one setting" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=4
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=20000
         """ should parseTo(SettingsFrame(List(Http2Protocol.SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE -> 0x20000)))
      }
      "with two settings" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=c   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=5
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=424242
            xxxxxxxx
            xxxxxxxx=3
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=123
         """ should parseTo(SettingsFrame(List(
          Http2Protocol.SettingIdentifier.SETTINGS_MAX_FRAME_SIZE -> 0x424242,
          Http2Protocol.SettingIdentifier.SETTINGS_MAX_CONCURRENT_STREAMS -> 0x123
        )))
      }
      // 6.5.3: An endpoint that receives a SETTINGS frame with any unknown or unsupported identifier MUST ignore that setting
      "with an experimental, unknown setting" in {
        // As observed being sent by grpcc in the first SETTINGS frame:
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            11111110
            00000011
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1
         """ should parseTo(SettingsFrame(Nil), checkRendering = false)
      }
      // 6.5.3: An endpoint that receives a SETTINGS frame with any unknown or unsupported identifier MUST ignore that setting
      "with an unsupported setting" in {
        // As observed being sent by envoy 1.14.1 in the first SETTINGS frame:
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=6   # length
            00000100     # type = 0x4 = SETTINGS
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx=8   # SETTINGS_ENABLE_CONNECT_PROTOCOL https://www.iana.org/assignments/http2-parameters/http2-parameters.xhtml#settings
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0
         """ should parseTo(SettingsFrame(Nil), checkRendering = false)
      }
      "ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # length
            00000100     # type = 0x4 = SETTINGS
            00000001     # ACK
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
         """ should parseTo(SettingsAckFrame(Nil))
      }
    }
    "PING frame" should {
      "without ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000110     # type = 0x6 = PING
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1234567890abcdef
         """ should parseTo(PingFrame(ack = false, hex"1234567890abcdef"))
      }
      "with ack" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000110     # type = 0x6 = PING
            00000001     # ACK
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # no stream ID
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=fedcba09
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=87654321
         """ should parseTo(PingFrame(ack = true, hex"fedcba0987654321"))
      }
    }
    "RST_FRAME" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=4   # length
          00000011     # type = 0x3 = RST_STREAM
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=23  # stream ID = 23
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=2   # error code = 0x2 = INTERNAL_ERROR
         """ should parseTo(RstStreamFrame(0x23, ErrorCode.INTERNAL_ERROR))
    }
    "PRIORITY_FRAME" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=5   # length
          00000010     # type = 0x2 = PRIORITY
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=23  # stream ID = 23
          1            # E flag set
           xxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=100 # stream dependency
          xxxxxxxx=fa  # weight
         """ should parseTo(PriorityFrame(0x23, exclusiveFlag = true, streamDependency = 0x100, weight = 0xfa))
    }
    "PRIORITY_FRAME2" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=5   # length
          00000010     # type = 0x2 = PRIORITY
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=dead  # stream ID = dead
          0              # E flag not set
           xxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=beef # stream dependency
          xxxxxxxx=15   # weight
         """ should parseTo(PriorityFrame(0xdead, exclusiveFlag = false, streamDependency = 0xbeef, weight = 0x15))
    }
    "WINDOW_UPDATE" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=4   # length
          00001000     # type = 0x8 = WINDOW_UPDATE          xxxxxxxx=42  # stream ID = 42
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=42  # stream ID = 42
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=12345 # windowSizeIncrement
         """ should parseTo(WindowUpdateFrame(0x42, 0x12345))
    }
    "WINDOW_UPDATE with the reserved bit set" in {
      b"""xxxxxxxx
          xxxxxxxx
          xxxxxxxx=4   # length
          00001000     # type = 0x8 = WINDOW_UPDATE
          00000000     # no flags
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=42  # stream ID = 42
          1            # reserved bit, ignored
           xxxxxxx
          xxxxxxxx
          xxxxxxxx
          xxxxxxxx=12345 # windowSizeIncrement
         """ should parseTo(WindowUpdateFrame(0x42, 0x12345), checkRendering = false)
    }
    "GOAWAY frame" should {
      "without debug data" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=8   # length
            00000111     # type = 0x7 = GOAWAY
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # stream ID = 0
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=21  # last stream ID = 21
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=2   # error code = 0x2 = INTERNAL_ERROR
         """ should parseTo(GoAwayFrame(0x21, ErrorCode.INTERNAL_ERROR))
      }
      "with debug data" in {
        b"""xxxxxxxx
            xxxxxxxx
            xxxxxxxx=9  # length
            00000111     # type = 0x7 = GOAWAY
            00000000     # no flags
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=0   # stream ID = 0
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=21  # last stream ID = 21
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx
            xxxxxxxx=1   # error code = 0x1 = PROTOCOL_ERROR
            xxxxxxxx=1
         """ should parseTo(GoAwayFrame(0x21, ErrorCode.PROTOCOL_ERROR, hex"1"))
      }
    }
  }

  private def frameHeader(length: Int, tpe: Int, flags: Int = 0, streamId: Int = 0): ByteString =
    ByteString(length >> 16, length >> 8, length, tpe, flags) ++
      ByteString(streamId >> 24, streamId >> 16, streamId >> 8, streamId)

  "The HTTP/2 parser error code handling" should {
    // error codes are unsigned 32 bit, so values from 0x80000000 on are negative as Int
    val unknownErrorCodes = Seq(14, 0x7fffffff, 0x80000000, 0xffffffff)
    def intBytes(i: Int) = ByteString(i >> 24, i >> 16, i >> 8, i)

    unknownErrorCodes.foreach { code =>
      s"keep unknown error code 0x${code.toHexString} of a RST_STREAM frame" in {
        val events = parseToEvents(Seq(frameHeader(4, tpe = 0x3, streamId = 1) ++ intBytes(code)))
        events.collect { case RstStreamFrame(1, errorCode) => errorCode.id } shouldEqual Seq(code)
      }
      s"keep unknown error code 0x${code.toHexString} of a GOAWAY frame" in {
        val events = parseToEvents(Seq(frameHeader(8, tpe = 0x7) ++ intBytes(1) ++ intBytes(code)))
        events.collect { case GoAwayFrame(1, errorCode, _) => errorCode.id } shouldEqual Seq(code)
      }
    }
  }

  "The HTTP/2 parser frame size and padding checks" should {
    // upstream stays open, as it does for a live connection
    def parseFailure(bytes: ByteString, maxFrameSize: Int): Throwable =
      Source.single(bytes).concat(Source.maybe[ByteString])
        .via(new Http2FrameParsing(shouldReadPreface = false, maxFrameSize, Logging(system, classOf[Http2FramingSpec])))
        .runWith(Sink.seq).failed.awaitResult(3.seconds.dilated)

    def shouldFailWithFrameSizeError(bytes: ByteString, maxFrameSize: Int = Http2Protocol.InitialMaxFrameSize) =
      parseFailure(bytes, maxFrameSize) should matchPattern {
        case e: Http2Compliance.Http2ProtocolException if e.errorCode == ErrorCode.FRAME_SIZE_ERROR =>
      }

    def shouldFailWithProtocolError(bytes: ByteString) =
      parseFailure(bytes, Http2Protocol.InitialMaxFrameSize) should matchPattern {
        case e: Http2Compliance.Http2ProtocolException if e.errorCode == ErrorCode.PROTOCOL_ERROR =>
      }

    "reject a frame larger than the advertised max frame size without waiting for the payload" in {
      shouldFailWithFrameSizeError(frameHeader(Http2Protocol.InitialMaxFrameSize + 1, tpe = 0x4))
    }
    "use the configured max frame size" in {
      shouldFailWithFrameSizeError(frameHeader(101, tpe = 0x4), maxFrameSize = 100)
    }
    "accept a frame of exactly the max frame size" in {
      val payload = ByteString(new Array[Byte](Http2Protocol.InitialMaxFrameSize))
      val events = Source.single(frameHeader(payload.length, tpe = 0x0, streamId = 1) ++ payload)
        .via(new Http2FrameParsing(shouldReadPreface = false, Http2Protocol.InitialMaxFrameSize, Logging(system, classOf[Http2FramingSpec])))
        .runWith(Sink.seq).awaitResult(3.seconds.dilated)
      events should have size 1
    }
    "reject an unknown frame type larger than the max frame size" in {
      shouldFailWithFrameSizeError(frameHeader(Http2Protocol.InitialMaxFrameSize + 1, tpe = 0xee))
    }
    "reject a WINDOW_UPDATE with a payload shorter than 4 bytes" in {
      shouldFailWithFrameSizeError(frameHeader(0, tpe = 0x8))
      shouldFailWithFrameSizeError(frameHeader(3, tpe = 0x8) ++ ByteString(0, 0, 0))
    }
    "reject a WINDOW_UPDATE with a payload longer than 4 bytes" in {
      shouldFailWithFrameSizeError(frameHeader(5, tpe = 0x8) ++ ByteString(0, 0, 0, 1, 0))
    }
    "reject a GOAWAY with a payload shorter than 8 bytes" in {
      shouldFailWithFrameSizeError(frameHeader(7, tpe = 0x7) ++ ByteString(0, 0, 0, 0, 0, 0, 0))
    }
    "reject a PADDED DATA or HEADERS frame without payload" in {
      shouldFailWithFrameSizeError(frameHeader(0, tpe = 0x0, flags = 0x8, streamId = 1))
      shouldFailWithFrameSizeError(frameHeader(0, tpe = 0x1, flags = 0x8, streamId = 1))
    }
    "reject a HEADERS frame with PRIORITY flag and payload shorter than 5 bytes" in {
      shouldFailWithFrameSizeError(frameHeader(4, tpe = 0x1, flags = 0x20, streamId = 1) ++ ByteString(0, 0, 0, 0))
    }
    "reject a PUSH_PROMISE with a payload shorter than 4 bytes" in {
      shouldFailWithFrameSizeError(frameHeader(3, tpe = 0x5, streamId = 1) ++ ByteString(0, 0, 0))
    }
    "reject a PADDED DATA frame with padding longer than the payload" in {
      shouldFailWithProtocolError(frameHeader(3, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(10, 1, 2))
    }
    "reject a PADDED HEADERS frame with padding longer than the payload" in {
      shouldFailWithProtocolError(frameHeader(3, tpe = 0x1, flags = 0x8, streamId = 1) ++ ByteString(10, 1, 2))
    }
    "reject a PADDED HEADERS frame with PRIORITY flag and padding longer than the header block" in {
      shouldFailWithProtocolError(frameHeader(8, tpe = 0x1, flags = 0x28, streamId = 1) ++ ByteString(3, 0, 0, 0, 3, 16, 1, 2))
    }
    "reject a PADDED PUSH_PROMISE with padding longer than the payload" in {
      shouldFailWithProtocolError(frameHeader(6, tpe = 0x5, flags = 0x8, streamId = 1) ++ ByteString(10, 0, 0, 0, 2, 'a'.toInt))
    }
    "reject a PADDED DATA frame with padding one byte longer than the content" in {
      shouldFailWithProtocolError(frameHeader(3, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(3, 1, 2))
    }
    "reject a PADDED HEADERS frame with padding one byte longer than the header block" in {
      shouldFailWithProtocolError(frameHeader(3, tpe = 0x1, flags = 0x8, streamId = 1) ++ ByteString(3, 1, 2))
    }
    "reject a PADDED PUSH_PROMISE frame with padding one byte longer than the header block" in {
      shouldFailWithProtocolError(frameHeader(7, tpe = 0x5, flags = 0x8, streamId = 1) ++ ByteString(3, 0, 0, 0, 2, 1, 2))
    }
    "count the pad length field and the padding in the window size of a PADDED DATA frame" in {
      val frames = parseToEvents(Seq(frameHeader(9, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(5, 1, 2, 3, 0, 0, 0, 0, 0)))
      frames.map { case d: DataFrame => (d.payload, d.sizeInWindow) } shouldEqual Seq((ByteString(1, 2, 3), 9))
    }
    "count only the pad length field in the window size of a PADDED DATA frame with zero padding" in {
      val frames = parseToEvents(Seq(frameHeader(3, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(0, 1, 2)))
      frames.map { case d: DataFrame => d.sizeInWindow } shouldEqual Seq(3)
    }
    "count only the data in the window size of an unpadded DATA frame" in {
      val frames = parseToEvents(Seq(frameHeader(2, tpe = 0x0, flags = 0x0, streamId = 1) ++ ByteString(1, 2)))
      frames.map { case d: DataFrame => d.sizeInWindow } shouldEqual Seq(2)
    }
    "render and parse a padded DATA frame back to the same event" in {
      val frame = DataFrame(1, endStream = true, ByteString(1, 2, 3), padding = 5)
      renderToByteString(Seq(frame)) shouldEqual frameHeader(8, tpe = 0x0, flags = 0x9, streamId = 1) ++ ByteString(4, 1, 2, 3, 0, 0, 0, 0)
      parseToEvents(Seq(renderToByteString(Seq(frame)))) shouldEqual Seq(frame)
    }
    "render and parse a padding-only DATA frame with only the pad length field back to the same event" in {
      val frame = DataFrame(1, endStream = false, ByteString.empty, padding = 1)
      parseToEvents(Seq(renderToByteString(Seq(frame)))) shouldEqual Seq(frame)
    }
    "render an unpadded DATA frame without the PADDED flag" in {
      renderToByteString(Seq(DataFrame(1, endStream = false, ByteString(1, 2)))) shouldEqual frameHeader(2, tpe = 0x0, flags = 0x0, streamId = 1) ++ ByteString(1, 2)
    }
    "accept a PADDED DATA frame with zero padding" in {
      parseToEvents(Seq(frameHeader(3, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(0, 1, 2))) shouldEqual
        Seq(DataFrame(1, endStream = false, ByteString(1, 2), padding = 1))
    }
    "accept a PADDED HEADERS frame with PRIORITY flag and zero padding" in {
      parseToEvents(Seq(frameHeader(8, tpe = 0x1, flags = 0x28, streamId = 1) ++ ByteString(0, 0, 0, 0, 3, 16, 1, 2))) shouldEqual
        Seq(HeadersFrame(1, endStream = false, endHeaders = false, ByteString(1, 2), Some(PriorityFrame(1, false, 3, 16))))
    }
    "accept a PADDED PUSH_PROMISE frame with zero padding" in {
      parseToEvents(Seq(frameHeader(7, tpe = 0x5, flags = 0x8, streamId = 1) ++ ByteString(0, 0, 0, 0, 2, 1, 2))) shouldEqual
        Seq(PushPromiseFrame(1, endHeaders = false, 2, ByteString(1, 2)))
    }
    "accept a PADDED DATA frame where the padding fills the rest of the payload" in {
      parseToEvents(Seq(frameHeader(3, tpe = 0x0, flags = 0x8, streamId = 1) ++ ByteString(2, 1, 2))) shouldEqual
        Seq(DataFrame(1, endStream = false, ByteString.empty, padding = 3))
    }
    "accept a PADDED HEADERS frame with PRIORITY flag where the padding fills the rest of the payload" in {
      parseToEvents(Seq(frameHeader(8, tpe = 0x1, flags = 0x28, streamId = 1) ++ ByteString(2, 0, 0, 0, 3, 16, 1, 2))) shouldEqual
        Seq(HeadersFrame(1, endStream = false, endHeaders = false, ByteString.empty, Some(PriorityFrame(1, false, 3, 16))))
    }
    "accept a PADDED PUSH_PROMISE frame where the padding fills the rest of the payload" in {
      parseToEvents(Seq(frameHeader(7, tpe = 0x5, flags = 0x8, streamId = 1) ++ ByteString(2, 0, 0, 0, 2, 1, 2))) shouldEqual
        Seq(PushPromiseFrame(1, endHeaders = false, 2, ByteString.empty))
    }
  }

  private def parseTo(events: FrameEvent*): Matcher[ByteString] =
    parseMultipleTo(events: _*).compose(Seq(_)) // TODO: try random chunkings

  private def parseTo(event: FrameEvent, checkRendering: Boolean): Matcher[ByteString] =
    parseMultipleTo(Seq(event), checkRendering).compose(Seq(_)) // TODO: try random chunkings

  private def parseMultipleTo(events: FrameEvent*): Matcher[Seq[ByteString]] =
    parseMultipleTo(events, checkRendering = true)

  private def parseMultipleTo(events: Seq[FrameEvent], checkRendering: Boolean): Matcher[Seq[ByteString]] =
    equal(events).matcher[Seq[FrameEvent]].compose {
      (chunks: Seq[ByteString]) =>
        val result = parseToEvents(chunks)
        result shouldEqual events

        if (checkRendering) {
          val rendered = renderToByteString(result)
          rendered shouldEqual chunks.reduce(_ ++ _)
        }
        result
    }

  private def parseToEvents(bytes: Seq[ByteString]): immutable.Seq[FrameEvent] =
    Source(bytes.toVector).via(new Http2FrameParsing(shouldReadPreface = false, Http2Protocol.InitialMaxFrameSize, Logging(system, classOf[Http2FramingSpec]))).runWith(Sink.seq)
      .awaitResult(1.second.dilated)
  private def renderToByteString(events: immutable.Seq[FrameEvent]): ByteString =
    Source(events).map(FrameRenderer.render).runFold(ByteString.empty)(_ ++ _)
      .awaitResult(1.second.dilated)
}
