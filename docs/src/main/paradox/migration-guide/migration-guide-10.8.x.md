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
