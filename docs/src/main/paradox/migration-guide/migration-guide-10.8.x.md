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

The HTTP/1 parser for requests and responses now rejects the DEL character (0x7F) in header values, as it already did for NUL and the other control characters below 0x20 except horizontal tab.
Such a message fails to parse like any other header value with an illegal character, which results in a `400 Bad Request` on the server side.
With `akka.http.parsing.illegal-response-header-value-processing-mode` set to `ignore` or `warn`, a header value with DEL is accepted instead of rejected. The DEL character may remain in the value.

The HTTP/1 renderers now fail the stream with an `IllegalArgumentException` instead of writing a CR or LF character taken from a chunk trailer header, a chunk extension, a status code reason phrase, a `Content-Type` value or the request line.

The HTTP/1 header value parser no longer treats the bytes following a UTF-8 lead byte (0xC0 to 0xF7) as part of the character unless they are continuation bytes (0x80 to 0xBF).
A lead byte followed by anything else, such as a line terminator or a byte below 0x80, is handled like any other illegal character, so the line terminator always ends the header line.
Input like `X-A: a<0xC3>` followed by a line break previously produced one header that swallowed the next line. It is now rejected, or parsed as separate header lines when illegal characters are ignored.
Header values with Latin-1 or other non-UTF-8 bytes, where a UTF-8 lead byte (0xC2 to 0xF4) is not followed by valid continuation bytes, such as a single 0xE9 (`é`), are therefore rejected with a `400 Bad Request` on the server side where they used to be copied through.
Setting `akka.http.parsing.illegal-response-header-value-processing-mode` to `ignore` or `warn` accepts such values instead of rejecting them. The illegal byte may remain in the value, and the line terminator still ends the header. Despite its name the setting applies to parsed requests as well as responses.

The HTTP/2 server answers a request whose header value contains DEL or another control character with `400 Bad Request` for that stream.
The HTTP/1 client refuses a `CONNECT` proxy target host name that contains a CR or LF character.
