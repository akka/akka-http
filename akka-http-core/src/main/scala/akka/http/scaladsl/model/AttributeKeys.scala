/*
 * Copyright (C) 2019-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.model

import akka.annotation.ApiMayChange
import akka.http.scaladsl.model.http2.PeerClosedStreamException
import akka.http.scaladsl.model.ws.WebSocketUpgrade

object AttributeKeys {
  val remoteAddress = AttributeKey[RemoteAddress]("remote-address")
  val webSocketUpgrade = AttributeKey[WebSocketUpgrade](name = "upgrade-to-websocket")
  val sslSession = AttributeKey[SslSessionInfo](name = "ssl-session")
  val trailer = AttributeKey[Trailer](name = "trailer")

  /**
   * Set on the `502 Bad Gateway` response of a managed persistent HTTP/2 connection when the server reset the stream of
   * that request before it sent the response headers. The exception carries the error code. The error code
   * `REFUSED_STREAM` means that the server did not process this request. Other requests in flight on the same
   * connection do not have the attribute and may have been processed.
   */
  @ApiMayChange
  val peerClosedStream = AttributeKey[PeerClosedStreamException]("http2-peer-closed-stream")
}

