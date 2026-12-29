# Migration Guide to Akka HTTP 10.8.x

## General Notes

See the general @ref[compatibility guidelines](../compatibility-guidelines.md).

## Jackson

Akka HTTP 10.8.0 updates the Jackson dependency to the 2.21 long-term-support line, aligned with Akka core 2.11.

## HTTP/2 request URI length limit

Since Akka HTTP 10.8.1, the `akka.http.server.parsing.max-uri-length` setting (default `2k`) also applies to the `:path` pseudo-header of HTTP/2 requests, as it already did for the request URI of HTTP/1 requests.
HTTP/2 requests with a `:path` longer than the limit are answered with `414 URI Too Long` on that stream. The connection stays open.
Akka HTTP does not log these HTTP/2 rejections, so a `414` seen by browsers or other clients has no matching log entry.
The change is server-side only. HTTP/2 clients are not affected, whatever `akka.http.client.parsing.max-uri-length` is set to.

If your clients send longer URIs over HTTP/2, increase the limit:

```
akka.http.server.parsing.max-uri-length = 8k
```

## Header values with control characters

Starting with Akka HTTP 10.8.1, the HTTP/1 parser for requests and responses rejects the DEL character (0x7F) in header values, as it already did for NUL and the other control characters below 0x20 except horizontal tab.
Such a message fails to parse like any other header value with an illegal character, which results in a `400 Bad Request` on the server side.
With `akka.http.parsing.illegal-response-header-value-processing-mode` set to `ignore` or `warn`, a header value with DEL is accepted instead of rejected. The DEL character is replaced with a space.

The HTTP/1 renderers now fail with an `IllegalArgumentException` instead of writing a CR or LF byte taken from a chunk trailer header, a chunk extension, a status code reason phrase, a `Content-Type` value or a `Raw-Request-URI` header.
On the server, a response whose status reason phrase or `Content-Type` value fails this way is replaced by a `500 Internal Server Error` response and the failure is logged. The connection stays usable.
A bad chunk trailer or chunk extension is found while the entity is streamed, so the server aborts the connection instead.

The HTTP/1 header value parser no longer treats the bytes following a UTF-8 lead byte (0xC0 to 0xF7) as part of the same character unless they are continuation bytes (0x80 to 0xBF).
A lead byte followed by a line terminator or any other byte that is not a continuation byte is kept as a single character, so the line terminator always ends the header line.
A lead byte without enough continuation bytes, such as a single 0xE9 (`é` in Latin-1), is still accepted.
A byte in the range 0x80 to 0xBF that does not follow a lead byte, or a byte in the range 0xF8 to 0xFF, is still rejected as an illegal character, unless `akka.http.parsing.illegal-response-header-value-processing-mode` is set to `ignore` or `warn`.

The HTTP/1 parser now reads each byte above 0x7F that it does not decode as UTF-8 as the character with the same code, for example U+00E9 for 0xE9. Before, it usually was U+FFE9.
This applies to bytes in header values that are not valid UTF-8, also in the headers of multipart body parts, and to all such bytes in header names, response reason phrases and chunk extensions.
A header with such a value, other than `Content-Type`, that is forwarded from HTTP/1 to HTTP/2 is now sent. Before, it was left out, because U+FFE9 cannot be sent over HTTP/2.

The HTTP/2 server answers a request whose header value contains DEL or another control character with `400 Bad Request` for that stream.
A request header value longer than `akka.http.server.parsing.max-header-value-length` is answered with `431 Request Header Fields Too Large`, as in HTTP/1.
The HTTP/2 client fails the connection when a response header value contains DEL or another control character, as it already does for other malformed responses. All requests in flight on that connection fail with the cause.
A trailer block that contains such a value or a pseudo-header fails the entity stream of that response, after the data received before it.
The HTTP/1 client fails a connection through a `CONNECT` proxy if the target host name contains a CR or LF character.

## HTTP/2 `max-content-length`

Since Akka HTTP 10.8.1, HTTP/2 applies `max-content-length` to requests (server) and responses (client) that declare
a `Content-Length`, as HTTP/1 does. Reading such an entity fails with an `EntityStreamSizeException` if the limit is
exceeded.

* The server default is `8m`. Reading an HTTP/2 request that declares a larger `Content-Length` now fails.
  A route that consumes the entity, for example with `entity(as[String])`, then cancels the request stream and
  the server responds with `413 Content Too Large`. If the client is still sending the body, the server discards the
  rest of it and resets the stream with `RST_STREAM` (`NO_ERROR`) after the response, so that the client stops sending.
