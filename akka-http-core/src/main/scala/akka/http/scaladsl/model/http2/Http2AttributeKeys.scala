/*
 * Copyright (C) 2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.model.http2

import akka.annotation.ApiMayChange
import akka.http.scaladsl.model.AttributeKey

@ApiMayChange
object Http2AttributeKeys {

  /**
   * Set on the `502 Bad Gateway` response that a managed persistent HTTP/2 connection returns for a request in flight
   * when the server reset a stream before sending response headers. The exception carries the error code,
   * for example `REFUSED_STREAM`, which tells that the server did not process the request.
   */
  val peerClosedStream = AttributeKey[PeerClosedStreamException]("http2-peer-closed-stream")
}
