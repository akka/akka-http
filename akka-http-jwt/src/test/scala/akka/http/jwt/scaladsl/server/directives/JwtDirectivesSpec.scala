/*
 * Copyright (C) 2024 Lightbend Inc. <https://akka.io>
 */

package akka.http.jwt.scaladsl.server.directives

import akka.http.jwt.internal.{ JwtClaimsImpl, JwtSprayJson }
import akka.http.jwt.scaladsl.JwtSettings
import akka.http.scaladsl.model.HttpResponse
import akka.http.scaladsl.model.headers._
import akka.http.scaladsl.server.AuthenticationFailedRejection.CredentialsRejected
import akka.http.scaladsl.server.{ AuthenticationFailedRejection, AuthorizationFailedRejection, Directives, Route }
import akka.http.scaladsl.testkit.ScalatestRouteTest
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json.{ JsArray, JsBoolean, JsNumber, JsObject, JsString, JsValue, enrichString }

import java.io.File
import java.util.Base64

class JwtDirectivesSpec extends AnyWordSpec with ScalatestRouteTest with JwtDirectives with Directives with Matchers {

  def secret = "akka is great"

  override def testConfigSource =
    s"""
       akka.loglevel = DEBUG
       akka.http.jwt {
         dev = off
         realm = my-realm
         secrets: [
           {
             key-id: my-key
             issuer: my-issuer
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString(secret.getBytes)}"
           },
           {
             key-id: other-key
             issuer: my-secondary-issuer
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString("akka is better than great".getBytes)}"
           },
           {
             key-id: my-key-no-issuer
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString("akka is top".getBytes)}"
           }
         ]
       }
      """

  val basicClaims = Map[String, JsValue](
    "sub" -> JsString("1234567890"),
    "name" -> JsString("John Doe"),
    "iat" -> JsNumber(1516239022))

  def jwtHeader(claims: Map[String, JsValue] = basicClaims, secret: String = secret): Authorization = {
    val token = JwtSprayJson.encode(JsObject("alg" -> JsString("HS256")), JsObject(claims), secret)
    Authorization(OAuth2BearerToken(token))
  }

  def tokenWith(alg: String, kid: Option[String], key: String) = {
    val header = JsObject(Map("alg" -> JsString(alg)) ++ kid.map(k => "kid" -> JsString(k)))
    Authorization(OAuth2BearerToken(JwtSprayJson.encode(header, JsObject(basicClaims), key)))
  }

  def configTemplate(secret: String) = s"""
          akka.loglevel = DEBUG
          akka.http.jwt {
            dev = off
            realm = my-realm
            secrets: [
              $secret
            ]
          }
          """

  val credentialsRejected = AuthenticationFailedRejection(CredentialsRejected, HttpChallenges.oAuth2("my-realm"))

