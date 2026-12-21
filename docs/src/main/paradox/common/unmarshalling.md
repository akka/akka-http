# Unmarshalling

"Unmarshalling" is the process of converting some kind of a lower-level representation, often a "wire format", into a
higher-level (object) structure. Other popular names for it are "Deserialization" or "Unpickling".

In Akka HTTP "Unmarshalling" means the conversion of a lower-level source object, e.g. a `MessageEntity`
(which forms the "entity body" of an HTTP request or response) or a full @apidoc[HttpRequest] or @apidoc[HttpResponse],
into an instance of type `T`.

## Basic Design

Unmarshalling of instances of type `A` into instances of type `B` is performed by an @apidoc[Unmarshaller[A, B]].

@@@ div { .group-scala }
Akka HTTP also predefines a number of helpful aliases for the types of unmarshallers that you'll likely work with most:

@@snip [package.scala](/akka-http/src/main/scala/akka/http/scaladsl/unmarshalling/package.scala) { #unmarshaller-aliases }

@@@

At its core an @apidoc[Unmarshaller[A, B]] is very similar to a @scala[function `A => Future[B]`]@java[`Function<A, CompletionStage<B>>`] and as such quite a bit simpler
than its @ref[marshalling](marshalling.md) counterpart. The process of unmarshalling does not have to support
content negotiation which saves two additional layers of indirection that are required on the marshalling side.

## Using unmarshallers

For an example on how to use an unmarshaller on the server side, see for example the @ref[Dynamic Routing Example](../routing-dsl/index.md#dynamic-routing-example).
For the client side, see @ref[Processing Responses](../client-side/request-and-response.md#processing-responses)

## Predefined Unmarshallers

Akka HTTP already predefines a number of unmarshallers for the most common types.
Specifically these are:

 * @scala[@scaladoc[PredefinedFromStringUnmarshallers](akka.http.scaladsl.unmarshalling.PredefinedFromStringUnmarshallers)]
   @java[@javadoc[StringUnmarshallers](akka.http.javadsl.unmarshalling.StringUnmarshallers)]
    * `Byte`
    * `Short`
    * @scala[`Int`]@java[`Integer`]
    * `Long`
    * `Float`
    * `Double`
    * `Boolean`
 * @scala[@scaladoc[PredefinedFromEntityUnmarshallers](akka.http.scaladsl.unmarshalling.PredefinedFromEntityUnmarshallers)]
   @java[@apidoc[Unmarshaller]]
    * @scala[`Array[Byte]`]@java[`byte[]`]
    * @apidoc[akka.util.ByteString]
    * @scala[`Array[Char]`]@java[`char[]`]
    * `String`
    * @scala[`akka.http.scaladsl.model.FormData`]@java[`akka.http.javadsl.model.FormData`]

@@@ div { .group-scala }
 * @scaladoc[GenericUnmarshallers](akka.http.scaladsl.unmarshalling.GenericUnmarshallers)
    * @apidoc[Unmarshaller[T, T]](Unmarshaller) (identity unmarshaller)
    * @apidoc[Unmarshaller[Option[A], B]], if an @apidoc[Unmarshaller[A, B]] is available
    * @apidoc[Unmarshaller[A, Option[B]]], if an @apidoc[Unmarshaller[A, B]] is available
@@@

Additional unmarshallers are available in separate modules for specific content types, such as
@ref[JSON](json-support.md)@scala[ and @ref[XML](xml-support.md)].

### Entity size limit

The predefined unmarshallers from an entity collect the whole entity into memory. If the entity has a size limit of its
own, that limit applies. Entities read from the network carry the `max-content-length` limit, and routes can change it
with the @ref[withSizeLimit](../routing-dsl/directives/misc-directives/withSizeLimit.md) and
@ref[withoutSizeLimit](../routing-dsl/directives/misc-directives/withoutSizeLimit.md) directives.
If the entity has no size limit, such as an HTTP/2 request without a `content-length` header, the unmarshallers apply
`akka.http.parsing.max-to-strict-bytes` (default `8m`) as a default limit. An entity that is larger than the limit
fails the unmarshalling with an `EntityStreamSizeException`, which routes answer with `413 Content Too Large`.

The default is read from the shared `akka.http.parsing` section only. The unmarshallers also run on the client, so
`akka.http.server.parsing.max-to-strict-bytes` and the parser settings of a single server binding do not change it.
They do change `toStrictEntity`, `extractStrictEntity` and the form field directives, which collect through
`toStrictEntity`.

Transforming the data bytes of an entity, for example with `transformDataBytes`, keeps the earlier limit, and the
default applies on top of it, as for any entity without an explicit limit. Only a later `withSizeLimit` or
`withoutSizeLimit` on the transformed entity replaces the earlier limit and the default.

The unmarshallers in the JSON and XML support modules use the default as well, but they refer to
`Unmarshaller.byteStringUnmarshaller` or `byteArrayUnmarshaller` directly. A local implicit unmarshaller
does not change them. Use `withSizeLimit`, or change the setting, for these.

To collect a different amount for a single route, use an unmarshaller that takes the limit explicitly,
@scala[such as `Unmarshaller.limitedStringUnmarshaller(maxBytes)`]@java[such as `Unmarshaller.entityToString(maxBytes)`].
The explicit limit replaces the default, and a size limit of the entity still applies as well.
@scala[The Scala API has `limitedByteStringUnmarshaller`, `limitedByteArrayUnmarshaller`, `limitedCharArrayUnmarshaller`,
`limitedStringUnmarshaller` and `limitedUrlEncodedFormDataUnmarshaller` on the `Unmarshaller` companion object.
To use one in a route, define it as a local implicit, for example
`implicit val um: FromEntityUnmarshaller[String] = Unmarshaller.limitedStringUnmarshaller(20 * 1024 * 1024)`,
before `entity(as[String])`.]@java[The Java API has `entityToByteString`, `entityToByteArray`, `entityToCharArray`,
`entityToString` and `entityToWwwUrlEncodedFormData` with a `maxBytes` parameter.]

@@@ div { .group-scala }

## Implicit Resolution

The unmarshalling infrastructure of Akka HTTP relies on a type-class based approach, which means that @apidoc[Unmarshaller]
instances from a certain type `A` to a certain type `B` have to be available implicitly.

The implicits for most of the predefined unmarshallers in Akka HTTP are provided through the companion object of the
@apidoc[Unmarshaller] trait. This means that they are always available and never need to be explicitly imported.
Additionally, you can simply "override" them by bringing your own custom version into local scope.

@@@

## Custom Unmarshallers

Akka HTTP gives you a few convenience tools for constructing unmarshallers for your own types.
Usually you won't have to "manually" implement the @apidoc[Unmarshaller] @scala[trait]@java[class] directly.
Rather, it should be possible to use one of the convenience construction helpers defined on
@scala[the @apidoc[Unmarshaller] companion]@java[@apidoc[Unmarshaller]]:

Scala
:  @@snip [Unmarshaller.scala](/akka-http/src/main/scala/akka/http/scaladsl/unmarshalling/Unmarshaller.scala) { #unmarshaller-creation }

Java
:  @@snip [Unmarshallers.scala](/akka-http/src/main/java/akka/http/javadsl/unmarshalling/Unmarshallers.java) { #unmarshaller-creation }

@@@ note
To avoid unnecessary memory pressure, unmarshallers should make sure to either fully consume the incoming entity data stream, or make sure it is properly cancelled on error.
Failure to do so might keep the remaining part of the stream in memory for longer than necessary.
@@@

## Deriving Unmarshallers

Sometimes you can save yourself some work by reusing existing unmarshallers for your custom ones.
The idea is to "wrap" an existing unmarshaller with some logic to "re-target" it to your type.

Usually what you want to do is to transform the output of some existing unmarshaller and convert it to your type.
For this type of unmarshaller transformation Akka HTTP defines these methods:

@@@ div { .group-scala }
 * `baseUnmarshaller.transform`
 * `baseUnmarshaller.map`
 * `baseUnmarshaller.mapWithInput`
 * `baseUnmarshaller.flatMap`
 * `baseUnmarshaller.flatMapWithInput`
 * `baseUnmarshaller.recover`
 * `baseUnmarshaller.withDefaultValue`
 * `baseUnmarshaller.mapWithCharset` (only available for FromEntityUnmarshallers)
 * `baseUnmarshaller.forContentTypes` (only available for FromEntityUnmarshallers)
@@@

@@@ div { .group-java }
 * `baseMarshaller.thenApply`
 * `baseMarshaller.flatMap`
 * `Unmarshaller.forMediaType` (to derive from a @apidoc[HttpEntity] unmarshaller)
 * `Unmarshaller.forMediaTypes` (to derive from a @apidoc[HttpEntity] unmarshaller)
@@@

The method signatures should make their semantics relatively clear.

## Using Unmarshallers

In many places throughout Akka HTTP unmarshallers are used implicitly, e.g. when you want to access the @ref[entity](../routing-dsl/directives/marshalling-directives/entity.md)
of a request using the @ref[Routing DSL](../routing-dsl/index.md).

However, you can also use the unmarshalling infrastructure directly if you wish, which can be useful for example in tests.
The best entry point for this is the @scala[`akka.http.scaladsl.unmarshalling.Unmarshal` object]@java[`akka.http.javadsl.unmarshalling.StringUnmarshallers` class], which you can use like this:

Scala
:  @@snip [UnmarshalSpec.scala](/docs/src/test/scala/docs/http/scaladsl/UnmarshalSpec.scala) { #use-unmarshal }

Java
:  @@snip [UnmarshalTest.scala](/docs/src/test/java/docs/http/javadsl/UnmarshalTest.java) { #imports #use-unmarshal }
