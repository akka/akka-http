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
   * that request before it sent the response headers. Also set when the client reset the stream before the
   * response headers, because a `WINDOW_UPDATE` of the server overflowed the stream window (`FLOW_CONTROL_ERROR`) or had
   * an increment of 0 (`PROTOCOL_ERROR`). The exception carries the error code, and its message says which side reset the stream. The error code
   * `REFUSED_STREAM` means that the server did not process this request. The client also uses it for a request that it
   * takes after the server closed the connection, and does not send that request. Other requests in flight on the same
   * connection do not have the attribute and may have been processed.
   */
  @ApiMayChange
  val peerClosedStream = AttributeKey[PeerClosedStreamException]("http2-peer-closed-stream")

  /**
   * Set on the `500 Internal Server Error` response that the HTTP/2 client creates itself when it cannot render a
   * request, for example because the content type of the entity has a character that HTTP/2 does not allow. Nothing was
   * sent to the server for this request. The value is the reason, and the response entity fails with it.
   * A response from the server never has this attribute.
   */
  @ApiMayChange
  val requestRenderingFailure = AttributeKey[Throwable]("http2-request-rendering-failure")
}

