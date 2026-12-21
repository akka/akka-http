/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.impl.engine.http2

import akka.annotation.InternalApi
import akka.http.impl.engine.http2.FrameEvent.Setting
import akka.http.impl.engine.http2.Http2Protocol.{ ErrorCode, SettingIdentifier }

/** INTERNAL API */
@InternalApi
private[http2] object Http2Compliance {

  final class IllegalHttp2StreamIdException(id: Int, expected: String)
    extends Http2ProtocolException(s"Illegal HTTP/2 stream id: [$id]. $expected!")

  final class MissingHttpIdHeaderException extends Http2ProtocolException("Expected `Http2StreamIdHeader` header to be present but was missing!")

  final class IllegalHttp2StreamDependency(id: Int)
    extends Http2ProtocolException(s"Illegal self dependency of stream for id: [$id]!")

  final class IllegalPayloadInSettingsAckFrame(size: Int, expected: String) extends IllegalHttp2FrameSize(size, expected)

  final class IllegalPayloadLengthInSettingsFrame(size: Int, expected: String) extends IllegalHttp2FrameSize(size, expected)

  final def missingHttpIdHeaderException = throw new MissingHttpIdHeaderException

  private[akka] sealed class IllegalHttp2FrameSize(size: Int, expected: String)
    extends Http2ProtocolException(ErrorCode.FRAME_SIZE_ERROR, s"Illegal HTTP/2 frame size: [$size]. $expected!")

  // require methods use `if` because `require` allocates

  /** Validate value of MAX_FRAME_SIZE setting. */
  def validateMaxFrameSize(value: Int): Unit = {
    import Http2Protocol.MinFrameSize
    import Http2Protocol.MaxFrameSize
    // values above 2^31-1 are negative as Int
    if (value < 0 || value < MinFrameSize) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, s"MAX_FRAME_SIZE MUST NOT be < than $MinFrameSize, attempted setting to: ${Integer.toUnsignedString(value)}!")
    if (value > MaxFrameSize) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, s"MAX_FRAME_SIZE MUST NOT be > than $MaxFrameSize, attempted setting to: ${Integer.toUnsignedString(value)}!")
  }

  /**
   * Validate a setting received from the peer (RFC 9113 section 6.5.2).
   * Throws an Http2ProtocolException with the error code to send in the GOAWAY.
   */
  def validateRemoteSetting(setting: Setting, receiverIsClient: Boolean): Unit = setting match {
    case Setting(SettingIdentifier.SETTINGS_INITIAL_WINDOW_SIZE, value) =>
      if (value < 0) throw new Http2ProtocolException(ErrorCode.FLOW_CONTROL_ERROR, s"Invalid value for SETTINGS_INITIAL_WINDOW_SIZE: ${Integer.toUnsignedString(value)}")
    case Setting(SettingIdentifier.SETTINGS_MAX_FRAME_SIZE, value) =>
      validateMaxFrameSize(value)
    case Setting(SettingIdentifier.SETTINGS_ENABLE_PUSH, value) =>
      if (value != 0 && value != 1) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, s"Invalid value for SETTINGS_ENABLE_PUSH: ${Integer.toUnsignedString(value)}")
      if (value == 1 && receiverIsClient) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "A server must not send SETTINGS_ENABLE_PUSH = 1")
    case _ =>
  }

  class Http2ProtocolException(val errorCode: ErrorCode, message: String) extends IllegalStateException(message) {
    def this(message: String) = this(ErrorCode.PROTOCOL_ERROR, message)
  }
  class Http2ProtocolStreamException(val streamId: Int, val errorCode: ErrorCode, message: String) extends IllegalStateException(message)

  final def requireZeroStreamId(id: Int): Unit =
    if (id != 0) throw new IllegalHttp2StreamIdException(id, "MUST BE == 0.")

  final def requireNonZeroStreamId(id: Int): Unit =
    if (id == 0) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "Stream ID MUST be > 0") // cause GOAWAY

  final def requirePositiveWindowUpdateIncrement(streamId: Int, increment: Int): Unit =
    if (increment <= 0)
      if (streamId == 0) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE MUST be > 0, was: " + increment) // cause GOAWAY
      else throw new Http2ProtocolStreamException(streamId, ErrorCode.PROTOCOL_ERROR, "WINDOW_UPDATE MUST be > 0, was: " + increment) // cause RST_STREAM

  /** checks if the stream id was client initiated, by checking if the stream id was odd-numbered */
  final def isClientInitiatedStreamId(id: Int): Boolean = id % 2 != 0

  final def requireFrameSize(size: Int, max: Int): Unit =
    if (size != max) throw new IllegalHttp2FrameSize(size, s"MUST BE == $max.")

  final def requirePaddingLength(paddingLength: Int, remainingSize: Int): Unit =
    if (paddingLength > remainingSize) throw new Http2ProtocolException(ErrorCode.PROTOCOL_ERROR, s"Padding length [$paddingLength] exceeds remaining frame payload [$remainingSize]")

  final def requireNoSelfDependency(id: Int, dependency: Int): Unit =
    if (id == dependency) throw new IllegalHttp2StreamDependency(id)
}
