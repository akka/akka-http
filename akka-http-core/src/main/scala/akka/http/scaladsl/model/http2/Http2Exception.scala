/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.model.http2

import akka.annotation.ApiMayChange
import akka.http.impl.engine.http2.Http2Protocol.ErrorCode

import scala.util.control.NoStackTrace

/**
 * Base class for HTTP2 exceptions.
 */
@ApiMayChange
class Http2Exception(msg: String) extends RuntimeException(msg)

/**
 * Exception that will be reported on the request entity stream when the peer closed the stream.
 *
 * The HTTP/2 client also fails a request with it when the client reset the stream because a `WINDOW_UPDATE` of the
 * server overflowed the stream window or had an increment of 0 before the response headers. The message then says that the client reset the stream.
 */
@ApiMayChange
class PeerClosedStreamException private[http] (val streamId: Int, val errorCode: String, val numericErrorCode: Int, private[http] val resetByClient: Boolean)
  extends Http2Exception(f"Stream with ID [$streamId%d] was ${if (resetByClient) "reset by this client" else "closed by peer"}%s with code $errorCode%s(0x$numericErrorCode%02x)") with NoStackTrace {
  def this(streamId: Int, errorCode: String, numericErrorCode: Int) = this(streamId, errorCode, numericErrorCode, resetByClient = false)
  private[http] def this(streamId: Int, errorCode: ErrorCode) = this(streamId, errorCode.toString, errorCode.id)
}