* To restore the 10.8.0 behavior for individual routes, use `withoutSizeLimit` (entity method or directive) on the
  routes that accept large uploads. Setting `akka.http.server.parsing.max-content-length = infinite` also lifts the
  HTTP/1 limit. There is no HTTP/2-only setting.
* The client default stays `infinite`, so only clients that configured `akka.http.client.parsing.max-content-length`
  are affected.
* By default, entities without a declared `Content-Length`, such as streaming or bidirectional (e.g. gRPC) bodies,
  are not limited. A client that omits `content-length` therefore bypasses `max-content-length`, so that setting
  alone does not protect an HTTP/2 server from a large body. To protect it, enable
  `akka.http.server.http2.limit-undeclared-length-entities` (and
  `akka.http.client.http2.limit-undeclared-length-entities` for responses), or apply `withSizeLimit` on the routes.
* A route that cancels the request entity before the request was fully received, for example a gRPC bidirectional
  call that stops reading, no longer causes `RST_STREAM` (`CANCEL`) at once. The stream stays open, the server sends
  the response, discards the rest of the request data, and then resets the stream with `RST_STREAM` (`NO_ERROR`).
  Requests rejected with `400`, `414` or `431` whose body has not been fully received are reset with
  `RST_STREAM` (`NO_ERROR`) after the response in the same way.
* When a route completes its response before the request entity was fully received and no code started to read the
  entity, the server fails the entity, drops the request data that it still holds, and frees the stream. It does not
  reset the stream. The client may keep sending the rest of the request, which the server discards. An entity counts
  as read once a route ran its `dataBytes` stream, even if that stream did not request data yet. A route that
  reads the entity keeps receiving the data, and the stream stays open until the entity ends or is cancelled.
* The server remembers at most 1000 streams that wait for the end of their discarded request. Beyond that, it sends
  `RST_STREAM` (`NO_ERROR`) for the oldest one, as RFC 9113 section 8.1 allows.
* An unread entity is already failed when the response completes, so cancelling it afterwards causes no reset. An
  entity that was fully received but is never read or discarded holds its stream slot and data, so routes should
  consume or discard the request entity.

## Default size limit when unmarshalling an entity

Since Akka HTTP 10.8.1, the predefined unmarshallers that collect an entity into memory, such as `entity(as[String])`
or `Unmarshal(entity).to[ByteString]`, apply `akka.http.parsing.max-to-strict-bytes` (default `8m`) to an entity that has
no size limit of its own. Unmarshalling a larger entity fails with an `EntityStreamSizeException`, and routes answer
with `413 Content Too Large`. The unmarshallers from the JSON and XML support modules build on them and get the same
limit. The default is read from `akka.http.parsing` only.

* Entities read from the network with a limit set by `max-content-length`, and entities with a limit set by
  `withSizeLimit` or `withoutSizeLimit`, keep their limit. The default does not change it.
* The default applies to HTTP/2 entities without a declared `content-length`, when
  `limit-undeclared-length-entities` is `off`, and to entities created in code without a limit.
  When `max-content-length` is `infinite`, HTTP/2 entities are not limited, as with HTTP/1.
* It also applies when an entity was transformed after it got its limit, for example with `transformDataBytes`, or
  when a client decodes a compressed response with a `Coder`, since the transformed entity has no limit of its own.
* To accept larger entities, apply `withSizeLimit` or `withoutSizeLimit` to the entity, use an unmarshaller with an
  explicit limit, such as `Unmarshaller.limitedStringUnmarshaller(maxBytes)` (Java: `Unmarshaller.entityToString(maxBytes)`),
  or increase `akka.http.parsing.max-to-strict-bytes`.

## HTTP/2 header validation

Akka HTTP 10.8.1 checks header fields in HTTP/2 more strictly, as described in RFC 9113 sections 8.2 and 8.3.

A server answers a request with a `400 Bad Request` response on its stream, and keeps the connection open, if the request:

* contains a pseudo-header other than `:method`, `:scheme`, `:authority` and `:path`
* uses uppercase letters, or characters that are not allowed in an HTTP token, in a header name
* has a header value containing NUL, CR or LF
* contains a `keep-alive`, `proxy-connection` or `upgrade` header, in addition to `connection` and `transfer-encoding`, which were already rejected
* has a `content-length` that is not a sequence of at most 18 digits

A client fails the connection with a protocol error if a response has the same problems, or a `:status` that is not three digits. The exception is `keep-alive`, `proxy-connection` and `upgrade` in a response: the client drops these fields and delivers the rest of the response, because servers released before this change still send them.

