/*
 * Copyright 2024 Lightbend Inc.
 */

/*
 * Copied from github.com/jwt-scala/jwt-scala/ with this license:
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package akka.http.jwt.internal

import akka.annotation.InternalApi
import pdi.jwt.exceptions.JwtNonStringException
import pdi.jwt.{ JwtAlgorithm, JwtClaim, JwtHeader, JwtJsonCommon }
import spray.json._

import java.time.Clock

/**
 * INTERNAL API
 *
 * Implementation of `JwtCore` using `JsObject` from spray-json.
 *
 * This class originally came from jwt-spray-json,
 * but was removed in https://github.com/jwt-scala/jwt-scala/commit/bf1131ce02480103c0b953b97da001105a3ee038
 */
@InternalApi
private[jwt] trait JwtSprayJsonParser[H, C] extends JwtJsonCommon[JsObject, H, C] {
  protected def parse(value: String): JsObject = {
    JwtSprayJson.requireNestingWithinLimit(value)
    value.parseJson.asJsObject
  }

  protected def stringify(value: JsObject): String = value.compactPrint

  protected def getAlgorithm(header: JsObject): Option[JwtAlgorithm] =
    header.fields.get("alg").flatMap {
      case JsString("none") => None
      case JsString(algo)   => Option(JwtAlgorithm.fromString(algo))
      case JsNull           => None
      case _                => throw new JwtNonStringException("alg")
    }

}

/** INTERNAL API */
@InternalApi
private[jwt] object JwtSprayJson extends JwtSprayJson(Clock.systemUTC) {
  def apply(clock: Clock): JwtSprayJson = new JwtSprayJson(clock)

  /**
   * Maximum nesting depth accepted in a token's JSON. JWT headers and claims are shallow in
   * practice, while the spray-json parser and printer recurse per level. A deeply nested payload
   * would otherwise exhaust the stack while the JSON is parsed or printed, before the signature
   * is even checked.
   */
  private val MaxJsonNesting = 64

  private final class JsonNestingTooDeepException
    extends RuntimeException(s"JWT JSON nesting exceeds the maximum of $MaxJsonNesting")

  /**
   * Reject JSON nested deeper than [[MaxJsonNesting]] without recursing, so the recursive
   * spray-json parse and print that follow stay well within the stack. Braces and brackets inside
   * string literals are ignored.
   */
  def requireNestingWithinLimit(json: String): Unit = {
    var depth = 0
    var inString = false
    var escaped = false
    var i = 0
    val len = json.length
    while (i < len) {
      val c = json.charAt(i)
      if (inString) {
        if (escaped) escaped = false
        else if (c == '\\') escaped = true
        else if (c == '"') inString = false
      } else c match {
        case '"' => inString = true
        case '{' | '[' =>
          depth += 1
          if (depth > MaxJsonNesting) throw new JsonNestingTooDeepException
        case '}' | ']' => depth -= 1
        case _         =>
      }
      i += 1
    }
  }
}

/** INTERNAL API */
@InternalApi
private[jwt] class JwtSprayJson(override val clock: Clock) extends JwtSprayJsonParser[JwtHeader, JwtClaim] {

  import DefaultJsonProtocol._
  override def parseHeader(header: String): JwtHeader = {
    val jsObj = parse(header)
    JwtHeader(
      algorithm = getAlgorithm(jsObj),
      typ = safeGetField[String](jsObj, "typ"),
      contentType = safeGetField[String](jsObj, "cty"),
      keyId = safeGetField[String](jsObj, "kid"))
  }

  override def parseClaim(claim: String): JwtClaim = {
    val jsObj = parse(claim)
    val content = JsObject(jsObj.fields - "iss" - "sub" - "aud" - "exp" - "nbf" - "iat" - "jti")
    JwtClaim(
      content = stringify(content),
      issuer = safeGetField[String](jsObj, "iss"),
      subject = safeGetField[String](jsObj, "sub"),
      audience = safeGetField[Set[String]](jsObj, "aud")
        .orElse(safeGetField[String](jsObj, "aud").map(s => Set(s))),
      expiration = safeGetField[Long](jsObj, "exp"),
      notBefore = safeGetField[Long](jsObj, "nbf"),
      issuedAt = safeGetField[Long](jsObj, "iat"),
      jwtId = safeGetField[String](jsObj, "jti"))
  }

  private[this] def safeRead[A: JsonReader](js: JsValue) =
    safeReader[A].read(js).fold(_ => None, a => Option(a))

  private[this] def safeGetField[A: JsonReader](js: JsObject, name: String) =
    js.fields.get(name).flatMap(safeRead[A])
}
