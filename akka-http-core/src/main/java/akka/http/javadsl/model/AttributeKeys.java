/*
 * Copyright (C) 2019-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.javadsl.model;

import akka.annotation.ApiMayChange;
import akka.http.javadsl.model.ws.WebSocketUpgrade;

public final class AttributeKeys {
    public static final AttributeKey<RemoteAddress> remoteAddress =
            (AttributeKey<RemoteAddress>)(Object)akka.http.scaladsl.model.AttributeKeys.remoteAddress();
    public static final AttributeKey<WebSocketUpgrade> webSocketUpgrade =
            (AttributeKey<WebSocketUpgrade>)(Object)akka.http.scaladsl.model.AttributeKeys.webSocketUpgrade();
    public static final AttributeKey<SslSessionInfo> sslSession =
            (AttributeKey<SslSessionInfo>)(Object)akka.http.scaladsl.model.AttributeKeys.sslSession();
    public static final AttributeKey<Trailer> trailer =
            (AttributeKey<Trailer>)(Object)akka.http.scaladsl.model.AttributeKeys.trailer();

    /**
     * Set on the {@code 502 Bad Gateway} response of a managed persistent HTTP/2 connection when the server reset the
     * stream of that request before it sent the response headers. Also set when the client reset the stream
     * before the response headers, because a {@code WINDOW_UPDATE} of the server overflowed the stream window
     * ({@code FLOW_CONTROL_ERROR}) or had an increment of 0 ({@code PROTOCOL_ERROR}). The exception carries the error code, and its message says which side reset the stream. The error
     * code {@code REFUSED_STREAM} means that the server did not process this request. Other requests in flight on the
     * same connection do not have the attribute and may have been processed.
     */
    @ApiMayChange
    public static final AttributeKey<akka.http.scaladsl.model.http2.PeerClosedStreamException> peerClosedStream =
            (AttributeKey<akka.http.scaladsl.model.http2.PeerClosedStreamException>)(Object)akka.http.scaladsl.model.AttributeKeys.peerClosedStream();

    /**
     * Set on the {@code 500 Internal Server Error} response that the HTTP/2 client creates itself when it cannot render
     * a request, for example because the content type of the entity has a character that HTTP/2 does not allow. Nothing
     * was sent to the server for this request. The value is the reason, and the response entity fails with it.
     * A response from the server never has this attribute.
     */
    @ApiMayChange
    public static final AttributeKey<Throwable> requestRenderingFailure =
            (AttributeKey<Throwable>)(Object)akka.http.scaladsl.model.AttributeKeys.requestRenderingFailure();
}