If a trailer block of a response has any of these problems, the client fails the response entity stream with a protocol error after it delivered the data received before. Trailers with `keep-alive`, `proxy-connection` or `upgrade` are dropped.

The server and client no longer send `keep-alive`, `proxy-connection` or `upgrade` header fields, in addition to `connection` and `transfer-encoding`. This applies to trailers as well, both the `Trailer` attribute and the trailers of a streamed entity (`LastChunk`). Trailers also drop a `te` field with a value other than `trailers`. Trailer names are rendered in lowercase.

A server still answers a request that carries one of these fields with `400 Bad Request`, because RFC 9113 requires it.

The server and client drop a header or trailer field that the application sets and that has an illegal name, or a value with NUL, CR, LF or a character above `U+00FF`. They remove leading and trailing spaces and tabs from the value of every field they send. A field set explicitly with a `Date`, `Server` or `User-Agent` header replaces the engine's field, but a `CustomHeader` with one of these names is dropped, as a `RawHeader` is. The same checks apply to the `Server` and `User-Agent` values from the settings: an invalid value is not sent. If several `Date` headers are set, only the first is sent. The same holds for several `Server` headers in a response and several `User-Agent` headers in a request. A `Server` header in a request and a `User-Agent` header in a response are not sent.

A request or response whose entity content type has NUL, CR, LF or a character above `U+00FF` is not sent. Other streams of the connection are not affected.

* The server logs a warning and resets the stream of that response with `INTERNAL_ERROR`.
* The client logs a warning and answers the request itself, with a `500 Internal Server Error` response whose entity fails. This response has the `AttributeKeys.requestRenderingFailure` attribute with the reason as a `Throwable`. A response from the server does not have the attribute. This applies to managed persistent connections as well.

Scala
:   ```scala
    response.attribute(AttributeKeys.requestRenderingFailure) match {
      case Some(reason) => // the client could not render the request and did not send it
      case None         => // any other response
    }
    ```

Java
:   ```java
    response.getAttribute(AttributeKeys.requestRenderingFailure).ifPresent(reason -> {
      // the client could not render the request and did not send it
    });
    ```

