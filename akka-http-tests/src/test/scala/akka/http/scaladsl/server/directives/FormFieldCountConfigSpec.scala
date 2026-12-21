/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.server
package directives

import akka.http.impl.settings.ParserSettingsImpl
import akka.http.scaladsl.model._
import akka.http.scaladsl.model.MediaTypes._

class FormFieldCountConfigSpec extends RoutingSpec {
  override def testConfigSource: String =
    super.testConfigSource +
      """
       akka.http.parsing.max-form-field-count = 4
       akka.http.server.parsing.max-form-field-count = 10
      """

  def form(n: Int) = HttpEntity(`application/x-www-form-urlencoded`, (1 to n).map(i => s"f$i=v").mkString("&"))

  "The form field count limit" should {
    "follow akka.http.server.parsing for form field directives" in {
      Post("/", form(10)) ~> formFieldMap { m => complete(m.size.toString) } ~> check {
        responseAs[String] shouldEqual "10"
      }
      Post("/", form(11)) ~> formFieldMap { _ => completeOk } ~> check {
        rejection shouldBe a[MalformedRequestContentRejection]
      }
    }
    "follow akka.http.parsing for the implicit FormData unmarshaller" in {
      Post("/", form(4)) ~> entity(as[FormData]) { f => complete(f.fields.size.toString) } ~> check {
        responseAs[String] shouldEqual "4"
      }
      Post("/", form(5)) ~> entity(as[FormData]) { _ => completeOk } ~> check {
        rejection shouldBe a[ValidationRejection]
      }
    }
    "read the actor system's settings from a cache" in {
      ParserSettingsImpl(system) should be theSameInstanceAs ParserSettingsImpl(system)
    }
  }
}
