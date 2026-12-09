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
With `akka.http.parsing.illegal-response-header-value-processing-mode` set to `ignore` or `warn`, a header value with DEL is accepted instead of rejected. The DEL character may remain in the value.

The HTTP/1 renderers now fail with an `IllegalArgumentException` instead of writing a CR or LF byte taken from a chunk trailer header, a chunk extension, a status code reason phrase, a `Content-Type` value or a `Raw-Request-URI` header.
On the server, a response that fails this way is replaced by a `500 Internal Server Error` response and the failure is logged. The connection stays usable.

The HTTP/1 header value parser no longer treats the bytes following a UTF-8 lead byte (0xC0 to 0xF7) as part of the same character unless they are continuation bytes (0x80 to 0xBF).
A lead byte followed by a line terminator or any other byte that is not a continuation byte is kept as a single character, so the line terminator always ends the header line.
Header values with Latin-1 or other non-UTF-8 bytes are still accepted.

The HTTP/2 server answers a request whose header value contains DEL or another control character with `400 Bad Request` for that stream.
The HTTP/2 client fails a response whose header value contains DEL or another control character with the cause, and fails the response entity with the cause when a trailer block contains such a value or a pseudo-header, after the data received before it.
The HTTP/1 client fails a connection through a `CONNECT` proxy if the target host name contains a CR or LF character.