The settings `illegal-response-header-name-processing-mode` and `illegal-response-header-value-processing-mode` no longer relax illegal characters in header names, or NUL, CR and LF in header values, for HTTP/2. For HTTP/1, `illegal-response-header-name-processing-mode` no longer relaxes CR, LF and NUL in header names, see [Stricter HTTP/1 parsing](#stricter-http-1-parsing).

The HTTP/2 client now accepts `:status` values from 100 to 599 that are not registered status codes, and previously failed the connection. A `:status` outside 100 to 599 is malformed unless it is configured as a custom status code.

A non-numeric `content-length` or `:status` previously failed the connection with an `INTERNAL_ERROR`.

## HTTP/2 content-length checks

Since Akka HTTP 10.8.1, an HTTP/2 request or response with a `content-length` header must carry exactly that many bytes of DATA, as RFC 9113 section 8.1.1 requires. The padding of DATA frames is not counted.
A message where the length differs, for example `content-length: 0` followed by DATA, is malformed. Akka HTTP then resets the stream with `PROTOCOL_ERROR` and fails the entity stream with an exception. This applies on the server for requests and on the client for responses.
The check does not apply to responses to `HEAD` requests, to `1xx`, `204` and `304` responses, or to messages without a `content-length` header.

## HTTP/2 client and `RST_STREAM` before the response

Since Akka HTTP 10.8.1, the HTTP/2 client no longer sends `GOAWAY(PROTOCOL_ERROR)` when the server resets a stream with
`RST_STREAM` before it sent the response headers, for example with `REFUSED_STREAM`. The client now fails the connection
stream with a `PeerClosedStreamException` that names the error code, and closes the connection. Other requests in flight on that
connection fail as well, but their response entities do not fail with the `PeerClosedStreamException`.
The host connection pool does not use the HTTP/2 client. The client sends `GOAWAY(NO_ERROR)` with last stream id `0` before it closes the connection.
A reset after the response headers still fails the response entity only.

The same applies when the server sends a `WINDOW_UPDATE` that overflows the stream window before the response headers while the client still sends the request entity. The client resets the stream with `FLOW_CONTROL_ERROR`, fails the request and fails the connection stream like above. The exception names `FLOW_CONTROL_ERROR`, and its message says that the client reset the stream.
A `WINDOW_UPDATE` with an increment of 0 on a stream before the response headers has the same effect, also when the request entity was sent completely. The error code is then `PROTOCOL_ERROR`.

A managed persistent connection (`managedPersistentHttp2`) does not retry. It answers every request in flight with
the `502 Bad Gateway` response and reconnects on the next request. The response of the request whose stream was reset by the server, or by the client as described above,
has the `AttributeKeys.peerClosedStream` attribute with the `PeerClosedStreamException`. The other requests in flight do not have the attribute.
An error code of `REFUSED_STREAM` on the reset request means the server did not process that request (RFC 9113 section 8.7).
The server may have processed the other requests in flight, so do not assume that they were not processed.

Scala
:   ```scala
    response.attribute(AttributeKeys.peerClosedStream) match {
      case Some(e) if e.errorCode == "REFUSED_STREAM" => // this request was not processed
      case _                                          => // no information about whether the request was processed
    }
    ```

Java
:   ```java
    response.getAttribute(AttributeKeys.peerClosedStream).ifPresent(e -> {
      if (e.errorCode().equals("REFUSED_STREAM")) {
        // this request was not processed
      }
    });
    ```

## HTTP/2 client request entity that fails before the response

Since Akka HTTP 10.8.1, the HTTP/2 client closes the connection when the entity of a request fails before the server sent the response headers.
Before, the client reset the stream, but the request never got an answer and the connection stayed open.

The client still sends `RST_STREAM(INTERNAL_ERROR)` for the stream. It then sends `GOAWAY(NO_ERROR)` with last stream id `0` and fails the connection stream
with an exception whose cause is the failure of the request entity. This is not a `PeerClosedStreamException`, because the server did not reset the stream.
The other requests in flight on that connection get no response, and response entities that are still incomplete fail.

A managed persistent connection (`managedPersistentHttp2`) answers every request in flight with a `502 Bad Gateway` response and reconnects on the next request.
It does not retry any of the requests. The text of the response says that the request entity failed only for the request whose own entity failed.
None of these responses has the `AttributeKeys.peerClosedStream` attribute.
The server may have processed any of the requests in flight, so do not assume that they were not processed.

A request entity that fails after the response headers arrived does not close the connection.

## HTTP/2 managed persistent client and a completed request stream

Since Akka HTTP 10.8.1, a managed persistent connection (`managedPersistentHttp2`) keeps a request that waits for a connection when the request stream completes.
It sends the request once a connection is established, and completes after the response.
Before, the managed flow completed without a response for that request.

With the default `max-persistent-attempts = 0`, the client then makes at most five more connection attempts.
With a limit, it uses the attempts that are left.
When the attempts are used up, the waiting request gets a `503 Service Unavailable` response and the managed flow completes.
So `Source.single(request)` through a managed persistent connection to a server that cannot be reached now gets a 503 response, and the stream completes.
If the connection attempts are used up while the request stream is still open, the managed flow fails after the 503 response, as before.
A source signals completion only after its last request has been pulled. While a request with more requests behind it waits, the client keeps trying without a limit, as before.

## Stricter HTTP/1 parsing

Akka HTTP 10.8.1 follows RFC 9110 and RFC 9112 more closely when parsing HTTP/1 messages. This applies to the server, which parses requests, and to the client, which parses responses. Well-formed peers are not affected. Input that was accepted before and is now rejected:

* `Content-Length` values with whitespace between digits, such as `4 2`, and empty values. Whitespace around the value is still accepted.
* A `Transfer-Encoding` header that cannot be parsed, such as `chunked,` or `chunked;q=1`. The message now fails, where it was framed by `Content-Length` before.
* Chunked bodies that use a bare LF instead of CRLF. This covers the chunk size line, the end of the chunk data and the trailer section. A bare LF is still accepted in the start line and in header lines.
* Whitespace inside the chunk size, such as `1 0`, or before it. Whitespace after the size is still accepted.
* Chunk extensions that do not follow the RFC 9112 syntax, such as `5;a=`, `5;a;` or an unterminated quoted string. Unquoted extension values must be tokens, so values containing characters like `/` or `=` must be sent as quoted strings.
* A `Content-Length` header value longer than `akka.http.parsing.max-header-value-length`, which includes leading zeros. The message fails with `431 Request Header Fields Too Large`, the same as other over-long header values.
* A CR, LF or NUL in a header name, including a header line that starts with a bare CR. `akka.http.parsing.illegal-response-header-name-processing-mode` set to `warn` or `ignore` no longer keeps a CR or LF in the name. A NUL caused an internal exception in these modes before.
* A space or tab directly before the colon of a header line, such as `Content-Length : 5`. `akka.http.parsing.illegal-response-header-name-processing-mode` set to `warn` or `ignore` no longer accepts it. Before, these modes kept the whitespace as part of the name, so a header such as `Content-Length` was not recognized. Whitespace inside a name is still accepted in these modes. The same applies to the headers of multipart parts: in these modes, a part with such a header now fails the whole multipart entity.
* A chunk size line longer than `akka.http.parsing.max-chunk-ext-length` (256 characters by default, but at least 16), including leading zeros and whitespace after the size. The limit applies to the size and whitespace before any extension. The extension has its own limit of the same length.
* A bare CR or a tab instead of the space between the request target and the HTTP version in a request line.
* A bare LF instead of the space between the request target and the HTTP version. The server answers with `505 HTTP Version Not Supported`, as for a request line without a version. A bare LF is still accepted as line end in the start line.
* A bare CR in the reason phrase of a response status line.

In the `warn` and `ignore` modes of `akka.http.parsing.illegal-response-header-value-processing-mode`, each illegal character in a header value is now replaced with a space. Before, the parser kept an illegal character in the value, or removed it when the value also contained a tab, a folded line or a multi-byte UTF-8 character.
A single byte from 0x80 to 0xBF or from 0xF8 to 0xFF that is not part of a UTF-8 sequence counts as an illegal character too. A value in Latin-1 can therefore lose characters: `©` (0xA9) and `°` (0xB0) become a space, while `é` (0xE9) is still kept.

Unless noted above, the server answers a rejected request with `400 Bad Request`, or `431 Request Header Fields Too Large` for a `Content-Length` value that is too long. When the problem is in a chunk, it fails the request entity stream. The client fails a rejected response in the same way: the response future fails, or the response entity stream fails when the problem is in a chunk.

There is no setting to turn the stricter parsing off. If you control the sending side, make it produce well-formed messages. If a client talks to a third-party server that sends such responses and you cannot change that server, put a proxy in between that normalizes the responses.

## HTTP/2 incoming entity after a failure of the outgoing side

When the outgoing side of an HTTP/2 stream fails after the incoming entity was completely received, the incoming entity now stays readable and completes. On the client this is the response entity, on the server the request entity. The buffered data is credited back to the connection as it is read. Before, such an entity never completed and kept its data counted against the connection window.

If the incoming entity was not complete, it now fails with an exception whose cause is the failure of the outgoing side. Before, such an entity also never completed.

A kept entity holds its stream slot until it is read or cancelled. A `RST_STREAM` from the peer on that stream is ignored. It does not fail the entity or free the stream.

## HTTP/2 client requests above the GOAWAY last stream id are not sent on that connection

When the server sends a GOAWAY, it did not process the requests on streams above the last stream id in that frame (RFC 9113 section 6.8).
The HTTP/2 client no longer sends requests on that connection after the GOAWAY.
The responses on streams up to and including the last stream id complete normally.

A response that already started on a stream above the last stream id is cut off. If its headers have arrived but its entity is incomplete, the response entity now fails at once.
Before, it waited for data until the connection closed.
The failure is a `PeerClosedStreamException` with the error code of the GOAWAY, which is often `NO_ERROR`, and not `REFUSED_STREAM`.
Its message names the GOAWAY, the error code and the last stream id.
The server may have processed such a request, so do not assume that it is safe to retry.

If the response on such a stream was completely received, its entity stays readable and completes.
In all these cases the client stops sending the request and cancels the request entity.

### Managed persistent client

The managed persistent client sends new requests on a new connection at once.
The old connection stays open next to it until its responses have ended, response entities included.
This also holds when no new connection can be made.
The client then takes no more requests.
After those responses, it completes the response stream if the request stream has completed, and fails it otherwise.

The client also sends a refused request again on the new connection.
This works for a request that the client did not send yet, with any entity.
For a request that the client already sent, it only works with a strict entity.
akka-grpc streams the entity of every request, so the client does not send an already sent gRPC call again.
The client sends a refused request again at most three times.

A refused request that the client does not send again gets a 502 with the `AttributeKeys.peerClosedStream` attribute for `REFUSED_STREAM`.
The `persistent-connection-request-timeout` counts from the first time the client sends a request.
The timeout also applies to requests on the old connection.
When one of them times out, the client closes the old connection, and response entities still open on it fail.

The client also keeps the old connection open after `persistent-connection-max-age` or `persistent-connection-max-requests`.
Before, it closed the connection while response entities were still streaming, and those entities failed.
The old and new connections can now be open at the same time.
A response entity that you neither read nor cancel keeps its old connection open.
The client `idle-timeout` closes such a connection when it has no traffic.
With `ping-interval` set, the pings count as traffic, so `idle-timeout` does not close it.
Once the request stream has completed, `completion-timeout` also cuts response entities that are still open on an old connection.

### Plain connection flows

A plain connection flow fails with a `PeerClosedStreamException` for `REFUSED_STREAM`, in the same way as for a reset stream.
This includes requests that the application sends after the GOAWAY.

The failure comes after the responses on streams up to and including the last stream id have ended, response entities included.
A response entity that is still open, such as a gRPC server stream, delays the failure until it ends.
New requests that the application sends after the GOAWAY wait in the same way, and then fail.
A request that the application sends after the connection has ended its response stream gets no answer.

The client also no longer answers a RST_STREAM frame from the server with a RST_STREAM frame after a GOAWAY (RFC 9113 section 5.4.2), and closes a stream above the last stream id when the server resets it.

## HTTP/2 client concurrent streams before the server settings

The HTTP/2 client now opens at most 100 concurrent streams until it receives the first SETTINGS frame of the server.
Before, the client opened as many streams as the caller offered requests.
RFC 9113 section 6.5.2 sets no initial limit, but recommends that servers allow at least 100 concurrent streams.
The limit of 100 applies only until the first SETTINGS frame and cannot be configured.
Further requests wait until a stream completes or the first SETTINGS frame arrives.

If the first SETTINGS frame has `SETTINGS_MAX_CONCURRENT_STREAMS`, the value of the server replaces the limit, whether it is higher or lower than 100.
The client may already have opened up to 100 streams before it processes that frame, and these streams stay open.
A server limit below 100 can therefore see more concurrent streams than it announced, at first.
The server then refuses the excess streams with `REFUSED_STREAM`, and the client handles that reset as described in the section about `RST_STREAM` before the response.
If the frame does not have the setting, the server announced no limit, and the client opens as many streams as the caller offers requests.
A later SETTINGS frame without the setting keeps the limit that is in place.
A `SETTINGS_MAX_CONCURRENT_STREAMS` value of 2^31 or more, for example 2^32-1, also means no limit.

## HTTP/2 stream flow-control errors

When a peer sends more DATA on a stream than its flow-control window allows, Akka HTTP resets the stream with `RST_STREAM` (`FLOW_CONTROL_ERROR`) as before. It now also stops using the stream, as RFC 9113 section 5.1 expects.

On the server, no response is sent on that stream. The buffered request data is released and the request entity fails with an `IllegalStateException` that names the exceeded window. DATA that the peer sent before it saw the reset is added back to the connection window and ignored.
A request that was still being collected for a strict entity is not dispatched to the route.

If the route already received the request and has not answered yet, the stream keeps counting against `max-concurrent-streams` until the route answers. This applies when the server reset the stream because the peer:

* sent more DATA than the stream-level window allows,
* sent `WINDOW_UPDATE` frames that overflow the stream-level window,
* sent a `WINDOW_UPDATE` frame with an increment of 0,
* sent DATA or HEADERS after it ended the stream, or
* sent DATA that does not match the declared `content-length`.

The response is then dropped without sending anything. A request entity that is still streaming fails with an exception that names the reason. If the route already received the whole body before the reset, the entity is not affected and completes normally.

The peer sees the stream as closed once it receives the `RST_STREAM`, but the server still counts it. A new stream that the peer opens while the route holds the reset request can therefore be refused with `REFUSED_STREAM`.

On a stream that the server reset this way, the peer's `RST_STREAM` is ignored and the stream keeps its slot until the route answers. On other streams, a `RST_STREAM` from the peer frees the stream as before.

On the client, the request entity that is still being sent on that stream is cancelled, the response entity fails, and the stream is free for the next request at once. Before, the client kept sending the request entity.

When a server sends a `WINDOW_UPDATE` that overflows the stream window after the client received a complete response, and the client still sends the request entity, the client cancels the request entity and resets the stream with `FLOW_CONTROL_ERROR`. A `WINDOW_UPDATE` with an increment of 0 does the same with `PROTOCOL_ERROR`. The buffered response entity stays readable, where it failed before. The stream counts as active until that entity is read or cancelled.

## WebSocket `toStrict` limit

Since Akka HTTP 10.8.1, `toStrict` on `TextMessage` and `BinaryMessage` fails with an `EntityStreamException` if the
message is larger than `akka.http.parsing.max-to-strict-bytes`, as `HttpEntity.toStrict` does. The default is `8m`.
Before, `toStrict` collected a message of any size.

* The limit counts bytes. For text messages it counts the bytes of the UTF-8 encoding.
* The limit also applies to messages that are already strict, so the result does not depend on how the message was split into frames.
* The Java method `toStrict(timeoutMillis, materializer)` applies the same default limit.
* `toStrict` without an explicit limit reads the setting from `akka.http.parsing` only. It does not follow
  `akka.http.server.parsing.max-to-strict-bytes` or `akka.http.client.parsing.max-to-strict-bytes`.

To accept larger messages, raise the limit or pass an explicit limit:

```
akka.http.parsing.max-to-strict-bytes = 32m
```

The new overload `toStrict(timeout, maxBytes)` takes the limit as an argument.

## HTTP/2 SETTINGS validation

A server or client sends a `GOAWAY` and does not acknowledge a SETTINGS frame that has `SETTINGS_ENABLE_PUSH` other than 0 or 1, a `SETTINGS_MAX_FRAME_SIZE` outside 16384 to 16777215, or a `SETTINGS_INITIAL_WINDOW_SIZE` above 2^31-1. The error code is `PROTOCOL_ERROR`, except `FLOW_CONTROL_ERROR` for `SETTINGS_INITIAL_WINDOW_SIZE`. A client also sends `GOAWAY` with `PROTOCOL_ERROR` when the server sends `SETTINGS_ENABLE_PUSH` with 1. When an `HTTP2-Settings` header of an h2c upgrade request has such a value, the server does not upgrade and answers the request over HTTP/1.1.

## Form field count limit

The unmarshaller for `application/x-www-form-urlencoded` entities now accepts at most `max-form-field-count` fields (10000 by default). An entity with more fields fails to unmarshal, and the form field directives reject the request. `formField` and `formFields` reject with a `MalformedFormFieldRejection`, and `formFieldMap`, `formFieldSeq` and `formFieldMultiMap` with a `MalformedRequestContentRejection`.

The form field directives read the limit from the request's parser settings, so it can be set with `akka.http.server.parsing.max-form-field-count` or with `withMaxFormFieldCount` on the parser settings of a request context. Parser settings passed to a server binding in code (`ServerSettings.parserSettings`) do not change the limit. Use `akka.http.server.parsing`, or `withParserSettings` in the route.

`entity(as[FormData])` with the default unmarshaller, and the client side, use `akka.http.parsing.max-form-field-count`. To apply other parser settings there, use `Unmarshaller.urlEncodedFormDataUnmarshaller(parserSettings, ranges)`. In the Java API, use `Unmarshaller.entityToWwwUrlEncodedFormData(parserSettings)`.

The directives `formFieldMap`, `formFieldSeq` and `formFieldMultiMap` now also parse `multipart/form-data` entities with the request's parser settings and log. Before, they used the settings from the actor system's configuration.

## JWT algorithm of HMAC secrets

Since Akka HTTP 10.8.1, a JWT secret with an HMAC algorithm accepts only tokens signed with its configured `algorithm`. Before, a secret configured for `HS256` also accepted tokens signed with `HMD5`, `HS224`, `HS384` or `HS512`. The `jwt` directive now answers such tokens with 401 Unauthorized.

If an issuer signs with another algorithm than the configured one, set `algorithm` in `akka.http.jwt.secrets` to the algorithm the issuer uses. If an issuer signs with several HMAC algorithms, add one entry for each algorithm. With several HMAC secrets, a key id in a token must be equal to the `key-id` of the entry for its algorithm. A token without a key id is also accepted. If the issuer uses the same key id for all algorithms, give the entries that same `key-id`:

```
akka.http.jwt.secrets = [
  { key-id: issuer-key, algorithm: HS256, secret: ${ISSUER_SECRET} }
  { key-id: issuer-key, algorithm: HS512, secret: ${ISSUER_SECRET} }
]
```

Public keys are not affected.

## CORS with a wildcard origin and credentials

Since Akka HTTP 10.8.1, the `cors` directive answers `Access-Control-Allow-Origin: *` without `Access-Control-Allow-Credentials` when `akka.http.cors.allowed-origins` is `["*"]`, which is the default.
The `akka.http.cors.allow-credentials` setting, which is `on` by default, has no effect in that case.
Before, the directive echoed the origin of the request and sent `Access-Control-Allow-Credentials: true`. The CORS specification does not allow credentials together with a wildcard origin.

You are affected if browser code from another origin calls your service with credentials, for example `fetch` with `credentials: "include"` or `XMLHttpRequest` with `withCredentials = true`, and you did not list the allowed origins. Requests without credentials work as before.
The browser then blocks the call:

* The `fetch` promise is rejected with a `TypeError`, and the browser console shows a CORS error. The error says that `Access-Control-Allow-Origin` must not be the wildcard `*` when the request includes credentials.
* If the request needs a preflight request, the browser does not send the actual request.
* If the request needs no preflight request, the server still processes it, but the browser does not let the calling code read the response.
* The server answers as usual and logs nothing about it.

To allow credentials, list the origins:

```
akka.http.cors {
  allowed-origins = ["https://app.example.com", "https://*.example.org"]
  allow-credentials = on
}
```

In code, use `withAllowedOrigins` on `CorsSettings`.

With listed origins, the directive echoes the matching origin as before, and now also adds a `Vary: Origin` header to those responses.

An actual request with several values in the `Origin` header is no longer treated as a CORS request, as was already the case for preflight requests.
It is passed to the inner route without CORS response headers, or rejected if `akka.http.cors.allow-generic-http-requests` is `off`.

## HTTP/2 client: complete response followed by `RST_STREAM(NO_ERROR)`

A server can send a complete response and then reset the stream with `RST_STREAM` (`NO_ERROR`) because it does not need the rest of the request, see RFC 9113 section 8.1. The client now keeps such a response entity readable. It delivers all its data and trailers and completes normally. Before, the entity failed with a `PeerClosedStreamException` if it was not fully read yet. A request entity that is still being sent is cancelled as before.

The stream keeps counting against the server's `SETTINGS_MAX_CONCURRENT_STREAMS` until the response entity is read or cancelled, the same as for a response without a reset. Further `RST_STREAM` frames on that stream are ignored, whatever their error code.

If the first `RST_STREAM` has another error code, or arrives before the response is complete, the response entity still fails. On the server, a `RST_STREAM` from the client still fails a request entity that is not fully read, also with `NO_ERROR`.

## HTTP/2 client: server closes the connection

When the server closes the connection, the HTTP/2 client now keeps a response readable if it was completely received.
Before, the client dropped the data that the application had not read yet, and the response entity completed without it.
Complete responses can still fail if the connection is reset, or closes in the middle of an HTTP/2 frame.
With `akka.http.client.stream-cancellation-delay = 0`, complete responses can also fail, for example over TLS.
Refused requests can then fail without the `REFUSED_STREAM` cause.
The `completion-timeout` no longer drops responses that wait for the caller after all streams are done.

The setting `akka.http.client.idle-timeout` limits how long the client keeps such entities.
The limit covers all kept entities of a connection together: an entity that is not read stays available while the application reads another one.
If the application reads none of them, they fail between one and two times the `idle-timeout` after the last read.
With `idle-timeout = infinite` there is no limit. The client then keeps the received data in memory until the application reads or cancels the entity.

A response entity that is not complete now fails with an exception.
Before, it completed normally, so the application could not detect that data was missing.

The managed persistent client fails requests without a response as before.
If complete responses still wait for the caller, these requests fail after the caller has taken the waiting responses.
Otherwise they fail at once. They do not wait until the kept entities are read.

While responses wait for the caller, the client can still take one more request from the application.
The client does not send it, and refuses it with `REFUSED_STREAM`. The managed persistent client answers it with a `502` response.
After a GOAWAY, the managed persistent client sends it again instead, on a new connection.
A plain connection flow fails its response stream with `RequestStreamResetException`, after the waiting responses.

## HTTP/2 client responses with status 1xx, 204 and 304

The HTTP/2 client now skips interim 1xx responses, such as 103 Early Hints, and returns the final response that follows.

A 204 or 304 response has no content, but the server may end the stream in a later frame. The caller receives the response with an empty entity at once. The stream counts as open until the server ends it. If the server sends content in a DATA frame, the client resets that stream with `RST_STREAM` (`PROTOCOL_ERROR`). The connection and the other streams keep working.

Before, a 1xx, 204 or 304 response that did not end the stream in the HEADERS frame failed all requests on the connection.

## HTTP/2 DATA frames on stream 0

Akka HTTP now treats a DATA frame with stream identifier 0 as a connection error of type `PROTOCOL_ERROR` (RFC 9113 section 6.1), in the server and in the client. Before, both ignored such a frame.

## HTTP/2 responses to HEAD requests

The HTTP/2 server now answers a HEAD request with the response headers only (RFC 9110 section 9.3.2), as the HTTP/1 server already did.
If the route returns an entity, its content type and content length are sent, and a streamed entity is cancelled. Trailers are not sent.
Error responses that the server creates itself, such as `400` and `414`, are also sent without content to a HEAD request.
This also holds for a HEAD request upgraded with h2c when `transparent-head-requests` is on.
Before, the server sent the entity as DATA frames. Some clients and proxies, such as Envoy, treat that as a protocol error and reset the stream.
