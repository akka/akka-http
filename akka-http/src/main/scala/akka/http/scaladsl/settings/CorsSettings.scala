/*
 * Copyright (C) 2024 Lightbend Inc. <https://akka.io>
 * Copyright 2016 Lomig Mégard
 */

package akka.http.scaladsl.settings

import akka.actor.ClassicActorSystemProvider
import akka.annotation.{ ApiMayChange, DoNotInherit }
import akka.http.impl.settings.CorsSettingsImpl
import akka.http.scaladsl.model.HttpMethod
import com.typesafe.config.Config

import scala.concurrent.duration.FiniteDuration

/**
 * Settings for the CORS support
 *
 * This implementation is based on the akka-http-cors project by Lomig Mégard, licensed under the Apache License, Version 2.0.
 *
 * Not for user extension
 */
@ApiMayChange @DoNotInherit
trait CorsSettings extends akka.http.javadsl.settings.CorsSettings { self: CorsSettingsImpl =>

  /**
   * Allow generic requests, that are outside the scope of the specification, for example lacking an `Origin` header
   * to pass through the directive.
   *
   * When false strict CORS filtering is applied and any invalid request will be rejected.
   */
  override def allowGenericHttpRequests: Boolean

  /**
   * If enabled, the header `Access-Control-Allow-Credentials`
   * is included in the response, indicating that the actual request can include user credentials. Examples of user
   * credentials are: cookies, HTTP authentication or client-side certificates.
   *
   * This has no effect when the allowed origins are set to `*`, because the CORS specification does not allow credentials
   * together with a wildcard origin. To allow credentials, list the origins explicitly with `withAllowedOrigins`.
   */
  override def allowCredentials: Boolean

  /**
   * List of origins that the CORS filter must allow.
   *
   * Can also be set to a single `*` to allow access to the resource from any origin.
   *
   * Controls the content of the `Access-Control-Allow-Origin` response header: if parameter is `*`,
   * a `*` is returned in `Access-Control-Allow-Origin` and credentials are not allowed. Otherwise the matching origin
   * from the `Origin` request header is echoed, together with a `Vary: Origin` response header.
   *
   * Hostname starting with `*.` will match any sub-domain. The scheme and the port are always strictly matched.
   *
   * The actual or preflight request is rejected if its origin is not allowed. A request with several origins is not
   * treated as a CORS request, `allowGenericHttpRequests` decides if it is passed through or rejected.
   */
  override def allowedOrigins: Set[String]

  /**
   * Set of request headers that are allowed when making an actual request.
   *
   * Controls the content of the `Access-Control-Allow-Headers` header in a preflight response: If set to a single `*`,
   * the headers from `Access-Control-Request-Headers` are echoed. Otherwise specified list of header names is returned
   * as part of the header.
   */
  override def allowedHeaders: Set[String]

  /**
   * List of methods allowed when making an actual request. The listed headers are returned as part of the
   * `Access-Control-Allow-Methods` preflight response header.
   *
   * The preflight request will be rejected if the `Access-Control-Request-Method` header's method is not part of the
   * list.
   */
  override def allowedMethods: Set[HttpMethod]

  /**
   * Set of headers (other than simple response headers) that browsers are allowed to access. If not empty, the listed
   * headers are returned as part of the `Access-Control-Expose-Headers` header in responses.
   */
  override def exposedHeaders: Set[String]

  /**
   * The time the browser is allowed to cache the results of a preflight request. This value is
   * returned as part of the `Access-Control-Max-Age` preflight response header. If `scala.concurrent.duration.Duration.Zero`,
   * the header is not added to the preflight response.
   */
  override def maxAge: FiniteDuration

  def withMaxAge(maxAge: FiniteDuration): CorsSettings =
    self.copy(maxAge = maxAge)

  override def withAllowAnyOrigin(): CorsSettings =
    self.copy(allowedOrigins = Set("*"))

  def withAllowedOrigins(origins: Set[String]): CorsSettings =
    self.copy(allowedOrigins = origins)

  override def withAllowAnyHeader(): CorsSettings =
    self.copy(allowedHeaders = Set("*"))
  def withAllowedHeaders(headerNames: Set[String]): CorsSettings =
    self.copy(allowedHeaders = headerNames)
  def withAllowedMethods(methods: Set[HttpMethod]): CorsSettings =
    self.copy(allowedMethods = methods)

  def withExposedHeaders(headerNames: Set[String]): CorsSettings =
    self.copy(exposedHeaders = headerNames)

  override def withAllowGenericHttpRequests(allow: Boolean): CorsSettings =
    self.copy(allowGenericHttpRequests = allow)

  override def withAllowCredentials(allow: Boolean): CorsSettings =
    self.copy(allowCredentials = allow)

}

object CorsSettings {
  def apply(system: ClassicActorSystemProvider): CorsSettings =
    CorsSettingsImpl(system.classicSystem)
  def apply(config: Config): CorsSettings =
    CorsSettingsImpl(config)
}