  "The jwt() directive" should {

    def route(): Route =
      jwt() { claims =>
        complete(claims.asInstanceOf[JwtClaimsImpl].claims.toString)
      }

    "extract the claims from a valid bearer token in the Authorization header" in {
      Get() ~> addHeader(jwtHeader(basicClaims)) ~> route() ~> check {
        responseAs[String] shouldBe """{"iat":1516239022,"name":"John Doe","sub":"1234567890"}"""
      }
    }

    "extract the claims from a valid bearer token with an issuer specified" in {
      Get() ~> addHeader(jwtHeader(basicClaims + ("iss" -> JsString("my-issuer")))) ~> route() ~> check {
        responseAs[String] shouldBe """{"iat":1516239022,"iss":"my-issuer","name":"John Doe","sub":"1234567890"}"""
      }

      Get() ~> addHeader(jwtHeader(basicClaims + ("iss" -> JsString("my-secondary-issuer")), secret = "akka is better than great")) ~> route() ~>
        check {
          responseAs[String] shouldBe """{"iat":1516239022,"iss":"my-secondary-issuer","name":"John Doe","sub":"1234567890"}"""
        }
    }

    "process the request if there is a matching secret configured with no issuer specified" in {
      val difIssuer = basicClaims + ("iss" -> JsString("other-issuer"))
      Get() ~> addHeader(jwtHeader(difIssuer, secret = "akka is top")) ~> route() ~> check {
        responseAs[String] shouldBe """{"iat":1516239022,"iss":"other-issuer","name":"John Doe","sub":"1234567890"}"""
      }
    }

    "reject the request if the bearer token is expired" in {
      val expired = basicClaims + ("exp" -> JsNumber(1516239022 - 1))
      Get() ~> addHeader(jwtHeader(expired)) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject the request if the bearer token is used before being valid" in {
      // notBefore is set to 60 seconds in the future
      val notBefore = basicClaims + ("nbf" -> JsNumber(System.currentTimeMillis() / 1000 + 60))
      Get() ~> addHeader(jwtHeader(notBefore)) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject the request if the bearer token uses a wrong secret" in {
      val token = JwtSprayJson.encode(JsObject("alg" -> JsString("HS256")), JsObject(basicClaims), "wrong-secret")
      Get() ~> addHeader(Authorization(OAuth2BearerToken(token))) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject the request if the bearer token has a different issuer than the secret configured" in {
      val difIssuer = basicClaims + ("iss" -> JsString("other-issuer"))
      Get() ~> addHeader(jwtHeader(difIssuer)) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject the request if the bearer token has a different key-id that the secret configured" in {
      val token = JwtSprayJson.encode(JsObject("alg" -> JsString("HS256"), "kid" -> JsString("other-key")), JsObject(basicClaims), secret)
      Get() ~> addHeader(Authorization(OAuth2BearerToken(token))) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject the request if the bearer token is signed with a different HMAC algorithm than the secret configured" in {
      // the secret is configured for HS256, the token is signed with HS512 using the same secret bytes
      val token = JwtSprayJson.encode(JsObject("alg" -> JsString("HS512")), JsObject(basicClaims), secret)
      Get() ~> addHeader(Authorization(OAuth2BearerToken(token))) ~> route() ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "reject a token signed with a different HMAC algorithm when a single secret is configured" in {
      // With a single configured secret the algorithm check during secret selection is skipped,
      // so the per-secret validation itself must reject a token signed with another HMAC algorithm.
      val singleSecret =
        s"""{
             key-id: only-key
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString(secret.getBytes)}"
           }"""
      val config = ConfigFactory.parseString(configTemplate(singleSecret)).withFallback(ConfigFactory.load())
      val route = jwt(settings = JwtSettings.apply(config)) { _ => complete("ok") }
      val token = JwtSprayJson.encode(JsObject("alg" -> JsString("HS512")), JsObject(basicClaims), secret)
      Get() ~> addHeader(Authorization(OAuth2BearerToken(token))) ~> route ~> check {
        rejection shouldEqual credentialsRejected
      }
    }

    "select by algorithm and enforce the key id when secrets use different HMAC algorithms" when {
      val otherSecret = "another secret"
      val mixed = configTemplate(s"""{
             key-id: key-256
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString(secret.getBytes)}"
           },
           {
             key-id: key-512
             algorithm: HS512
             secret: "${Base64.getEncoder.encodeToString(otherSecret.getBytes)}"
           }""")
      val mixedSettings = JwtSettings.apply(ConfigFactory.parseString(mixed).withFallback(ConfigFactory.load()))
      val mixedRoute = jwt(settings = mixedSettings) { _ => complete("ok") }

      "the token has no key id" in {
        Get() ~> addHeader(tokenWith("HS256", None, secret)) ~> mixedRoute ~> check {
          responseAs[String] shouldBe "ok"
        }
        Get() ~> addHeader(tokenWith("HS512", None, otherSecret)) ~> mixedRoute ~> check {
          responseAs[String] shouldBe "ok"
        }
      }
      "the key id names the secret for the algorithm" in {
        Get() ~> addHeader(tokenWith("HS256", Some("key-256"), secret)) ~> mixedRoute ~> check {
          responseAs[String] shouldBe "ok"
        }
        Get() ~> addHeader(tokenWith("HS512", Some("key-512"), otherSecret)) ~> mixedRoute ~> check {
          responseAs[String] shouldBe "ok"
        }
      }
      "the key id is unknown" in {
        Get() ~> addHeader(tokenWith("HS256", Some("nope"), secret)) ~> mixedRoute ~> check {
          rejection shouldEqual credentialsRejected
        }
      }
      "the key id names a secret for another algorithm" in {
        Get() ~> addHeader(tokenWith("HS256", Some("key-512"), secret)) ~> mixedRoute ~> check {
          rejection shouldEqual credentialsRejected
        }
        Get() ~> addHeader(tokenWith("HS512", Some("key-256"), otherSecret)) ~> mixedRoute ~> check {
          rejection shouldEqual credentialsRejected
        }
      }
      "describing why the token is rejected" in {
        def failure(token: Authorization) =
          mixedSettings.jwtSupport.validate(token.credentials.token()).left.map(_.getMessage)

        failure(tokenWith("HS256", Some("key-512"), secret)) shouldBe
          Left("Failed to verify JWT token because its key id does not name the secret for its algorithm")
        failure(tokenWith("HS384", None, secret)) shouldBe
          Left("Failed to verify JWT token because no configured secret matches its issuer and algorithm")
      }
    }

    "accept tokens of each HMAC algorithm when their secrets share a key id" when {
      def entry(keyId: String, algorithm: String, key: String) =
        s"""{
             key-id: $keyId
             algorithm: $algorithm
             secret: "${Base64.getEncoder.encodeToString(key.getBytes)}"
           }"""

      def routeFor(entries: String*) = {
        val config = ConfigFactory.parseString(configTemplate(entries.mkString(",\n")))
        jwt(settings = JwtSettings.apply(config.withFallback(ConfigFactory.load()))) { _ => complete("ok") }
      }

      "there is one secret for each algorithm" in {
        val route = routeFor(entry("shared", "HS256", secret), entry("shared", "HS512", secret))
        for (alg <- Seq("HS256", "HS512"); kid <- Seq(Some("shared"), None))
          Get() ~> addHeader(tokenWith(alg, kid, secret)) ~> route ~> check {
            responseAs[String] shouldBe "ok"
          }
        Get() ~> addHeader(tokenWith("HS512", Some("nope"), secret)) ~> route ~> check {
          rejection shouldEqual credentialsRejected
        }
      }
      "there are several secrets for one algorithm" in {
        val route = routeFor(
          entry("shared", "HS256", secret),
          entry("other", "HS512", "another secret"),
          entry("shared", "HS512", secret))
        for (alg <- Seq("HS256", "HS512"))
          Get() ~> addHeader(tokenWith(alg, Some("shared"), secret)) ~> route ~> check {
            responseAs[String] shouldBe "ok"
          }
      }
    }

    "ignore the key id of an HMAC token when only one HMAC secret is configured" when {
      val hmacSecret =
        s"""{
             key-id: key-256
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString(secret.getBytes)}"
           }"""

      def routeFor(config: String) = {
        val settings = JwtSettings.apply(ConfigFactory.parseString(config).withFallback(ConfigFactory.load()))
        jwt(settings = settings) { _ => complete("ok") }
      }

      "a public key is also configured" in {
        val route = routeFor(configTemplate(s"""$hmacSecret,
           {
             key-id: asymmetric-key
             algorithm: RS256
             public-key: "${getClass.getClassLoader.getResource("my-public.key").getPath}"
           }"""))
        Get() ~> addHeader(tokenWith("HS256", Some("nope"), secret)) ~> route ~> check {
          responseAs[String] shouldBe "ok"
        }
        Get() ~> addHeader(tokenWith("HS256", Some("asymmetric-key"), secret)) ~> route ~> check {
          responseAs[String] shouldBe "ok"
        }
      }
      "dev mode is on" in {
        val route = routeFor(configTemplate(hmacSecret) + "\nakka.http.jwt.dev = on")
        Get() ~> addHeader(tokenWith("HS256", Some("nope"), secret)) ~> route ~> check {
          responseAs[String] shouldBe "ok"
        }
      }
    }

    // JSON nested the given number of levels, the innermost value counts as one level
    def nested(levels: Int): JsValue = if (levels == 1) JsNumber(1) else JsObject("x" -> nested(levels - 1))

    // the claims object itself is the first level
    def nestedClaims(levels: Int): Map[String, JsValue] = basicClaims + ("data" -> nested(levels - 1))

    def devModeRoute: Route = {
      val config = ConfigFactory.parseString("akka.http.jwt.dev = on").withFallback(ConfigFactory.load())
      jwt(settings = JwtSettings(config)) { _ => complete("ok") }
    }

    val devModeCredentialsRejected =
      AuthenticationFailedRejection(CredentialsRejected, HttpChallenges.oAuth2("akka-http-jwt"))

    def unsignedJwtHeader(claims: Map[String, JsValue]): Authorization =
      Authorization(OAuth2BearerToken(JwtSprayJson.encode(JsObject("alg" -> JsString("none")), JsObject(claims))))

    "accept a signed token with claims nested 64 levels and reject deeper ones" in {
      Get() ~> addHeader(jwtHeader(nestedClaims(64))) ~> route() ~> check {
        responseAs[String].parseJson shouldBe JsObject(nestedClaims(64))
      }
      Seq(65, 200).foreach { levels =>
        Get() ~> addHeader(jwtHeader(nestedClaims(levels))) ~> route() ~> check {
          rejection shouldEqual credentialsRejected
        }
      }
    }

    "accept an unsigned token with claims nested 64 levels and reject deeper ones in dev mode" in {
      Get() ~> addHeader(unsignedJwtHeader(nestedClaims(64))) ~> devModeRoute ~> check {
        responseAs[String] shouldBe "ok"
      }
      Seq(65, 200).foreach { levels =>
        Get() ~> addHeader(unsignedJwtHeader(nestedClaims(levels))) ~> devModeRoute ~> check {
          rejection shouldEqual devModeCredentialsRejected
        }
      }
    }

    "accept a token with a header nested 64 levels and reject deeper ones" in {
      def nestedHeader(levels: Int): Authorization = {
        val header = JsObject("alg" -> JsString("HS256"), "x" -> nested(levels - 1))
        Authorization(OAuth2BearerToken(JwtSprayJson.encode(header, JsObject(basicClaims), secret)))
      }

      Get() ~> addHeader(nestedHeader(64)) ~> route() ~> check {
        handled shouldBe true
      }
      Get() ~> addHeader(nestedHeader(64)) ~> devModeRoute ~> check {
        handled shouldBe true
      }
      Seq(65, 200).foreach { levels =>
        Get() ~> addHeader(nestedHeader(levels)) ~> route() ~> check {
          rejection shouldEqual credentialsRejected
        }
        Get() ~> addHeader(nestedHeader(levels)) ~> devModeRoute ~> check {
          rejection shouldEqual devModeCredentialsRejected
        }
      }
    }

    "not count braces and brackets inside string values as nesting" in {
      val claims = basicClaims + ("data" -> JsString("\"" + "{[".repeat(100)))
      Get() ~> addHeader(jwtHeader(claims)) ~> route() ~> check {
        responseAs[String].parseJson shouldBe JsObject(claims)
      }
    }

    "reject the request if the bearer token is expired even when dev mod is on" in {

      val devModeSettings = "akka.http.jwt.dev = on"
      val config = ConfigFactory.parseString(devModeSettings).withFallback(ConfigFactory.load())
      val expired = basicClaims + ("exp" -> JsNumber(1516239022 - 1))

      val route = jwt(settings = JwtSettings.apply(config)) { _ => complete("ok") }

      Get() ~> addHeader(jwtHeader(expired)) ~> route ~> check {
        rejection shouldEqual AuthenticationFailedRejection(CredentialsRejected, HttpChallenges.oAuth2("akka-http-jwt"))
      }
    }
  }

  "The extracted JwtClaims from jwt() directive" should {

    "allow for extracting claims with a specific type" in {
      val extraClaims = basicClaims + ("int" -> JsNumber(42)) + ("double" -> JsNumber(42.42)) + ("long" -> JsNumber(11111111111L)) + ("bool" -> JsBoolean(true))
      val routeWithTypedClaims =
        jwt() { claims =>
          {
            val result = for {
              sub <- claims.stringClaim("sub")
              int <- claims.intClaim("int")
              long <- claims.longClaim("long")
              double <- claims.doubleClaim("double")
              bool <- claims.booleanClaim("bool")
            } yield s"$sub:$int:$long:$double:$bool"

            complete(result)
          }
        }

      Get() ~> addHeader(jwtHeader(extraClaims)) ~> routeWithTypedClaims ~> check {
        responseAs[String] shouldBe "1234567890:42:11111111111:42.42:true"
      }
    }

    "supply typed default values" in {

      Get() ~> addHeader(jwtHeader(basicClaims)) ~> {
        jwt() { claims =>
          val amount = claims.intClaim("amount").getOrElse(45)
          complete(amount.toString)
        }
      } ~> check {
        responseAs[String] shouldEqual "45"
      }
    }

    "create typed optional parameters that extract Some(value) when present" in {
      Get() ~> addHeader(jwtHeader(basicClaims + ("amount" -> JsNumber(12)))) ~> {
        jwt() { claims =>
          val amount = claims.intClaim("amount")
          complete(amount.toString)
        }
      } ~> check {
        responseAs[String] shouldEqual "Some(12)"
      }

      Get() ~> addHeader(jwtHeader(basicClaims + ("id" -> JsString("hello")))) ~> {
        jwt() { claims =>
          val id = claims.stringClaim("id")
          complete(id.toString)
        }
      } ~> check {
        responseAs[String] shouldEqual "Some(hello)"
      }
    }

    "create typed optional parameters that extract None when not present" in {
      Get() ~> addHeader(jwtHeader(basicClaims)) ~> {
        jwt() { claims =>
          val amount = claims.intClaim("amount")
          complete(amount.toString)
        }
      } ~> check {
        responseAs[String] shouldEqual "None"
      }
    }

    "allow extraction of a raw claim" in {
      val complexClaim = JsObject("id" -> JsString("abc"), "amount" -> JsNumber(12))
      Get() ~> addHeader(jwtHeader(basicClaims + ("extra" -> complexClaim))) ~> {
        jwt() {
          _.rawClaim("extra") match {
            case Some(f: JsValue) => complete(f.asJsObject.fields("id").toString)
            case _                => reject(AuthorizationFailedRejection)
          }
        }
      } ~> check {
        responseAs[String] shouldEqual "\"abc\"" // rawClaim returns the raw JSON value
      }
    }

    "allow extraction of a list of string claim values" in {
      Get() ~> addHeader(jwtHeader(basicClaims + ("roles" -> JsArray(JsString("read"), JsString("write"))))) ~> {
        jwt() {
          _.stringClaims("roles") match {
            case elems if elems.contains("read") => complete("ok")
            case _                               => reject(AuthorizationFailedRejection)
          }
        }
      } ~> check {
        responseAs[String] shouldEqual "ok"
      }
    }

    "allow for checking the value of the required claim" in {
      Get() ~> addHeader(jwtHeader(basicClaims)) ~> {
        jwt() {
          _.stringClaim("role") match {
            case Some("admin") => complete(HttpResponse())
            case _             => reject(AuthorizationFailedRejection)
          }
        }
      } ~> check {
        rejection shouldEqual AuthorizationFailedRejection
      }
    }

    "validate JWTs using asymmetric keys" in {
      val asymmetricSecret = configTemplate(
        s"""
             {
               key-id: asymmetric-key
               issuer: my-issuer
               algorithm: RS256
               public-key: "${getClass.getClassLoader.getResource("my-public.key").getPath}"
             }
          """)

      val config = ConfigFactory.parseString(asymmetricSecret).withFallback(ConfigFactory.load())
      val route =
        jwt(settings = JwtSettings.apply(config)) { claims =>
          complete(s"${claims.stringClaim("sub").get}:${claims.stringClaim("name").get}")
        }

      val jwtToken = Authorization(OAuth2BearerToken(
        read(getClass.getClassLoader.getResource("my-jwt-token.txt").getPath)
      ))
      Get() ~> addHeader(jwtToken) ~> route ~> check {
        responseAs[String] shouldBe "1234567890:John Doe"
      }
    }

    "reject when asymmetric secret is not properly configured" in {
      {
        val asymmetricUsingSecret = configTemplate(
          s"""
             {
               key-id: asymmetric-key
               issuer: my-issuer
               algorithm: RS256
               secret: "something"
             }
          """)

        val wrongConfig = ConfigFactory.parseString(asymmetricUsingSecret).withFallback(ConfigFactory.load())

        intercept[IllegalArgumentException] {
          Get() ~> jwt(settings = JwtSettings.apply(wrongConfig)) { _ => complete("ok") }
        }.getMessage should include("Secret literal for key id [asymmetric-key] not supported with asymmetric algorithms")
      }

      {
        val asymmetricWithoutPublicKey = configTemplate(
          s"""
             {
               key-id: asymmetric-key
               issuer: my-issuer
               algorithm: RS256
             }
          """)

        val wrongConfig = ConfigFactory.parseString(asymmetricWithoutPublicKey).withFallback(ConfigFactory.load())
        intercept[IllegalArgumentException] {
          Get() ~> jwt(settings = JwtSettings.apply(wrongConfig)) { _ => complete("ok") }
        }.getMessage should include("Depending on the used algorithm, a secret or a public key must be configured.")
      }
    }

    "ignore the key id of an unsigned token if using dev mode" in {
      val twoSecrets = configTemplate(s"""{
             key-id: key-a
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString(secret.getBytes)}"
           },
           {
             key-id: key-b
             algorithm: HS256
             secret: "${Base64.getEncoder.encodeToString("other".getBytes)}"
           }""")
      val config = ConfigFactory.parseString("akka.http.jwt.dev = on")
        .withFallback(ConfigFactory.parseString(twoSecrets))
        .withFallback(ConfigFactory.load())
      val route = jwt(settings = JwtSettings.apply(config)) { _ => complete("ok") }
      val header = Base64.getUrlEncoder.withoutPadding.encodeToString("""{"alg":"none","kid":"nope"}""".getBytes)
      val claims = Base64.getUrlEncoder.withoutPadding.encodeToString(JsObject(basicClaims).compactPrint.getBytes)
      Get() ~> addHeader(Authorization(OAuth2BearerToken(s"$header.$claims."))) ~> route ~> check {
        responseAs[String] shouldBe "ok"
      }
    }

    "ignore signature if using dev mode" in {
      val devModeSettings = "akka.http.jwt.dev = on"
      val config = ConfigFactory.parseString(devModeSettings).withFallback(ConfigFactory.load())

      val route =
        jwt(settings = JwtSettings.apply(config)) {
          _.stringClaim("sub") match {
            case Some(sub) => complete(sub)
            case None      => reject(AuthorizationFailedRejection)
          }
        }

      // removing the signature part of the JWT token, this makes it invalid unless dev mode is on
      val jwtTokenNoSignature =
        read(getClass.getClassLoader.getResource("my-jwt-token.txt").getPath).split('.').take(2).mkString(".")

      val header = Authorization(OAuth2BearerToken(jwtTokenNoSignature))
      Get() ~> addHeader(header) ~> route ~> check {
        responseAs[String] shouldBe "1234567890"
      }
    }

  }

  private def read(filePath: String): String = {
    val source = scala.io.Source.fromFile(new File(filePath), "UTF-8")
    try {
      source.mkString
    } finally {
      source.close()
    }
  }
}
